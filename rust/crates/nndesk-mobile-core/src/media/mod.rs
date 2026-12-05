//! 会话级音视频媒体管线门面（`SessionMediaEngine`）：
//! - 统一维护 `ParameterSetCache`（`VPS/SPS/PPS` 提取、切屏变更检测与 IDR 参数集前置补齐）、
//!   首帧/重绑 Surface 后的关键帧门控自愈状态机，以及 `MobileAudioEngine`；
//! - 在 Android 目标上直接驱动 NDK `AMediaCodec` 零拷贝渲染到 `ANativeWindow`，
//!   在主机测试目标上完整执行 Annex-B 状态机与 `RequestIdr` 自愈决策以保障 100% 确定性测试覆盖。
//!
//! @author kongweiguang

pub mod android_codec;
pub mod audio_engine;

use std::{sync::Mutex, time::Instant};

use nndesk_domain::VideoCodecKind;
use nndesk_media::codec::annex_b::ParameterSetCache;
use nndesk_protocol::{IdrReason, VideoFrameHeader};

use tokio::sync::Notify;

use crate::media::audio_engine::MobileAudioEngine;

/// 单帧视频推入媒体引擎后的反馈结果（供 `run_video_pump` 驱动节流 `RequestIdr` 与尺寸通知）。
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct VideoPushOutcome {
    pub decode_time_us: u32,
    pub need_idr: Option<IdrReason>,
    pub format_changed_size: Option<(u32, u32)>,
    pub decoded_or_accepted: bool,
}

struct VideoPipelineState {
    codec: Option<VideoCodecKind>,
    width: u32,
    height: u32,
    param_cache: ParameterSetCache,
    awaiting_idr: bool,
    rendered_any_frame: bool,
    surface_attached: bool,
    pending_idr: Option<IdrReason>,
    frames_scratch: Vec<u8>,
    #[cfg(target_os = "android")]
    android_slot: android_codec::imp::AndroidCodecSlot,
}

/// 单个远控会话持有的音视频媒体核心引擎。
pub struct SessionMediaEngine {
    video: Mutex<VideoPipelineState>,
    idr_notify: Notify,
    audio: MobileAudioEngine,
}

impl Default for SessionMediaEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl SessionMediaEngine {
    /// 创建初始待命态的会话媒体引擎。
    pub fn new() -> Self {
        Self {
            video: Mutex::new(VideoPipelineState {
                codec: None,
                width: 1920,
                height: 1080,
                param_cache: ParameterSetCache::new(),
                awaiting_idr: true,
                rendered_any_frame: false,
                surface_attached: false,
                pending_idr: Some(IdrReason::InitialSync),
                frames_scratch: Vec::with_capacity(256 * 1024),
                #[cfg(target_os = "android")]
                android_slot: android_codec::imp::AndroidCodecSlot::default(),
            }),
            idr_notify: Notify::new(),
            audio: MobileAudioEngine::new(),
        }
    }

    /// 返回低延迟 Opus 音频子引擎引用。
    pub fn audio(&self) -> &MobileAudioEngine {
        &self.audio
    }

    /// 返回紧急 IDR 需求即时唤醒器（供视频接收泵在 750ms 静止桌面间隙 0ms 响应前后台恢复）。
    pub fn idr_notify(&self) -> &Notify {
        &self.idr_notify
    }

    /// 更新协商确认的编码格式与流分辨率；发生切换时自动重置参数缓存并标记等待关键帧。
    pub fn update_stream_params(&self, codec: VideoCodecKind, width: u32, height: u32) {
        let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
        let changed = guard.codec != Some(codec) || guard.width != width || guard.height != height;
        guard.codec = Some(codec);
        guard.width = width.max(64);
        guard.height = height.max(64);
        if changed {
            guard.param_cache.clear();
            guard.awaiting_idr = true;
            guard.rendered_any_frame = false;
            guard.pending_idr = Some(IdrReason::DisplaySwitch);
            #[cfg(target_os = "android")]
            guard.android_slot.reset_decoder();
            drop(guard);
            self.idr_notify.notify_one();
        }
    }

    /// 切换显示器前预先标记解码器等待新流 IDR。
    pub fn notify_display_switching(&self) {
        {
            let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
            guard.param_cache.clear();
            guard.awaiting_idr = true;
            guard.rendered_any_frame = false;
            guard.pending_idr = Some(IdrReason::DisplaySwitch);
            #[cfg(target_os = "android")]
            guard.android_slot.reset_decoder();
        }
        self.idr_notify.notify_one();
    }

    /// Android JNI 入口：绑定或更新 `SurfaceView` 的 `NativeWindow`，立即触发 `DecoderReset` IDR 请求实现重回前台秒亮屏。
    #[cfg(target_os = "android")]
    pub fn attach_android_window(&self, window: ndk::native_window::NativeWindow, w: u32, h: u32) {
        {
            let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
            guard.android_slot.attach_window(window, w, h);
            guard.surface_attached = true;
            guard.awaiting_idr = true;
            guard.rendered_any_frame = false;
            guard.pending_idr = Some(IdrReason::DecoderReset);
        }
        self.idr_notify.notify_one();
    }

    /// 主机测试模拟绑定 Surface 状态（用于在不依赖 Android 硬件的集成测试中验证前后台切换自愈状态机）。
    #[cfg(not(target_os = "android"))]
    pub fn simulate_attach_surface_for_host(&self) {
        {
            let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
            guard.surface_attached = true;
            guard.awaiting_idr = true;
            guard.rendered_any_frame = false;
            guard.pending_idr = Some(IdrReason::DecoderReset);
        }
        self.idr_notify.notify_one();
    }

    /// 同步立即解绑并停止硬解（`surfaceDestroyed` / 退后台 / 会话关闭时调用，幂等无死锁）。
    pub fn detach_surface(&self) {
        let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
        #[cfg(target_os = "android")]
        guard.android_slot.detach_window();
        guard.surface_attached = false;
        guard.awaiting_idr = true;
        guard.rendered_any_frame = false;
    }

    /// 返回当前是否有已绑定的渲染 Surface。
    pub fn is_surface_attached(&self) -> bool {
        let guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
        #[cfg(target_os = "android")]
        {
            guard.android_slot.has_surface()
        }
        #[cfg(not(target_os = "android"))]
        {
            guard.surface_attached
        }
    }

    /// 仅窥视待发送的一次性 `IdrReason` 而不提前消费，防止被节流窗口误吞丢弃。
    pub fn peek_pending_idr(&self) -> Option<IdrReason> {
        self.video
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .pending_idr
    }

    /// 取出待发送的一次性 `IdrReason`（如重回前台 `attach_surface` 刚刚触发的 `DecoderReset`）。
    pub fn take_pending_idr(&self) -> Option<IdrReason> {
        self.video
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .pending_idr
            .take()
    }

    /// 当普通 `IdrReason` 命中节流窗口未能立即发出时回填保留，确保下一允许时刻必达。
    pub fn restore_pending_idr(&self, reason: IdrReason) {
        let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
        if guard.pending_idr.is_none() {
            guard.pending_idr = Some(reason);
        }
    }

    /// 读取当前视频遥测元数据 `(width, height, codec, hw_accelerated)`。
    pub fn video_telemetry_meta(&self) -> (u32, u32, Option<VideoCodecKind>, bool) {
        let guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
        (
            guard.width,
            guard.height,
            guard.codec,
            cfg!(target_os = "android"),
        )
    }

    /// 消费单帧 28B `VideoFrameHeader` + Annex-B 负载：
    /// 追踪 `VPS/SPS/PPS` 变更、守护首帧 IDR 门控，并在 Android 上执行零拷贝 `AMediaCodec` 解码渲染。
    pub fn push_video_frame(&self, header: &VideoFrameHeader, payload: &[u8]) -> VideoPushOutcome {
        let started = Instant::now();
        let Ok(frame_codec) = header.codec_kind() else {
            return VideoPushOutcome {
                need_idr: Some(IdrReason::PacketLoss),
                ..Default::default()
            };
        };
        let Ok(flags) = header.frame_flags() else {
            return VideoPushOutcome::default();
        };

        let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
        if guard.codec != Some(frame_codec) {
            guard.codec = Some(frame_codec);
            guard.param_cache.clear();
            guard.awaiting_idr = true;
            guard.rendered_any_frame = false;
            #[cfg(target_os = "android")]
            guard.android_slot.reset_decoder();
        }

        let (summary, param_changed) = guard
            .param_cache
            .inspect_and_track_changes(frame_codec, payload);

        if param_changed && guard.rendered_any_frame {
            guard.awaiting_idr = true;
            guard.rendered_any_frame = false;
            #[cfg(target_os = "android")]
            guard.android_slot.reset_decoder();
        }

        let is_key = flags.is_key_frame() || summary.has_idr;
        let pending = guard.pending_idr.take();

        if guard.awaiting_idr && !is_key {
            return VideoPushOutcome {
                decode_time_us: started.elapsed().as_micros() as u32,
                need_idr: Some(pending.unwrap_or(IdrReason::InitialSync)),
                format_changed_size: None,
                decoded_or_accepted: false,
            };
        }

        // 确保 IDR 帧前一定包含完整的 VPS/SPS/PPS，防止被控端编码器省略重复参数集导致硬解黑屏。
        let mut temp_buf = std::mem::take(&mut guard.frames_scratch);
        temp_buf.clear();
        if is_key {
            guard
                .param_cache
                .ensure_parameter_sets_on_idr(frame_codec, summary, &mut temp_buf);
        }
        temp_buf.extend_from_slice(payload);

        #[cfg(target_os = "android")]
        let mut format_changed_size = None;
        #[cfg(not(target_os = "android"))]
        let format_changed_size = None;
        #[cfg(target_os = "android")]
        let mut need_idr = pending;
        #[cfg(not(target_os = "android"))]
        let need_idr = pending;
        let mut accepted = false;

        #[cfg(target_os = "android")]
        {
            if guard.android_slot.has_surface() {
                let w = guard.width;
                let h = guard.height;
                let ensure_res = {
                    let VideoPipelineState {
                        param_cache,
                        android_slot,
                        ..
                    } = &mut *guard;
                    android_slot.ensure_started(frame_codec, w, h, param_cache)
                };
                if ensure_res.is_ok() {
                    let eager = !guard.rendered_any_frame || is_key || flags.is_still_keepalive();
                    let step = guard.android_slot.decode_annex_b(
                        &temp_buf,
                        header.capture_timestamp_us,
                        eager,
                    );
                    if step.fatal_codec_error {
                        guard.awaiting_idr = true;
                        guard.rendered_any_frame = false;
                        need_idr = Some(IdrReason::DecoderReset);
                    } else {
                        guard.awaiting_idr = false;
                        if step.rendered_frames > 0 {
                            guard.rendered_any_frame = true;
                        }
                        accepted = true;
                        if let Some((nw, nh)) = step.output_size {
                            guard.width = nw;
                            guard.height = nh;
                            format_changed_size = Some((nw, nh));
                        }
                    }
                } else {
                    guard.awaiting_idr = true;
                    need_idr = Some(IdrReason::DecoderReset);
                }
            } else {
                // Surface 退后台未挂载期间仅维护 ParameterSetCache，不启动硬解。
                guard.awaiting_idr = true;
            }
        }

        #[cfg(not(target_os = "android"))]
        {
            if guard.surface_attached {
                guard.awaiting_idr = false;
                guard.rendered_any_frame = true;
                accepted = true;
            } else {
                guard.awaiting_idr = true;
            }
        }

        temp_buf.clear();
        guard.frames_scratch = temp_buf;

        VideoPushOutcome {
            decode_time_us: started.elapsed().as_micros() as u32,
            need_idr,
            format_changed_size,
            decoded_or_accepted: accepted,
        }
    }
}
