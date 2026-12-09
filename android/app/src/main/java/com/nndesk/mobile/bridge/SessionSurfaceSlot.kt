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
        old
    }

    /** 缓存并立即尝试绑定硬件解码 `Surface`，成功触发挂载时返回 `true` 以便上层补发 IDR 请求。 */
    fun attach(surface: Surface, width: Int, height: Int): Boolean {
        if (!surface.isValid) return false
        val handle = synchronized(lock) {
            pendingSurface = surface
            pendingWidth = width
            pendingHeight = height
            session?.nativeHandle()
        }
        if (handle != null && handle != 0L) {
            attachVideoSurfaceFn(handle, surface, width, height)
            return true
        }
        return false
    }

    /** 握手完成后若已有缓存 `Surface` 立即挂载硬解，成功返回 `true`。 */
    fun bindPendingIfPresent(handle: Long): Boolean {
        val (surf, w, h) = synchronized(lock) { Triple(pendingSurface, pendingWidth, pendingHeight) }
        if (surf != null && surf.isValid && handle != 0L) {
            attachVideoSurfaceFn(handle, surf, w, h)
            return true
        }
        return false
    }

    /** 同步解绑底层硬解 `Surface` 并清空缓存。 */
    fun detach() {
        val cur = synchronized(lock) {
            pendingSurface = null
            pendingWidth = 0
            pendingHeight = 0
            session
        }
        if (cur != null) {
            val handle = runCatching { cur.nativeHandle() }.getOrDefault(0L)
            if (handle != 0L) detachVideoSurfaceFn(handle)
            runCatching { cur.detachSurface() }
        }
    }
}
