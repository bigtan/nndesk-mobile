//! 会话级音视频媒体管线门面（`SessionMediaEngine`）：
//! - 统一维护 `ParameterSetCache`（`VPS/SPS/PPS` 提取、切屏变更检测与 IDR 参数集前置补齐）、
//!   首帧/重绑渲染器后的关键帧门控自愈状态机，以及 `MobileAudioEngine`；
//! - 在 Android 目标上直接驱动 NDK `AMediaCodec` 零拷贝渲染到 `ANativeWindow`，
//!   在 iOS / 宿主渲染器挂载时先释放互斥锁再向 `MobileVideoFrameSink` 投递补齐参数集的 Annex-B 帧，根绝重入死锁。
//!
//! @author kongweiguang

pub mod android_codec;
pub mod audio_engine;
pub mod audio_ring;

use std::{
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    time::Instant,
};

use nndesk_domain::VideoCodecKind;
use nndesk_media::codec::annex_b::ParameterSetCache;
use nndesk_protocol::{IdrReason, VideoFrameHeader};
use tokio::sync::Notify;

use crate::{
    media::audio_engine::MobileAudioEngine,
    types::{MobileEncodedVideoFrame, MobileVideoCodec, MobileVideoFrameSink},
};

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
    sink_generation: u64,
    pending_idr: Option<IdrReason>,
    frames_scratch: Vec<u8>,
    video_sink: Option<Arc<dyn MobileVideoFrameSink>>,
    #[cfg(target_os = "android")]
    android_slot: android_codec::imp::AndroidCodecSlot,
}

impl VideoPipelineState {
    /// 判断当前是否存在活跃的视频渲染输出（Android 原生 `Surface` 或宿主 `video_sink`）。
    fn has_active_output(&self) -> bool {
        #[cfg(target_os = "android")]
        {
            self.android_slot.has_surface() || self.video_sink.is_some()
        }
        #[cfg(not(target_os = "android"))]
        {
            self.surface_attached || self.video_sink.is_some()
        }
    }

    /// 每次绑定或解绑渲染目标时递增代数并同步至原子镜像，拦截锁外回调窗口内的晚到旧帧。
    fn bump_sink_generation(&mut self, mirror: &AtomicU64) {
        self.sink_generation = self.sink_generation.wrapping_add(1);
        mirror.store(self.sink_generation, Ordering::Release);
    }

    /// 标记渲染输出刚刚绑定就绪：递增代数并置位 `DecoderReset` 待发关键帧请求。
    fn mark_output_attached(&mut self, mirror: &AtomicU64) {
        self.bump_sink_generation(mirror);
        self.surface_attached = true;
        self.awaiting_idr = true;
        self.rendered_any_frame = false;
        self.pending_idr = Some(IdrReason::DecoderReset);
    }

    /// 标记全部渲染输出已解绑：置回未挂载态并清空待发 IDR 请求。
    fn mark_all_outputs_detached(&mut self) {
        self.surface_attached = false;
        self.awaiting_idr = true;
        self.rendered_any_frame = false;
        self.pending_idr = None;
    }

    /// 重置流参数集缓存与解码状态；若当前已挂载活跃输出则置位 `DisplaySwitch` 待发请求。
    fn reset_for_stream_switch(&mut self) -> bool {
        self.param_cache.clear();
        self.awaiting_idr = true;
        self.rendered_any_frame = false;
        #[cfg(target_os = "android")]
        self.android_slot.reset_decoder();
        if self.has_active_output() {
            self.pending_idr = Some(IdrReason::DisplaySwitch);
            true
        } else {
            self.pending_idr = None;
            false
        }
    }
}

/// 单个远控会话持有的音视频媒体核心引擎。
pub struct SessionMediaEngine {
    video: Mutex<VideoPipelineState>,
    sink_generation: AtomicU64,
    idr_notify: Notify,
    audio: Arc<MobileAudioEngine>,
}

impl Default for SessionMediaEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl SessionMediaEngine {
    /// 创建初始待命态的会话媒体引擎（尚未挂载渲染输出前不预置 IDR 请求，防止后台空转请求）。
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
                sink_generation: 0,
                pending_idr: None,
                frames_scratch: Vec::with_capacity(256 * 1024),
                video_sink: None,
                #[cfg(target_os = "android")]
                android_slot: android_codec::imp::AndroidCodecSlot::default(),
            }),
            sink_generation: AtomicU64::new(0),
            idr_notify: Notify::new(),
            audio: Arc::new(MobileAudioEngine::new()),
        }
    }

    /// 返回低延迟 Opus 音频子引擎借用引用。
    pub fn audio(&self) -> &MobileAudioEngine {
        &self.audio
    }

    /// 克隆音频子引擎强引用，供 C-ABI `nndesk_session_retain_audio_handle` 转换为实时线程零查表句柄。
    pub fn audio_arc(&self) -> Arc<MobileAudioEngine> {
        Arc::clone(&self.audio)
    }

    /// 返回紧急 IDR 需求即时唤醒器（供视频接收泵在 750ms 静止桌面间隙 0ms 响应前后台恢复）。
    pub fn idr_notify(&self) -> &Notify {
        &self.idr_notify
    }

    /// 更新协商确认的编码格式与流分辨率；发生切换且存在活跃输出时自动请求新流关键帧。
    pub fn update_stream_params(&self, codec: VideoCodecKind, width: u32, height: u32) {
        let should_notify = {
            let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
            let changed =
                guard.codec != Some(codec) || guard.width != width || guard.height != height;
            guard.codec = Some(codec);
            guard.width = width.max(64);
            guard.height = height.max(64);
            changed && guard.reset_for_stream_switch()
        };
        if should_notify {
            self.idr_notify.notify_one();
        }
    }

    /// 切换显示器前预先标记解码器等待新流 IDR（仅在活跃输出已挂载时立即唤醒请求）。
    pub fn notify_display_switching(&self) {
        let should_notify = self
            .video
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .reset_for_stream_switch();
        if should_notify {
            self.idr_notify.notify_one();
        }
    }

    /// Android JNI 入口：绑定或更新 `SurfaceView` 的 `NativeWindow`，递增代数并立即触发 `DecoderReset` IDR。
    #[cfg(target_os = "android")]
    pub fn attach_android_window(&self, window: ndk::native_window::NativeWindow, w: u32, h: u32) {
        {
            let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
            guard.android_slot.attach_window(window, w, h);
            guard.mark_output_attached(&self.sink_generation);
        }
        self.idr_notify.notify_one();
    }

    /// 绑定宿主侧视频帧接收器（如 iOS `AVSampleBufferVideoRenderer`），递增代数并立即触发免节流 `DecoderReset` IDR。
    pub fn attach_host_video_sink(&self, sink: Arc<dyn MobileVideoFrameSink>) {
        let old_sink = {
            let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
            guard.mark_output_attached(&self.sink_generation);
            guard.video_sink.replace(sink)
        };
        // 在互斥锁外释放旧外层回调引用，严防宿主 deinit 反调 Rust 引发死锁。
        drop(old_sink);
        self.idr_notify.notify_one();
    }

    /// 解绑宿主侧视频帧接收器（退后台或最小化同步调用），递增代数阻断在途旧帧，无原生 Surface 时清空待发 IDR。
    pub fn detach_host_video_sink(&self) {
        let old_sink = {
            let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
            guard.bump_sink_generation(&self.sink_generation);
            let removed = guard.video_sink.take();
            #[cfg(target_os = "android")]
            let has_native_surface = guard.android_slot.has_surface();
            #[cfg(not(target_os = "android"))]
            let has_native_surface = false;
            if !has_native_surface {
                guard.mark_all_outputs_detached();
            }
            removed
        };
        drop(old_sink);
    }

    /// 主机测试模拟绑定 Surface 状态（递增代数并触发 `DecoderReset` 前后台自愈状态机）。
    #[cfg(not(target_os = "android"))]
    pub fn simulate_attach_surface_for_host(&self) {
        self.video
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .mark_output_attached(&self.sink_generation);
        self.idr_notify.notify_one();
    }

    /// 同步立即解绑并停止硬解（`surfaceDestroyed` / 退后台 / 会话关闭时调用，递增代数并锁外释放回调）。
    pub fn detach_surface(&self) {
        let old_sink = {
            let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
            guard.bump_sink_generation(&self.sink_generation);
            #[cfg(target_os = "android")]
            guard.android_slot.detach_window();
            let removed = guard.video_sink.take();
            guard.mark_all_outputs_detached();
            removed
        };
        drop(old_sink);
    }

    /// 返回当前渲染目标绑定代数（每次 `attach` / `detach` 单调递增）。
    pub fn sink_generation(&self) -> u64 {
        self.sink_generation.load(Ordering::Acquire)
    }

    /// 返回当前是否有已绑定的渲染 Surface 或宿主 `video_sink`。
    pub fn is_surface_attached(&self) -> bool {
        self.video
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .has_active_output()
    }

    /// 仅窥视待发送的一次性 `IdrReason` 而不提前消费，防止被节流窗口误吞丢弃。
    pub fn peek_pending_idr(&self) -> Option<IdrReason> {
        self.video
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .pending_idr
    }

    /// 取出待发送的一次性 `IdrReason`（如重回前台 `attach_surface` / `attach_video_sink` 触发的 `DecoderReset`）。
    pub fn take_pending_idr(&self) -> Option<IdrReason> {
        self.video
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .pending_idr
            .take()
    }

    /// 当 `IdrReason` 命中节流窗口或底层发送失败时安全回填；若已有更高优先级的紧急原因则不降级覆盖。
    pub fn restore_pending_idr(&self, reason: IdrReason) {
        let mut guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
        match guard.pending_idr {
            None => guard.pending_idr = Some(reason),
            Some(existing)
                if !crate::session::pumps::should_bypass_idr_throttle(existing)
                    && crate::session::pumps::should_bypass_idr_throttle(reason) =>
            {
                guard.pending_idr = Some(reason);
            }
            Some(_) => {}
        }
    }

    /// 读取当前视频遥测元数据 `(width, height, codec, hw_accelerated)`；
    /// 当 Android `AMediaCodec` Surface 已挂载**或**宿主 `video_sink`（如 iOS `VideoToolbox`）已挂载时上报 `hw_accelerated = true`。
    pub fn video_telemetry_meta(&self) -> (u32, u32, Option<VideoCodecKind>, bool) {
        let guard = self.video.lock().unwrap_or_else(|p| p.into_inner());
        #[cfg(target_os = "android")]
        let hw_accelerated = guard.android_slot.has_surface() || guard.video_sink.is_some();
        #[cfg(not(target_os = "android"))]
        let hw_accelerated = guard.video_sink.is_some();
        (guard.width, guard.height, guard.codec, hw_accelerated)
    }

    /// 消费单帧 28B `VideoFrameHeader` + Annex-B 负载：
    /// 锁内完成 `VPS/SPS/PPS` 变更追踪与关键帧参数集前置补齐后，**先显式释放互斥锁**，再向宿主 `video_sink` 回调投递。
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

        if !guard.has_active_output() {
            // 无活跃输出挂载期间仅缓存 VPS/SPS/PPS，绝不返回 InitialSync 触发每 350ms 后台 IDR 风暴。
            guard.mark_all_outputs_detached();
            return VideoPushOutcome {
                decode_time_us: started.elapsed().as_micros() as u32,
                need_idr: None,
                format_changed_size: None,
                decoded_or_accepted: false,
            };
        }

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

        let captured_gen = guard.sink_generation;
        let sink_dispatch = guard.video_sink.as_ref().map(|sink| {
            (
                Arc::clone(sink),
                MobileEncodedVideoFrame {
                    codec: MobileVideoCodec::from(frame_codec),
                    width: guard.width,
                    height: guard.height,
                    is_keyframe: is_key,
                    timestamp_us: header.capture_timestamp_us,
                    annex_b_data: temp_buf.clone(),
                },
            )
        });

        #[cfg(target_os = "android")]
        let (mut format_changed_size, mut need_idr, mut accepted, mut accepted_by_native_surface) =
            (None, if is_key { None } else { pending }, false, false);
        #[cfg(not(target_os = "android"))]
        let (format_changed_size, need_idr, mut accepted, accepted_by_native_surface) = (
            None,
            if is_key { None } else { pending },
            true,
            guard.surface_attached && sink_dispatch.is_none(),
        );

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
                        if is_key {
                            guard.pending_idr = None;
                        }
                        if step.rendered_frames > 0 {
                            guard.rendered_any_frame = true;
                        }
                        accepted = true;
                        accepted_by_native_surface = true;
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
            } else if sink_dispatch.is_some() {
                guard.awaiting_idr = false;
                guard.rendered_any_frame = true;
                if is_key {
                    guard.pending_idr = None;
                }
                accepted = true;
            }
        }

        #[cfg(not(target_os = "android"))]
        {
            guard.awaiting_idr = false;
            guard.rendered_any_frame = true;
            if is_key {
                guard.pending_idr = None;
            }
        }

        temp_buf.clear();
        guard.frames_scratch = temp_buf;
        // 铁律：必须先释放 self.video 互斥锁，再跨 FFI 触发宿主回调，严防回调内重入访问会话状态导致死锁！
        drop(guard);

        if let Some((sink, encoded_frame)) = sink_dispatch {
            if self.sink_generation.load(Ordering::Acquire) == captured_gen {
                sink.on_video_frame(encoded_frame);
            } else if !accepted_by_native_surface {
                accepted = false;
            }
        }

        VideoPushOutcome {
            decode_time_us: started.elapsed().as_micros() as u32,
            need_idr,
            format_changed_size,
            decoded_or_accepted: accepted,
        }
    }
}
