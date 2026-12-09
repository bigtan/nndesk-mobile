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
    /// 会话是否处于最小化回主控台状态（最小化期间退/回前台不误拉起后台视频硬解）。
    public internal(set) var isMinimized: Bool = false
    /// 被控端键鼠注入遭遇 Windows UIPI / 高权限窗口拦截时的可操作提醒标记。
    public internal(set) var inputElevationRequired: Bool = false
    /// 是否正在等待被控端确认系统服务提权（防重复点击请求）。
    public internal(set) var inputElevationInFlight: Bool = false
    /// 被控端高权限系统服务已就绪并触发平滑移交重连过渡标记。
    public internal(set) var serviceTakeoverReconnecting: Bool = false
    /// 最近一次从远端电脑同步到达的剪贴板文本。
    public internal(set) var lastRemoteClipboardText: String?

    public let videoRenderer: any VideoRendererEngineProtocol
    public let audioEngine: any AudioSessionEngineProtocol

    var onToast: ((String, ToastStyle) -> Void)?
    /// 远端电脑推送剪贴板文本时的写入协调回调（写入系统粘贴板不触发 iOS 粘贴隐私横幅）。
    public var onRemoteClipboardReceived: ((String) -> Void)?
    var backend: (any MobileBackendProtocol)?
    var client: (any RemoteSessionClientProtocol)?
    var lastConnectRequest: SessionConnectRequest?
    /// 单调递增的连接代次守卫：防止建连握手或断线重连期间用户点击「取消」或切换设备后迟到结果劫持会话状态与音频。
    var connectGeneration: UInt64 = 0
    /// 提权请求等待远端 `SystemControlAck` 回执的超时自动复位任务（防按钮永久卡在「等待确认…」）。
    var inputElevationTimeoutTask: Task<Void, Never>?
    /// 提权请求未收到回执时的自动复位超时时长（默认 30 秒，供单元测试注入短超时）。
    var inputElevationTimeoutDuration: Duration = .seconds(30)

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

        connectGeneration &+= 1
        let activeGeneration = connectGeneration
        cancelInputElevationTimeout()
        isMinimized = false
        inputElevationRequired = false
        inputElevationInFlight = false
        serviceTakeoverReconnecting = false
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
                    guard let self, self.connectGeneration == activeGeneration else { return }
                    self.applyIncomingSnapshot(nextSnap)
                }
            },
            onVideoSizeChanged: { [weak self] _, w, h in
                Task { @MainActor [weak self] in
                    guard let self, self.connectGeneration == activeGeneration else { return }
                    self.updateVideoDimensions(width: w, height: h)
                }
            },
            onCursorUpdated: { [weak self] nextCursor in
                Task { @MainActor [weak self] in
                    guard let self, self.connectGeneration == activeGeneration else { return }
                    self.cursor = nextCursor
                }
            },
            onRemoteClipboardText: { [weak self] text in
                Task { @MainActor [weak self] in
                    guard let self, self.connectGeneration == activeGeneration else { return }
                    self.handleIncomingRemoteClipboardText(text)
                }
            },
            onSystemControlAck: { [weak self] action, accepted, detail in
                Task { @MainActor [weak self] in
                    guard let self, self.connectGeneration == activeGeneration else { return }
                    self.handleSystemControlAck(action: action, accepted: accepted, detail: detail)
                }
            },
            onSessionError: { [weak self] message in
                Task { @MainActor [weak self] in
                    guard let self, self.connectGeneration == activeGeneration else { return }
                    self.snapshot.lastError = message
                    self.onToast?(message, .warning)
                }
            },
            onEncodedVideoFrame: { frame in
                // 铁律：直接在后台线程非阻塞送入硬解器专属高优串行队列，零 MainActor 跳转延迟！
                rendererRef.enqueueEncodedFrame(frame)
            }
        )

        do {
            let connectedClient = try await backend.connectSession(request: req, callbacks: callbacks)
            // 校验代次：若在握手期间用户已点击「取消连接」或切换了目标设备，立刻销毁幽灵连接，绝不覆写状态或出声！
            guard connectGeneration == activeGeneration else {
                connectedClient.detachVideoSink()
                try? await connectedClient.disconnect(reason: "cancelled_during_connect")
                return false
            }
            self.client = connectedClient
            applyIncomingSnapshot(connectedClient.snapshot())
            videoRenderer.setKeyframeRequestHandler { [weak self] in
                Task { @MainActor [weak self] in
                    guard let self,
                          self.connectGeneration == activeGeneration,
                          let activeClient = self.client,
                          !self.isMinimized
                    else { return }
                    try? await activeClient.requestIdr()
                }
            }
            connectedClient.attachVideoSink()
            audioEngine.startSessionAudio(
                sessionMediaHandle: connectedClient.sessionMediaHandle(),
                playbackMuted: !req.audioEnabled
            )
            return true
        } catch {
            guard connectGeneration == activeGeneration else {
                return false
            }
            let reason = LiveRustTypeMappers.describeError(error)
            snapshot.phase = .failed
            snapshot.lastError = reason
            return false
        }
    }

    /// 重新连接当前远控会话。
    ///
    /// 设计原因与约束：
    /// - 当会话已落入终态（`.failed` / `.closed`）或句柄为空时，旧 Rust 会话对象内的 `session_closed_cancel`
    ///   已不可逆触发，直接调 `existingClient.reconnect()` 会落入无动作空转；
    /// - 因此必须先销毁终态 `client` 与媒体引擎绑定，再以 `lastConnectRequest` 重新走 `connect(_:)` 全新握手，
    ///   彻底根治失败卡片上「重新连接」按钮点击无反应的 P0 缺陷；
    /// - 在 `await activeClient.reconnect()` 前捕获 `connectGeneration`，挂起返回及 `catch` 均立即校验代次，
    ///   杜绝用户在重连途中退出或切换设备后迟到结果复活幽灵会话。
    public func reconnect() async {
        if client == nil || snapshot.phase == .failed || snapshot.phase == .closed {
            teardownTerminalClient()
            await reconnectFreshFromLastRequest()
            return
        }
        guard let activeClient = client else { return }
        let expectedGeneration = connectGeneration
        releaseAllModifiersAndLocks()
        do {
            let next = try await activeClient.reconnect()
            guard connectGeneration == expectedGeneration else { return }
            if next.phase == .failed || next.phase == .closed {
                teardownTerminalClient()
                await reconnectFreshFromLastRequest()
                return
            }
            applyIncomingSnapshot(next)
            if !isMinimized {
                activeClient.attachVideoSink()
            }
        } catch {
            guard connectGeneration == expectedGeneration else { return }
            if snapshot.phase == .failed || snapshot.phase == .closed {
                teardownTerminalClient()
            }
            onToast?("重连失败：\(LiveRustTypeMappers.describeError(error))", .error)
        }
    }

    public func disconnect(reason: String = "user_exit") async {
        // 递增连接代次，立即作废仍在握手或重连途中的任何异步任务。
        connectGeneration &+= 1
        cancelInputElevationTimeout()
        isMinimized = false
        inputElevationRequired = false
        inputElevationInFlight = false
        serviceTakeoverReconnecting = false
        releaseAllModifiersAndLocks()
        keyboardMode = .hidden
        activeDrawer = .none
        virtualMouseVisible = false

        let oldClient = client
        client = nil
        videoRenderer.setKeyframeRequestHandler(nil)
        oldClient?.detachVideoSink()
        audioEngine.stopSessionAudio()
        videoRenderer.reset()

        if let oldClient {
            try? await oldClient.disconnect(reason: reason)
        }
        snapshot.lastError = nil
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
    /// 仅当会话未处于最小化退回主控台态时，检查 `AVSampleBufferVideoRenderer` 状态并按需 `flush`，
    /// 随后重新 `attachVideoSink()` 触发免 350ms 节流的即时 `DecoderReset` IDR 关键帧！
    public func handleDidBecomeActive() {
        guard let client, snapshot.phase.isActiveOrConnecting, !isMinimized else { return }
        let needsExplicitIdr = videoRenderer.prepareForForegroundResume()
        client.attachVideoSink()
        if needsExplicitIdr {
            Task { try? await client.requestIdr() }
        }
    }

    /// 最小化远控会话退回主控台：收起软键盘、释放修饰键并解绑视频渲染器，避免后台持续解码。
    public func suspendVideoForMinimize() {
        isMinimized = true
        releaseAllModifiersAndLocks()
        setKeyboardMode(.hidden)
        activeDrawer = .none
        client?.detachVideoSink()
        videoRenderer.suspendForBackground()
    }

    /// 从主控台重返活跃远控会话：重新绑定 `videoSink` 并主动请求 IDR 关键帧，杜绝重返黑屏。
    public func resumeVideoAfterMinimize() {
        isMinimized = false
        guard let client, snapshot.phase.isActiveOrConnecting else { return }
        _ = videoRenderer.prepareForForegroundResume()
        client.attachVideoSink()
        Task { try? await client.requestIdr() }
    }

    /// 接收远端电脑推送的剪贴板文本：当会话活跃且能力支持剪贴板同步时安全写入本地粘贴板并记录最新文本。
    private func handleIncomingRemoteClipboardText(_ text: String) {
        guard !text.isEmpty, snapshot.phase.isActiveOrConnecting, snapshot.capabilities.supportsClipboard else { return }
        lastRemoteClipboardText = text
        onRemoteClipboardReceived?(text)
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
        applyRelativePointerDelta(dxPts: accel.dx, dyPts: accel.dy)
    }

    /// 消费已由 `PointerGestureMachine` 完成速度加速度曲线增益后的相对位移，严格 1:1 透传不二次倍增。
    public func movePointerRelativePreAccelerated(dxPts: Double, dyPts: Double) {
        guard snapshot.interactionMode != .viewOnly else { return }
        applyRelativePointerDelta(dxPts: dxPts, dyPts: dyPts)
    }

    private func applyRelativePointerDelta(dxPts: Double, dyPts: Double) {
        let rect = SessionViewportMath.transformedVideoRect(state: viewport)
        guard rect.width > 1.0, rect.height > 1.0 else { return }

        let du = Float(dxPts / rect.width)
        let dv = Float(dyPts / rect.height)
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
        let previousPhase = snapshot.phase
        let sizeChanged = next.videoWidth != snapshot.videoWidth || next.videoHeight != snapshot.videoHeight
        var sanitized = next
        if !sanitized.grantedFullControl && sanitized.interactionMode != .viewOnly {
            sanitized.interactionMode = .viewOnly
        }
        snapshot = sanitized
        if sanitized.phase == .closed || sanitized.phase == .failed {
            // 终态（远端异常关闭或正常退出）立即释放终态句柄与音视频管线，
            // 既防止后台继续播放/解码，也确保点击「重新连接」不会误调已失效的死句柄。
            releaseAllModifiersAndLocks()
            keyboardMode = .hidden
            activeDrawer = .none
            virtualMouseVisible = false
            isMinimized = false
            cancelInputElevationTimeout()
            inputElevationRequired = false
            inputElevationInFlight = false
            serviceTakeoverReconnecting = false
            teardownTerminalClient()
        } else {
            if sanitized.phase == .streaming {
                serviceTakeoverReconnecting = false
                if previousPhase == .reconnecting, !isMinimized {
                    _ = videoRenderer.prepareForForegroundResume()
                    client?.attachVideoSink()
                }
            }
            if !sanitized.grantedFullControl {
                releaseAllModifiersAndLocks()
                keyboardMode = .hidden
            }
        }
        if sizeChanged && sanitized.videoWidth > 0 && sanitized.videoHeight > 0 {
            updateVideoDimensions(width: sanitized.videoWidth, height: sanitized.videoHeight)
        }
    }

    /// 消费远端 `SystemControlAck`：区分高权限服务接管（`HostServiceTakeover`）、被动 UIPI 阻断通知（`InputElevationRequired`）与常规系统回执。
    private func handleSystemControlAck(action: String, accepted: Bool, detail: String?) {
        let trimmed = detail?.trimmingCharacters(in: .whitespacesAndNewlines)
        let nonEmptyDetail = (trimmed?.isEmpty == false) ? trimmed : nil

        switch action {
        case "HostServiceTakeover":
            cancelInputElevationTimeout()
            inputElevationInFlight = false
            if accepted {
                inputElevationRequired = false
                serviceTakeoverReconnecting = true
                onToast?(nonEmptyDetail ?? "被控端高权限系统服务已就绪，正在自动切换并重连…", .info)
            } else {
                onToast?(nonEmptyDetail ?? "被控端服务接管失败，请稍后手动重连", .warning)
            }

        case "InputElevationRequired":
            if accepted {
                inputElevationRequired = false
                if let text = nonEmptyDetail, text.contains("自动切换至服务托管") {
                    cancelInputElevationTimeout()
                    inputElevationInFlight = false
                    serviceTakeoverReconnecting = true
                    onToast?(text, .info)
                }
            } else {
                let isPassiveProbe = nonEmptyDetail.map { !$0.contains("系统服务") && !$0.contains("观看模式") } ?? true
                if isPassiveProbe {
                    inputElevationRequired = true
                } else {
                    cancelInputElevationTimeout()
                    inputElevationInFlight = false
                    onToast?(nonEmptyDetail ?? "未能启用高权限控制", .warning)
                }
            }

        case "EnableHostService":
            cancelInputElevationTimeout()
            inputElevationInFlight = false
            if accepted {
                inputElevationRequired = false
                onToast?(nonEmptyDetail ?? "被控端已启用系统服务高权限控制", .success)
            } else {
                onToast?(nonEmptyDetail ?? "未能启用高权限控制，请在被控端手动开启后台系统服务", .warning)
            }

        default:
            if !accepted, let nonEmptyDetail {
                onToast?(nonEmptyDetail, .warning)
            }
        }
    }

    /// 取消并清理在途提权超时保护任务，避免旧定时器误复位后续新一轮提权请求状态。
    func cancelInputElevationTimeout() {
        inputElevationTimeoutTask?.cancel()
        inputElevationTimeoutTask = nil
    }

    /// 释放已进入终态（`.failed` / `.closed`）的客户端句柄与音视频管线资源。
    private func teardownTerminalClient() {
        let deadClient = client
        client = nil
        videoRenderer.setKeyframeRequestHandler(nil)
        deadClient?.detachVideoSink()
        audioEngine.stopSessionAudio()
        videoRenderer.reset()
    }

    /// 复用最近一次连接请求重新执行完整建链握手（用于终态恢复重连）。
    private func reconnectFreshFromLastRequest() async {
        guard let req = lastConnectRequest else { return }
        let ok = await connect(req)
        if !ok {
            onToast?("重连失败：\(snapshot.lastError ?? "建立远程连接失败")", .error)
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
