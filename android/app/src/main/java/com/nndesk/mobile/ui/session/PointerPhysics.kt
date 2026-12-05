// @author kongweiguang
package com.nndesk.mobile.ui.session

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 远控会话三大触控操控模式：
 * - [Trackpad]：默认推荐鼠标指针模式（任意位置相对滑动 + 加速度曲线 + 0ms 本地光标 + 双击按住拖拽）；
 * - [DirectTouch]：触屏直点模式（落点归一化直达 + 单指拖拽 + 长按右键 + 双指缩放/滚轮）；
 * - [ViewOnly]：观看模式防误触锁（阻断一切远端键鼠事件，仅开放画布缩放与平移）。
 */
enum class SessionControlMode {
    Trackpad,
    DirectTouch,
    ViewOnly,
}

/**
 * 协议对齐的鼠标按键类型（覆盖标准左/右/中键及外接五键鼠标前/后侧键）。
 */
enum class SessionMouseButton {
    Left,
    Right,
    Middle,
    Back,
    Forward,
}

/**
 * 鼠标指针模式（Trackpad）的速度感知加速度曲线与亚像素累积器：
 * - 低速精细区（`< 40 dp/s`）：增益下探至 `0.60x`，配合亚像素余数累积实现 `1px` 级微调点窗口关闭按钮；
 * - 中速常规区（`40..300 dp/s`）：连续平滑幂函数过渡，无任何阶跃突变感；
 * - 高速跨屏区（`> 300 dp/s`）：增益平滑拉升至 `3.35x` 上限，单拇指一划即可轻松横跨 2K/4K 大屏。
 */
class PointerAccelerationCurve(
    var sensitivity: Float = 1.0f,
) {
    private var remainderRemoteX: Float = 0f
    private var remainderRemoteY: Float = 0f

    /**
     * 单步位移结算结果：同时提供更新后的 `[0, 1]` 光标单位坐标与远端整数像素相对增量。
     */
    data class StepResult(
        val cursorU: Float,
        val cursorV: Float,
        val deltaRemotePxX: Int,
        val deltaRemotePxY: Int,
        val appliedGain: Float,
    )

    /**
     * 根据手指像素位移 `(fingerDxPx, fingerDyPx)` 与帧间隔 `dtMs` 计算加速后的光标新位置与整数像素增量。
     */
    fun advance(
        currentCursorU: Float,
        currentCursorV: Float,
        fingerDxPx: Float,
        fingerDyPx: Float,
        dtMs: Long,
        density: Float,
        remoteWidth: Int,
        remoteHeight: Int,
    ): StepResult {
        val safeW = max(remoteWidth, 1)
        val safeH = max(remoteHeight, 1)
        val safeDensity = if (density.isFinite() && density > 0f) density else 2.75f
        if (!fingerDxPx.isFinite() || !fingerDyPx.isFinite() ||
            (fingerDxPx == 0f && fingerDyPx == 0f)
        ) {
            return StepResult(
                cursorU = currentCursorU.coerceIn(0f, 1f),
                cursorV = currentCursorV.coerceIn(0f, 1f),
                deltaRemotePxX = 0,
                deltaRemotePxY = 0,
                appliedGain = MIN_GAIN,
            )
        }

        val dxDp = fingerDxPx / safeDensity
        val dyDp = fingerDyPx / safeDensity
        val distDp = hypot(dxDp, dyDp)
        val clampedDtSec = (dtMs.coerceIn(4L, 120L)).toFloat() / 1000f
        val speedDpPerSec = distDp / clampedDtSec

        val gain = computeGain(speedDpPerSec) * sensitivity.coerceIn(0.3f, 2.5f)

        // 将 1dp 基准映射为远端约 1.45 像素（1080p 下约合直觉触控板行程，4K 下按长边温和补偿）
        val resolutionScale = (max(safeW, safeH).toFloat() / 1920f).coerceIn(0.85f, 1.85f)
        val rawRemoteDx = dxDp * BASE_REMOTE_PX_PER_DP * resolutionScale * gain + remainderRemoteX
        val rawRemoteDy = dyDp * BASE_REMOTE_PX_PER_DP * resolutionScale * gain + remainderRemoteY

        val intDx = rawRemoteDx.toInt()
        val intDy = rawRemoteDy.toInt()
        remainderRemoteX = rawRemoteDx - intDx.toFloat()
        remainderRemoteY = rawRemoteDy - intDy.toFloat()

        val nextU = (currentCursorU + rawRemoteDx.minus(remainderRemoteX) / safeW.toFloat()).coerceIn(0f, 1f)
        val nextV = (currentCursorV + rawRemoteDy.minus(remainderRemoteY) / safeH.toFloat()).coerceIn(0f, 1f)

        return StepResult(
            cursorU = nextU,
            cursorV = nextV,
            deltaRemotePxX = intDx.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()),
            deltaRemotePxY = intDy.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()),
            appliedGain = gain,
        )
    }

    /**
     * 清空亚像素累积余数（在手指重新按下开启新手势序列或切换模式时调用）。
     */
    fun reset() {
        remainderRemoteX = 0f
        remainderRemoteY = 0f
    }

    companion object {
        const val MIN_GAIN: Float = 0.60f
        const val MAX_GAIN: Float = 3.35f
        private const val LOW_SPEED_DP_S: Float = 38f
        private const val HIGH_SPEED_DP_S: Float = 560f
        private const val BASE_REMOTE_PX_PER_DP: Float = 1.45f

        /**
         * 计算给定手指速度（`dp/s`）下的平滑加速度增益因子，严格单调不减且全定义域连续。
         */
        fun computeGain(speedDpPerSec: Float): Float {
            if (!speedDpPerSec.isFinite() || speedDpPerSec <= LOW_SPEED_DP_S) {
                val ratio = (speedDpPerSec.coerceAtLeast(0f) / LOW_SPEED_DP_S).coerceIn(0f, 1f)
                return MIN_GAIN + (0.88f - MIN_GAIN) * ratio
            }
            if (speedDpPerSec >= HIGH_SPEED_DP_S) {
                return MAX_GAIN
            }
            val t = ((speedDpPerSec - LOW_SPEED_DP_S) / (HIGH_SPEED_DP_S - LOW_SPEED_DP_S)).coerceIn(0f, 1f)
            val curved = t.pow(0.82f)
            return 0.88f + (MAX_GAIN - 0.88f) * curved
        }
    }
}

/**
 * 双指同向滑动平滑滚轮累积器：
 * 按协议高精度微步（`120` 微步 = `1` 标准刻度）保留浮点余数，使慢速阅读网页如原生列表般顺滑。
 */
class WheelScrollAccumulator(
    private val dpPerWheelNotch: Float = 34f,
) {
    private var remainderMicroX: Float = 0f
    private var remainderMicroY: Float = 0f

    /**
     * 输入双指中心位移 `(dxPx, dyPx)`，返回 `(deltaX, deltaY)` 高精度滚轮微步；不足 1 微步时暂存余数返回 `null`。
     */
    fun consumePanDelta(
        dxPx: Float,
        dyPx: Float,
        density: Float,
    ): Pair<Int, Int>? {
        if (!dxPx.isFinite() || !dyPx.isFinite()) return null
        val safeDensity = if (density.isFinite() && density > 0f) density else 2.75f
        val scale = MICRO_STEPS_PER_NOTCH / (dpPerWheelNotch * safeDensity)

        val totalX = dxPx * scale + remainderMicroX
        val totalY = dyPx * scale + remainderMicroY
        val outX = totalX.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        val outY = totalY.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        remainderMicroX = totalX - outX.toFloat()
        remainderMicroY = totalY - outY.toFloat()

        if (outX == 0 && outY == 0) return null
        return outX to outY
    }

    /**
     * 手势结束或切换捏合缩放时清空滚轮微步余数。
     */
    fun reset() {
        remainderMicroX = 0f
        remainderMicroY = 0f
    }

    companion object {
        const val MICRO_STEPS_PER_NOTCH: Float = 120f
    }
}

/**
 * 双指手势意图仲裁器：区分「双指同向平滑滚轮」与「双指捏合无级缩放画布」。
 * - 双指间距变化超过 `pinchSpanSlopPx`（或开合比例变化 `> 11%`）时锁定为画布缩放平移；
 * - 双指保持平行同向移动超过 `scrollMoveSlopPx` 时锁定为远端平滑滚轮（观看模式下始终用于画布平移缩放）。
 */
enum class TwoFingerIntent {
    Undecided,
    WheelScroll,
    CanvasZoomPan,
}

object TwoFingerGestureArbiter {
    /**
     * 根据初始双指间距、当前双指间距及双指中心累计位移判定双指手势意图。
     */
    fun resolve(
        mode: SessionControlMode,
        initialSpanPx: Float,
        currentSpanPx: Float,
        centroidTravelPx: Float,
        density: Float,
    ): TwoFingerIntent {
        if (mode == SessionControlMode.ViewOnly) {
            return TwoFingerIntent.CanvasZoomPan
        }
        val safeDensity = if (density.isFinite() && density > 0f) density else 2.75f
        val pinchSlopPx = 16f * safeDensity
        val scrollSlopPx = 9f * safeDensity
        val spanDelta = abs(currentSpanPx - initialSpanPx)
        val spanRatioDelta = if (initialSpanPx > 1f) {
            abs(currentSpanPx / initialSpanPx - 1f)
        } else {
            0f
        }
        if (spanDelta >= pinchSlopPx || spanRatioDelta >= 0.13f) {
            return TwoFingerIntent.CanvasZoomPan
        }
        if (centroidTravelPx >= scrollSlopPx) {
            return TwoFingerIntent.WheelScroll
        }
        return TwoFingerIntent.Undecided
    }
}

/**
 * 鼠标指针模式（Trackpad）确定性手势状态机输出动作：
 * 彻底解耦手势时序判定与 Compose 协程调度，确保「单击 / 双击 / 双击第二下按住拖拽 / 长按右键」零冲突可测。
 */
sealed interface TrackpadAction {
    data class MoveCursor(val u: Float, val v: Float, val dxRemote: Int, val dyRemote: Int) : TrackpadAction
    data class ClickButton(val button: SessionMouseButton, val count: Int = 1) : TrackpadAction
    data class SetLeftButtonPressed(val pressed: Boolean) : TrackpadAction
    data object TriggerLongPressHaptic : TrackpadAction
}

/**
 * 鼠标指针模式单指手势状态机（对标网易 UU 远程手机端天花板手感）：
 * 1. 单指轻点后进入短暂双击观察窗（`DOUBLE_TAP_TIMEOUT_MS`），超时未按第二下则立即触发左键单击；
 * 2. 若在观察窗内按下第二指：
 *    - 紧接着滑动或长按保持 -> **仅下发一次 `Left Pressed` 进入顺手拖拽态**（框选文件/拖窗口标题栏绝不误触双击最大化！）；
 *    - 若未拖动直接松开第二指 -> 立即补发完整左键双击（秒开桌面文件夹/图标）；
 * 3. 单指原地按住满 `LONG_PRESS_TIMEOUT_MS` -> 伴随触觉反馈触发右键单击；
 * 4. 任何中断、切后台或切观看模式时若处于拖拽按住态，必定补发 `SetLeftButtonPressed(false)` 严防左键卡死。
 */
class TrackpadSingleFingerMachine(
    private val curve: PointerAccelerationCurve = PointerAccelerationCurve(),
) {
    private enum class State {
        Idle,
        FirstDown,
        WaitingSecondDown,
        SecondDownPending,
        LeftDragging,
        MovingPointer,
        LongPressedConsumed,
    }

    private var state: State = State.Idle
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var downTimeMs: Long = 0L
    private var lastMoveTimeMs: Long = 0L
    private var firstTapUpTimeMs: Long = 0L

    val isLeftButtonHeld: Boolean get() = state == State.LeftDragging
    val hasPendingSingleTap: Boolean get() = state == State.WaitingSecondDown

    /**
     * 处理单指按下事件；若命中双击窗口则进入 `SecondDownPending` 准备双击或按住拖拽。
     */
    fun onDown(x: Float, y: Float, nowMs: Long): List<TrackpadAction> {
        curve.reset()
        val actions = mutableListOf<TrackpadAction>()
        if (state == State.WaitingSecondDown && (nowMs - firstTapUpTimeMs) <= DOUBLE_TAP_TIMEOUT_MS) {
            state = State.SecondDownPending
        } else {
            if (state == State.WaitingSecondDown) {
                actions += TrackpadAction.ClickButton(SessionMouseButton.Left, count = 1)
            } else if (state == State.LeftDragging) {
                actions += TrackpadAction.SetLeftButtonPressed(false)
            }
            state = State.FirstDown
        }
        downX = x
        downY = y
        lastX = x
        lastY = y
        downTimeMs = nowMs
        lastMoveTimeMs = nowMs
        return actions
    }

    /**
     * 处理单指移动事件：驱动速度加速度曲线更新 0ms 光标，并在第二击拖动时无缝拉起左键拖拽。
     */
    fun onMove(
        x: Float,
        y: Float,
        nowMs: Long,
        density: Float,
        currentCursorU: Float,
        currentCursorV: Float,
        remoteWidth: Int,
        remoteHeight: Int,
    ): List<TrackpadAction> {
        val safeDensity = if (density.isFinite() && density > 0f) density else 2.75f
        val slopPx = TAP_SLOP_DP * safeDensity
        val totalDist = hypot(x - downX, y - downY)
        val actions = mutableListOf<TrackpadAction>()

        when (state) {
            State.FirstDown -> {
                if (totalDist > slopPx) {
                    state = State.MovingPointer
                } else {
                    return emptyList()
                }
            }
            State.SecondDownPending -> {
                if (totalDist > slopPx * 0.75f) {
                    state = State.LeftDragging
                    actions += TrackpadAction.TriggerLongPressHaptic
                    actions += TrackpadAction.SetLeftButtonPressed(true)
                } else {
                    return emptyList()
                }
            }
            State.MovingPointer, State.LeftDragging -> Unit
            State.Idle, State.WaitingSecondDown, State.LongPressedConsumed -> return emptyList()
        }

        val dtMs = max(nowMs - lastMoveTimeMs, 4L)
        val step = curve.advance(
            currentCursorU = currentCursorU,
            currentCursorV = currentCursorV,
            fingerDxPx = x - lastX,
            fingerDyPx = y - lastY,
            dtMs = min(dtMs, 100L),
            density = safeDensity,
            remoteWidth = remoteWidth,
            remoteHeight = remoteHeight,
        )
        lastX = x
        lastY = y
        lastMoveTimeMs = nowMs
        actions += TrackpadAction.MoveCursor(
            u = step.cursorU,
            v = step.cursorV,
            dxRemote = step.deltaRemotePxX,
            dyRemote = step.deltaRemotePxY,
        )
        return actions
    }

    /**
     * 在手指按住静止期间由定时器驱动检查：
     * - `FirstDown` 满长按阈值 -> 触发触觉反馈 + 右键单击；
     * - `SecondDownPending` 满按住拖拽阈值 -> 无需先滑动也立即进入左键按住态并反馈震动。
     */
    fun onHoldTimeoutCheck(nowMs: Long): List<TrackpadAction> {
        val heldMs = nowMs - downTimeMs
        return when (state) {
            State.FirstDown -> {
                if (heldMs >= LONG_PRESS_TIMEOUT_MS) {
                    state = State.LongPressedConsumed
                    listOf(
                        TrackpadAction.TriggerLongPressHaptic,
                        TrackpadAction.ClickButton(SessionMouseButton.Right, count = 1),
                    )
                } else {
                    emptyList()
                }
            }
            State.SecondDownPending -> {
                if (heldMs >= DOUBLE_TAP_HOLD_LOCK_MS) {
                    state = State.LeftDragging
                    listOf(
                        TrackpadAction.TriggerLongPressHaptic,
                        TrackpadAction.SetLeftButtonPressed(true),
                    )
                } else {
                    emptyList()
                }
            }
            else -> emptyList()
        }
    }

    /**
     * 处理单指抬起事件。
     */
    fun onUp(nowMs: Long): List<TrackpadAction> {
        return when (state) {
            State.FirstDown -> {
                state = State.WaitingSecondDown
                firstTapUpTimeMs = nowMs
                emptyList()
            }
            State.SecondDownPending -> {
                state = State.Idle
                listOf(TrackpadAction.ClickButton(SessionMouseButton.Left, count = 2))
            }
            State.LeftDragging -> {
                state = State.Idle
                listOf(TrackpadAction.SetLeftButtonPressed(false))
            }
            State.MovingPointer, State.LongPressedConsumed -> {
                state = State.Idle
                emptyList()
            }
            State.Idle, State.WaitingSecondDown -> emptyList()
        }
    }

    /**
     * 当双击等待窗口到期而未按下第二指时调用，兑现暂存的单指左键单击。
     */
    fun flushPendingSingleTap(nowMs: Long): List<TrackpadAction> {
        if (state == State.WaitingSecondDown && (nowMs - firstTapUpTimeMs) >= DOUBLE_TAP_TIMEOUT_MS) {
            state = State.Idle
            return listOf(TrackpadAction.ClickButton(SessionMouseButton.Left, count = 1))
        }
        return emptyList()
    }

    /**
     * 当升级为双指手势、切换模式或生命周期中断时强制中止单指状态机；若处于左键拖拽态立即释放左键。
     */
    fun cancel(): List<TrackpadAction> {
        val wasDragging = state == State.LeftDragging
        state = State.Idle
        curve.reset()
        return if (wasDragging) {
            listOf(TrackpadAction.SetLeftButtonPressed(false))
        } else {
            emptyList()
        }
    }

    companion object {
        const val TAP_SLOP_DP: Float = 8f
        const val DOUBLE_TAP_TIMEOUT_MS: Long = 175L
        const val DOUBLE_TAP_HOLD_LOCK_MS: Long = 150L
        const val LONG_PRESS_TIMEOUT_MS: Long = 460L
    }
}
