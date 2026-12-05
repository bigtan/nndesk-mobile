// @author kongweiguang
package com.nndesk.mobile.core

import android.content.Context
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 极薄 JNI 零拷贝媒体与底层 Android 上下文桥接器（与 UniFFI 生成的同包控制面配合使用）。
 *
 * 设计原因与约束：
 * - 视频帧绝不经过 Kotlin/ByteArray：直接将原生 `Surface` 交由 Rust NDK `ANativeWindow` + `AMediaCodec` 零拷贝渲染；
 * - 音频采用预分配 `ShortArray` 区域拷贝读写 Rust 无锁环形缓冲，消除 10ms 实时线程 GC 抖动；
 * - 启动时一次性注入 `ApplicationContext` 初始化 `ndk_context`，根治 `iroh` (`netdev`) 在 Android 上枚举网卡异常。
 */
object NnDeskNativeBridge {
    private val initialized = AtomicBoolean(false)

    /**
     * 幂等加载 `libnndesk_mobile_core.so` 并初始化 Android NDK 全局上下文与 `rustls` 提供器。
     */
    fun ensureInitialized(appContext: Context) {
        if (initialized.compareAndSet(false, true)) {
            System.loadLibrary("nndesk_mobile_core")
            nativeInitAndroidRuntime(appContext.applicationContext ?: appContext)
        }
    }

    /**
     * 注册全局 `ApplicationContext` 至 Rust `ndk_context` 并初始化 `rustls` `ring` 提供器。
     */
    @JvmStatic
    external fun nativeInitAndroidRuntime(appContext: Context)

    /**
     * 在 `SurfaceHolder.Callback.surfaceCreated` / `surfaceChanged` 时绑定原生 `Surface` 启动零拷贝硬解。
     */
    @JvmStatic
    external fun nativeAttachVideoSurface(
        sessionHandle: Long,
        surface: Surface,
        widthPx: Int,
        heightPx: Int,
    )

    /**
     * 在 `SurfaceHolder.Callback.surfaceDestroyed` 时同步立即停机释放 `AMediaCodec` 与 `ANativeWindow`，杜绝退后台崩溃。
     */
    @JvmStatic
    external fun nativeDetachVideoSurface(sessionHandle: Long)

    /**
     * 从会话无锁音频缓冲拉取 48kHz 双声道交错 PCM16 播放帧（`outInterleavedPcm16.size >= framesPerChannel * 2`）。
     */
    @JvmStatic
    external fun nativePullPlaybackPcm16(
        sessionHandle: Long,
        outInterleavedPcm16: ShortArray,
        framesPerChannel: Int,
    ): Int

    /**
     * 向会话推入 48kHz 单声道麦克风采集 PCM16 样本，满 10ms（480 样本）自动编码发送 `MicAudio` Datagram。
     */
    @JvmStatic
    external fun nativePushMicPcm16(
        sessionHandle: Long,
        inMonoPcm16: ShortArray,
        samples: Int,
    ): Boolean
}
