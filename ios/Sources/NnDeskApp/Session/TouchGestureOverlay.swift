// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import Foundation
import NnDeskIOSCore
import SwiftUI
import UIKit
#if canImport(GameController)
import GameController
#endif

/// 远控会话多指触控、iPadOS 妙控键盘触控板悬停/双指滚轮、外接蓝牙鼠标与 `GCKeyboard` 物理键盘直通交互层。
///
/// 设计原因与硬件级体验保障：
/// 1. **手指多点触控 7 态状态机**：完整接入 `PointerGestureMachine`，实现 `mousePointer` 相对加速度微调、单击、双击、
///    双击按住左键拖拽、原地 `450ms` 长按右键、双指轻点右键、双指捏合无级缩放与双指同向滚轮；
/// 2. **iPadOS 悬停与滚轮直通**：挂载 `UIHoverGestureRecognizer`（实时驱动 `0ms` 本地光标与远端绝对坐标移动）、
///    挂载 `UIPanGestureRecognizer`（`allowedScrollTypesMask = [.discrete, .continuous]` 且 `maximumNumberOfTouches = 0`）
///    专职拦截触控板双指滚动与物理鼠标滚轮而不抢占手指触摸；
/// 3. **消除 iPadOS 系统灰圆点双光标**：挂载 `UIPointerInteraction` 并在可控模式下返回 `.hidden()` 隐藏系统圆斑指针；
/// 4. **物理键盘双保险直通**：同时支持 `GCKeyboard.coalesced` 硬件边沿监听与 UIKit `pressesBegan`/`pressesEnded` USB HID 直发。
@MainActor
public final class TouchGestureHostUIView: UIView, UIPointerInteractionDelegate {
    public var store: RemoteSessionStore?
    /// 标记上层是否期望画布作为第一响应者接收外接物理键盘事件（同时用于 `didMoveToWindow` 消除挂载竞态）。
    public var isFirstResponderDesired: Bool = true
    public var isCanvasFirstResponderDesired: Bool {
        get { isFirstResponderDesired }
        set { isFirstResponderDesired = newValue }
    }
    public var onDirectTouchRipple: ((CGPoint) -> Void)?
    public var onExternalMouseDetected: (() -> Void)?
    public var onExternalKeyboardDetected: (() -> Void)?

    private var gestureMachine = PointerGestureMachine()
    private var activeFingerTouches: [UITouch] = []
    private var holdTask: Task<Void, Never>?
    private var twoFingerStartTimeMs: Int64 = 0
    private var twoFingerMaxTouches: Int = 0
    private var twoFingerPrevSpan: CGFloat = 0
    private var twoFingerPrevCentroid: CGPoint = .zero
    private var twoFingerTotalTravel: CGFloat = 0
    private var twoFingerTotalScaleDelta: CGFloat = 0

    private var previousIndirectButtons: UIEvent.ButtonMask = []
    var pressedResponderHidUsages: Set<Int32> = []
    private var lastScrollTranslation: CGPoint = .zero

    private let impactMedium = UIImpactFeedbackGenerator(style: .medium)
    private let impactLight = UIImpactFeedbackGenerator(style: .light)

    #if canImport(GameController)
    var gcConnectObserver: (any NSObjectProtocol)?
    var boundGCKeyboard: GCKeyboardInput?
    #endif

    public override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = NnDeskPalette.uiClear
        isOpaque = false
        isMultipleTouchEnabled = true
        isExclusiveTouch = false

        let hover = UIHoverGestureRecognizer(target: self, action: #selector(handleHover(_:)))
        addGestureRecognizer(hover)

        let scrollPan = UIPanGestureRecognizer(target: self, action: #selector(handleScrollWheelPan(_:)))
        scrollPan.allowedScrollTypesMask = [.discrete, .continuous]
        scrollPan.maximumNumberOfTouches = 0
        addGestureRecognizer(scrollPan)

        addInteraction(UIPointerInteraction(delegate: self))
        setupGameControllerKeyboardObserver()
    }

    @available(*, unavailable)
    public required init?(coder: NSCoder) {
        fatalError("TouchGestureHostUIView 仅支持纯代码构建")
    }

    public override var canBecomeFirstResponder: Bool {
        true
    }

    public override func didMoveToWindow() {
        super.didMoveToWindow()
        guard window != nil, isFirstResponderDesired, !isFirstResponder else { return }
        DispatchQueue.main.async { [weak self] in
            MainActor.assumeIsolated {
                guard let self, self.window != nil, self.isFirstResponderDesired, !self.isFirstResponder else { return }
                _ = self.becomeFirstResponder()
            }
        }
    }

    public func cleanupAndReleaseAll() {
        invalidateHoldTimer()
        let cancelOutputs = gestureMachine.cancelOrInterrupt()
        dispatchOutputs(cancelOutputs)
        releaseIndirectMouseButtonsIfNeeded()
        releaseResponderHardwareKeys()
        #if canImport(GameController)
        if let obs = gcConnectObserver {
            NotificationCenter.default.removeObserver(obs)
            gcConnectObserver = nil
        }
        boundGCKeyboard?.keyChangedHandler = nil
        boundGCKeyboard = nil
        #endif
    }

    // MARK: - UIPointerInteractionDelegate（隐藏 iPadOS 默认灰圆斑避免双光标）

    public func pointerInteraction(
        _ interaction: UIPointerInteraction,
        styleFor region: UIPointerRegion
    ) -> UIPointerStyle? {
        guard let mode = store?.snapshot.interactionMode, mode != .viewOnly else {
            return nil
        }
        return UIPointerStyle.hidden()
    }

    // MARK: - iPadOS 触控板 / 蓝牙鼠标悬停与滚轮

    @objc private func handleHover(_ recognizer: UIHoverGestureRecognizer) {
        guard let store else { return }
        switch recognizer.state {
        case .began, .changed:
            onExternalMouseDetected?()
            let loc = recognizer.location(in: self)
            store.movePointerAbsolute(viewPoint: ViewportPoint(x: loc.x, y: loc.y))
        default:
            break
        }
    }

    @objc private func handleScrollWheelPan(_ recognizer: UIPanGestureRecognizer) {
        guard let store, store.snapshot.interactionMode != .viewOnly else { return }
        switch recognizer.state {
        case .began:
            onExternalMouseDetected?()
            lastScrollTranslation = .zero
        case .changed:
            let cur = recognizer.translation(in: self)
            let dx = cur.x - lastScrollTranslation.x
            let dy = cur.y - lastScrollTranslation.y
            lastScrollTranslation = cur
            let wheelX = Int32((dx * 2.4).rounded())
            let wheelY = Int32((dy * 2.4).rounded())
            if wheelX != 0 || wheelY != 0 {
                store.sendWheel(deltaX: wheelX, deltaY: wheelY, highResolution: true)
            }
        default:
            lastScrollTranslation = .zero
        }
    }

    // MARK: - 手指多点触控与外接鼠标左右中键处理

    public override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        if isCanvasFirstResponderDesired && !isFirstResponder {
            _ = becomeFirstResponder()
        }

        if let indirect = touches.first(where: { $0.type == .indirectPointer }) {
            handleIndirectPointerTouch(indirect, event: event, ended: false)
            return
        }

        for t in touches where t.type != .indirectPointer && !activeFingerTouches.contains(t) {
            activeFingerTouches.append(t)
        }
        let count = activeFingerTouches.count
        let nowMs = Self.uptimeMs()
        guard let store else { return }
        let mode = store.snapshot.interactionMode

        if count == 1, let first = activeFingerTouches.first {
            twoFingerMaxTouches = 1
            let loc = first.location(in: self)
            let outs = gestureMachine.onSingleTouchDown(
                point: ViewportPoint(x: loc.x, y: loc.y),
                nowMs: nowMs,
                mode: mode
            )
            dispatchOutputs(outs)
            scheduleHoldTimer()
        } else if count >= 2 {
            invalidateHoldTimer()
            twoFingerMaxTouches = max(twoFingerMaxTouches, count)
            let p0 = activeFingerTouches[0].location(in: self)
            let p1 = activeFingerTouches[1].location(in: self)
            twoFingerStartTimeMs = nowMs
            twoFingerPrevSpan = hypot(p1.x - p0.x, p1.y - p0.y)
            twoFingerPrevCentroid = CGPoint(x: (p0.x + p1.x) * 0.5, y: (p0.y + p1.y) * 0.5)
            twoFingerTotalTravel = 0
            twoFingerTotalScaleDelta = 0
            dispatchOutputs(gestureMachine.cancelOrInterrupt())
        }
    }

    public override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        if let indirect = touches.first(where: { $0.type == .indirectPointer }) {
            handleIndirectPointerTouch(indirect, event: event, ended: false)
            return
        }

        guard let store else { return }
        let mode = store.snapshot.interactionMode
        let nowMs = Self.uptimeMs()
        let count = activeFingerTouches.count

        if count >= 2 {
            let p0 = activeFingerTouches[0].location(in: self)
            let p1 = activeFingerTouches[1].location(in: self)
            let span = hypot(p1.x - p0.x, p1.y - p0.y)
            let centroid = CGPoint(x: (p0.x + p1.x) * 0.5, y: (p0.y + p1.y) * 0.5)
            let scaleDelta = (twoFingerPrevSpan > 4.0 && span > 4.0) ? Double(span / twoFingerPrevSpan) : 1.0
            let dx = Double(centroid.x - twoFingerPrevCentroid.x)
            let dy = Double(centroid.y - twoFingerPrevCentroid.y)

            twoFingerTotalTravel += hypot(CGFloat(dx), CGFloat(dy))
            twoFingerTotalScaleDelta += abs(CGFloat(scaleDelta - 1.0))
            twoFingerPrevSpan = span
            twoFingerPrevCentroid = centroid

            let outs = gestureMachine.onTwoFingerGesture(
                scaleDelta: scaleDelta,
                centroidDeltaX: dx,
                centroidDeltaY: dy,
                focalPoint: ViewportPoint(x: centroid.x, y: centroid.y),
                mode: mode
            )
            dispatchOutputs(outs)
        } else if count == 1, twoFingerMaxTouches <= 1, let finger = activeFingerTouches.first {
            let loc = finger.location(in: self)
            let zoomed = store.viewport.scale > 1.005 || store.viewport.bottomOccludedPts > 1.0
            let outs = gestureMachine.onSingleTouchMove(
                point: ViewportPoint(x: loc.x, y: loc.y),
                nowMs: nowMs,
                mode: mode,
                viewportZoomed: zoomed
            )
            if !outs.isEmpty {
                invalidateHoldTimer()
                dispatchOutputs(outs)
            }
        }
    }

    public override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        if let indirect = touches.first(where: { $0.type == .indirectPointer }) {
            handleIndirectPointerTouch(indirect, event: event, ended: true)
            return
        }

        let lastKnownPoint = touches.first?.location(in: self) ?? .zero
        activeFingerTouches.removeAll { touches.contains($0) }
        guard let store else { return }
        let mode = store.snapshot.interactionMode
        let nowMs = Self.uptimeMs()

        if activeFingerTouches.isEmpty {
            invalidateHoldTimer()
            if twoFingerMaxTouches == 2
                && (nowMs - twoFingerStartTimeMs) <= 240
                && twoFingerTotalTravel < 14.0
                && twoFingerTotalScaleDelta < 0.04
            {
                impactLight.impactOccurred()
                dispatchOutputs(gestureMachine.onTwoFingerTap(mode: mode))
            } else if twoFingerMaxTouches <= 1 {
                let outs = gestureMachine.onSingleTouchUp(
                    point: ViewportPoint(x: lastKnownPoint.x, y: lastKnownPoint.y),
                    nowMs: nowMs,
                    mode: mode
                )
                dispatchOutputs(outs)
            }
            twoFingerMaxTouches = 0
        }
    }

    public override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        activeFingerTouches.removeAll { touches.contains($0) }
        if activeFingerTouches.isEmpty {
            invalidateHoldTimer()
            twoFingerMaxTouches = 0
            dispatchOutputs(gestureMachine.cancelOrInterrupt())
        }
        releaseIndirectMouseButtonsIfNeeded()
    }

    private func handleIndirectPointerTouch(_ touch: UITouch, event: UIEvent?, ended: Bool) {
        guard let store else { return }
        onExternalMouseDetected?()
        let loc = touch.location(in: self)
        let vp = ViewportPoint(x: loc.x, y: loc.y)
        store.movePointerAbsolute(viewPoint: vp)

        let currentMask: UIEvent.ButtonMask = ended ? [] : (event?.buttonMask ?? [.primary])
        syncIndirectButton(.primary, remote: .left, current: currentMask, at: vp)
        syncIndirectButton(.secondary, remote: .right, current: currentMask, at: vp)
        syncIndirectButton(UIEvent.ButtonMask.button(3), remote: .middle, current: currentMask, at: vp)
        previousIndirectButtons = currentMask
    }

    private func syncIndirectButton(
        _ mask: UIEvent.ButtonMask,
        remote: RemoteMouseButton,
        current: UIEvent.ButtonMask,
        at point: ViewportPoint
    ) {
        let wasDown = previousIndirectButtons.contains(mask)
        let isDown = current.contains(mask)
        if wasDown != isDown {
            store?.setMouseButton(remote, pressed: isDown, at: point)
        }
    }

    private func releaseIndirectMouseButtonsIfNeeded() {
        guard !previousIndirectButtons.isEmpty else { return }
        if previousIndirectButtons.contains(.primary) {
            store?.setMouseButton(.left, pressed: false, at: nil)
        }
        if previousIndirectButtons.contains(.secondary) {
            store?.setMouseButton(.right, pressed: false, at: nil)
        }
        if previousIndirectButtons.contains(UIEvent.ButtonMask.button(3)) {
            store?.setMouseButton(.middle, pressed: false, at: nil)
        }
        previousIndirectButtons = []
    }

    // MARK: - 动作分发与长按定时器

    private func scheduleHoldTimer() {
        invalidateHoldTimer()
        holdTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 40_000_000)
                guard !Task.isCancelled, let self, let store = self.store else { break }
                let outs = self.gestureMachine.onTimerTick(
                    nowMs: Self.uptimeMs(),
                    mode: store.snapshot.interactionMode
                )
                if !outs.isEmpty {
                    self.dispatchOutputs(outs)
                }
            }
        }
    }

    private func invalidateHoldTimer() {
        holdTask?.cancel()
        holdTask = nil
    }

    private func dispatchOutputs(_ outputs: [PointerGestureOutput]) {
        guard let store, !outputs.isEmpty else { return }
        for out in outputs {
            switch out {
            case .moveRelative(let dxPts, let dyPts):
                // `PointerGestureMachine` 已完成一次速度加速度增益，传入稳态 `dtMs = 100` 保持 1.0x 透传不二次倍增
                store.movePointerRelative(dxPts: dxPts, dyPts: dyPts, dtMs: 100.0)
            case .moveAbsolute(let point):
                store.movePointerAbsolute(viewPoint: point)
            case .mouseButton(let button, let pressed, let point):
                store.setMouseButton(button, pressed: pressed, at: point)
            case .click(let button, let point):
                if button == .left, let pt = point, store.snapshot.interactionMode == .directTouch {
                    onDirectTouchRipple?(CGPoint(x: pt.x, y: pt.y))
                }
                store.clickMouse(button, at: point)
            case .doubleClick(let point):
                if let pt = point, store.snapshot.interactionMode == .directTouch {
                    onDirectTouchRipple?(CGPoint(x: pt.x, y: pt.y))
                }
                store.doubleClickMouse(at: point)
            case .wheel(let deltaX, let deltaY, let highResolution):
                store.sendWheel(deltaX: deltaX, deltaY: deltaY, highResolution: highResolution)
            case .pinchZoom(let scaleDelta, let focalPoint):
                store.handlePinchZoom(scaleDelta: scaleDelta, focalPoint: focalPoint)
            case .panViewport(let deltaX, let deltaY):
                store.handlePanOrTwoFingerScroll(deltaX: deltaX, deltaY: deltaY, pointerCount: 1)
            case .triggerHapticLongPress:
                impactMedium.impactOccurred()
            case .triggerHapticDragLock:
                impactLight.impactOccurred()
            }
        }
    }

    private static func uptimeMs() -> Int64 {
        Int64(ProcessInfo.processInfo.systemUptime * 1000.0)
    }
}

/// 包装 `TouchGestureHostUIView` 的 SwiftUI 代表视图。
@MainActor
public struct TouchGestureOverlay: UIViewRepresentable {
    public let store: RemoteSessionStore
    public let isCanvasFirstResponderDesired: Bool
    public let onDirectTouchRipple: (CGPoint) -> Void
    public let onExternalMouseDetected: () -> Void
    public let onExternalKeyboardDetected: () -> Void

    public init(
        store: RemoteSessionStore,
        isCanvasFirstResponderDesired: Bool,
        onDirectTouchRipple: @escaping (CGPoint) -> Void,
        onExternalMouseDetected: @escaping () -> Void,
        onExternalKeyboardDetected: @escaping () -> Void
    ) {
        self.store = store
        self.isCanvasFirstResponderDesired = isCanvasFirstResponderDesired
        self.onDirectTouchRipple = onDirectTouchRipple
        self.onExternalMouseDetected = onExternalMouseDetected
        self.onExternalKeyboardDetected = onExternalKeyboardDetected
    }

    public func makeUIView(context: Context) -> TouchGestureHostUIView {
        let view = TouchGestureHostUIView(frame: .zero)
        bind(to: view)
        return view
    }

    public func updateUIView(_ uiView: TouchGestureHostUIView, context: Context) {
        bind(to: uiView)
        if isCanvasFirstResponderDesired && !uiView.isFirstResponder {
            DispatchQueue.main.async { [weak uiView] in
                MainActor.assumeIsolated {
                    guard let uiView, uiView.window != nil, uiView.isFirstResponderDesired, !uiView.isFirstResponder else { return }
                    _ = uiView.becomeFirstResponder()
                }
            }
        } else if !isCanvasFirstResponderDesired && uiView.isFirstResponder {
            _ = uiView.resignFirstResponder()
        }
    }

    public static func dismantleUIView(_ uiView: TouchGestureHostUIView, coordinator: ()) {
        uiView.cleanupAndReleaseAll()
    }

    private func bind(to view: TouchGestureHostUIView) {
        view.store = store
        view.isFirstResponderDesired = isCanvasFirstResponderDesired
        view.onDirectTouchRipple = onDirectTouchRipple
        view.onExternalMouseDetected = onExternalMouseDetected
        view.onExternalKeyboardDetected = onExternalKeyboardDetected
    }
}
#endif
