//! 远控会话后台三平面数据泵（Plane 0 控制与剪贴板/光标、Plane 1 Opus 音频与 RTT 遥测、Plane 2 Annex-B 硬解视频流）
//! 及防抖门控 `RequestIdr` 自愈调度。
//!
//! @author kongweiguang

use std::{
    sync::{Arc, atomic::Ordering},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

use nndesk_domain::{SessionGeneration, compute_rtt_stats};
use nndesk_protocol::{
    ClipboardPayload, ControlMessage, DatagramPacket, IdrReason, PeerCapabilitiesExtInfo,
    SystemControlKind,
};
use tokio_util::sync::CancellationToken;

pub use crate::session::telemetry::{
    TelemetryExtFields, TelemetryMediaSample, build_telemetry_snapshot,
    build_telemetry_snapshot_with_ext, is_service_takeover_ack,
};
use crate::session::{MobileRemoteSession, telemetry::refresh_session_telemetry};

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
                session.on_remote_session_closing(generation, reason).await;
                break;
            }
            Ok(Some(msg)) => handle_inbound_control(&session, &transport, generation, msg).await,
            Ok(None) => {
                session
                    .on_transport_dropped(generation, "远端已关闭控制连接")
                    .await;
                break;
            }
            Err(err)
                if crate::runtime::lightweight_pool::is_skippable_unknown_control_error(&err) =>
            {
                tracing::warn!("远控会话控制流跳过高版本未知控制消息：{err}");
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

/// 将升级信令交给收到它的连接，避免重连后推进另一条连接的状态机。
async fn handle_inbound_control(
    session: &Arc<MobileRemoteSession>,
    transport: &Arc<dyn nndesk_application::ports::transport::PeerTransport>,
    generation: SessionGeneration,
    msg: ControlMessage,
) {
    match msg {
        ControlMessage::P2pUpgradeSignal(msg) => transport.handle_p2p_upgrade_signal(msg),
        ControlMessage::DisplayTopology(displays) => {
            let action = session.with_adaptive(|state| state.on_topology(&displays));
            let _ = session.orchestrator.update_displays(generation, displays);
            if matches!(
                action,
                crate::session::adaptive::AdaptiveTopologyAction::SwitchTo(_)
            ) {
                session.media_engine.notify_display_switching();
            }
            session.run_adaptive_topology_action(action).await;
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
        ControlMessage::AppsCatalogV2 { apps } => {
            session.rpc_hub.on_apps_catalog_v2(apps);
        }
        ControlMessage::PeerCapabilitiesExt {
            feature_bits,
            hw_encode,
            capture_backend,
        } => {
            let first_time = session.rpc_hub.remote_capabilities_ext().is_none();
            let ext = PeerCapabilitiesExtInfo {
                feature_bits,
                hw_encode,
                capture_backend,
            };
            session.runtime.lightweight_pool.record_peer_tier(
                &session.target_endpoint(),
                crate::runtime::control_rpc::PeerProtocolTier::ConfirmedV3(ext.clone()),
            );
            session.rpc_hub.on_peer_capabilities_ext(ext.clone());
            let _ = session
                .orchestrator
                .update_remote_capabilities_ext(generation, ext);
            if first_time {
                let _ = session
                    .orchestrator
                    .send_peer_capabilities_ext(
                        crate::runtime::diagnostics::mobile_viewer_capabilities_ext(),
                    )
                    .await;
            }
            refresh_session_telemetry(session, transport, generation);
            session.emit_snapshot_changed();
        }
        ControlMessage::DiagProbeResponse {
            probe_id,
            client_send_us,
            host_env,
            downlink_payload,
        } => {
            session.rpc_hub.on_diag_probe_response(
                probe_id,
                client_send_us,
                host_env,
                downlink_payload.len(),
            );
        }
        ControlMessage::MobileViewportFitAck {
            active,
            user_overridden,
            detail,
        } => {
            session.on_mobile_viewport_fit_ack(active, user_overridden, detail.clone());
            // 用户主动关闭自适应或一键还原全部窗口时，被控端返回 `active=false, user_overridden=false`，
            // 属于正常成功回执，不应伪装为失败告警弹红框。
            let fit_enabled = session
                .mirror
                .lock()
                .unwrap_or_else(|p| p.into_inner())
                .window_fit
                .enabled;
            let accepted = !user_overridden && (active || !fit_enabled);
            session.listener.on_system_control_ack(
                "MobileViewportFit".to_owned(),
                accepted,
                detail,
            );
            session.emit_snapshot_changed();
        }
        ControlMessage::SystemControlAck {
            action,
            accepted,
            detail,
        } => {
            if action == SystemControlKind::LaunchApp {
                session.rpc_hub.on_launch_app_ack(accepted, detail.clone());
            }
            if !accepted
                && matches!(
                    action,
                    SystemControlKind::VirtualDisplay | SystemControlKind::AttachVirtualDisplay
                )
                && session.with_adaptive(|state| state.on_attach_rejected())
            {
                session.emit_snapshot_changed();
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
                        {
                            let mut hist = session.rtt_history_ms.lock().unwrap_or_else(|p| p.into_inner());
                            if hist.len() >= 16 {
                                hist.pop_front();
                            }
                            hist.push_back(rtt_ms);
                            let slices: Vec<u32> = hist.iter().copied().collect();
                            let jitter = compute_rtt_stats(&slices).jitter_ms;
                            session.latest_jitter_ms.store(jitter, Ordering::Relaxed);
                        }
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

fn now_unix_micros() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_micros().min(u128::from(u64::MAX)) as u64)
        .unwrap_or(0)
}
