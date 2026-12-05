// @author kongweiguang
package com.nndesk.mobile.bridge

import android.view.Surface
import com.nndesk.mobile.bridge.RustCoreMappers.mergeIntoCursor
import com.nndesk.mobile.bridge.RustCoreMappers.mergeIntoUiState
import com.nndesk.mobile.bridge.RustCoreMappers.readableError
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreApp
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreButton
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreMode
import com.nndesk.mobile.bridge.RustCoreMappers.toCorePower
import com.nndesk.mobile.bridge.RustCoreMappers.toCorePreset
import com.nndesk.mobile.core.MobileConnectRequest
import com.nndesk.mobile.core.MobileCoreRuntime
import com.nndesk.mobile.core.MobileCursorSnapshot
import com.nndesk.mobile.core.MobileRemoteSession
import com.nndesk.mobile.core.MobileSessionListener
import com.nndesk.mobile.core.MobileSessionSnapshot
import com.nndesk.mobile.core.NnDeskNativeBridge
import com.nndesk.mobile.service.ClipboardBridge
import com.nndesk.mobile.service.SessionAudioPump
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 直连 Rust `MobileRemoteSession` + JNI `NnDeskNativeBridge` 的生产级远程桌面会话控制器。
 *
 * 关键保证：
 * 1. 支持 `SurfaceView` 先于 QUIC 握手就绪时缓存 `Surface`，握手完成后 0ms 自动挂载硬解；
 * 2. `detachSurface()` 在调用线程同步立即调用 `nativeDetachVideoSurface` 释放 `AMediaCodec` 与 `ANativeWindow`；
 * 3. 连接建立后自动联动低延迟双声道 `AudioTrack` 与麦克风 `AudioRecord` PCM16 零分配泵；
 * 4. 退出或取消连接时幂等释放远端修饰键、拔除自适应虚拟屏并通知前台服务下线。
 */
internal class RustSessionControllerAdapter(
    private val runtime: MobileCoreRuntime,
    private val connectRequest: MobileConnectRequest,
    initialDisplayName: String,
    initialDeviceId: String?,
    defaultLandscape: Boolean,
    initialLaunchApp: RemoteAppItemUi? = null,
    private val clipboardBridge: ClipboardBridge,
    private val onForegroundStateChanged: (active: Boolean, peerName: String?, micActive: Boolean) -> Unit,
    private val onSessionClosed: (RustSessionControllerAdapter) -> Unit,
) : RemoteSessionController, MobileSessionListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val surfaceLock = Any()
    private val closed = AtomicBoolean(false)
    private val pendingInitialLaunchApp = AtomicReference(initialLaunchApp)

    private var pendingSurface: Surface? = null
    private var pendingSurfaceWidth: Int = 0
    private var pendingSurfaceHeight: Int = 0

    @Volatile
    private var rustSession: MobileRemoteSession? = null

    private var connectJob: Job? = null
    private var timerJob: Job? = null

    private val audioPump = SessionAudioPump(
        pullPlaybackPcm16 = NnDeskNativeBridge::nativePullPlaybackPcm16,
        pushMicPcm16 = NnDeskNativeBridge::nativePushMicPcm16,
    )

    private val _state = MutableStateFlow(
        RemoteSessionUiState(
            deviceId = initialDeviceId,
            endpointId = connectRequest.ticketOrEndpoint,
            peerName = initialDisplayName,
            phase = SessionLifecyclePhase.RESOLVING_PEER,
            interactionMode = with(RustCoreMappers) { connectRequest.initialInteractionMode.toUiMode() },
            qualityTier = with(RustCoreMappers) { connectRequest.qualityPreset.toUiTier() },
            targetFps = connectRequest.targetFps,
            localAudioMuted = !connectRequest.audio_enabledCompat(),
            landscapeLocked = defaultLandscape,
        ),
    )
    override val state: StateFlow<RemoteSessionUiState> = _state.asStateFlow()

    init {
        startConnection(connectRequest)
    }

    /** 返回当前活跃 Rust 会话底层整数句柄（供会话内打开终端/文件传输直接零握手复用连接）。 */
    fun activeNativeHandleOrNull(): Long? = rustSession?.nativeHandle()

    /** 在当前已连接远控会话内直接拉起指定远端桌面应用。 */
    fun launchRemoteApp(app: RemoteAppItemUi) {
        val current = rustSession
        if (current != null) {
            scope.launch {
                runCatching { current.launchRemoteApp(app.toCoreApp()) }
                    .onSuccess {
                        _state.update { it.copy(bannerMessage = "正在远端启动「${app.name}」") }
                    }
                    .onFailure { err ->
                        _state.update { it.copy(bannerMessage = "启动应用失败：${readableError(err)}") }
                    }
            }
        } else {
            pendingInitialLaunchApp.set(app)
        }
    }

    private fun startConnection(request: MobileConnectRequest) {
        connectJob?.cancel()
        _state.update {
            it.copy(
                phase = SessionLifecyclePhase.CONNECTING_TRANSPORT,
                errorMessage = null,
            )
        }
        connectJob = scope.launch {
            runCatching {
                runtime.connectSession(request, this@RustSessionControllerAdapter)
            }.onSuccess { session ->
                if (closed.get()) {
                    runCatching { session.disconnect("cancelled_during_handshake") }
                    runCatching { session.close() }
                    return@onSuccess
                }
                rustSession = session
                val snap = session.snapshot()
                _state.update { snap.mergeIntoUiState(it) }
                bindPendingSurfaceIfPresent(session.nativeHandle())
                syncAudioAndForegroundService(session.nativeHandle())
                pendingInitialLaunchApp.getAndSet(null)?.let { appToLaunch ->
                    runCatching { session.launchRemoteApp(appToLaunch.toCoreApp()) }
                        .onSuccess {
                            _state.update { it.copy(bannerMessage = "已为您拉起「${appToLaunch.name}」") }
                        }
                        .onFailure { err ->
                            _state.update { it.copy(bannerMessage = "启动应用失败：${readableError(err)}") }
                        }
                }
                startElapsedTimer()
            }.onFailure { err ->
                if (!closed.get()) {
                    _state.update {
                        it.copy(
                            phase = SessionLifecyclePhase.FAILED,
                            errorMessage = readableError(err),
                        )
                    }
                    onForegroundStateChanged(false, null, false)
                }
            }
        }
    }

    override fun attachSurface(surface: Surface, width: Int, height: Int) {
        if (!surface.isValid || closed.get()) return
        val handle = synchronized(surfaceLock) {
            pendingSurface = surface
            pendingSurfaceWidth = width
            pendingSurfaceHeight = height
            rustSession?.nativeHandle()
        }
        if (handle != null && handle != 0L) {
            NnDeskNativeBridge.nativeAttachVideoSurface(handle, surface, width, height)
            requestIdr()
        }
    }

    override fun detachSurface() {
        val session = synchronized(surfaceLock) {
            pendingSurface = null
            pendingSurfaceWidth = 0
            pendingSurfaceHeight = 0
            rustSession
        }
        if (session != null) {
            val handle = runCatching { session.nativeHandle() }.getOrDefault(0L)
            if (handle != 0L) {
                NnDeskNativeBridge.nativeDetachVideoSurface(handle)
            }
            runCatching { session.detachSurface() }
        }
    }

    override fun sendMouseMove(displayId: Int, xNorm: Int, yNorm: Int) {
        val ux = (xNorm.coerceIn(0, 65535) / 65535f).coerceIn(0f, 1f)
        val uy = (yNorm.coerceIn(0, 65535) / 65535f).coerceIn(0f, 1f)
        _state.update { it.copy(cursor = it.cursor.copy(xUnit = ux, yUnit = uy)) }
        rustSession?.sendMouseMoveNorm(displayId, xNorm, yNorm)
    }

    override fun sendMouseMoveUnit(displayId: Int, xUnit: Float, yUnit: Float) {
        val ux = xUnit.coerceIn(0f, 1f)
        val uy = yUnit.coerceIn(0f, 1f)
        _state.update { it.copy(cursor = it.cursor.copy(xUnit = ux, yUnit = uy)) }
        rustSession?.sendMouseMoveUnit(displayId, ux, uy)
    }

    override fun sendMouseRelative(dx: Int, dy: Int) {
        _state.update { cur ->
            val w = cur.videoWidth.coerceAtLeast(1)
            val h = cur.videoHeight.coerceAtLeast(1)
            val nx = (cur.cursor.xUnit + dx.toFloat() / w.toFloat()).coerceIn(0f, 1f)
            val ny = (cur.cursor.yUnit + dy.toFloat() / h.toFloat()).coerceIn(0f, 1f)
            cur.copy(cursor = cur.cursor.copy(xUnit = nx, yUnit = ny))
        }
        rustSession?.sendMouseRelative(dx, dy)
    }

    override fun sendMouseButton(
        button: RemoteMouseButton,
        pressed: Boolean,
        displayId: Int,
        xNorm: Int?,
        yNorm: Int?,
    ) {
        val ux = xNorm?.let { (it.coerceIn(0, 65535) / 65535f).coerceIn(0f, 1f) }
        val uy = yNorm?.let { (it.coerceIn(0, 65535) / 65535f).coerceIn(0f, 1f) }
        sendMouseButtonUnit(button, pressed, displayId, ux, uy)
    }

    override fun sendMouseButtonUnit(
        button: RemoteMouseButton,
        pressed: Boolean,
        displayId: Int,
        xUnit: Float?,
        yUnit: Float?,
    ) {
        if (xUnit != null && yUnit != null) {
            _state.update {
                it.copy(cursor = it.cursor.copy(xUnit = xUnit.coerceIn(0f, 1f), yUnit = yUnit.coerceIn(0f, 1f)))
            }
        }
        rustSession?.sendMouseButton(button.toCoreButton(), pressed, displayId, xUnit, yUnit)
    }

    override fun sendMouseWheel(deltaX: Int, deltaY: Int, highRes: Boolean) {
        rustSession?.sendMouseWheel(deltaX, deltaY, highRes)
    }

    override fun sendKeyHid(hidUsage: Int, pressed: Boolean, modifiersMask: Int) {
        rustSession?.sendHidKey(hidUsage, pressed, modifiersMask)
    }

    override fun sendKeyCombo(hidUsages: List<Int>) {
        rustSession?.sendKeyCombo(hidUsages)
    }

    override fun sendText(text: String) {
        rustSession?.sendText(text)
    }

    override fun releaseAllModifiers() {
        rustSession?.releaseAllModifiers()
    }

    override fun setInteractionMode(mode: SessionInteractionMode) {
        _state.update { it.copy(interactionMode = mode) }
        rustSession?.setControlInteractionMode(mode.toCoreMode())
    }

    override fun switchDisplay(displayId: Int) = launchControl { it.switchDisplay(displayId) }

    override fun attachVirtualDisplay(width: Int, height: Int, refreshHz: Int) =
        launchControl { it.createVirtualDisplay(width, height, refreshHz) }

    override fun detachVirtualDisplay(displayId: Int) =
        launchControl { it.removeVirtualDisplay(displayId) }

    override fun setPhoneAspectVirtualDisplay(
        enabled: Boolean,
        widthPx: Int,
        heightPx: Int,
        refreshHz: Int,
    ) = launchControl { it.setAdaptiveMobileDisplay(enabled, widthPx, heightPx, refreshHz) }

    override fun setDisplayDpiScale(displayId: Int, scalePercent: Int) =
        launchControl { it.setDisplayDpiScale(displayId, scalePercent) }

    override fun setStreamQuality(tier: StreamQualityTier, targetFps: Int) =
        launchControl { it.setStreamQuality(tier.toCorePreset(), targetFps) }

    override fun setForceRelay(enabled: Boolean) =
        launchControl { it.setForceRelay(enabled) }

    override fun setLocalAudioMuted(muted: Boolean) {
        _state.update { it.copy(localAudioMuted = muted) }
        launchControl { session ->
            session.setLocalAudioMuted(muted)
            syncAudioAndForegroundService(session.nativeHandle())
        }
    }

    override fun setMicPassthrough(enabled: Boolean) {
        _state.update { it.copy(micPassthroughEnabled = enabled) }
        launchControl { session ->
            session.setMicPassthrough(enabled)
            syncAudioAndForegroundService(session.nativeHandle())
        }
    }

    override fun setHostMuted(muted: Boolean) = launchControl { it.setHostAudioMuted(muted) }

    override fun setPrivacyScreen(enabled: Boolean) = launchControl { it.setPrivacyCurtain(enabled) }

    override fun setLockOnDisconnect(enabled: Boolean) =
        launchControl { it.setAutoLockOnDisconnect(enabled) }

    override fun setLandscapeLocked(landscape: Boolean) {
        _state.update { it.copy(landscapeLocked = landscape) }
    }

    override fun sendCtrlAltDel() =
        sendPowerCommand(RemotePowerCommand.SEND_CTRL_ALT_DEL)

    override fun sendPowerCommand(command: RemotePowerCommand) =
        launchControl { it.sendPowerAction(command.toCorePower()) }

    override fun syncClipboardToRemote(textOverride: String?) {
        val text = textOverride ?: clipboardBridge.readPrimaryText()
        if (text.isNullOrEmpty()) {
            _state.update { it.copy(bannerMessage = "手机剪贴板当前没有可发送的文本") }
            return
        }
        launchControl { session ->
            session.sendClipboardText(text)
            _state.update { it.copy(bannerMessage = "已同步剪贴板至远端电脑") }
        }
    }

    override fun requestIdr() = launchControl { it.requestIdr() }

    override fun dismissBanner() {
        _state.update { it.copy(bannerMessage = null, errorMessage = null) }
    }

    override fun reconnect() {
        releaseAllModifiers()
        val existing = rustSession
        if (existing != null) {
            scope.launch {
                runCatching { existing.reconnect() }
                    .onSuccess { snap -> _state.update { snap.mergeIntoUiState(it) } }
                    .onFailure { err -> _state.update { it.copy(errorMessage = readableError(err)) } }
            }
        } else if (!closed.get()) {
            startConnection(connectRequest)
        }
    }

    override fun disconnect() {
        if (!closed.compareAndSet(false, true)) return
        connectJob?.cancel()
        timerJob?.cancel()
        audioPump.shutdown()
        detachSurface()
        val session = rustSession
        rustSession = null
        _state.update { it.copy(phase = SessionLifecyclePhase.CLOSED) }
        onForegroundStateChanged(false, null, false)
        onSessionClosed(this)

        CoroutineScope(Dispatchers.IO).launch {
            runCatching { session?.releaseAllModifiers() }
            runCatching { session?.disconnect("user_exit") }
            runCatching { session?.close() }
            scope.cancel()
        }
    }

    // ---- MobileSessionListener 回调 ----

    override fun onSessionSnapshotChanged(snapshot: MobileSessionSnapshot) {
        if (closed.get()) return
        _state.update { snapshot.mergeIntoUiState(it) }
        val handle = rustSession?.let { runCatching { it.nativeHandle() }.getOrDefault(0L) } ?: 0L
        syncAudioAndForegroundService(handle)
    }

    override fun onVideoSizeChanged(displayId: Int, width: Int, height: Int) {
        if (closed.get() || width <= 0 || height <= 0) return
        _state.update {
            it.copy(
                activeDisplayId = displayId,
                videoWidth = width,
                videoHeight = height,
                telemetry = it.telemetry.copy(width = width, height = height),
            )
        }
    }

    override fun onCursorUpdated(cursor: MobileCursorSnapshot) {
        if (closed.get()) return
        _state.update { it.copy(cursor = cursor.mergeIntoCursor(it.cursor)) }
    }

    override fun onRemoteClipboardText(text: String) {
        if (closed.get() || text.isEmpty()) return
        clipboardBridge.applyRemoteClipboardText(text)
    }

    override fun onSystemControlAck(action: String, accepted: Boolean, detail: String?) {
        if (closed.get()) return
        if (!accepted && !detail.isNullOrBlank()) {
            _state.update { it.copy(bannerMessage = detail) }
        }
    }

    override fun onSessionError(message: String) {
        if (closed.get() || message.isBlank()) return
        _state.update { it.copy(bannerMessage = message) }
    }

    private fun bindPendingSurfaceIfPresent(handle: Long) {
        val (surf, w, h) = synchronized(surfaceLock) {
            Triple(pendingSurface, pendingSurfaceWidth, pendingSurfaceHeight)
        }
        if (surf != null && surf.isValid && handle != 0L) {
            NnDeskNativeBridge.nativeAttachVideoSurface(handle, surf, w, h)
            requestIdr()
        }
    }

    private fun syncAudioAndForegroundService(handle: Long) {
        val cur = _state.value
        val isStreaming = cur.phase == SessionLifecyclePhase.STREAMING ||
            cur.phase == SessionLifecyclePhase.RECONNECTING
        audioPump.setPlaybackActive(handle, isStreaming && !cur.localAudioMuted)
        audioPump.setMicCaptureActive(handle, isStreaming && cur.micPassthroughEnabled)
        if (!closed.get()) {
            onForegroundStateChanged(isStreaming, cur.peerName, cur.micPassthroughEnabled)
        }
    }

    private fun startElapsedTimer() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive && !closed.get()) {
                delay(1_000L)
                if (_state.value.phase == SessionLifecyclePhase.STREAMING) {
                    _state.update { it.copy(connectedElapsedSecs = it.connectedElapsedSecs + 1L) }
                }
            }
        }
    }

    private fun launchControl(block: suspend (MobileRemoteSession) -> Unit) {
        val session = rustSession ?: return
        scope.launch {
            runCatching { block(session) }
                .onFailure { err ->
                    _state.update { it.copy(bannerMessage = readableError(err)) }
                }
        }
    }

    private fun MobileConnectRequest.audio_enabledCompat(): Boolean = audioEnabled
}
