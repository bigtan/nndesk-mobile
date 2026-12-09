//! 移动端超低延迟纯 Rust Opus 双向音频管线（`MobileAudioEngine`）：
//! - 下行播放：复用 `nndesk_media::audio::{OpusAudioDecoder, AdaptiveJitterBuffer}` 与零分配 `LockFreeStereoRingBuffer`，
//!   在收到 QUIC Datagram `OpusAudio` 时执行乱序重排、In-band FEC / PLC 补偿与 5ms Declick 防爆音，
//!   同时向 Android JNI 提供双声道交错 `i16` 拉取、向 iOS CoreAudio 提供零锁零分配平面 `f32` 拉取；
//! - 上行麦克风：接收 48kHz 单声道 PCM16 样本，满 10ms（480 样本）即时编码为 `RestrictedLowDelay` Opus 帧并推入有界队列。
//!
//! @author kongweiguang

use std::{
    collections::VecDeque,
    sync::{
        Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{SystemTime, UNIX_EPOCH},
};

use nndesk_media::audio::{
    AdaptiveJitterBuffer, OPUS_AUDIO_FRAME_MS, OPUS_FRAME_SAMPLES_PER_CHANNEL, OpusAudioDecoder,
    OpusAudioEncoder, STREAM_AUDIO_SAMPLE_RATE,
};
use nndesk_protocol::DatagramPacket;
use tokio::sync::Notify;

use crate::media::audio_ring::LockFreeStereoRingBuffer;

/// 播放环形缓冲最小容量（48kHz 双声道约 160ms = 15,360 样本，向上取 2 次幂为 16,384）。
const PLAYBACK_RING_MIN_SAMPLES: usize = 16_384;
/// 单次从抖动缓冲泵入无锁环形缓冲的标准帧长（10ms 双声道 = 960 样本）。
const STEREO_10MS_SAMPLES: usize = OPUS_FRAME_SAMPLES_PER_CHANNEL * 2;
/// 实时音频拉取循环栈上分块样本数（256 立体声帧 = 512 个 `f32`，仅占 2KiB 栈空间）。
const REALTIME_PULL_STACK_SAMPLES: usize = 512;
/// 麦克风上行待发包最大积压上限（16 包 = 160ms），避免断网期间积压旧语音延迟。
const MAX_OUTBOUND_MIC_PACKETS: usize = 16;

struct PlaybackJitterPipeline {
    decoder_stereo: OpusAudioDecoder,
    decoder_mono: OpusAudioDecoder,
    jitter_stereo: AdaptiveJitterBuffer,
    jitter_mono: AdaptiveJitterBuffer,
    active_channels: u8,
    pop_scratch: Vec<f32>,
    upmix_scratch: Vec<f32>,
}

struct MicEncoderPipeline {
    encoder: OpusAudioEncoder,
    pcm_accum: Vec<f32>,
    encoded_scratch: Vec<u8>,
    seq: u32,
}

/// 移动端会话级双向音频引擎（线程安全，支持硬实时无锁 CoreAudio 与 JNI 音频线程调用）。
pub struct MobileAudioEngine {
    playback: Mutex<Option<PlaybackJitterPipeline>>,
    playback_ring: LockFreeStereoRingBuffer,
    local_muted: AtomicBool,
    mic_enabled: AtomicBool,
    mic: Mutex<Option<MicEncoderPipeline>>,
    outbound_mic_queue: Mutex<VecDeque<DatagramPacket>>,
    outbound_mic_notify: Notify,
}

impl Default for MobileAudioEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl MobileAudioEngine {
    /// 创建初始化好 48kHz 双声道/单声道 Opus 解码器与无锁播放环的音频引擎。
    pub fn new() -> Self {
        let playback = match (OpusAudioDecoder::new(2), OpusAudioDecoder::new(1)) {
            (Ok(decoder_stereo), Ok(decoder_mono)) => Some(PlaybackJitterPipeline {
                decoder_stereo,
                decoder_mono,
                jitter_stereo: AdaptiveJitterBuffer::new(STREAM_AUDIO_SAMPLE_RATE, 2),
                jitter_mono: AdaptiveJitterBuffer::new(STREAM_AUDIO_SAMPLE_RATE, 1),
                active_channels: 2,
                pop_scratch: vec![0.0; STEREO_10MS_SAMPLES],
                upmix_scratch: Vec::with_capacity(STEREO_10MS_SAMPLES),
            }),
            _ => None,
        };
        let mic = OpusAudioEncoder::new_microphone_mono()
            .ok()
            .map(|encoder| MicEncoderPipeline {
                encoder,
                pcm_accum: Vec::with_capacity(OPUS_FRAME_SAMPLES_PER_CHANNEL * 2),
                encoded_scratch: Vec::with_capacity(256),
                seq: 1,
            });

        Self {
            playback: Mutex::new(playback),
            playback_ring: LockFreeStereoRingBuffer::with_min_capacity(PLAYBACK_RING_MIN_SAMPLES),
            local_muted: AtomicBool::new(false),
            mic_enabled: AtomicBool::new(false),
            mic: Mutex::new(mic),
            outbound_mic_queue: Mutex::new(VecDeque::with_capacity(MAX_OUTBOUND_MIC_PACKETS)),
            outbound_mic_notify: Notify::new(),
        }
    }

    /// 设置手机本地播放静音状态：静音时重置抖动缓冲并清空 `playback_ring` 残留的静音前 PCM 样本，
    /// 同时在 `push_opus_packet` 短路跳过 Opus 解码；既节省移动设备 CPU/电量，
    /// 又确保后续解除静音瞬间以新序号平滑锚定，绝不爆出最多 160ms 的静音前陈旧残音。
    pub fn set_local_muted(&self, muted: bool) {
        let was_muted = self.local_muted.swap(muted, Ordering::AcqRel);
        if muted && !was_muted {
            let mut guard = self.playback.lock().unwrap_or_else(|p| p.into_inner());
            if let Some(pipe) = guard.as_mut() {
                pipe.jitter_stereo = AdaptiveJitterBuffer::new(STREAM_AUDIO_SAMPLE_RATE, 2);
                pipe.jitter_mono = AdaptiveJitterBuffer::new(STREAM_AUDIO_SAMPLE_RATE, 1);
            }
            // 在持有生产者互斥锁的前提下清空无锁播放环，保证与 `push_opus_packet` 串行且不与硬实时消费线程竞争。
            self.playback_ring.clear();
        }
    }

    /// 返回当前本地静音状态。
    pub fn is_local_muted(&self) -> bool {
        self.local_muted.load(Ordering::Acquire)
    }

    /// 设置手机麦克风上行开关（关闭时自动清空未满 10ms 的残余采集缓冲与待发队列）。
    pub fn set_mic_enabled(&self, enabled: bool) {
        self.mic_enabled.store(enabled, Ordering::Release);
        if !enabled {
            if let Some(m) = self.mic.lock().unwrap_or_else(|p| p.into_inner()).as_mut() {
                m.pcm_accum.clear();
            }
            self.outbound_mic_queue
                .lock()
                .unwrap_or_else(|p| p.into_inner())
                .clear();
        }
    }

    /// 返回麦克风上行是否已启用。
    pub fn is_mic_enabled(&self) -> bool {
        self.mic_enabled.load(Ordering::Acquire)
    }

    /// 推入被控端发来的一包 `OpusAudio` Datagram，解码并平滑写入无锁播放环形缓冲。
    ///
    /// 设计原因与取舍：本地处于静音态（`local_muted == true`）时立即短路返回、完全跳过 Opus 解码与抖动缓冲锁竞争，
    /// 显著降低移动端后台静音场景 CPU 唤醒与耗电。
    pub fn push_opus_packet(&self, seq: u32, channels: u8, frame_ms: u8, payload: &[u8]) {
        if payload.is_empty() || self.is_local_muted() {
            return;
        }
        let mut guard = self.playback.lock().unwrap_or_else(|p| p.into_inner());
        let Some(pipe) = guard.as_mut() else {
            return;
        };
        let frame_samples_per_ch =
            ((STREAM_AUDIO_SAMPLE_RATE as usize) * usize::from(frame_ms.max(5)) / 1000).max(240);

        if channels == 1 {
            pipe.active_channels = 1;
            let _ = pipe
                .jitter_mono
                .push_packet(seq, frame_ms, payload, &mut pipe.decoder_mono);
            while pipe.jitter_mono.buffered_pcm_frames() >= frame_samples_per_ch {
                pipe.pop_scratch.resize(frame_samples_per_ch, 0.0);
                if pipe
                    .jitter_mono
                    .pop_samples(&mut pipe.pop_scratch, &mut pipe.decoder_mono)
                    .is_err()
                {
                    break;
                }
                pipe.upmix_scratch.clear();
                for &mono in &pipe.pop_scratch {
                    pipe.upmix_scratch.push(mono);
                    pipe.upmix_scratch.push(mono);
                }
                self.playback_ring.push_slice(&pipe.upmix_scratch);
            }
        } else {
            pipe.active_channels = 2;
            let _ =
                pipe.jitter_stereo
                    .push_packet(seq, frame_ms, payload, &mut pipe.decoder_stereo);
            while pipe.jitter_stereo.buffered_pcm_frames() >= frame_samples_per_ch {
                let total = frame_samples_per_ch * 2;
                pipe.pop_scratch.resize(total, 0.0);
                if pipe
                    .jitter_stereo
                    .pop_samples(&mut pipe.pop_scratch, &mut pipe.decoder_stereo)
                    .is_err()
                {
                    break;
                }
                self.playback_ring.push_slice(&pipe.pop_scratch);
            }
        }
    }

    /// 供 iOS CoreAudio `AVAudioSourceNode` 硬实时回调拉取 48kHz 双声道非交错平面 `f32` 样本。
    ///
    /// 硬实时约束保证：
    /// - **零 `Mutex::lock()` / `try_lock()`**、**零堆内存分配**、**零实时线程 Opus PLC 解码**；
    /// - 直接在 `[f32; 512]` 栈数组上循环从 `playback_ring` 无锁弹出交错样本并拆分至 `out_left` / `out_right`；
    /// - 不足帧与本地静音态均自动填 `0.0` 确保输出缓冲区 100% 初始化，返回实际从无锁环弹出的有效帧数（`0..=target_frames`）。
    pub fn pull_playback_f32_planar(&self, out_left: &mut [f32], out_right: &mut [f32]) -> usize {
        let target_frames = out_left.len().min(out_right.len());
        if target_frames == 0 {
            return 0;
        }
        let muted = self.is_local_muted();
        let mut stack_interleaved = [0.0_f32; REALTIME_PULL_STACK_SAMPLES];
        let max_batch_frames = REALTIME_PULL_STACK_SAMPLES / 2;
        let mut popped_frames_total = 0usize;

        while popped_frames_total < target_frames {
            let batch_frames = (target_frames - popped_frames_total).min(max_batch_frames);
            let got_samples = self
                .playback_ring
                .pop_slice(&mut stack_interleaved[..batch_frames * 2]);
            let got_frames = got_samples / 2;
            if got_frames == 0 {
                break;
            }
            if !muted {
                for i in 0..got_frames {
                    let raw_l = stack_interleaved[i * 2];
                    let raw_r = stack_interleaved[i * 2 + 1];
                    out_left[popped_frames_total + i] = sanitize_unit_f32(raw_l);
                    out_right[popped_frames_total + i] = sanitize_unit_f32(raw_r);
                }
            }
            popped_frames_total += got_frames;
            if got_frames < batch_frames {
                break;
            }
        }

        if muted {
            out_left[..target_frames].fill(0.0);
            out_right[..target_frames].fill(0.0);
        } else if popped_frames_total < target_frames {
            out_left[popped_frames_total..target_frames].fill(0.0);
            out_right[popped_frames_total..target_frames].fill(0.0);
        }
        popped_frames_total
    }

    /// 供 Android 低延迟 `AudioTrack` 线程批量拉取 48kHz 双声道交错 `i16` 样本（栈分块零堆分配）。
    /// 返回实际填充的每声道帧数（始终等于请求的 `frames_per_channel`，不足部分以平滑静音或 PLC 补齐）。
    pub fn pull_playback_pcm16(&self, out_interleaved: &mut [i16]) -> usize {
        let frames = out_interleaved.len() / 2;
        if frames == 0 {
            return 0;
        }
        let needed_samples = frames * 2;
        let muted = self.is_local_muted();

        // 若无锁环余量不足一帧且未静音，尝试非阻塞推进双声道或单声道抖动缓冲做一次尾帧/PLC 补充。
        if !muted
            && self.playback_ring.available_read() < needed_samples
            && let Ok(mut guard) = self.playback.try_lock()
            && let Some(pipe) = guard.as_mut()
        {
            let deficit_frames = (needed_samples - self.playback_ring.available_read()).div_ceil(2);
            if deficit_frames > 0 {
                if pipe.active_channels == 1 {
                    pipe.pop_scratch.resize(deficit_frames, 0.0);
                    if pipe
                        .jitter_mono
                        .pop_samples(&mut pipe.pop_scratch, &mut pipe.decoder_mono)
                        .is_ok()
                    {
                        pipe.upmix_scratch.clear();
                        pipe.upmix_scratch.reserve(deficit_frames * 2);
                        for &mono in &pipe.pop_scratch {
                            pipe.upmix_scratch.push(mono);
                            pipe.upmix_scratch.push(mono);
                        }
                        self.playback_ring.push_slice(&pipe.upmix_scratch);
                    }
                } else if pipe.active_channels == 2 {
                    pipe.pop_scratch.resize(deficit_frames * 2, 0.0);
                    if pipe
                        .jitter_stereo
                        .pop_samples(&mut pipe.pop_scratch, &mut pipe.decoder_stereo)
                        .is_ok()
                    {
                        self.playback_ring.push_slice(&pipe.pop_scratch);
                    }
                }
            }
        }

        let mut stack_f32 = [0.0_f32; REALTIME_PULL_STACK_SAMPLES];
        let mut written_samples = 0usize;
        while written_samples < needed_samples {
            let chunk = (needed_samples - written_samples).min(REALTIME_PULL_STACK_SAMPLES);
            let got = self.playback_ring.pop_slice(&mut stack_f32[..chunk]);
            if got == 0 {
                break;
            }
            if !muted {
                for (dst, &sample) in out_interleaved[written_samples..written_samples + got]
                    .iter_mut()
                    .zip(stack_f32[..got].iter())
                {
                    *dst = (sanitize_unit_f32(sample) * 32_767.0).round() as i16;
                }
            }
            written_samples += got;
            if got < chunk {
                break;
            }
        }

        if muted {
            out_interleaved[..needed_samples].fill(0);
        } else if written_samples < needed_samples {
            out_interleaved[written_samples..needed_samples].fill(0);
        }
        frames
    }

    /// 推入 Android `AudioRecord` 采集的 48kHz 单声道 `i16` 麦克风样本，每攒满 480 样本（10ms）编码一包 `MicAudio`。
    pub fn push_mic_pcm16(&self, mono_samples: &[i16]) -> bool {
        if !self.is_mic_enabled() || mono_samples.is_empty() {
            return false;
        }
        let mut produced = false;
        {
            let mut guard = self.mic.lock().unwrap_or_else(|p| p.into_inner());
            let Some(pipe) = guard.as_mut() else {
                return false;
            };
            pipe.pcm_accum.extend(
                mono_samples
                    .iter()
                    .map(|&s| (f32::from(s) / 32_768.0).clamp(-1.0, 1.0)),
            );

            while pipe.pcm_accum.len() >= OPUS_FRAME_SAMPLES_PER_CHANNEL {
                let ok = pipe
                    .encoder
                    .encode_10ms_frame(
                        &pipe.pcm_accum[..OPUS_FRAME_SAMPLES_PER_CHANNEL],
                        &mut pipe.encoded_scratch,
                    )
                    .is_ok();
                pipe.pcm_accum.drain(..OPUS_FRAME_SAMPLES_PER_CHANNEL);
                if ok && !pipe.encoded_scratch.is_empty() {
                    let pkt = DatagramPacket::MicAudio {
                        seq: pipe.seq,
                        timestamp_us: now_micros(),
                        channels: 1,
                        frame_ms: OPUS_AUDIO_FRAME_MS,
                        payload: pipe.encoded_scratch.clone(),
                    };
                    pipe.seq = pipe.seq.wrapping_add(1);
                    let mut q = self
                        .outbound_mic_queue
                        .lock()
                        .unwrap_or_else(|p| p.into_inner());
                    if q.len() >= MAX_OUTBOUND_MIC_PACKETS {
                        q.pop_front();
                    }
                    q.push_back(pkt);
                    produced = true;
                }
            }
        }
        if produced {
            self.outbound_mic_notify.notify_one();
        }
        produced
    }

    /// 弹出下一包已编码待发送的麦克风 `DatagramPacket::MicAudio`（供发送泵与确定性测试共用）。
    pub fn pop_outbound_mic_datagram(&self) -> Option<DatagramPacket> {
        self.outbound_mic_queue
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .pop_front()
    }

    /// 返回麦克风上行队列唤醒通知器。
    pub fn mic_outbound_notify(&self) -> &Notify {
        &self.outbound_mic_notify
    }
}

fn sanitize_unit_f32(sample: f32) -> f32 {
    if sample.is_finite() {
        sample.clamp(-1.0, 1.0)
    } else {
        0.0
    }
}

fn now_micros() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_micros().min(u128::from(u64::MAX)) as u64)
        .unwrap_or(0)
}
