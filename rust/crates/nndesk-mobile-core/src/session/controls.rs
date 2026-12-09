//! 移动端 HID 键码查表、ASCII 可打印字符转 HID 组合键、自适应手机比例虚拟屏分辨率计算与会话控制动作实现。
//!
//! @author kongweiguang

use std::{sync::Arc, time::Duration};

use nndesk_application::{ShutdownDeadline, ViewerConnectRequest, ViewerSessionOrchestrator};
use nndesk_domain::{AccessMode, DeviceOs, PrivacyScreenMode, VirtualDisplayMode};
use nndesk_protocol::{
    ClipboardPayload, CodecCapabilities, ControlMessage, KeyState, ModifierFlags,
    ReliableInputEvent, RemotePowerAction,
    hid::{HID_KEY_TABLE, usage},
};
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;

use crate::{
    error::MobileError,
    media::SessionMediaEngine,
    runtime::{MobileCoreRuntime, control_rpc::ControlRpcHub, helpers::parse_device_uuid},
    session::{
        MobileRemoteSession,
        lifecycle::{SessionUiMirrorState, register_session_media_engine, spawn_input_pump},
        pumps::spawn_session_pumps,
    },
    types::{
        MobileAsciiHidCombo, MobileConnectRequest, MobileDeviceOs, MobileInteractionMode,
        MobilePowerAction, MobileQualityPreset, MobileSessionListener,
        resolve_auth_wire_credential,
    },
};

/// 按标准规范键名（如 `"escape"`, `"tab"`, `"f1"`, `"control_left"`, `"arrow_up"`）查询 USB HID Usage ID。
#[uniffi::export]
pub fn lookup_hid_usage_by_name(key_name: String) -> Option<i32> {
    let normalized = key_name.trim().to_ascii_lowercase();
    match normalized.as_str() {
        "esc" | "escape" => return Some(i32::from(usage::ESCAPE)),
        "tab" => return Some(i32::from(usage::TAB)),
        "enter" | "return" => return Some(i32::from(usage::ENTER)),
        "backspace" => return Some(i32::from(usage::BACKSPACE)),
        "space" => return Some(i32::from(usage::SPACE)),
        "ctrl" | "control" | "ctrl_left" => return Some(i32::from(usage::CONTROL_LEFT)),
        "alt" | "alt_left" => return Some(i32::from(usage::ALT_LEFT)),
        "shift" | "shift_left" => return Some(i32::from(usage::SHIFT_LEFT)),
        "win" | "meta" | "super" | "cmd" => return Some(i32::from(usage::META_LEFT)),
        "up" | "arrow_up" => return Some(i32::from(usage::ARROW_UP)),
        "down" | "arrow_down" => return Some(i32::from(usage::ARROW_DOWN)),
        "left" | "arrow_left" => return Some(i32::from(usage::ARROW_LEFT)),
        "right" | "arrow_right" => return Some(i32::from(usage::ARROW_RIGHT)),
        "del" | "delete" => return Some(i32::from(usage::DELETE)),
        "ins" | "insert" => return Some(i32::from(usage::INSERT)),
        "home" => return Some(i32::from(usage::HOME)),
        "end" => return Some(i32::from(usage::END)),
        "pgup" | "page_up" => return Some(i32::from(usage::PAGE_UP)),
        "pgdn" | "page_down" => return Some(i32::from(usage::PAGE_DOWN)),
        _ => {}
    }
    HID_KEY_TABLE
        .iter()
        .find(|entry| entry.canonical_name.eq_ignore_ascii_case(&normalized))
        .map(|entry| i32::from(entry.hid))
}

/// 将单个可打印 ASCII 字符映射为标准美式键盘的 `(hid_usage, with_shift)`，供移动端软键盘与符号条直发 HID 事件。
#[uniffi::export]
pub fn ascii_char_to_hid_combo(ch: String) -> Option<MobileAsciiHidCombo> {
    let mut chars = ch.chars();
    let c = chars.next()?;
    if chars.next().is_some() {
        return None;
    }
    let (hid, shift) = match c {
        'a'..='z' => (usage::A + (c as u16 - b'a' as u16), false),
        'A'..='Z' => (usage::A + (c as u16 - b'A' as u16), true),
        '1'..='9' => (usage::DIGIT_1 + (c as u16 - b'1' as u16), false),
        '0' => (usage::DIGIT_0, false),
        '!' => (0x1E, true),
        '@' => (0x1F, true),
        '#' => (0x20, true),
        '$' => (0x21, true),
        '%' => (0x22, true),
        '^' => (0x23, true),
        '&' => (0x24, true),
        '*' => (0x25, true),
        '(' => (0x26, true),
        ')' => (0x27, true),
        '\n' | '\r' => (usage::ENTER, false),
        '\t' => (usage::TAB, false),
        ' ' => (usage::SPACE, false),
        '-' => (0x2D, false),
        '_' => (0x2D, true),
        '=' => (0x2E, false),
        '+' => (0x2E, true),
        '[' => (0x2F, false),
        '{' => (0x2F, true),
        ']' => (0x30, false),
        '}' => (0x30, true),
        '\\' => (0x31, false),
        '|' => (0x31, true),
        ';' => (0x33, false),
        ':' => (0x33, true),
        '\'' => (0x34, false),
        '"' => (0x34, true),
        '`' => (usage::GRAVE, false),
        '~' => (usage::GRAVE, true),
        ',' => (0x36, false),
        '<' => (0x36, true),
        '.' => (0x37, false),
        '>' => (0x37, true),
        '/' => (0x38, false),
        '?' => (0x38, true),
        _ => return None,
    };
    Some(MobileAsciiHidCombo {
        hid_usage: i32::from(hid),
        with_shift: shift,
    })
}

/// 根据 USB HID Usage Page 0x07 键码构造携带精确 Windows PS/2 Set-1 扫描码的 `ReliableInputEvent::Key`。
pub fn build_hid_key_event(
    hid_usage: u16,
    pressed: bool,
    modifiers_mask: u8,
) -> ReliableInputEvent {
    let scancode = HID_KEY_TABLE
        .iter()
        .find(|entry| entry.hid == hid_usage)
        .and_then(|entry| entry.win)
        .map(|win| win.to_wire_scancode())
        .unwrap_or(0);
    ReliableInputEvent::Key {
        scancode,
        hid_usage: Some(hid_usage),
        state: if pressed {
            KeyState::Pressed
        } else {
            KeyState::Released
        },
        modifiers: ModifierFlags(modifiers_mask & 0x0F),
    }
}

/// 将一组组合键（如 `[CONTROL_LEFT, C]` 或 `[ALT_LEFT, TAB]`）展开为严格的先顺序按下、后逆序抬起可靠事件序列。
pub fn expand_key_combo_events(hid_usages: &[i32]) -> Vec<ReliableInputEvent> {
    let valid: Vec<u16> = hid_usages
        .iter()
        .copied()
        .filter(|&u| (1..=0xFF).contains(&u))
        .map(|u| u as u16)
        .collect();
    if valid.is_empty() {
        return Vec::new();
    }
    let mut events = Vec::with_capacity(valid.len() * 2);
    let mut active_mods = 0u8;
    for &hid in &valid {
        active_mods |= hid_modifier_bit(hid);
        events.push(build_hid_key_event(hid, true, active_mods));
    }
    for &hid in valid.iter().rev() {
        active_mods &= !hid_modifier_bit(hid);
        events.push(build_hid_key_event(hid, false, active_mods));
    }
    events
}

fn hid_modifier_bit(hid: u16) -> u8 {
    match hid {
        usage::SHIFT_LEFT | usage::SHIFT_RIGHT => ModifierFlags::SHIFT,
        usage::CONTROL_LEFT | usage::CONTROL_RIGHT => ModifierFlags::CTRL,
        usage::ALT_LEFT | usage::ALT_RIGHT => ModifierFlags::ALT,
        usage::META_LEFT | usage::META_RIGHT => ModifierFlags::META,
        _ => 0,
    }
}

/// 按手机物理横屏视口长宽比计算最适配硬件编码器（8 像素对齐、长边限制在 `1280..=2560`）的虚拟显示器分辨率。
pub fn compute_adaptive_mobile_virtual_resolution(phone_w: i32, phone_h: i32) -> (u32, u32) {
    let raw_long = phone_w.max(phone_h).max(640) as f64;
    let raw_short = phone_w.min(phone_h).max(360) as f64;
    let aspect = (raw_long / raw_short).clamp(1.25, 2.5);
    let target_short = raw_short.clamp(720.0, 1200.0);
    let target_long = (target_short * aspect).clamp(1280.0, 2560.0);
    let aligned_w = (((target_long.round() as u32) + 4) & !7).clamp(1280, 2560);
    let aligned_h = (((target_short.round() as u32) + 4) & !7).clamp(720, 1440);
    (aligned_w, aligned_h)
}

impl MobileRemoteSession {
    /// 执行完整建链握手、注册媒体句柄并拉起三平面并发泵。
    pub(crate) async fn connect_new(
        runtime: Arc<MobileCoreRuntime>,
        req: MobileConnectRequest,
        listener: Arc<dyn MobileSessionListener>,
    ) -> Result<Arc<Self>, MobileError> {
        let target = runtime
            .resolve_peer_address(
                &req.ticket_or_endpoint,
                &req.direct_addrs,
                req.relay_url.as_deref(),
            )
            .await?;
        let device_id = req
            .device_id
            .as_deref()
            .and_then(|raw| parse_device_uuid(raw).ok());
        let access_mode = if req.initial_interaction_mode == MobileInteractionMode::ViewOnly {
            AccessMode::ViewOnly
        } else {
            AccessMode::FullControl
        };
        let profile = req.quality_preset.into_stream_profile(
            req.target_fps.clamp(15, 120) as u16,
            req.audio_enabled,
            true,
        );
        let mut caps = CodecCapabilities::baseline();
        caps.supports_yuv444 = false;
        caps.supports_hdr10 = false;
        caps.supports_opus_audio = true;
        caps.supports_true_opus = true;
        caps.max_width = 3840;
        caps.max_height = 2160;
        caps.max_fps = req.max_screen_fps.clamp(30, 120) as u16;

        let viewer_req = ViewerConnectRequest {
            target: target.clone(),
            device_id,
            access_mode,
            profile: profile.clone(),
            auth_method: req.auth_kind.into(),
            credential: resolve_auth_wire_credential(req.auth_kind, &req.credential),
            capabilities: caps,
            client_name: runtime.current_device_name(),
            client_os: DeviceOs::Unknown,
        };

        let orchestrator = Arc::new(ViewerSessionOrchestrator::new(
            runtime.transport_hub.clone(),
            target.endpoint_id.clone(),
            device_id,
            access_mode,
            profile,
        )?);

        let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(15));
        let snap = orchestrator.connect(viewer_req.clone(), deadline).await?;
        // 远控视频会话建立后立即驱逐同 endpoint 的旧轻量连接，防止后续退出桌面时复用陈旧路径
        runtime.lightweight_pool.evict(&target.endpoint_id).await;
        let media_engine = Arc::new(SessionMediaEngine::new());
        if let Some(neg) = &snap.negotiated {
            media_engine.update_stream_params(neg.selected_codec, neg.width, neg.height);
        }
        let handle_id = register_session_media_engine(&media_engine);

        let (input_tx, input_rx) = mpsc::unbounded_channel();
        let cancel = CancellationToken::new();
        let session_closed_cancel = CancellationToken::new();
        let rpc_hub = Arc::new(ControlRpcHub::new());

        let session = Arc::new(Self {
            handle_id,
            runtime: Arc::clone(&runtime),
            orchestrator: Arc::clone(&orchestrator),
            media_engine: Arc::clone(&media_engine),
            listener,
            rpc_hub,
            session_closed_cancel: session_closed_cancel.clone(),
            closed_by_user: std::sync::atomic::AtomicBool::new(false),
            service_takeover_pending: std::sync::atomic::AtomicBool::new(false),
            service_takeover_reconnecting: std::sync::atomic::AtomicBool::new(false),
            service_takeover_attempt: std::sync::atomic::AtomicU32::new(0),
            service_takeover_in_flight: std::sync::atomic::AtomicBool::new(false),
            reconnect_mutex: tokio::sync::Mutex::new(()),
            mirror: std::sync::Mutex::new(SessionUiMirrorState {
                interaction_mode: req.initial_interaction_mode,
                quality_preset: req.quality_preset,
                adaptive_display_enabled: false,
                adaptive_virtual_display_id: None,
                pending_adaptive_attach: false,
                previous_physical_display_id: snap.active_display_id,
                mic_passthrough_enabled: false,
                host_audio_muted: false,
                privacy_curtain_enabled: false,
                auto_lock_on_disconnect: false,
                connect_request: viewer_req,
                pump_cancel: Some(cancel.clone()),
                remote_failure: None,
            }),
            input_tx,
            latest_rtt_ms: std::sync::atomic::AtomicU32::new(0),
            latest_encode_us: std::sync::atomic::AtomicU32::new(0),
            latest_decode_us: std::sync::atomic::AtomicU32::new(0),
            latest_fps_x10: std::sync::atomic::AtomicU32::new(0),
            latest_bitrate_kbps: std::sync::atomic::AtomicU32::new(0),
        });

        spawn_input_pump(
            runtime.tokio_rt.handle(),
            Arc::clone(&orchestrator),
            input_rx,
            session_closed_cancel,
        );
        spawn_session_pumps(&session, snap.generation, cancel);
        runtime.register_live_session(handle_id, &session);

        let host_label = snap
            .remote_host_name
            .clone()
            .unwrap_or_else(|| target.endpoint_id.short_label());
        let _ = runtime.recent_peers.upsert(
            target.endpoint_id.as_str(),
            &host_label,
            &req.ticket_or_endpoint,
            snap.remote_os.map(MobileDeviceOs::from).unwrap_or_default(),
            None,
        );
        session.emit_snapshot_changed();
        Ok(session)
    }

    pub(crate) async fn apply_adaptive_display_inner(
        &self,
        enabled: bool,
        phone_width_px: i32,
        phone_height_px: i32,
        refresh_hz: i32,
    ) -> Result<(), MobileError> {
        if enabled {
            let (w, h) =
                compute_adaptive_mobile_virtual_resolution(phone_width_px, phone_height_px);
            let cur_active = self.orchestrator.snapshot().active_display_id;
            {
                let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
                guard.adaptive_display_enabled = true;
                guard.pending_adaptive_attach = true;
                if guard.previous_physical_display_id.is_none() {
                    guard.previous_physical_display_id = cur_active;
                }
            }
            self.orchestrator
                .attach_virtual_display(
                    0,
                    w,
                    h,
                    refresh_hz.clamp(30, 120) as u32,
                    VirtualDisplayMode::Extend,
                )
                .await?;
        } else {
            let (maybe_vid, maybe_prev) = {
                let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
                guard.adaptive_display_enabled = false;
                guard.pending_adaptive_attach = false;
                (
                    guard.adaptive_virtual_display_id.take(),
                    guard.previous_physical_display_id.take(),
                )
            };
            if let Some(prev) = maybe_prev {
                let _ = self.orchestrator.switch_display(prev).await;
            }
            if let Some(vid) = maybe_vid {
                let _ = self.orchestrator.detach_virtual_display(vid).await;
            }
        }
        self.emit_snapshot_changed();
        Ok(())
    }

    pub(crate) async fn apply_stream_quality_inner(
        &self,
        preset: MobileQualityPreset,
        target_fps: i32,
    ) -> Result<(), MobileError> {
        let current = self.orchestrator.snapshot().profile;
        let next_profile = preset.into_stream_profile(
            target_fps.clamp(15, 120) as u16,
            current.audio_enabled,
            current.clipboard_sync,
        );
        {
            let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
            guard.quality_preset = preset;
            guard.connect_request.profile = next_profile.clone();
        }
        self.orchestrator.update_profile_hot(next_profile).await?;
        self.emit_snapshot_changed();
        Ok(())
    }

    pub(crate) async fn apply_privacy_curtain_inner(
        &self,
        enabled: bool,
    ) -> Result<(), MobileError> {
        let mode = if enabled {
            PrivacyScreenMode::BlackoutCurtain
        } else {
            PrivacyScreenMode::Off
        };
        self.send_raw_control(ControlMessage::SetPrivacyMode { mode })
            .await?;
        self.mirror
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .privacy_curtain_enabled = enabled;
        self.emit_snapshot_changed();
        Ok(())
    }

    pub(crate) async fn send_power_action_inner(
        &self,
        action: MobilePowerAction,
    ) -> Result<(), MobileError> {
        if action == MobilePowerAction::SendCtrlAltDel {
            let _ = self
                .send_raw_control(ControlMessage::PowerAction(
                    RemotePowerAction::SendCtrlAltDel,
                ))
                .await;
            let combo = vec![
                i32::from(usage::CONTROL_LEFT),
                i32::from(usage::ALT_LEFT),
                i32::from(usage::DELETE),
            ];
            for ev in expand_key_combo_events(&combo) {
                let _ = self.orchestrator.send_reliable_input(ev).await;
            }
            return Ok(());
        }
        self.send_raw_control(ControlMessage::PowerAction(action.into()))
            .await
    }

    pub(crate) async fn send_clipboard_text_inner(&self, text: String) -> Result<(), MobileError> {
        if text.is_empty() {
            return Ok(());
        }
        self.send_raw_control(ControlMessage::ClipboardUpdate(ClipboardPayload::Text(
            text,
        )))
        .await
    }

    /// 校验完整控制权限并下发 `ControlMessage::RequestInputElevation`。
    ///
    /// 设计原因与约束：复用统一 `is_full_control` 守卫拦截只读会话，避免非法触发远端提权流程。
    pub(crate) async fn request_input_elevation_inner(&self) -> Result<(), MobileError> {
        if !crate::types::is_full_control(self.orchestrator.snapshot().access_mode) {
            return Err(MobileError::PermissionDenied {
                reason: "当前远控会话处于只读观看授权，无法请求启用被控端高权限系统服务".to_owned(),
            });
        }
        self.send_raw_control(ControlMessage::RequestInputElevation)
            .await
    }
}
