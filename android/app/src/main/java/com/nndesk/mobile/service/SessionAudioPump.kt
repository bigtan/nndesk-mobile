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
 */
class SessionAudioPump(
    private val pullPlaybackPcm16: (sessionHandle: Long, outInterleaved: ShortArray, framesPerChannel: Int) -> Int,
    private val pushMicPcm16: (sessionHandle: Long, inMono: ShortArray, samples: Int) -> Boolean,
) {
    private val playbackRunning = AtomicBoolean(false)
    private val micRunning = AtomicBoolean(false)
    private var playbackThread: Thread? = null
    private var micThread: Thread? = null

    /**
     * 按会话句柄与静音状态启停 48kHz 双声道低延迟音频播放线程。
     */
    fun setPlaybackActive(sessionHandle: Long, active: Boolean) {
        if (!active || sessionHandle == 0L) {
            stopPlayback()
            return
        }
        if (!playbackRunning.compareAndSet(false, true)) return

        playbackThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runPlaybackLoop(sessionHandle)
        }, "nndesk-audio-play").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 按会话句柄与权限状态启停 48kHz 单声道 10ms（480 样本）麦克风采集上行线程。
     */
    fun setMicCaptureActive(sessionHandle: Long, active: Boolean) {
        if (!active || sessionHandle == 0L) {
            stopMicCapture()
            return
        }
        if (!micRunning.compareAndSet(false, true)) return

        micThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runMicLoop(sessionHandle)
        }, "nndesk-audio-mic").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 会话断开时同步停止播放与麦克风线程并释放全部底层硬件资源。
     */
    fun shutdown() {
        stopPlayback()
        stopMicCapture()
    }

    private fun stopPlayback() {
        playbackRunning.set(false)
        playbackThread?.interrupt()
        playbackThread = null
    }

    private fun stopMicCapture() {
        micRunning.set(false)
        micThread?.interrupt()
        micThread = null
    }

    private fun runPlaybackLoop(sessionHandle: Long) {
        val minBufBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(FRAMES_PER_10MS * 2 * 2 * 2)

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
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(minBufBytes)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: run {
            playbackRunning.set(false)
            return
        }

        val stereoBuffer = ShortArray(FRAMES_PER_10MS * 2)
        try {
            track.play()
            while (playbackRunning.get() && !Thread.currentThread().isInterrupted) {
                val pulledFrames = runCatching {
                    pullPlaybackPcm16(sessionHandle, stereoBuffer, FRAMES_PER_10MS)
                }.getOrDefault(0)

                if (pulledFrames > 0) {
                    track.write(stereoBuffer, 0, pulledFrames * 2, AudioTrack.WRITE_BLOCKING)
                } else {
                    Thread.sleep(5L)
                }
            }
        } catch (_: InterruptedException) {
            // 正常退出音频播放循环
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runMicLoop(sessionHandle: Long) {
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(FRAMES_PER_10MS * 2 * 4)

        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufBytes,
            )
        }.getOrNull()

        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record?.release() }
            micRunning.set(false)
            return
        }

        val aec = runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            } else {
                null
            }
        }.getOrNull()

        val monoBuffer = ShortArray(FRAMES_PER_10MS)
        try {
            record.startRecording()
            while (micRunning.get() && !Thread.currentThread().isInterrupted) {
                val readSamples = record.read(monoBuffer, 0, FRAMES_PER_10MS)
                if (readSamples == FRAMES_PER_10MS) {
                    runCatching { pushMicPcm16(sessionHandle, monoBuffer, readSamples) }
                } else if (readSamples < 0) {
                    break
                }
            }
        } catch (_: InterruptedException) {
            // 正常停止麦克风采集
        } finally {
            runCatching { aec?.release() }
            runCatching { record.stop() }
            runCatching { record.release() }
        }
    }

    companion object {
        private const val SAMPLE_RATE_HZ = 48_000
        private const val FRAMES_PER_10MS = 480
    }
}
