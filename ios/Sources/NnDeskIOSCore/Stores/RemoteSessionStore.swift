// @author kongweiguang

import Foundation
import Observation

/// 横屏沉浸式远程桌面会话核心状态容器（`@Observable @MainActor`）：
/// 统筹零延迟本地光标、视口缩放与键盘推屏避让、7 态手势仲裁、零双发 IME、粘滞键防卡死以及音视频硬件引擎生命周期。
@Observable
@MainActor
public final class RemoteSessionStore {
    public internal(set) var snapshot: SessionSnapshot = SessionSnapshot()
    public internal(set) var cursor: CursorSnapshot = CursorSnapshot()
    public internal(set) var localCursorNormalized: NormalizedPoint = NormalizedPoint(x: 0.5, y: 0.5)
    public internal(set) var viewport: SessionViewportState = SessionViewportState()

    public internal(set) var keyboardMode: SessionKeyboardMode = .hidden
    public internal(set) var pcKeyboardPage: PcKeyboardPage = .main
    public internal(set) var capsLockOn: Bool = false
    public internal(set) var stickyModifiers: StickyModifierSnapshot = StickyModifierSnapshot()
    public internal(set) var imeMarkedText: String?

    public internal(set) var virtualMouseVisible: Bool = false
    public internal(set) var virtualMouseDragLocked: Bool = false
    public var hudVisible: Bool = false
    public var activeDrawer: SessionToolDrawer = .none
    public var floatingBallOnRightEdge: Bool = true
    public var floatingBallVerticalRatio: Double = 0.42
    public internal(set) var floatingBallIdle: Bool = false
    public var maxScreenFps: Int32 = 120

    public let videoRenderer: any VideoRendererEngineProtocol
    public let audioEngine: any AudioSessionEngineProtocol

    var onToast: ((String, ToastStyle) -> Void)?
    var backend: (any MobileBackendProtocol)?
    var client: (any RemoteSessionClientProtocol)?
    var lastConnectRequest: SessionConnectRequest?

    var gestureMachine = PointerGestureMachine()
    var stickyMachine = StickyModifierMachine()
    var imeArbiter = ImeInputArbiter()

    public var activeSessionHandle: Int64? {
        client?.nativeHandle()
    }

    public init(
        backend: (any MobileBackendProtocol)?,
        videoRenderer: any VideoRendererEngineProtocol = NoopVideoRendererEngine(),
        audioEngine: any AudioSessionEngineProtocol = NoopAudioSessionEngine()
    ) {
        self.backend = backend
        self.videoRenderer = videoRenderer
        self.audioEngine = audioEngine
    }

    public func bindBackend(_ backend: any MobileBackendProtocol) {
        self.backend = backend
    }

    // MARK: - 会话建连、重连、前后台自愈与优雅退出

    public func connect(_ req: SessionConnectRequest) async -> Bool {
        guard let backend else {
            snapshot.phase = .failed
            snapshot.lastError = "核心引擎尚未就绪"
            return false
        }

        if client != nil {
            await disconnect(reason: "switch_session")
        }

        lastConnectRequest = req
        videoRenderer.reset()
        snapshot = SessionSnapshot(
            phase: .connecting,
            targetEndpoint: req.ticketOrEndpoint,
            remoteHostName: req.deviceName,
            interactionMode: req.initialInteractionMode,
            qualityPreset: req.qualityPreset,
            targetFps: req.targetFps,
            localAudioMuted: !req.audioEnabled
        )

        let rendererRef = videoRenderer
        let callbacks = RemoteSessionCallbacks(
            onSnapshotChanged: { [weak self] nextSnap in
                Task { @MainActor [weak self] in
                    self?.applyIncomingSnapshot(nextSnap)
                }
            },
            onVideoSizeChanged: { [weak self] _, w, h in
                Task { @MainActor [weak self] in
                    self?.updateVideoDimensions(width: w, height: h)
                }
            },
            onCursorUpdated: { [weak self] nextCursor in
                Task { @MainActor [weak self] in
                    self?.cursor = nextCursor
                }
            },
            onRemoteClipboardText: { _ in
                // 收到远端剪贴板同步通知时不静默轮询读取系统粘贴板，按需写入或交由控制中心协调。
            },
            onSystemControlAck: { [weak self] _, accepted, detail in
                guard !accepted, let detail else { return }
                Task { @MainActor [weak self] in
                    self?.onToast?(detail, .warning)
                }
            },
            onSessionError: { [weak self] message in
                Task { @MainActor [weak self] in
                    self?.snapshot.lastError = message
                    self?.onToast?(message, .warning)
                }
            },
            onEncodedVideoFrame: { frame in
                // 铁律：直接在后台线程非阻塞送入硬解器专属高优串行队列，零 MainActor 跳转延迟！
                rendererRef.enqueueEncodedFrame(frame)
            }
        )

        do {
            let connectedClient = try await backend.connectSession(request: req, callbacks: callbacks)
            self.client = connectedClient
            applyIncomingSnapshot(connectedClient.snapshot())
            connectedClient.attachVideoSink()
            audioEngine.startSessionAudio(
                sessionMediaHandle: connectedClient.sessionMediaHandle(),
                playbackMuted: !req.audioEnabled
            )
            return true
        } catch {
            let reason = LiveRustTypeMappers.describeError(error)
            snapshot.phase = .failed
            snapshot.lastError = reason
            return false
        }
    }

    public func reconnect() async {
        guard let client else {
            if let req = lastConnectRequest {
                let ok = await connect(req)
                if !ok {
                    onToast?("重连失败：\(snapshot.lastError ?? "建立远程连接失败")", .error)
                }
            }
            return
        }
        releaseAllModifiersAndLocks()
        do {
            let next = try await client.reconnect()
            applyIncomingSnapshot(next)
            client.attachVideoSink()
        } catch {
            onToast?("重连失败：\(LiveRustTypeMappers.describeError(error))", .error)
        }
    }

    public func disconnect(reason: String = "user_exit") async {
        releaseAllModifiersAndLocks()
        keyboardMode = .hidden
        activeDrawer = .none
        virtualMouseVisible = false

        let oldClient = client
        client = nil
        oldClient?.detachVideoSink()
        audioEngine.stopSessionAudio()
        videoRenderer.reset()

        if let oldClient {
            try? await oldClient.disconnect(reason: reason)
        }
        snapshot.phase = .closed
    }

    /// 退至后台或锁屏前同步执行（解决架构挑刺大坑 #1：`kVTInvalidSessionErr -12903` 永久黑屏）：
    /// 1) 清空全部粘滞键与拖拽左键锁；
    /// 2) 同步调 `detachVideoSink()` 令 Rust 停止向失效解码会话喂帧；
    /// 3) 清空挂起帧缓冲。
    public func handleWillResignActive() {
        releaseAllModifiersAndLocks()
        client?.detachVideoSink()
        videoRenderer.suspendForBackground()
    }

    /// 回到前台后执行自愈恢复：
    /// 检查 `AVSampleBufferVideoRenderer` 状态并按需 `flush(removingDisplayedImage: false)`，
    /// 随后重新 `attachVideoSink()` 触发免 350ms 节流的即时 `DecoderReset` IDR 关键帧！
    public func handleDidBecomeActive() {
        guard let client, snapshot.phase.isActiveOrConnecting else { return }
        let needsExplicitIdr = videoRenderer.prepareForForegroundResume()
        client.attachVideoSink()
        if needsExplicitIdr {
            Task { try? await client.requestIdr() }
        }
    }

    /// 最小化远控会话退回主控台：收起软键盘、释放修饰键并解绑视频渲染器，避免后台持续解码。
    public func suspendVideoForMinimize() {
        releaseAllModifiersAndLocks()
        setKeyboardMode(.hidden)
        activeDrawer = .none
        client?.detachVideoSink()
        videoRenderer.suspendForBackground()
    }

    /// 从主控台重返活跃远控会话：重新绑定 `videoSink` 并主动请求 IDR 关键帧，杜绝重返黑屏。
    public func resumeVideoAfterMinimize() {
        guard let client, snapshot.phase.isActiveOrConnecting else { return }
        _ = videoRenderer.prepareForForegroundResume()
        client.attachVideoSink()
        Task { try? await client.requestIdr() }
    }

    /// 构造复用当前活跃会话句柄的专业工具连接目标。
    public func currentToolTarget() -> ToolLaunchTarget? {
        guard let req = lastConnectRequest else { return nil }
        return ToolLaunchTarget(
            activeSessionHandle: client?.nativeHandle(),
            ticketOrEndpoint: snapshot.targetEndpoint.isEmpty ? req.ticketOrEndpoint : snapshot.targetEndpoint,
            deviceId: req.deviceId,
            deviceName: snapshot.remoteHostName.isEmpty ? req.deviceName : snapshot.remoteHostName,
            deviceOs: snapshot.remoteOs,
            directAddrs: req.directAddrs,
            relayUrl: req.relayUrl,
            authKind: req.authKind,
            credential: req.credential
        )
    }

    // MARK: - 视口几何、光标推屏避让与手势输入

    public func updateViewportGeometry(size: ViewportSize, bottomOccludedPts: Double) {
        var next = viewport
        next.containerSize = size
        next.bottomOccludedPts = max(bottomOccludedPts, 0.0)
        next = SessionViewportMath.clampPanBounds(state: next)
        next = SessionViewportMath.followCursorForKeyboardAvoidance(
            state: next,
            cursorNormalized: localCursorNormalized
        )
        viewport = next
    }

    public func handlePinchZoom(scaleDelta: Double, focalPoint: ViewportPoint) {
        var next = SessionViewportMath.applyPinch(
            state: viewport,
            scaleDelta: scaleDelta,
            focalPoint: focalPoint
        )
        next = SessionViewportMath.followCursorForKeyboardAvoidance(
            state: next,
            cursorNormalized: localCursorNormalized
        )
        viewport = next
    }

    public func handlePanOrTwoFingerScroll(deltaX: Double, deltaY: Double, pointerCount: Int) {
        if pointerCount >= 2 && snapshot.interactionMode != .viewOnly {
            let outputs = gestureMachine.onTwoFingerGesture(
                scaleDelta: 1.0,
                centroidDeltaX: deltaX,
                centroidDeltaY: deltaY,
                focalPoint: ViewportPoint(x: viewport.containerSize.width * 0.5, y: viewport.containerSize.height * 0.5),
                mode: snapshot.interactionMode
            )
            applyGestureOutputs(outputs)
        } else {
            viewport = SessionViewportMath.applyPan(state: viewport, deltaX: deltaX, deltaY: deltaY)
        }
    }

    public func resetZoom() {
        var next = viewport
        next.scale = 1.0
        next.panX = 0
        next.panY = 0
        viewport = SessionViewportMath.followCursorForKeyboardAvoidance(
            state: next,
            cursorNormalized: localCursorNormalized
        )
    }

    public func movePointerRelative(dxPts: Double, dyPts: Double, dtMs: Double) {
        guard snapshot.interactionMode != .viewOnly else { return }
        let accel = PointerAccelerationCurve.accelerate(dxPts: dxPts, dyPts: dyPts, dtMs: dtMs)
        let rect = SessionViewportMath.transformedVideoRect(state: viewport)
        guard rect.width > 1.0, rect.height > 1.0 else { return }

        let du = Float(accel.dx / rect.width)
        let dv = Float(accel.dy / rect.height)
        localCursorNormalized = NormalizedPoint(
            x: localCursorNormalized.x + du,
            y: localCursorNormalized.y + dv
        )
        viewport = SessionViewportMath.followCursorForKeyboardAvoidance(
            state: viewport,
            cursorNormalized: localCursorNormalized
        )
        client?.sendMouseMoveUnit(
            displayId: snapshot.activeDisplayId,
            xUnit: localCursorNormalized.x,
            yUnit: localCursorNormalized.y
        )
    }

    public func movePointerAbsolute(viewPoint: ViewportPoint) {
        guard snapshot.interactionMode != .viewOnly,
              let norm = SessionViewportMath.viewPointToNormalized(state: viewport, point: viewPoint)
        else { return }
        localCursorNormalized = norm
        viewport = SessionViewportMath.followCursorForKeyboardAvoidance(
            state: viewport,
            cursorNormalized: norm
        )
        client?.sendMouseMoveUnit(displayId: snapshot.activeDisplayId, xUnit: norm.x, yUnit: norm.y)
    }

    public func clickMouse(_ button: RemoteMouseButton, at viewPoint: ViewportPoint? = nil) {
        guard snapshot.interactionMode != .viewOnly else { return }
        let targetNorm = resolveTargetNormalized(viewPoint: viewPoint)
        client?.sendMouseButton(
            button,
            pressed: true,
            displayId: snapshot.activeDisplayId,
            xUnit: targetNorm.x,
            yUnit: targetNorm.y
        )
        client?.sendMouseButton(
            button,
            pressed: false,
            displayId: snapshot.activeDisplayId,
            xUnit: targetNorm.x,
            yUnit: targetNorm.y
        )
        dispatchKeyboardWireCommands(stickyMachine.onPointerClickCompleted())
    }

    public func doubleClickMouse(at viewPoint: ViewportPoint? = nil) {
        clickMouse(.left, at: viewPoint)
        clickMouse(.left, at: viewPoint)
    }

    public func setMouseButton(_ button: RemoteMouseButton, pressed: Bool, at viewPoint: ViewportPoint? = nil) {
        if pressed && snapshot.interactionMode == .viewOnly { return }
        let targetNorm = resolveTargetNormalized(viewPoint: viewPoint)
        client?.sendMouseButton(
            button,
            pressed: pressed,
            displayId: snapshot.activeDisplayId,
            xUnit: targetNorm.x,
            yUnit: targetNorm.y
        )
    }

    public func sendWheel(deltaX: Int32, deltaY: Int32, highResolution: Bool = true) {
        guard snapshot.interactionMode != .viewOnly else { return }
        client?.sendMouseWheel(deltaX: deltaX, deltaY: deltaY, highResolution: highResolution)
    }

    public func touchFloatingBall() {
        floatingBallIdle = false
    }

    public func markFloatingBallIdle() {
        floatingBallIdle = true
    }

    func applyIncomingSnapshot(_ next: SessionSnapshot) {
        let sizeChanged = next.videoWidth != snapshot.videoWidth || next.videoHeight != snapshot.videoHeight
        var sanitized = next
        if !sanitized.grantedFullControl && sanitized.interactionMode != .viewOnly {
            sanitized.interactionMode = .viewOnly
        }
        snapshot = sanitized
        if !sanitized.grantedFullControl {
            releaseAllModifiersAndLocks()
            keyboardMode = .hidden
        }
        if sizeChanged && sanitized.videoWidth > 0 && sanitized.videoHeight > 0 {
            updateVideoDimensions(width: sanitized.videoWidth, height: sanitized.videoHeight)
        }
    }

    func updateVideoDimensions(width: Int32, height: Int32) {
        guard width > 0, height > 0 else { return }
        snapshot.videoWidth = width
        snapshot.videoHeight = height
        var next = viewport
        next.videoWidth = width
        next.videoHeight = height
        next = SessionViewportMath.clampPanBounds(state: next)
        viewport = SessionViewportMath.followCursorForKeyboardAvoidance(
            state: next,
            cursorNormalized: localCursorNormalized
        )
    }

    func resolveTargetNormalized(viewPoint: ViewportPoint?) -> NormalizedPoint {
        if let pt = viewPoint,
           let norm = SessionViewportMath.viewPointToNormalized(state: viewport, point: pt)
        {
            localCursorNormalized = norm
            return norm
        }
        return localCursorNormalized
    }
}
