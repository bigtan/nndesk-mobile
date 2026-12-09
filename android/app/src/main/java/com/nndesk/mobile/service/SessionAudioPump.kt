// @author kongweiguang
package com.nndesk.mobile.service

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 面向远控会话的低延迟 PCM16 双工音频泵（48kHz 双声道播放 + 48kHz 单声道 10ms 麦克风上行）。
 *
 * 设计原因：通过预分配固定长度 `ShortArray` 循环对接 Rust JNI 零分配缓冲，
 * 避免每 10ms 产生 GC 抖动，并在启用麦克风时优先挂载硬件级回声消除（`AcousticEchoCanceler`）。
 *
 * 并发契约（根治切会话永久静音与快速开关麦克风争抢崩溃）：
 * 1. 每条硬件线程都持有自己的 [Worker]（含独立 `running` 标志与绑定句柄），旧线程的退出绝不会误清新线程的运行标志；
 * 2. 句柄变更（重连换代/切会话）时先停旧线程并 **`join` 等待其释放 `AudioTrack`/`AudioRecord`**，再启动新硬件实例；
 * 3. 播放侧连续静音（内核无数据或全零帧）达到阈值后暂停 `AudioTrack` 进入低功耗轮询，不再每秒 100 次阻塞写全零 PCM。
 */
class SessionAudioPump(
    private val pullPlaybackPcm16: (sessionHandle: Long, outInterleaved: ShortArray, framesPerChannel: Int) -> Int,
    private val pushMicPcm16: (sessionHandle: Long, inMono: ShortArray, samples: Int) -> Boolean,
    private val hardware: AudioHardware = AndroidAudioHardware,
) {
    /** 单条音频硬件线程的句柄绑定与运行标志。 */
    private class Worker(val handle: Long) {
        val running = AtomicBoolean(true)
        var thread: Thread? = null
    }

    private val lock = Any()
    private var playback: Worker? = null
    private var mic: Worker? = null

    /** 当前播放线程绑定的会话句柄（无播放时为 `0`），供测试与诊断核对热更新是否生效。 */
    val playbackHandle: Long get() = synchronized(lock) { playback?.takeIf { it.running.get() }?.handle ?: 0L }

    /** 当前麦克风线程绑定的会话句柄（未采集时为 `0`）。 */
    val micHandle: Long get() = synchronized(lock) { mic?.takeIf { it.running.get() }?.handle ?: 0L }

    /**
     * 按会话句柄与静音状态启停 48kHz 双声道低延迟音频播放线程。
     *
     * 约束：同句柄重复调用幂等；句柄变化时安全重启到新句柄（先 join 旧线程释放 `AudioTrack`）。
     */
    fun setPlaybackActive(sessionHandle: Long, active: Boolean) = synchronized(lock) {
        val cur = playback
        if (!active || sessionHandle == 0L) {
            stopWorker(cur)
            playback = null
            return@synchronized
        }
        if (cur != null && cur.handle == sessionHandle && cur.running.get()) return@synchronized
        stopWorker(cur)
        playback = startWorker(sessionHandle, "nndesk-audio-play") { w -> runPlaybackLoop(w) }
    }

    /**
     * 按会话句柄与权限状态启停 48kHz 单声道 10ms（480 样本）麦克风采集上行线程。
     *
     * 约束：快速开关时必须等待旧 `AudioRecord` 真正 `release()` 后才创建新实例，避免硬件被占用而初始化失败/崩溃。
     */
    fun setMicCaptureActive(sessionHandle: Long, active: Boolean) = synchronized(lock) {
        val cur = mic
        if (!active || sessionHandle == 0L) {
            stopWorker(cur)
            mic = null
            return@synchronized
        }
        if (cur != null && cur.handle == sessionHandle && cur.running.get()) return@synchronized
        stopWorker(cur)
        mic = startWorker(sessionHandle, "nndesk-audio-mic") { w -> runMicLoop(w) }
    }

    /**
     * 会话断开或句柄回收前同步停止播放与麦克风线程，并等待其释放全部底层硬件资源。
     *
     * 约束：调用方随后可安全 `close()` Rust 句柄——返回时已无线程再通过 JNI 访问该句柄（有界等待防止 ANR）。
     */
    fun shutdown() = synchronized(lock) {
        stopWorker(playback)
        stopWorker(mic)
        playback = null
        mic = null
    }

    private fun startWorker(handle: Long, name: String, body: (Worker) -> Unit): Worker {
        val worker = Worker(handle)
        worker.thread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            try {
                body(worker)
            } finally {
                worker.running.set(false)
            }
        }, name).apply {
            isDaemon = true
            start()
        }
        return worker
    }

    /** 置停旧线程并有界 join，确保硬件实例已释放再允许新实例启动；在音频线程自身调用时跳过 join 防自锁。 */
    private fun stopWorker(worker: Worker?) {
        if (worker == null) return
        worker.running.set(false)
        val t = worker.thread ?: return
        if (t === Thread.currentThread()) return
        t.interrupt()
        runCatching { t.join(JOIN_TIMEOUT_MS) }
    }

    private fun runPlaybackLoop(worker: Worker) {
        val track = hardware.openTrack(SAMPLE_RATE_HZ, FRAMES_PER_10MS) ?: return
        val stereoBuffer = ShortArray(FRAMES_PER_10MS * 2)
        val gate = PlaybackSilenceGate()
        try {
            track.play()
            while (worker.running.get() && !Thread.currentThread().isInterrupted) {
                val pulledFrames = runCatching {
                    pullPlaybackPcm16(worker.handle, stereoBuffer, FRAMES_PER_10MS)
                }.getOrDefault(0)
                val samples = (pulledFrames * 2).coerceIn(0, stereoBuffer.size)
                when (gate.onBlock(stereoBuffer, samples)) {
                    PlaybackSilenceGate.Decision.WRITE -> {
                        if (!track.isPlaying()) track.play()
                        track.write(stereoBuffer, samples)
                    }
                    PlaybackSilenceGate.Decision.SKIP -> Thread.sleep(SHORT_WAIT_MS)
                    PlaybackSilenceGate.Decision.IDLE -> {
                        if (track.isPlaying()) track.pauseAndFlush()
                        Thread.sleep(IDLE_POLL_MS)
                    }
                }
            }
        } catch (_: InterruptedException) {
            // 正常退出音频播放循环
        } finally {
            track.release()
        }
    }

    private fun runMicLoop(worker: Worker) {
        val record = hardware.openRecord(SAMPLE_RATE_HZ, FRAMES_PER_10MS) ?: return
        val monoBuffer = ShortArray(FRAMES_PER_10MS)
        try {
            record.start()
            while (worker.running.get() && !Thread.currentThread().isInterrupted) {
                val readSamples = record.read(monoBuffer, FRAMES_PER_10MS)
                if (readSamples == FRAMES_PER_10MS) {
                    runCatching { pushMicPcm16(worker.handle, monoBuffer, readSamples) }
                } else if (readSamples < 0) {
                    break
                }
            }
        } catch (_: InterruptedException) {
            // 正常停止麦克风采集
        } finally {
            record.release()
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ: Int = 48_000
        const val FRAMES_PER_10MS: Int = 480
        private const val SHORT_WAIT_MS: Long = 5L
        private const val IDLE_POLL_MS: Long = 10L
        private const val JOIN_TIMEOUT_MS: Long = 500L
    }
}

/**
 * 播放侧静音门：连续静音块（无数据或全零 PCM）超过阈值即判定进入低功耗空闲。
 *
 * 设计原因：内核在远端无声时可能持续返回全零帧，若照常 `WRITE_BLOCKING` 会让音频线程每秒 100 次阻塞写零、
 * 持续占用 AudioFlinger 混音通路耗电；短暂静音（< 阈值，如字间停顿）仍照常写入以免爆音与重新缓冲。
 */
class PlaybackSilenceGate(private val idleAfterBlocks: Int = IDLE_AFTER_SILENT_BLOCKS) {
    /** 单个 10ms 块的处理决策。 */
    enum class Decision { WRITE, SKIP, IDLE }

    private var silentBlocks: Int = 0

    /** 根据本块样本给出写入/短等/低功耗空闲决策。 */
    fun onBlock(buffer: ShortArray, samples: Int): Decision {
        if (samples <= 0) {
            silentBlocks++
            return if (silentBlocks >= idleAfterBlocks) Decision.IDLE else Decision.SKIP
        }
        var allZero = true
        for (i in 0 until samples) {
            if (buffer[i].toInt() != 0) {
                allZero = false
                break
            }
        }
        if (!allZero) {
            silentBlocks = 0
            return Decision.WRITE
        }
        silentBlocks++
        return if (silentBlocks >= idleAfterBlocks) Decision.IDLE else Decision.WRITE
    }

    companion object {
        /** 连续 50 块（约 500ms）静音后进入低功耗空闲。 */
        const val IDLE_AFTER_SILENT_BLOCKS: Int = 50
    }
}

/** 音频硬件抽象：便于 JVM 单测注入假硬件验证线程交接，生产走 [AndroidAudioHardware]。 */
interface AudioHardware {
    /** 打开低延迟立体声播放轨，失败返回 `null`。 */
    fun openTrack(sampleRate: Int, framesPer10ms: Int): PlaybackSink?

    /** 打开 10ms 单声道录音源（自动挂回声消除），失败返回 `null`。 */
    fun openRecord(sampleRate: Int, framesPer10ms: Int): CaptureSource?
}

/** 播放轨最小操作集。 */
interface PlaybackSink {
    fun play()
    fun isPlaying(): Boolean
    fun write(buffer: ShortArray, samples: Int)
    fun pauseAndFlush()
    fun release()
}

/** 录音源最小操作集。 */
interface CaptureSource {
    fun start()
    fun read(buffer: ShortArray, samples: Int): Int
    fun release()
}

/** 基于 `AudioTrack` / `AudioRecord` 的生产硬件实现。 */
object AndroidAudioHardware : AudioHardware {
    override fun openTrack(sampleRate: Int, framesPer10ms: Int): PlaybackSink? {
        val minBufBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(framesPer10ms * 2 * 2 * 2)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(minBufBytes)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return null
        return object : PlaybackSink {
            override fun play() { runCatching { track.play() } }
            override fun isPlaying(): Boolean = track.playState == AudioTrack.PLAYSTATE_PLAYING
            override fun write(buffer: ShortArray, samples: Int) {
                track.write(buffer, 0, samples, AudioTrack.WRITE_BLOCKING)
            }
            override fun pauseAndFlush() {
                runCatching { track.pause() }
                runCatching { track.flush() }
            }
            override fun release() {
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun openRecord(sampleRate: Int, framesPer10ms: Int): CaptureSource? {
        val minBufBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(framesPer10ms * 2 * 4)
        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufBytes,
            )
        }.getOrNull()
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record?.release() }
            return null
        }
        val aec = runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            } else {
                null
            }
        }.getOrNull()
        return object : CaptureSource {
            override fun start() = record.startRecording()
            override fun read(buffer: ShortArray, samples: Int): Int = record.read(buffer, 0, samples)
            override fun release() {
                runCatching { aec?.release() }
                runCatching { record.stop() }
                runCatching { record.release() }
            }
        }
    }
}
