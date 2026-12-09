//! 远控会话生命周期内聚实现：安全媒体句柄表、非阻塞输入发送泵、切网平滑重连、退场修饰键释放与自适应虚拟屏清理。
//!
//! @author kongweiguang

use std::{
    collections::BTreeMap,
    sync::{
        Arc, LazyLock, RwLock, Weak,
        atomic::{AtomicI64, Ordering},
    },
    time::{Duration, Instant},
};

use nndesk_application::{
    AppError, ShutdownDeadline, ViewerConnectRequest, ViewerSessionOrchestrator,
    ports::transport::PeerTransport,
};
use nndesk_domain::{EndpointIdentity, SessionGeneration, SessionPhase};
use nndesk_protocol::{ControlMessage, DisplayDescriptor, ReliableInputEvent, RemotePowerAction};
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;

use crate::{
    error::MobileError,
    media::SessionMediaEngine,
    runtime::control_rpc::{launch_remote_app_over_transport, query_remote_apps_over_transport},
    session::{
        MobileRemoteSession,
        pumps::{spawn_service_takeover_auto_reconnect, spawn_session_pumps},
    },
    types::{
        MobileDeviceOs, MobileDisplayItem, MobileHostCapabilities, MobileInteractionMode,
        MobileQualityPreset, MobileRemoteAppItem, MobileSessionPhase, MobileSessionSnapshot,
        MobileTelemetry, MobileTransportPath, format_codec_label, is_full_control,
    },
};

pub(crate) static NEXT_SESSION_HANDLE: AtomicI64 = AtomicI64::new(1);
/// 被控端宣告 `HostServiceTakeover` 后允许静默转入服务接管重连的最大等待窗口（15 秒）。
///
/// 设计原因与约束：有界 TTL 确保偶发未兑现的移交通知自动过期，绝不会在数分钟后劫持无关的 `SessionClosing` 或断流错误。
pub const SERVICE_TAKEOVER_PENDING_TTL: Duration = Duration::from_secs(15);

/// 判断服务接管待命截止时刻在给定 `now` 是否仍处于有效窗口内（纯函数供确定性边界单测复用）。
pub fn is_service_takeover_deadline_active(deadline: Option<Instant>, now: Instant) -> bool {
    deadline.is_some_and(|until| now <= until)
}
pub(crate) static SESSION_MEDIA_REGISTRY: LazyLock<
    RwLock<BTreeMap<i64, Weak<SessionMediaEngine>>>,
> = LazyLock::new(|| RwLock::new(BTreeMap::new()));

/// 在全局弱引用注册表中登记会话媒体引擎并返回单调递增正整数句柄。
pub fn register_session_media_engine(engine: &Arc<SessionMediaEngine>) -> i64 {
    let handle = NEXT_SESSION_HANDLE.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    SESSION_MEDIA_REGISTRY
        .write()
        .unwrap_or_else(|p| p.into_inner())
        .insert(handle, Arc::downgrade(engine));
    handle
}

/// 从全局弱引用注册表移除指定会话媒体句柄。
pub fn unregister_session_media_engine(handle: i64) {
    SESSION_MEDIA_REGISTRY
        .write()
        .unwrap_or_else(|p| p.into_inner())
        .remove(&handle);
}

/// 根据整数句柄从全局弱引用表安全查找会话媒体引擎（绝不裸指针强转，免疫悬垂指针 UAF）。
pub fn lookup_session_media_engine(handle: i64) -> Option<Arc<SessionMediaEngine>> {
    SESSION_MEDIA_REGISTRY
        .read()
        .unwrap_or_else(|p| p.into_inner())
        .get(&handle)
        .and_then(Weak::upgrade)
}

impl Drop for MobileRemoteSession {
    fn drop(&mut self) {
        self.media_engine.detach_surface();
        self.session_closed_cancel.cancel();
        self.rpc_hub.fail_all("远控会话对象已释放");
        if let Some(cancel) = self
            .mirror
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .pump_cancel
            .take()
        {
            cancel.cancel();
        }
        unregister_session_media_engine(self.handle_id);
    }
}

#[derive(Clone, Debug)]
pub(crate) struct SessionUiMirrorState {
    pub(crate) interaction_mode: MobileInteractionMode,
    pub(crate) quality_preset: MobileQualityPreset,
    pub(crate) adaptive_display_enabled: bool,
    pub(crate) adaptive_virtual_display_id: Option<u16>,
    pub(crate) pending_adaptive_attach: bool,
    pub(crate) previous_physical_display_id: Option<u16>,
    pub(crate) mic_passthrough_enabled: bool,
    pub(crate) host_audio_muted: bool,
    pub(crate) privacy_curtain_enabled: bool,
    pub(crate) auto_lock_on_disconnect: bool,
    pub(crate) connect_request: ViewerConnectRequest,
    pub(crate) pump_cancel: Option<CancellationToken>,
    /// 远端主动发送 `SessionClosing { reason }` 或服务接管重连耗尽时保留的真实错误原因。
    pub(crate) remote_failure: Option<String>,
}

pub(crate) enum NonBlockingInputCmd {
    MouseMove {
        display_id: u16,
        x_norm: u16,
        y_norm: u16,
    },
    MouseRelative {
        dx: i16,
        dy: i16,
    },
    Reliable(ReliableInputEvent),
    ForceReleaseModifiers,
}

/// 启动单会话专用的无锁/非阻塞输入消费任务（会话关闭取消令牌触发时立即退出，零协程残留）。
pub(crate) fn spawn_input_pump(
    rt_handle: &tokio::runtime::Handle,
    orchestrator: Arc<ViewerSessionOrchestrator>,
    mut rx: mpsc::UnboundedReceiver<NonBlockingInputCmd>,
    session_closed: CancellationToken,
) {
    rt_handle.spawn(async move {
        loop {
            let cmd = tokio::select! {
                biased;
                _ = session_closed.cancelled() => break,
                maybe = rx.recv() => match maybe {
                    Some(cmd) => cmd,
                    None => break,
                },
            };
            match cmd {
                NonBlockingInputCmd::MouseMove {
                    display_id,
                    x_norm,
                    y_norm,
                } => {
                    let _ = orchestrator
                        .send_mouse_move(display_id, x_norm, y_norm)
                        .await;
                }
                NonBlockingInputCmd::MouseRelative { dx, dy } => {
                    let _ = orchestrator.send_mouse_relative(dx, dy).await;
                }
                NonBlockingInputCmd::Reliable(ev) => {
                    let _ = orchestrator.send_reliable_input(ev).await;
                }
                NonBlockingInputCmd::ForceReleaseModifiers => {
                    let _ = orchestrator.release_all_modifiers().await;
                }
            }
        }
    });
}

impl MobileRemoteSession {
    /// 检查当前是否允许向被控端发送键鼠事件（观看模式或非推流阶段严格拦截）。
    pub(crate) fn allows_outgoing_input(&self) -> bool {
        let mode = self
            .mirror
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .interaction_mode;
        if mode == MobileInteractionMode::ViewOnly {
            return false;
        }
        let snap = self.orchestrator.snapshot();
        snap.phase == SessionPhase::Streaming && is_full_control(snap.access_mode)
    }

    /// 推送最新会话快照至外层 Kotlin 监听器（先在锁外构造快照，严防跨 JNI 重入死锁）。
    pub(crate) fn emit_snapshot_changed(&self) {
        let snap = self.build_snapshot();
        self.listener.on_session_snapshot_changed(snap);
    }

    /// 构造完整的跨语言 `MobileSessionSnapshot`。
    pub(crate) fn build_snapshot(&self) -> MobileSessionSnapshot {
        let core = self.orchestrator.snapshot();
        let mirror = self
            .mirror
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        let closed_by_user = self.closed_by_user.load(Ordering::Acquire);
        let takeover_reconnecting =
            self.service_takeover_reconnecting.load(Ordering::Acquire) && !closed_by_user;
        let (phase, reconnect_attempt, last_error) = if takeover_reconnecting {
            (
                MobileSessionPhase::Reconnecting,
                self.service_takeover_attempt.load(Ordering::Acquire).max(1) as i32,
                None,
            )
        } else if !closed_by_user
            && let Some(remote_err) = mirror.remote_failure.clone()
        {
            (MobileSessionPhase::Failed, 0, Some(remote_err))
        } else {
            let attempt = match core.phase {
                SessionPhase::Reconnecting { attempt } => attempt as i32,
                _ => 0,
            };
            (MobileSessionPhase::from(core.phase), attempt, core.last_error)
        };
        let (video_width, video_height, adjustment_reasons) = match &core.negotiated {
            Some(neg) => (
                neg.width as i32,
                neg.height as i32,
                neg.adjustment_reasons.clone(),
            ),
            None => (1920, 1080, Vec::new()),
        };
        let host_label = core
            .remote_host_name
            .unwrap_or_else(|| core.target_endpoint.short_label());
        let capabilities = core
            .remote_capabilities
            .as_ref()
            .map(MobileHostCapabilities::from)
            .unwrap_or_default();
        let frame_delay = core.telemetry.frame_delay_ms();
        let telemetry = MobileTelemetry {
            path_kind: MobileTransportPath::from(core.telemetry.path_kind),
            rtt_ms: core.telemetry.rtt_ms as i32,
            fps: core.telemetry.fps,
            bitrate_kbps: core.telemetry.bitrate_kbps as i32,
            encode_ms: core.telemetry.encode_ms,
            decode_ms: core.telemetry.decode_ms,
            frame_delay_ms: frame_delay,
            packet_loss_pct: core.telemetry.packet_loss_pct,
            codec_name: format_codec_label(
                core.telemetry
                    .codec
                    .or_else(|| core.negotiated.as_ref().map(|n| n.selected_codec)),
            ),
            hw_accelerated: core.telemetry.hw_accelerated,
        };

        MobileSessionSnapshot {
            session_id: core.session_id.to_string(),
            phase,
            reconnect_attempt,
            target_endpoint: core.target_endpoint.as_str().to_owned(),
            remote_host_name: host_label,
            remote_os: core
                .remote_os
                .map(MobileDeviceOs::from)
                .unwrap_or(MobileDeviceOs::Unknown),
            granted_full_control: is_full_control(core.access_mode),
            interaction_mode: if is_full_control(core.access_mode) {
                mirror.interaction_mode
            } else {
                MobileInteractionMode::ViewOnly
            },
            quality_preset: mirror.quality_preset,
            target_fps: i32::from(core.profile.target_fps),
            video_width,
            video_height,
            active_display_id: core.active_display_id.map(i32::from).unwrap_or(0),
            displays: core.displays.iter().map(MobileDisplayItem::from).collect(),
            adaptive_display_enabled: mirror.adaptive_display_enabled,
            adaptive_virtual_display_id: mirror.adaptive_virtual_display_id.map(i32::from),
            force_relay: core.force_relay,
            local_audio_muted: self.media_engine.audio().is_local_muted(),
            mic_passthrough_enabled: mirror.mic_passthrough_enabled,
            host_audio_muted: mirror.host_audio_muted,
            privacy_curtain_enabled: mirror.privacy_curtain_enabled,
            auto_lock_on_disconnect: mirror.auto_lock_on_disconnect,
            capabilities,
            telemetry,
            adjustment_reasons,
            last_error,
        }
    }

    /// 当收到远端显示器拓扑更新且处于等待自适应虚拟屏挂载阶段时，自动记录并返回新建虚拟屏 ID。
    pub(crate) fn note_virtual_display_from_topology(
        &self,
        displays: &[DisplayDescriptor],
    ) -> Option<u16> {
        let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
        if !guard.adaptive_display_enabled {
            return None;
        }
        let found = displays.iter().rev().find(|d| d.is_virtual).map(|d| d.id)?;
        guard.adaptive_virtual_display_id = Some(found);
        if guard.pending_adaptive_attach {
            guard.pending_adaptive_attach = false;
            return Some(found);
        }
        None
    }

    /// 发送任意 Plane 0 控制消息。
    pub(crate) async fn send_raw_control(&self, msg: ControlMessage) -> Result<(), MobileError> {
        let transport = self
            .orchestrator
            .active_transport()
            .ok_or_else(|| MobileError::network("会话传输连接尚未就绪或已断开"))?;
        Ok(transport.send_control(&msg).await?)
    }

    /// 在活跃远控会话上枚举远端电脑已安装桌面应用。
    pub(crate) async fn list_remote_apps_inner(
        &self,
    ) -> Result<Vec<MobileRemoteAppItem>, MobileError> {
        let transport = self
            .orchestrator
            .active_transport()
            .ok_or_else(|| MobileError::network("会话传输连接尚未就绪或已断开"))?;
        query_remote_apps_over_transport(transport.as_ref(), &self.rpc_hub).await
    }

    /// 在活跃远控会话上一键拉起远端电脑指定桌面应用（要求拥有完整控制权限）。
    pub(crate) async fn launch_remote_app_inner(
        &self,
        app: MobileRemoteAppItem,
    ) -> Result<(), MobileError> {
        if !is_full_control(self.orchestrator.snapshot().access_mode) {
            return Err(MobileError::PermissionDenied {
                reason: "当前远控会话处于只读观看授权，无法启动远端电脑应用".to_owned(),
            });
        }
        let transport = self
            .orchestrator
            .active_transport()
            .ok_or_else(|| MobileError::network("会话传输连接尚未就绪或已断开"))?;
        launch_remote_app_over_transport(transport.as_ref(), &self.rpc_hub, app).await
    }

    /// 记录被控端 `HostServiceTakeover` 移交通知的 15 秒有界截止时刻。
    ///
    /// 设计原因与约束：用 `Instant + SERVICE_TAKEOVER_PENDING_TTL` 替代无界布尔标志，
    /// 避免未兑现的服务切换预告长期滞留并在后续劫持无关的远端关闭原因。
    pub(crate) fn arm_service_takeover_deadline(&self) {
        let mut guard = self
            .service_takeover_deadline
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        *guard = Some(Instant::now() + SERVICE_TAKEOVER_PENDING_TTL);
    }

    /// 原子消费服务接管待命截止时刻，仅在未超过 15 秒 TTL 时返回 `true`。
    pub(crate) fn take_valid_service_takeover_deadline(&self) -> bool {
        let deadline = self
            .service_takeover_deadline
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .take();
        is_service_takeover_deadline_active(deadline, Instant::now())
    }

    /// 显式清空服务接管待命截止时刻（在断流重连、远端终态失败与主动断开时调用，阻断跨代次残留）。
    pub(crate) fn clear_service_takeover_deadline(&self) {
        *self
            .service_takeover_deadline
            .lock()
            .unwrap_or_else(|p| p.into_inner()) = None;
    }

    /// 处理远端主动下发的 `ControlMessage::SessionClosing { reason }`：
    /// - 本地主动退出期间直接忽略；
    /// - 若此前已收到 `HostServiceTakeover` 移交通知且尚未超过 15 秒 TTL，则转入非破坏服务接管自动重连而不报红框；
    /// - 否则保留 `remote_failure = Some(reason)`、切为 `MobileSessionPhase::Failed` 并回调 `on_session_error`，
    ///   杜绝 Windows 锁屏（`0x80070005`）等远端关闭原因被静默吞掉并错退回控制台。
    pub(crate) async fn on_remote_session_closing(
        self: &Arc<Self>,
        closing_gen: SessionGeneration,
        reason: String,
    ) {
        if self.closed_by_user.load(Ordering::Acquire)
            || self.session_closed_cancel.is_cancelled()
        {
            return;
        }
        let snap = self.orchestrator.snapshot();
        if snap.generation != closing_gen || snap.phase.is_terminal() {
            return;
        }
        if self.take_valid_service_takeover_deadline() {
            self.begin_service_takeover_reconnect().await;
            return;
        }
        let normalized = normalize_remote_close_reason(&reason);
        self.fail_session_from_remote(normalized).await;
    }

    /// 将远端主动关闭或服务接管自动重连耗尽收敛为可诊断的 `Failed` 终态，保留错误文案并回收媒体与传输句柄。
    ///
    /// 设计原因与约束：先完成底层传输与连接池回收，再原子发布 `remote_failure`、回调 `on_session_error`
    /// 并推送 `Failed` 快照，确保观测到终态 `Failed` 时错误通知已送达且旧连接已释放，点击「重新连接」不会撞上残留传输。
    pub(crate) async fn fail_session_from_remote(self: &Arc<Self>, reason: String) {
        if self.closed_by_user.load(Ordering::Acquire) {
            return;
        }
        self.clear_service_takeover_deadline();
        self.service_takeover_reconnecting
            .store(false, Ordering::Release);
        self.service_takeover_attempt.store(0, Ordering::Release);
        self.media_engine.detach_surface();
        self.session_closed_cancel.cancel();
        self.rpc_hub.fail_all(&reason);
        let maybe_cancel = {
            let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
            guard.adaptive_display_enabled = false;
            guard.pending_adaptive_attach = false;
            guard.adaptive_virtual_display_id = None;
            guard.pump_cancel.take()
        };
        if let Some(cancel) = maybe_cancel {
            cancel.cancel();
        }

        let target_ep = self.target_endpoint();
        let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(2));
        let _ = self.orchestrator.disconnect(&reason, deadline).await;
        self.runtime.lightweight_pool.evict(&target_ep).await;
        self.runtime.unregister_live_session(self.handle_id);
        unregister_session_media_engine(self.handle_id);
        {
            let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
            guard.remote_failure = Some(reason.clone());
        }
        self.listener.on_session_error(reason);
        self.emit_snapshot_changed();
    }

    /// 收到 `HostServiceTakeover` 后断开旧桌面宿主连接并启动后台有界退避自动重连，期间对外呈现 `Reconnecting`。
    async fn begin_service_takeover_reconnect(self: &Arc<Self>) {
        self.rpc_hub.fail_all("被控端正在切换至高权限系统服务");
        self.service_takeover_reconnecting
            .store(true, Ordering::Release);
        self.service_takeover_attempt.store(1, Ordering::Release);
        let maybe_cancel = {
            let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
            guard.remote_failure = None;
            guard.pump_cancel.take()
        };
        if let Some(cancel) = maybe_cancel {
            cancel.cancel();
        }
        let target_ep = self.target_endpoint();
        let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(1));
        let _ = self
            .orchestrator
            .disconnect("host service takeover", deadline)
            .await;
        self.runtime.lightweight_pool.evict(&target_ep).await;
        self.emit_snapshot_changed();
        spawn_service_takeover_auto_reconnect(Arc::clone(self));
    }

    /// 单轮执行被控端服务接管自动重连；返回 `Ok(true)` 表示已恢复推流，`Ok(false)` 表示应退出重试循环。
    pub(crate) async fn attempt_service_takeover_reconnect(
        self: &Arc<Self>,
        deadline: ShutdownDeadline,
    ) -> Result<bool, AppError> {
        let _reconnect_guard = self.reconnect_mutex.lock().await;
        if self.closed_by_user.load(Ordering::Acquire)
            || self.session_closed_cancel.is_cancelled()
        {
            return Ok(false);
        }
        let current = self.orchestrator.snapshot();
        if current.phase == SessionPhase::Streaming {
            self.service_takeover_reconnecting
                .store(false, Ordering::Release);
            self.service_takeover_attempt.store(0, Ordering::Release);
            self.emit_snapshot_changed();
            return Ok(true);
        }
        self.runtime
            .lightweight_pool
            .evict(&self.target_endpoint())
            .await;
        let mut req = {
            let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
            if let Some(old_cancel) = guard.pump_cancel.take() {
                old_cancel.cancel();
            }
            guard.connect_request.clone()
        };
        if let Ok(refreshed_addr) = self
            .runtime
            .resolve_peer_address(
                req.target.endpoint_id.as_str(),
                &req.target.direct_addrs,
                req.target.relay_url.as_deref(),
            )
            .await
        {
            req.target = refreshed_addr;
        }
        let reconnected = if current.phase.is_terminal() {
            self.orchestrator.connect(req, deadline).await?
        } else {
            self.orchestrator
                .reconnect("host service takeover", req, deadline)
                .await?
        };
        if self.closed_by_user.load(Ordering::Acquire)
            || self.session_closed_cancel.is_cancelled()
            || reconnected.phase.is_terminal()
        {
            return Ok(false);
        }
        self.service_takeover_reconnecting
            .store(false, Ordering::Release);
        self.service_takeover_attempt.store(0, Ordering::Release);
        if let Some(neg) = &reconnected.negotiated {
            self.media_engine
                .update_stream_params(neg.selected_codec, neg.width, neg.height);
        }
        let next_cancel = CancellationToken::new();
        {
            let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
            guard.remote_failure = None;
            if let Some(old_cancel) = guard.pump_cancel.replace(next_cancel.clone()) {
                old_cancel.cancel();
            }
        }
        spawn_session_pumps(self, reconnected.generation, next_cancel);
        self.emit_snapshot_changed();
        Ok(true)
    }

    /// 底层控制流意外中断时按代次触发自动平滑重连。
    ///
    /// 设计原因与约束：
    /// - 若排队等待单飞锁期间已由 `notify_network_changed` 推进至新代次，锁内二次校验会自动跳过重复重连；
    /// - 若重连失败，必须统一走 `fail_session_from_remote` 完整回收 `session_closed_cancel`、`orchestrator`、
    ///   `active_sessions` 与 `SESSION_MEDIA_REGISTRY`，严禁仅覆写 `mirror.remote_failure` 而泄漏会话资源。
    pub(crate) async fn on_transport_dropped(
        self: &Arc<Self>,
        dropped_gen: SessionGeneration,
        reason: &str,
    ) {
        if self.closed_by_user.load(Ordering::Acquire)
            || self.session_closed_cancel.is_cancelled()
        {
            return;
        }
        let snap = self.orchestrator.snapshot();
        if snap.generation != dropped_gen || snap.phase.is_terminal() {
            return;
        }
        if self.take_valid_service_takeover_deadline() {
            self.begin_service_takeover_reconnect().await;
            return;
        }
        self.rpc_hub.fail_all(reason);
        self.listener.on_session_error(reason.to_owned());
        if let Err(err) = self
            .trigger_network_reconnect_inner(Some(dropped_gen))
            .await
        {
            self.fail_session_from_remote(err.to_string()).await;
        }
    }

    /// 执行 Wi-Fi ↔ 5G 切网或手动触发的单飞代次平滑重连，并重新拉起三平面数据泵。
    pub(crate) async fn trigger_network_reconnect(self: &Arc<Self>) -> Result<(), MobileError> {
        self.trigger_network_reconnect_inner(None).await
    }

    /// 单飞串行化切网、断流与手动重连：
    /// - 持有 `reconnect_mutex` 防止并发重入覆盖 `pump_cancel` 泄漏旧后台泵；
    /// - 每次清空与替换 `pump_cancel` 均先对旧令牌调用 `cancel()`，并在重连后复核会话未关闭才启动新泵。
    async fn trigger_network_reconnect_inner(
        self: &Arc<Self>,
        expected_gen: Option<SessionGeneration>,
    ) -> Result<(), MobileError> {
        let _reconnect_guard = self.reconnect_mutex.lock().await;
        let current = self.orchestrator.snapshot();
        let in_service_takeover = self.service_takeover_reconnecting.load(Ordering::Acquire);
        if self.closed_by_user.load(Ordering::Acquire)
            || self.session_closed_cancel.is_cancelled()
            || (current.phase.is_terminal() && !in_service_takeover)
        {
            return Ok(());
        }
        if let Some(expected) = expected_gen
            && current.generation != expected
        {
            return Ok(());
        }
        self.clear_service_takeover_deadline();
        self.runtime
            .lightweight_pool
            .evict(&self.target_endpoint())
            .await;
        let mut req = {
            let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
            if let Some(old_cancel) = guard.pump_cancel.take() {
                old_cancel.cancel();
            }
            guard.connect_request.clone()
        };
        if let Ok(refreshed_addr) = self
            .runtime
            .resolve_peer_address(
                req.target.endpoint_id.as_str(),
                &req.target.direct_addrs,
                req.target.relay_url.as_deref(),
            )
            .await
        {
            req.target = refreshed_addr;
        }
        self.emit_snapshot_changed();

        let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(12));
        let reconnected = if current.phase.is_terminal() {
            self.orchestrator.connect(req, deadline).await?
        } else {
            self.orchestrator
                .reconnect("mobile network switch", req, deadline)
                .await?
        };

        if self.closed_by_user.load(Ordering::Acquire)
            || self.session_closed_cancel.is_cancelled()
            || reconnected.phase.is_terminal()
        {
            if let Some(old_cancel) = self
                .mirror
                .lock()
                .unwrap_or_else(|p| p.into_inner())
                .pump_cancel
                .take()
            {
                old_cancel.cancel();
            }
            return Ok(());
        }

        self.service_takeover_reconnecting
            .store(false, Ordering::Release);
        self.service_takeover_attempt.store(0, Ordering::Release);
        if let Some(neg) = &reconnected.negotiated {
            self.media_engine
                .update_stream_params(neg.selected_codec, neg.width, neg.height);
        }
        let next_cancel = CancellationToken::new();
        {
            let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
            guard.remote_failure = None;
            if let Some(old_cancel) = guard.pump_cancel.replace(next_cancel.clone()) {
                old_cancel.cancel();
            }
        }
        spawn_session_pumps(self, reconnected.generation, next_cancel);
        self.emit_snapshot_changed();
        Ok(())
    }

    /// 返回当前会话三平面数据泵绑定的取消令牌克隆（供生命周期诊断与外置回归测试观测，不导出至 UniFFI）。
    pub fn active_pump_cancel_token(&self) -> Option<CancellationToken> {
        self.mirror
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .pump_cancel
            .clone()
    }

    /// 执行有界优雅断开全套清理：停硬解 -> 停输入泵与应答等待 -> 释放修饰键 -> 分离自适应虚拟屏 -> 可选自动锁屏 -> 关闭传输。
    pub(crate) async fn disconnect_inner(
        self: &Arc<Self>,
        reason: &str,
    ) -> Result<(), MobileError> {
        self.closed_by_user.store(true, Ordering::Release);
        self.clear_service_takeover_deadline();
        self.service_takeover_reconnecting
            .store(false, Ordering::Release);
        self.service_takeover_attempt.store(0, Ordering::Release);
        self.media_engine.detach_surface();
        self.session_closed_cancel.cancel();
        self.rpc_hub.fail_all(reason);
        let (maybe_cancel, maybe_vid, auto_lock) = {
            let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
            guard.adaptive_display_enabled = false;
            guard.pending_adaptive_attach = false;
            guard.remote_failure = None;
            (
                guard.pump_cancel.take(),
                guard.adaptive_virtual_display_id.take(),
                guard.auto_lock_on_disconnect,
            )
        };
        if let Some(cancel) = maybe_cancel {
            cancel.cancel();
        }

        if let Some(transport) = self.orchestrator.active_transport() {
            let step_budget = Duration::from_millis(600);
            let _ = tokio::time::timeout(
                step_budget,
                transport.send_control(&ControlMessage::InputReliable(
                    ReliableInputEvent::ReleaseAllModifiers,
                )),
            )
            .await;
            if let Some(vid) = maybe_vid {
                let _ = tokio::time::timeout(
                    step_budget,
                    transport
                        .send_control(&ControlMessage::DetachVirtualDisplay { display_id: vid }),
                )
                .await;
            }
            if auto_lock && is_full_control(self.orchestrator.snapshot().access_mode) {
                let _ = tokio::time::timeout(
                    step_budget,
                    transport
                        .send_control(&ControlMessage::PowerAction(RemotePowerAction::LockScreen)),
                )
                .await;
            }
        }

        let target_ep = self.target_endpoint();
        let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(2));
        let _ = self.orchestrator.disconnect(reason, deadline).await;
        // 视频会话关闭会扰动底层 Magicsock 对同一节点的路径表，必须同步驱逐轻量池缓存迫使下次工具连接全新握手
        self.runtime.lightweight_pool.evict(&target_ep).await;
        self.runtime.unregister_live_session(self.handle_id);
        unregister_session_media_engine(self.handle_id);
        self.emit_snapshot_changed();
        Ok(())
    }

    /// 返回当前会话已激活的底层 QUIC 传输连接（供终端、文件传输与端口映射多路复用）。
    pub(crate) fn active_transport(&self) -> Option<Arc<dyn PeerTransport>> {
        self.orchestrator.active_transport()
    }

    /// 返回当前会话的目标节点公钥标识。
    pub(crate) fn target_endpoint(&self) -> EndpointIdentity {
        self.orchestrator.snapshot().target_endpoint
    }
}

/// 规范化远端 `SessionClosing { reason }` 文案，避免空白字符串导致界面缺少失败说明。
fn normalize_remote_close_reason(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        "远端主机已主动关闭远程会话".to_owned()
    } else {
        trimmed.to_owned()
    }
}
