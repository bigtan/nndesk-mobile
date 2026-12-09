// @author kongweiguang

import Foundation

/// 触控手势引擎输出的原子远控动作指令。
public enum PointerGestureOutput: Equatable, Sendable {
    case moveRelative(dxPts: Double, dyPts: Double)
    case moveAbsolute(point: ViewportPoint)
    case mouseButton(button: RemoteMouseButton, pressed: Bool, point: ViewportPoint?)
    case click(button: RemoteMouseButton, point: ViewportPoint?)
    case doubleClick(point: ViewportPoint?)
    case wheel(deltaX: Int32, deltaY: Int32, highResolution: Bool)
    case pinchZoom(scaleDelta: Double, focalPoint: ViewportPoint)
    case panViewport(deltaX: Double, deltaY: Double)
    case triggerHapticLongPress
    case triggerHapticDragLock
}

/// 分段平滑指针速度加速度曲线（1:1 对齐 `design-mobile.md` §4.2）：
/// - 慢速 `< 0.4 pt/ms`：严格保持 `1.0x` 像素级微调，轻松点中远端窗口右上角小关闭钮；
/// - 中速 `0.4 .. 2.2 pt/ms`：线性平滑爬升至 `2.8x`；
/// - 高速 `>= 2.2 pt/ms`：封顶 `2.8x`，防止光标失控飞出视野。
public enum PointerAccelerationCurve {
    public static let lowSpeedThresholdPtPerMs: Double = 0.4
    public static let highSpeedCapPtPerMs: Double = 2.2
    public static let maxGain: Double = 2.8

    /// 根据位移与采样间隔计算加速增益系数 `[1.0, 2.8]`。
    public static func gain(distancePts: Double, dtMs: Double) -> Double {
        guard distancePts > 0, dtMs > 0.1 else { return 1.0 }
        let speed = distancePts / dtMs
        if speed <= lowSpeedThresholdPtPerMs {
            return 1.0
        }
        if speed >= highSpeedCapPtPerMs {
            return maxGain
        }
        let progress = (speed - lowSpeedThresholdPtPerMs) / (highSpeedCapPtPerMs - lowSpeedThresholdPtPerMs)
        return 1.0 + progress * (maxGain - 1.0)
    }

    /// 对原始触控位移增量应用加速度曲线。
    public static func accelerate(dxPts: Double, dyPts: Double, dtMs: Double) -> (dx: Double, dy: Double) {
        let dist = hypot(dxPts, dyPts)
        let factor = gain(distancePts: dist, dtMs: dtMs)
        return (dxPts * factor, dyPts * factor)
    }
}

/// 7 态触控板状态机阶段枚举。
public enum PointerGesturePhase: String, Equatable, Sendable {
    case idle
    case singleTouchPending
    case relativeDragging
    case awaitingSecondTap
    case secondTapHoldPending
    case tapAndHoldDragging
    case twoFingerActive
}

/// 零 UIKit 依赖的远控触控手势与三态操控仲裁状态机（`MousePointer / DirectTouch / ViewOnly`）。
///
/// 核心安全红线：
/// - 在 `tapAndHoldDragging`（双击第二下按住左键拖拽）或 `DirectTouch` 单指按住拖拽期间，
///   若遭遇系统手势打断、来电、切后台或多指突入，`cancelOrInterrupt()` **无条件补发左键抬起**，杜绝远端卡死左键！
public struct PointerGestureMachine: Sendable {
    public static let tapSlopPts: Double = 10.0
    public static let doubleTapSlopPts: Double = 24.0
    public static let doubleTapWindowMs: Int64 = 280
    public static let longPressThresholdMs: Int64 = 450
    public static let dragHoldEngageMs: Int64 = 160

    public private(set) var phase: PointerGesturePhase = .idle
    public private(set) var leftButtonHeld: Bool = false

    private var downPoint: ViewportPoint = ViewportPoint()
    private var lastPoint: ViewportPoint = ViewportPoint()
    private var downTimeMs: Int64 = 0
    private var lastMoveTimeMs: Int64 = 0
    private var firstTapUpPoint: ViewportPoint = ViewportPoint()
    private var firstTapUpTimeMs: Int64 = -10_000
    private var longPressFired: Bool = false

    public init() {}

    /// 单指按下事件处理。
    public mutating func onSingleTouchDown(
        point: ViewportPoint,
        nowMs: Int64,
        mode: SessionInteractionMode
    ) -> [PointerGestureOutput] {
        var outputs: [PointerGestureOutput] = []
        if leftButtonHeld {
            outputs.append(.mouseButton(button: .left, pressed: false, point: nil))
            leftButtonHeld = false
        }

        downPoint = point
        lastPoint = point
        downTimeMs = nowMs
        lastMoveTimeMs = nowMs
        longPressFired = false

        switch mode {
        case .viewOnly:
            phase = .singleTouchPending
        case .directTouch:
            phase = .singleTouchPending
        case .mousePointer:
            let dtFromFirstTap = nowMs - firstTapUpTimeMs
            let distFromFirstTap = hypot(point.x - firstTapUpPoint.x, point.y - firstTapUpPoint.y)
            if phase == .awaitingSecondTap
                && dtFromFirstTap <= Self.doubleTapWindowMs
                && distFromFirstTap <= Self.doubleTapSlopPts
            {
                phase = .secondTapHoldPending
            } else {
                phase = .singleTouchPending
            }
        }
        return outputs
    }

    /// 单指移动事件处理。
    public mutating func onSingleTouchMove(
        point: ViewportPoint,
        nowMs: Int64,
        mode: SessionInteractionMode,
        viewportZoomed: Bool
    ) -> [PointerGestureOutput] {
        let dx = point.x - lastPoint.x
        let dy = point.y - lastPoint.y
        let dt = Double(max(nowMs - lastMoveTimeMs, 1))
        let totalMove = hypot(point.x - downPoint.x, point.y - downPoint.y)
        lastPoint = point
        lastMoveTimeMs = nowMs

        if longPressFired {
            return []
        }

        switch mode {
        case .viewOnly:
            guard viewportZoomed, totalMove > 2.0 else { return [] }
            phase = .relativeDragging
            return [.panViewport(deltaX: dx, deltaY: dy)]

        case .directTouch:
            if phase == .singleTouchPending && totalMove > Self.tapSlopPts {
                phase = .tapAndHoldDragging
                leftButtonHeld = true
                return [
                    .moveAbsolute(point: downPoint),
                    .mouseButton(button: .left, pressed: true, point: downPoint),
                    .moveAbsolute(point: point),
                ]
            } else if phase == .tapAndHoldDragging {
                return [.moveAbsolute(point: point)]
            }
            return []

        case .mousePointer:
            if phase == .secondTapHoldPending && totalMove > Self.tapSlopPts * 0.6 {
                phase = .tapAndHoldDragging
                leftButtonHeld = true
                let accel = PointerAccelerationCurve.accelerate(dxPts: dx, dyPts: dy, dtMs: dt)
                return [
                    .triggerHapticDragLock,
                    .mouseButton(button: .left, pressed: true, point: nil),
                    .moveRelative(dxPts: accel.dx, dyPts: accel.dy),
                ]
            }
            if phase == .singleTouchPending && totalMove > Self.tapSlopPts {
                phase = .relativeDragging
            }
            if phase == .relativeDragging || phase == .tapAndHoldDragging {
                let accel = PointerAccelerationCurve.accelerate(dxPts: dx, dyPts: dy, dtMs: dt)
                return [.moveRelative(dxPts: accel.dx, dyPts: accel.dy)]
            }
            return []
        }
    }

    /// 定时器推进检查：用于原地长按 `450ms` 触发右键，以及双击第二下按住 `160ms` 激活拖拽锁。
    public mutating func onTimerTick(
        nowMs: Int64,
        mode: SessionInteractionMode
    ) -> [PointerGestureOutput] {
        guard mode != .viewOnly, !longPressFired else { return [] }
        let elapsed = nowMs - downTimeMs

        if mode == .mousePointer && phase == .secondTapHoldPending && elapsed >= Self.dragHoldEngageMs {
            phase = .tapAndHoldDragging
            leftButtonHeld = true
            return [
                .triggerHapticDragLock,
                .mouseButton(button: .left, pressed: true, point: nil),
            ]
        }

        if phase == .singleTouchPending && elapsed >= Self.longPressThresholdMs {
            longPressFired = true
            phase = .idle
            let targetPt: ViewportPoint? = (mode == .directTouch) ? downPoint : nil
            return [
                .triggerHapticLongPress,
                .click(button: .right, point: targetPt),
            ]
        }
        return []
    }

    /// 单指抬起事件处理。
    public mutating func onSingleTouchUp(
        point: ViewportPoint,
        nowMs: Int64,
        mode: SessionInteractionMode
    ) -> [PointerGestureOutput] {
        defer { lastMoveTimeMs = nowMs }

        if leftButtonHeld {
            leftButtonHeld = false
            phase = .idle
            let releasePt: ViewportPoint? = (mode == .directTouch) ? point : nil
            return [.mouseButton(button: .left, pressed: false, point: releasePt)]
        }

        if longPressFired {
            longPressFired = false
            phase = .idle
            return []
        }

        guard mode != .viewOnly else {
            phase = .idle
            return []
        }

        switch phase {
        case .singleTouchPending:
            if mode == .directTouch {
                let dtFromFirst = nowMs - firstTapUpTimeMs
                let distFromFirst = hypot(point.x - firstTapUpPoint.x, point.y - firstTapUpPoint.y)
                if dtFromFirst <= Self.doubleTapWindowMs && distFromFirst <= Self.doubleTapSlopPts {
                    // 第一次轻点已发出第 1 击，此处仅补发第 2 击（由被控端按双击时间窗识别为标准双击），根除误发 3 击。
                    firstTapUpTimeMs = -10_000
                    phase = .idle
                    return [.click(button: .left, point: point)]
                }
                firstTapUpPoint = point
                firstTapUpTimeMs = nowMs
                phase = .idle
                return [.click(button: .left, point: point)]
            } else {
                firstTapUpPoint = point
                firstTapUpTimeMs = nowMs
                phase = .awaitingSecondTap
                return [.click(button: .left, point: nil)]
            }

        case .secondTapHoldPending:
            // 第二次轻点迅速抬起：因为第一次轻点已发过单击，此处补发第二次单击或标准双击指令。
            firstTapUpTimeMs = -10_000
            phase = .idle
            return [.click(button: .left, point: nil)]

        default:
            phase = .idle
            return []
        }
    }

    /// 双指轻点触发右键单击（仅指针模式下生效）。
    public mutating func onTwoFingerTap(mode: SessionInteractionMode) -> [PointerGestureOutput] {
        var outputs = cancelOrInterrupt()
        if mode == .mousePointer {
            outputs.append(.click(button: .right, point: nil))
        }
        return outputs
    }

    /// 双指手势仲裁：根据缩放比变化量与双指质心同向位移自动区分「画布捏合缩放」与「鼠标平滑滚轮」。
    public mutating func onTwoFingerGesture(
        scaleDelta: Double,
        centroidDeltaX: Double,
        centroidDeltaY: Double,
        focalPoint: ViewportPoint,
        mode: SessionInteractionMode
    ) -> [PointerGestureOutput] {
        var outputs: [PointerGestureOutput] = []
        if leftButtonHeld {
            outputs.append(.mouseButton(button: .left, pressed: false, point: nil))
            leftButtonHeld = false
        }
        phase = .twoFingerActive

        let pinchMagnitude = abs(scaleDelta - 1.0)
        let panMagnitude = hypot(centroidDeltaX, centroidDeltaY)

        // 兼容 120Hz ProMotion（单帧 8.3ms 微幅缩放）：
        // 只要存在可观测缩放变化且缩放趋势占优（`pinchMagnitude >= 0.006` 或 `pinchMagnitude * 180 >= panMagnitude`）即优先画布缩放，
        // 避免平滑捏合时被 8.3ms 小帧误判成远端滚轮。
        if mode == .viewOnly || pinchMagnitude >= 0.012 || (pinchMagnitude >= 0.005 && pinchMagnitude * 180.0 >= panMagnitude) {
            if pinchMagnitude > 0.0015 {
                outputs.append(.pinchZoom(scaleDelta: scaleDelta, focalPoint: focalPoint))
            }
            if mode == .viewOnly && panMagnitude > 1.0 {
                outputs.append(.panViewport(deltaX: centroidDeltaX, deltaY: centroidDeltaY))
            }
            return outputs
        }

        // 双指同向平行滑动：转换为高分辨率鼠标滚轮事件（指尖上滑查看下方内容，对齐触控板自然滚动习惯）。
        let wheelX = Int32((centroidDeltaX * 2.5).rounded())
        let wheelY = Int32((centroidDeltaY * 2.5).rounded())
        if wheelX != 0 || wheelY != 0 {
            outputs.append(.wheel(deltaX: wheelX, deltaY: wheelY, highResolution: true))
        }
        return outputs
    }

    /// 手势取消、系统中断、切换模式或退后台时强制收敛状态并确保释放左键。
    public mutating func cancelOrInterrupt() -> [PointerGestureOutput] {
        phase = .idle
        longPressFired = false
        if leftButtonHeld {
            leftButtonHeld = false
            return [.mouseButton(button: .left, pressed: false, point: nil)]
        }
        return []
    }
}
