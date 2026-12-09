//! 免视频流 Plane 0+3 轻量连接池（`LightweightTransportPool`）：
//! - 为设备详情页并发拉取应用列表、打开远程终端、文件传输与端口映射提供按 `endpoint_id` 异步单飞合并建链，
//!   根治同一目标并发拨号互相 `close("replaced")` 轰断在途流的竞态；
//! - 对高版本被控端发来的未知 `ControlMessage` 安全跳过并保持连接不断开。
//!
//! @author kongweiguang

use std::{
    collections::HashMap,
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use nndesk_application::{
    AppError, ShutdownDeadline, ViewerConnectRequest,
    ports::transport::{PeerAddress, PeerTransport, TransportEndpoint},
    viewer::handshake::{execute_viewer_auth, execute_viewer_stream_negotiation},
};
use nndesk_domain::{AccessMode, DeviceOs, EndpointIdentity, StreamProfile};
use nndesk_protocol::{
    AuthMethod, CodecCapabilities, ControlMessage, PeerCapabilitiesExtInfo, ProtocolError,
    SystemControlKind,
};
use tokio::sync::Mutex as AsyncMutex;
use tokio_util::sync::CancellationToken;
use tracing::warn;

use crate::runtime::control_rpc::ControlRpcHub;
pub use crate::runtime::transport_hub::{MobileTransportHub, build_viewer_only_endpoint_config};

/// 判定 `recv_control` 返回的错误是否属于「完整帧已从流中读出、仅因高版本扩展枚举变体而反序列化失败」的可安全跳过错误。
///
/// 设计原因与约束：
/// - 仅放行 `ProtocolError::InvalidTag` 与 `ProtocolError::Codec` 中由 `postcard` 枚举变体不识别（`enum`/`variant`）触发的单帧错误；
/// - 绝不放行 `PayloadTooLarge`、`BufferTooShort` 或 `AppError::Transport`（流 EOF / QUIC 断流），确保帧失步或断网仍立即回收重连。
pub fn is_skippable_unknown_control_error(err: &AppError) -> bool {
    match err {
        AppError::Protocol(ProtocolError::InvalidTag { .. }) => true,
        AppError::Protocol(ProtocolError::Codec(detail)) => {
            let lower = detail.to_ascii_lowercase();
            lower.contains("enum")
                || lower.contains("variant")
                || lower.contains("serde deserialization")
        }
        _ => false,
    }
}

struct CachedLightweightConn {
    generation: u64,
    transport: Arc<dyn PeerTransport>,
    rpc_hub: Arc<ControlRpcHub>,
    cancel: CancellationToken,
}

/// 免视频流 Plane 0+3 轻量连接池（供首页直开终端、文件传输、端口映射与快速启动共享复用）。
#[derive(Default)]
pub struct LightweightTransportPool {
    entries: Arc<Mutex<HashMap<EndpointIdentity, CachedLightweightConn>>>,
    inflight: Mutex<HashMap<EndpointIdentity, Arc<AsyncMutex<()>>>>,
    next_generation: AtomicU64,
}

impl LightweightTransportPool {
    /// 创建空的轻量连接池。
    pub fn new() -> Self {
        Self::default()
    }

    /// 获取或按需建立到目标主机的免视频流（`supported_codecs = []`）Plane 0+3 连接。
    pub async fn get_or_connect(
        &self,
        hub: &Arc<MobileTransportHub>,
        runtime_handle: &tokio::runtime::Handle,
        target: PeerAddress,
        auth_method: AuthMethod,
        credential: Vec<u8>,
        client_name: String,
    ) -> Result<Arc<dyn PeerTransport>, AppError> {
        let (transport, _) = self
            .get_or_connect_with_rpc(
                hub,
                runtime_handle,
                target,
                auth_method,
                credential,
                client_name,
            )
            .await?;
        Ok(transport)
    }

    /// 获取或建立免视频轻量连接，并同时返回其绑定的 `ControlRpcHub`（供 `ListInstalledApps` / `LaunchRemoteApp` 使用）。
    pub async fn get_or_connect_with_rpc(
        &self,
        hub: &Arc<MobileTransportHub>,
        runtime_handle: &tokio::runtime::Handle,
        target: PeerAddress,
        auth_method: AuthMethod,
        credential: Vec<u8>,
        client_name: String,
    ) -> Result<(Arc<dyn PeerTransport>, Arc<ControlRpcHub>), AppError> {
        self.get_or_connect_via_endpoint(
            hub.as_ref(),
            runtime_handle,
            target,
            auth_method,
            credential,
            client_name,
        )
        .await
    }

    /// 基于任意 `TransportEndpoint` 执行按 `endpoint_id` 单飞合并的轻量连接获取或拨号。
    ///
    /// 设计原因与约束：
    /// - 快路径直接命中活跃缓存，零异步锁开销；
    /// - 未命中时按 `endpoint_id` 获取独立 `AsyncMutex` 串行化同目标并发建链，持锁后二次检查缓存，
    ///   确保并发打开应用列表与文件/终端时只拨号一次、共享同一连接，绝不触发自相残杀的 `close("replaced")`；
    /// - 不同 `endpoint_id` 拥有各自独立的异步锁，慢节点握手不会阻塞其他设备秒开。
    pub async fn get_or_connect_via_endpoint(
        &self,
        endpoint: &dyn TransportEndpoint,
        runtime_handle: &tokio::runtime::Handle,
        target: PeerAddress,
        auth_method: AuthMethod,
        credential: Vec<u8>,
        client_name: String,
    ) -> Result<(Arc<dyn PeerTransport>, Arc<ControlRpcHub>), AppError> {
        if let Some(existing) = self.lookup_active(&target.endpoint_id) {
            return Ok(existing);
        }

        let gate = self.acquire_endpoint_gate(&target.endpoint_id);
        let singleflight_guard = gate.lock().await;
        let result = self
            .connect_under_endpoint_gate(
                endpoint,
                runtime_handle,
                target.clone(),
                auth_method,
                credential,
                client_name,
            )
            .await;
        drop(singleflight_guard);
        self.cleanup_endpoint_gate_if_idle(&target.endpoint_id, &gate);
        result
    }

    fn lookup_active(
        &self,
        endpoint_id: &EndpointIdentity,
    ) -> Option<(Arc<dyn PeerTransport>, Arc<ControlRpcHub>)> {
        self.entries
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .get(endpoint_id)
            .filter(|c| !c.cancel.is_cancelled())
            .map(|c| (Arc::clone(&c.transport), Arc::clone(&c.rpc_hub)))
    }

    fn acquire_endpoint_gate(&self, endpoint_id: &EndpointIdentity) -> Arc<AsyncMutex<()>> {
        let mut guard = self.inflight.lock().unwrap_or_else(|p| p.into_inner());
        Arc::clone(
            guard
                .entry(endpoint_id.clone())
                .or_insert_with(|| Arc::new(AsyncMutex::new(()))),
        )
    }

    fn cleanup_endpoint_gate_if_idle(
        &self,
        endpoint_id: &EndpointIdentity,
        gate: &Arc<AsyncMutex<()>>,
    ) {
        let mut guard = self.inflight.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(mapped) = guard.get(endpoint_id)
            && Arc::ptr_eq(mapped, gate)
            && Arc::strong_count(gate) == 2
        {
            guard.remove(endpoint_id);
        }
    }

    async fn connect_under_endpoint_gate(
        &self,
        endpoint: &dyn TransportEndpoint,
        runtime_handle: &tokio::runtime::Handle,
        target: PeerAddress,
        auth_method: AuthMethod,
        credential: Vec<u8>,
        client_name: String,
    ) -> Result<(Arc<dyn PeerTransport>, Arc<ControlRpcHub>), AppError> {
        if let Some(existing) = self.lookup_active(&target.endpoint_id) {
            return Ok(existing);
        }

        let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(12));
        let conn = endpoint
            .connect(target.clone(), deadline.as_instant())
            .await?;
        let transport: Arc<dyn PeerTransport> = Arc::from(conn);

        let mut caps = CodecCapabilities::baseline();
        caps.supported_codecs.clear();
        caps.supports_yuv444 = false;
        caps.supports_hdr10 = false;
        caps.supports_opus_audio = true;
        caps.supports_true_opus = true;

        let mut profile = StreamProfile::balanced();
        profile.audio_enabled = false;
        profile.clipboard_sync = false;

        let req = ViewerConnectRequest {
            target: target.clone(),
            device_id: None,
            access_mode: AccessMode::FullControl,
            profile,
            auth_method,
            credential,
            capabilities: caps,
            client_name,
            // 严格传 DeviceOs::Unknown 保证与存量桌面端 postcard v3 100% 线缆兼容
            client_os: DeviceOs::Unknown,
        };

        if let Err(err) = execute_viewer_auth(&transport, &req, deadline).await {
            let _ = transport.close("auth failed", deadline.as_instant()).await;
            return Err(err);
        }
        let bootstrap = match execute_viewer_stream_negotiation(&transport, &req, deadline).await {
            Ok(b) => b,
            Err(err) => {
                let _ = transport
                    .close("negotiation failed", deadline.as_instant())
                    .await;
                return Err(err);
            }
        };

        let generation = self.next_generation.fetch_add(1, Ordering::Relaxed);
        let cancel = CancellationToken::new();
        let rpc_hub = Arc::new(ControlRpcHub::new());
        if let Some(ext) = bootstrap.remote_capabilities_ext {
            rpc_hub.on_peer_capabilities_ext(ext);
            let _ = transport
                .send_control(
                    &crate::runtime::diagnostics::mobile_viewer_capabilities_ext().to_message(),
                )
                .await;
        }

        let replaced = self
            .entries
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .insert(
                target.endpoint_id.clone(),
                CachedLightweightConn {
                    generation,
                    transport: Arc::clone(&transport),
                    rpc_hub: Arc::clone(&rpc_hub),
                    cancel: cancel.clone(),
                },
            );
        if let Some(prev) = replaced {
            prev.cancel.cancel();
            prev.rpc_hub.fail_all("轻量连接已被新连接替换");
            let prev_transport = prev.transport;
            runtime_handle.spawn(async move {
                let d = ShutdownDeadline::from_timeout(Duration::from_secs(1));
                let _ = prev_transport.close("replaced", d.as_instant()).await;
            });
        }

        spawn_lightweight_control_pump(
            runtime_handle,
            Arc::clone(&self.entries),
            target.endpoint_id,
            generation,
            Arc::clone(&transport),
            Arc::clone(&rpc_hub),
            cancel,
        );

        Ok((transport, rpc_hub))
    }

    /// 检查池中当前是否持有到指定目标节点的存活轻量连接。
    pub fn contains_active(&self, endpoint_id: &EndpointIdentity) -> bool {
        self.entries
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .get(endpoint_id)
            .is_some_and(|c| !c.cancel.is_cancelled())
    }

    /// 驱逐并关闭指定目标节点的缓存轻量连接。
    pub async fn evict(&self, endpoint_id: &EndpointIdentity) {
        let removed = self
            .entries
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .remove(endpoint_id);
        if let Some(item) = removed {
            item.cancel.cancel();
            item.rpc_hub.fail_all("轻量连接已驱逐重连");
            let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(1));
            let _ = item
                .transport
                .close("evict lightweight conn", deadline.as_instant())
                .await;
        }
    }

    /// 驱逐并关闭全部缓存的轻量连接（用于切网重绑或退出应用）。
    pub async fn clear_all(&self) {
        let drained: Vec<CachedLightweightConn> = {
            let mut guard = self.entries.lock().unwrap_or_else(|p| p.into_inner());
            guard.drain().map(|(_, v)| v).collect()
        };
        for item in drained {
            item.cancel.cancel();
            item.rpc_hub.fail_all("轻量连接池已清空");
            let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(1));
            let _ = item
                .transport
                .close("pool cleared", deadline.as_instant())
                .await;
        }
    }
}

fn spawn_lightweight_control_pump(
    runtime_handle: &tokio::runtime::Handle,
    entries: Arc<Mutex<HashMap<EndpointIdentity, CachedLightweightConn>>>,
    endpoint_id: EndpointIdentity,
    generation: u64,
    transport: Arc<dyn PeerTransport>,
    rpc_hub: Arc<ControlRpcHub>,
    cancel: CancellationToken,
) {
    // 独立发送任务：避免与非 cancel-safe 的 `recv_control` (`read_exact`) 在同一 `select!` 中竞争造成半包丢字节
    let ping_transport = Arc::clone(&transport);
    let ping_cancel = cancel.clone();
    runtime_handle.spawn(async move {
        let period = Duration::from_secs(6);
        let mut ping_ticker =
            tokio::time::interval_at(tokio::time::Instant::now() + period, period);
        ping_ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        let mut ping_seq = 1u64;
        loop {
            tokio::select! {
                biased;
                _ = ping_cancel.cancelled() => break,
                _ = ping_ticker.tick() => {
                    if ping_transport
                        .send_control(&ControlMessage::Ping {
                            seq: ping_seq,
                            client_ts_us: now_unix_micros(),
                        })
                        .await
                        .is_err()
                    {
                        ping_cancel.cancel();
                        break;
                    }
                    ping_seq = ping_seq.wrapping_add(1);
                }
            }
        }
    });

    runtime_handle.spawn(async move {
        loop {
            tokio::select! {
                biased;
                _ = cancel.cancelled() => break,
                inbound = transport.recv_control() => {
                    match inbound {
                        Ok(Some(ControlMessage::PeerCapabilitiesExt {
                            feature_bits,
                            hw_encode,
                            capture_backend,
                        })) => {
                            let first_time = rpc_hub.remote_capabilities_ext().is_none();
                            rpc_hub.on_peer_capabilities_ext(PeerCapabilitiesExtInfo {
                                feature_bits,
                                hw_encode,
                                capture_backend,
                            });
                            if first_time {
                                let _ = transport
                                    .send_control(
                                        &crate::runtime::diagnostics::mobile_viewer_capabilities_ext()
                                            .to_message(),
                                    )
                                    .await;
                            }
                        }
                        Ok(Some(ControlMessage::InstalledAppsList { apps })) => {
                            rpc_hub.on_installed_apps(apps);
                        }
                        Ok(Some(ControlMessage::AppsCatalogV2 { apps })) => {
                            rpc_hub.on_apps_catalog_v2(apps);
                        }
                        Ok(Some(ControlMessage::DiagProbeResponse {
                            probe_id,
                            client_send_us,
                            host_env,
                            downlink_payload,
                        })) => {
                            rpc_hub.on_diag_probe_response(
                                probe_id,
                                client_send_us,
                                host_env,
                                downlink_payload.len(),
                            );
                        }
                        Ok(Some(ControlMessage::SystemControlAck {
                            action: SystemControlKind::LaunchApp,
                            accepted,
                            detail,
                        })) => {
                            rpc_hub.on_launch_app_ack(accepted, detail);
                        }
                        Ok(Some(ControlMessage::Ping { seq, client_ts_us })) => {
                            let _ = transport
                                .send_control(&ControlMessage::Pong {
                                    seq,
                                    client_ts_us,
                                    host_rx_us: now_unix_micros(),
                                })
                                .await;
                        }
                        Ok(Some(ControlMessage::SessionClosing { .. })) | Ok(None) => {
                            break;
                        }
                        Ok(Some(_)) => {}
                        Err(err) if is_skippable_unknown_control_error(&err) => {
                            warn!("轻量控制流跳过高版本未知控制消息：{err}");
                        }
                        Err(_) => {
                            break;
                        }
                    }
                }
            }
        }
        // 共享同一个根 `cancel`：一旦远端关闭连接，立即终止独立 Ping 协程并按代次移除僵尸缓存
        cancel.cancel();
        rpc_hub.fail_all("远端轻量控制连接已断开");
        let mut guard = entries.lock().unwrap_or_else(|p| p.into_inner());
        if guard
            .get(&endpoint_id)
            .is_some_and(|cur| cur.generation == generation)
        {
            guard.remove(&endpoint_id);
        }
    });
}

fn now_unix_micros() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_micros().min(u128::from(u64::MAX)) as u64)
        .unwrap_or(0)
}
