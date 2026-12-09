// @author kongweiguang
package com.nndesk.mobile.bridge

import android.view.Surface
import com.nndesk.mobile.core.MobileRemoteSessionInterface

/**
 * 远程桌面 `Surface` 预挂载与活跃会话句柄同步锁槽位（从 [RustSessionControllerAdapter] 拆出以保持单文件精简）。
 *
 * 设计原因：支持 `SurfaceView` 在 QUIC 握手完成前先到达时缓存 `Surface`，握手完成后 0ms 自动挂载硬解；
 * `detachSurface` 与终态销毁共享同一把锁，保证不会对已释放的 `ANativeWindow` 或死句柄越界操作。
 */
internal class SessionSurfaceSlot(
    private val attachVideoSurfaceFn: (Long, Surface, Int, Int) -> Unit,
    private val detachVideoSurfaceFn: (Long) -> Unit,
) {
    private val lock = Any()
    private var pendingSurface: Surface? = null
    private var pendingWidth: Int = 0
    private var pendingHeight: Int = 0
    private var attachedHandle: Long = 0L
    private var attachedSurface: Surface? = null
    private var attachedWidth: Int = 0
    private var attachedHeight: Int = 0

    @Volatile
    var session: MobileRemoteSessionInterface? = null
        private set

    /** 安装新的活跃会话句柄。 */
    fun setSession(next: MobileRemoteSessionInterface) {
        synchronized(lock) { session = next }
    }

    /** 原子摘下并清空当前会话句柄，保留已缓存 `Surface` 以便重连后自动复挂。 */
    fun takeSession(): MobileRemoteSessionInterface? = synchronized(lock) {
        val old = session
        session = null
        attachedHandle = 0L
        attachedSurface = null
        attachedWidth = 0
        attachedHeight = 0
        old
    }

    /**
     * 缓存并串行绑定硬件解码 `Surface`：
     * - 全程在 `synchronized(lock)` 内完成 JNI `attach`/`detach` 串行化，根除 `Dispatchers.IO` 复挂与主线程 `surfaceDestroyed` 的 `ANativeWindow` 释放后使用竞态；
     * - 对相同 `(handle, surface, width, height)` 自动去重，避免 `surfaceCreated` + `surfaceChanged` 连续触发重复重建 `AMediaCodec` 与双倍 IDR 闪烁。
     */
    fun attach(surface: Surface, width: Int, height: Int): Boolean {
        if (!surface.isValid) return false
        return synchronized(lock) {
            pendingSurface = surface
            pendingWidth = width
            pendingHeight = height
            val handle = session?.nativeHandle() ?: 0L
            if (handle == 0L || !surface.isValid) return@synchronized false
            if (attachedHandle == handle &&
                attachedSurface === surface &&
                attachedWidth == width &&
                attachedHeight == height
            ) {
                return@synchronized false
            }
            attachVideoSurfaceFn(handle, surface, width, height)
            attachedHandle = handle
            attachedSurface = surface
            attachedWidth = width
            attachedHeight = height
            true
        }
    }

    /** 握手完成后若已有缓存 `Surface` 立即串行挂载硬解，成功返回 `true`。 */
    fun bindPendingIfPresent(handle: Long): Boolean {
        if (handle == 0L) return false
        return synchronized(lock) {
            val surf = pendingSurface
            if (surf == null || !surf.isValid) return@synchronized false
            if (attachedHandle == handle &&
                attachedSurface === surf &&
                attachedWidth == pendingWidth &&
                attachedHeight == pendingHeight
            ) {
                return@synchronized false
            }
            attachVideoSurfaceFn(handle, surf, pendingWidth, pendingHeight)
            attachedHandle = handle
            attachedSurface = surf
            attachedWidth = pendingWidth
            attachedHeight = pendingHeight
            true
        }
    }

    /** 同步解绑底层硬解 `Surface` 并清空缓存（与 `attach`/`bindPendingIfPresent` 共享互斥锁）。 */
    fun detach() {
        val cur = synchronized(lock) {
            pendingSurface = null
            pendingWidth = 0
            pendingHeight = 0
            val oldHandle = attachedHandle
            attachedHandle = 0L
            attachedSurface = null
            attachedWidth = 0
            attachedHeight = 0
            val currentSession = session
            val handle = oldHandle.takeIf { it != 0L }
                ?: runCatching { currentSession?.nativeHandle() ?: 0L }.getOrDefault(0L)
            if (handle != 0L) {
                detachVideoSurfaceFn(handle)
            }
            currentSession
        }
        if (cur != null) {
            runCatching { cur.detachSurface() }
        }
    }
}
