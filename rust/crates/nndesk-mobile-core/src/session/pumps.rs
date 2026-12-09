//! 远控会话后台三平面数据泵（Plane 0 控制与剪贴板/光标、Plane 1 Opus 音频与 RTT 遥测、Plane 2 Annex-B 硬解视频流）
//! 及防抖门控 `RequestIdr` 自愈调度。
//!
//! @author kongweiguang

use std::{
    sync::{Arc, atomic::Ordering},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

use nndesk_application::{AppError, ShutdownDeadline, ports::transport::PeerConnectionStats};
use nndesk_domain::{SessionGeneration, TelemetrySnapshot, VideoCodecKind};
use nndesk_protocol::{
    ClipboardPayload, ControlMessage, DatagramPacket, IdrReason, SystemControlKind,
    compute_frame_delay_ms,
};
use tokio_util::sync::CancellationToken;

use crate::session::MobileRemoteSession;

/// 两次自动 `RequestIdr` 之间的最小节流窗口，避免弱网抖动时连续风暴刷爆关键帧。
const IDR_REQUEST_THROTTLE: Duration = Duration::from_millis(350);

/// 启动指定会话代次的 Plane 0 / Plane 1 / Plane 2 并发接收与遥测心跳泵。
pub(crate) fn spawn_session_pumps(
    session: &Arc<MobileRemoteSession>,
    generation: SessionGeneration,
    cancel: CancellationToken,
) {
    let Some(transport) = session.orchestrator.active_transport() else {
        return;
    };
    let handle = session.runtime.tokio_rt.handle();

    let s_ctrl = Arc::clone(session);
    let t_ctrl = Arc::clone(&transport);
    let c_ctrl = cancel.child_token();
    handle.spawn(async move {
        run_control_pump(s_ctrl, t_ctrl, generation, c_ctrl).await;
    });

    let s_dgram = Arc::clone(session);
    let t_dgram = Arc::clone(&transport);
    let c_dgram = cancel.child_token();
    handle.spawn(async move {
        run_datagram_and_ping_pump(s_dgram, t_dgram, generation, c_dgram).await;
    });

    let s_vid = Arc::clone(session);
    let t_vid = transport;
    let c_vid = cancel;
    handle.spawn(async move {
        run_video_pump(s_vid, t_vid, c_vid).await;
    });
}

async fn run_control_pump(
    session: Arc<MobileRemoteSession>,
    transport: Arc<dyn nndesk_application::ports::transport::PeerTransport>,
    generation: SessionGeneration,
    cancel: CancellationToken,
) {
    loop {
        let inbound = tokio::select! {
            _ = cancel.cancelled() => break,
            msg = transport.recv_control() => msg,
        };
        match inbound {
            Ok(Some(ControlMessage::SessionClosing { reason })) => {
                session
                    .on_remote_session_closing(generation, reason)
                    .await;
                break;
            }
            Ok(Some(msg)) => handle_inbound_control(&session, &transport, generation, msg).await,
            Ok(None) => {
                session
                    .on_transport_dropped(generation, "远端已关闭控制连接")
                    .await;
                break;
            }
            Err(err) => {
                session
                    .on_transport_dropped(generation, &format!("控制通道中断：{err}"))
                    .await;
                break;
            }
        }
    }
}

async fn handle_inbound_control(
    session: &Arc<MobileRemoteSession>,
    transport: &Arc<dyn nndesk_application::ports::transport::PeerTransport>,
    generation: SessionGeneration,
    msg: ControlMessage,
) {
    match msg {
        ControlMessage::DisplayTopology(displays) => {
            let maybe_virtual_switch = session.note_virtual_display_from_topology(&displays);
            let _ = session.orchestrator.update_displays(generation, displays);
            if let Some(vid) = maybe_virtual_switch {
                let _ = session.orchestrator.switch_display(vid).await;
            }
            session.emit_snapshot_changed();
        }
        ControlMessage::NegotiateStream(negotiated) => {
            let width = negotiated.width as i32;
            let height = negotiated.height as i32;
            let display_id = i32::from(negotiated.display_id);
            session.media_engine.update_stream_params(
                negotiated.selected_codec,
                negotiated.width,
                negotiated.height,
            );
            let _ = session
                .orchestrator
                .update_negotiated(generation, negotiated);
            session
                .listener
                .on_video_size_changed(display_id, width, height);
            session.emit_snapshot_changed();
        }
        ControlMessage::HostInfo {
            host_os,
            host_name,
            capabilities,
        } => {
            let _ = session.orchestrator.update_remote_host_info(
                generation,
                host_os,
                Some(host_name),
                capabilities,
            );
            session.emit_snapshot_changed();
        }
        ControlMessage::CursorShape(cursor) => {
            session.listener.on_cursor_updated(cursor.into());
        }
        ControlMessage::ClipboardUpdate(ClipboardPayload::Text(text)) => {
            session.listener.on_remote_clipboard_text(text);
        }
        ControlMessage::InstalledAppsList { apps } => {
            session.rpc_hub.on_installed_apps(apps);
        }
        ControlMessage::SystemControlAck {
            action,
            accepted,
            detail,
        } => {
            if action == SystemControlKind::LaunchApp {
                session.rpc_hub.on_launch_app_ack(accepted, detail.clone());
            }
            if is_service_takeover_ack(action, accepted, detail.as_deref()) {
                session.arm_service_takeover_deadline();
            }
            session
                .listener
                .on_system_control_ack(format!("{action:?}"), accepted, detail);
        }
        ControlMessage::Ping { seq, client_ts_us } => {
            let _ = transport
                .send_control(&ControlMessage::Pong {
                    seq,
                    client_ts_us,
                    host_rx_us: now_unix_micros(),
                })
                .await;
        }
        _ => {}
    }
}

async fn run_datagram_and_ping_pump(
    session: Arc<MobileRemoteSession>,
    transport: Arc<dyn nndesk_application::ports::transport::PeerTransport>,
    generation: SessionGeneration,
    cancel: CancellationToken,
) {
    let mut ping_ticker = tokio::time::interval(Duration::from_secs(1));
    ping_ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut ping_seq = 1u64;

    loop {
        while let Some(mic_pkt) = session.media_engine.audio().pop_outbound_mic_datagram() {
            let _ = transport.send_datagram(&mic_pkt).await;
        }
        tokio::select! {
            _ = cancel.cancelled() => break,
            _ = session.media_engine.audio().mic_outbound_notify().notified() => {
                while let Some(mic_pkt) = session.media_engine.audio().pop_outbound_mic_datagram() {
                    let _ = transport.send_datagram(&mic_pkt).await;
                }
            }
            _ = ping_ticker.tick() => {
                let ts = now_unix_micros();
                let _ = transport.send_datagram(&DatagramPacket::TelemetryPing {
                    seq: ping_seq,
                    client_ts_us: ts,
                }).await;
                ping_seq = ping_seq.wrapping_add(1);
                refresh_session_telemetry(&session, &transport, generation);
            }
            dgram = transport.recv_datagram() => {
                match dgram {
                    Ok(Some(DatagramPacket::OpusAudio { seq, channels, frame_ms, payload, .. })) => {
                        session.media_engine.audio().push_opus_packet(seq, channels, frame_ms, &payload);
                    }
                    Ok(Some(DatagramPacket::TelemetryPong { client_ts_us, host_encode_us, .. })) => {
                        let now_us = now_unix_micros();
                        let rtt_ms = (now_us.saturating_sub(client_ts_us) / 1_000) as u32;
                        session.latest_rtt_ms.store(rtt_ms, Ordering::Relaxed);
                        if host_encode_us > 0 {
                            session.latest_encode_us.store(host_encode_us, Ordering::Relaxed);
                        }
                    }
                    Ok(Some(_)) => {}
                    Ok(None) | Err(_) => break,
                }
            }
        }
    }
}

/// 判断给定 `IdrReason` 是否属于必须豁免 `IDR_REQUEST_THROTTLE` 立即下发的紧急恢复事件
///（如前后台切换重绑 `Surface` 的 `DecoderReset`、切换显示器的 `DisplaySwitch` 与手动刷新）。
pub fn should_bypass_idr_throttle(reason: IdrReason) -> bool {
    matches!(
        reason,
        IdrReason::DecoderReset | IdrReason::DisplaySwitch | IdrReason::ManualRefresh
    )
}

/// 统一执行带紧急豁免与未发送回填保护的 `RequestIdr` 门控判决（纯函数可测核心）。
pub fn try_acquire_idr_dispatch(
    reason: IdrReason,
    last_sent_at: &mut Option<Instant>,
    now: Instant,
) -> bool {
    if should_bypass_idr_throttle(reason)
        || last_sent_at
            .is_none_or(|prev| now.saturating_duration_since(prev) >= IDR_REQUEST_THROTTLE)
    {
        *last_sent_at = Some(now);
        true
    } else {
        false
    }
}

async fn run_video_pump(
    session: Arc<MobileRemoteSession>,
    transport: Arc<dyn nndesk_application::ports::transport::PeerTransport>,
    cancel: CancellationToken,
) {
    let mut last_idr_req_at: Option<Instant> = None;
    let mut fps_window_start = Instant::now();
    let mut frames_in_window = 0u32;
    let mut bytes_in_window = 0u64;

    loop {
        let next_frame = tokio::select! {
            _ = cancel.cancelled() => break,
            _ = session.media_engine.idr_notify().notified() => {
                if let Some(urgent_reason) = session.media_engine.take_pending_idr() {
                    if try_acquire_idr_dispatch(urgent_reason, &mut last_idr_req_at, Instant::now())
                    {
                        let active_id = session.orchestrator.snapshot().active_display_id.unwrap_or(0);
                        if session
                            .orchestrator
                            .request_idr_for_display(active_id, urgent_reason)
                            .await
                            .is_err()
                        {
                            session.media_engine.restore_pending_idr(urgent_reason);
                        }
                    } else {
                        session.media_engine.restore_pending_idr(urgent_reason);
                    }
                }
                continue;
            }
            frame = transport.recv_video_frame() => frame,
        };
        let frame = match next_frame {
            Ok(Some(f)) => f,
            Ok(None) | Err(_) => break,
        };
        let header = frame.header;
        let payload = frame.payload;

        if header.encode_time_us > 0 {
            session
                .latest_encode_us
                .store(header.encode_time_us, Ordering::Relaxed);
        }

        let outcome = session.media_engine.push_video_frame(&header, &payload);
        session
            .latest_decode_us
            .store(outcome.decode_time_us, Ordering::Relaxed);

        if let Some((w, h)) = outcome.format_changed_size {
            session.listener.on_video_size_changed(
                i32::from(header.display_id),
                w as i32,
                h as i32,
            );
        }

        let candidate_idr = outcome
            .need_idr
            .or_else(|| session.media_engine.take_pending_idr());
        if let Some(reason) = candidate_idr {
            if try_acquire_idr_dispatch(reason, &mut last_idr_req_at, Instant::now()) {
                if session
                    .orchestrator
                    .request_idr_for_display(header.display_id, reason)
                    .await
                    .is_err()
                {
                    session.media_engine.restore_pending_idr(reason);
                }
            } else {
                session.media_engine.restore_pending_idr(reason);
            }
        }

        frames_in_window += 1;
        bytes_in_window += payload.len() as u64;
        let elapsed = fps_window_start.elapsed();
        if elapsed >= Duration::from_millis(950) {
            let secs = elapsed.as_secs_f32().max(0.001);
            let fps = frames_in_window as f32 / secs;
            let kbps = ((bytes_in_window as f32 * 8.0) / 1000.0 / secs) as u32;
            session
                .latest_fps_x10
                .store((fps * 10.0) as u32, Ordering::Relaxed);
            session.latest_bitrate_kbps.store(kbps, Ordering::Relaxed);
            frames_in_window = 0;
            bytes_in_window = 0;
            fps_window_start = Instant::now();
            // 仅更新原子遥测指标，由 `run_datagram_and_ping_pump` 的单一 1s 节拍统一聚合推送快照，
            // 消除 0.95s 与 1.0s 双定时器交错导致的重复 UniFFI 快照与 SwiftUI 冗余重绘。
        }
    }
}

/// 判定一条 `SystemControlAck` 是否表示被控端即将退出桌面进程并由高权限系统服务接管托管。
///
/// 设计原因与约束：优先识别结构化 `SystemControlKind::HostServiceTakeover`，同时兼容旧版通过
/// `InputElevationRequired` 携带“自动切换至服务托管”文案的过渡回执。
pub fn is_service_takeover_ack(
    action: SystemControlKind,
    accepted: bool,
    detail: Option<&str>,
) -> bool {
    if !accepted {
        return false;
    }
    action == SystemControlKind::HostServiceTakeover
        || (action == SystemControlKind::InputElevationRequired
            && detail.is_some_and(|text| text.contains("自动切换至服务托管")))
}

/// 构造诚实的会话遥测快照，严格透传底层传输层的真实 `path_kind` 与 `remote_addr`。
///
/// 设计原因与约束：切勿在 `TransportPathKind::Connecting` 阶段仅凭收到 RTT 心跳就伪造 `DirectLan`，
/// 避免中继握手或打洞未完成期间向移动端 HUD 误报“LAN P2P”；同时对齐共享 `nndesk-domain` 的
/// `TelemetrySnapshot` 新增地址字段，移动端暂不暴露本机出口 IP（`local_addr: None`）以保持零 ABI 变更。
pub fn build_telemetry_snapshot(
    stats: &PeerConnectionStats,
    rtt_ms: u32,
    encode_us: u32,
    decode_us: u32,
    fps: f32,
    bitrate_kbps: u32,
    video_meta: (u32, u32, Option<VideoCodecKind>, bool),
) -> TelemetrySnapshot {
    let effective_rtt = if rtt_ms > 0 { rtt_ms } else { stats.rtt_ms };
    let (w, h, codec, hw_accel) = video_meta;
    TelemetrySnapshot {
        path_kind: stats.path_kind,
        rtt_ms: effective_rtt,
        encode_ms: encode_us as f32 / 1_000.0,
        decode_ms: decode_us as f32 / 1_000.0,
        e2e_est_ms: effective_rtt / 2 + compute_frame_delay_ms(encode_us, decode_us) as u32,
        fps,
        bitrate_kbps,
        packet_loss_pct: stats.packet_loss_pct,
        width: w,
        height: h,
        codec,
        hw_accelerated: hw_accel,
        chroma: None,
        remote_addr: stats.remote_addr.clone(),
        local_addr: None,
    }
}

fn refresh_session_telemetry(
    session: &Arc<MobileRemoteSession>,
    transport: &Arc<dyn nndesk_application::ports::transport::PeerTransport>,
    generation: SessionGeneration,
) {
    let stats = transport.stats();
    let rtt_ms = session.latest_rtt_ms.load(Ordering::Relaxed);
    let enc_us = session.latest_encode_us.load(Ordering::Relaxed);
    let dec_us = session.latest_decode_us.load(Ordering::Relaxed);
    let fps = session.latest_fps_x10.load(Ordering::Relaxed) as f32 / 10.0;
    let kbps = session.latest_bitrate_kbps.load(Ordering::Relaxed);
    let video_meta = session.media_engine.video_telemetry_meta();

    let snap = build_telemetry_snapshot(&stats, rtt_ms, enc_us, dec_us, fps, kbps, video_meta);
    let _ = session.orchestrator.record_telemetry(generation, snap);
    session.emit_snapshot_changed();
}

/// 服务托管自动重连单飞 RAII 守卫：确保后台重试协程无论正常返回、取消或错误退出均归零单飞标志。
struct ServiceTakeoverReconnectGuard(Arc<MobileRemoteSession>);

impl Drop for ServiceTakeoverReconnectGuard {
    fn drop(&mut self) {
        self.0
            .service_takeover_in_flight
            .store(false, Ordering::Release);
    }
}

/// 在被控端发出 `HostServiceTakeover` 移交服务托管后，以单飞有界递增退避自动重连至新托管端点。
///
/// 设计原因、约束与取舍：
/// - 退避序列 `[400, 1000, 1500, 2000, 2500, 3000]` ms（总计约 10.4s）与桌面端对齐，覆盖 Windows 服务接管与 Iroh 重绑窗口；
/// - 遇 `AppError::AuthFailed` 立即中止并转为可读 `Failed` 错误提示重新验证，避免无意义盲重试；
/// - 监听 `session_closed_cancel` 确保用户随时点击退出时零等待中止。
pub(crate) fn spawn_service_takeover_auto_reconnect(session: Arc<MobileRemoteSession>) {
    if session
        .service_takeover_in_flight
        .swap(true, Ordering::AcqRel)
    {
        return;
    }
    let handle = session.runtime.tokio_rt.handle().clone();
    handle.spawn(async move {
        let _guard = ServiceTakeoverReconnectGuard(Arc::clone(&session));
        const RETRY_DELAYS_MS: [u64; 6] = [400, 1000, 1500, 2000, 2500, 3000];
        let mut last_err: Option<String> = None;

        for (idx, delay_ms) in RETRY_DELAYS_MS.into_iter().enumerate() {
            tokio::select! {
                biased;
                _ = session.session_closed_cancel.cancelled() => return,
                _ = tokio::time::sleep(Duration::from_millis(delay_ms)) => {}
            }
            if session.closed_by_user.load(Ordering::Acquire) {
                return;
            }
            session
                .service_takeover_attempt
                .store((idx + 1) as u32, Ordering::Release);
            session.emit_snapshot_changed();

            let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(6));
            match session.attempt_service_takeover_reconnect(deadline).await {
                Ok(true) => return,
                Ok(false) => return,
                Err(AppError::AuthFailed(err)) => {
                    last_err = Some(format!(
                        "被控端已切入高权限系统服务，请重新验证后重连：{err}"
                    ));
                    break;
                }
                Err(err) => {
                    if session.closed_by_user.load(Ordering::Acquire) {
                        return;
                    }
                    last_err = Some(err.to_string());
                }
            }
        }

        if !session.closed_by_user.load(Ordering::Acquire)
            && !session.session_closed_cancel.is_cancelled()
        {
            let final_reason = last_err.unwrap_or_else(|| {
                "被控端切换高权限系统服务后自动重连超时，请点击重新连接".to_owned()
            });
            session.fail_session_from_remote(final_reason).await;
        }
    });
}

fn now_unix_micros() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_micros().min(u128::from(u64::MAX)) as u64)
        .unwrap_or(0)
}
