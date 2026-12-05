// @author kongweiguang
package com.nndesk.mobile.ui.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PointerAccelerationCurve]、[WheelScrollAccumulator]、[TwoFingerGestureArbiter]
 * 与 [TrackpadSingleFingerMachine] 的外置 JVM 单元测试。
 */
class PointerPhysicsTest {

    @Test
    fun `pointer acceleration curve is monotonic and preserves subpixel slow precision`() {
        val slowGain = PointerAccelerationCurve.computeGain(15f)
        val midGain = PointerAccelerationCurve.computeGain(180f)
        val fastGain = PointerAccelerationCurve.computeGain(650f)

        assertTrue(slowGain in PointerAccelerationCurve.MIN_GAIN..0.88f)
        assertTrue(midGain > slowGain)
        assertTrue(fastGain > midGain)
        assertEquals(PointerAccelerationCurve.MAX_GAIN, fastGain, 0.001f)

        // 连续极微弱低速滑动（每次仅 0.35px @ density=3.0）应经由余数累积精准推进若干像素而不被截断归零
        val curve = PointerAccelerationCurve()
        var u = 0.5f
        var v = 0.5f
        var totalRemoteDx = 0
        repeat(16) {
            val step = curve.advance(
                currentCursorU = u,
                currentCursorV = v,
                fingerDxPx = 0.45f,
                fingerDyPx = 0f,
                dtMs = 16L,
                density = 3.0f,
                remoteWidth = 1920,
                remoteHeight = 1080,
            )
            u = step.cursorU
            v = step.cursorV
            totalRemoteDx += step.deltaRemotePxX
        }
        assertTrue("慢速微移累积应至少前进 1px 但不过冲: $totalRemoteDx", totalRemoteDx in 1..6)
        assertTrue(u > 0.5f)
    }

    @Test
    fun `trackpad single tap and double tap emit exact click counts`() {
        val machine = TrackpadSingleFingerMachine()

        // 单击 -> 等待超时兑现 1 次左键单击
        assertTrue(machine.onDown(100f, 100f, nowMs = 1_000L).isEmpty())
        assertTrue(machine.onUp(nowMs = 1_060L).isEmpty())
        assertTrue(machine.hasPendingSingleTap)
        val singleActions = machine.flushPendingSingleTap(nowMs = 1_260L)
        assertEquals(
            listOf(TrackpadAction.ClickButton(SessionMouseButton.Left, count = 1)),
            singleActions,
        )

        // 双击（第二下未拖动直接抬起）-> 立即下发双击，不滞留
        machine.onDown(200f, 200f, nowMs = 2_000L)
        machine.onUp(nowMs = 2_050L)
        machine.onDown(202f, 201f, nowMs = 2_140L)
        val doubleActions = machine.onUp(nowMs = 2_190L)
        assertEquals(
            listOf(TrackpadAction.ClickButton(SessionMouseButton.Left, count = 2)),
            doubleActions,
        )
    }

    @Test
    fun `trackpad double tap hold and drag presses left button once without premature click`() {
        val machine = TrackpadSingleFingerMachine()

        // 第 1 击轻点抬起
        machine.onDown(300f, 300f, nowMs = 5_000L)
        machine.onUp(nowMs = 5_050L)

        // 第 2 击按下并拖动：必须只触发震动 + Left Pressed(true) + MoveCursor，绝不能先发单击导致窗口最大化
        val down2 = machine.onDown(301f, 300f, nowMs = 5_130L)
        assertTrue(down2.isEmpty())

        val dragStart = machine.onMove(
            x = 345f,
            y = 320f,
            nowMs = 5_160L,
            density = 2.5f,
            currentCursorU = 0.5f,
            currentCursorV = 0.5f,
            remoteWidth = 1920,
            remoteHeight = 1080,
        )
        assertTrue(machine.isLeftButtonHeld)
        assertEquals(TrackpadAction.TriggerLongPressHaptic, dragStart[0])
        assertEquals(TrackpadAction.SetLeftButtonPressed(true), dragStart[1])
        assertTrue(dragStart[2] is TrackpadAction.MoveCursor)

        // 松手立即释放左键
        val up2 = machine.onUp(nowMs = 5_300L)
        assertFalse(machine.isLeftButtonHeld)
        assertEquals(listOf(TrackpadAction.SetLeftButtonPressed(false)), up2)
    }

    @Test
    fun `trackpad long press fires haptic right click and cancel releases held drag`() {
        val machine = TrackpadSingleFingerMachine()
        machine.onDown(400f, 400f, nowMs = 8_000L)
        val longPress = machine.onHoldTimeoutCheck(nowMs = 8_500L)
        assertEquals(
            listOf(
                TrackpadAction.TriggerLongPressHaptic,
                TrackpadAction.ClickButton(SessionMouseButton.Right, count = 1),
            ),
            longPress,
        )
        // 长按消费后松手不应补发左键点击
        assertTrue(machine.onUp(nowMs = 8_600L).isEmpty())

        // 模拟双击按住锁入拖拽后突遇多指打断或退后台取消 -> 必须补发释放左键
        machine.onDown(100f, 100f, nowMs = 9_000L)
        machine.onUp(nowMs = 9_040L)
        machine.onDown(100f, 100f, nowMs = 9_110L)
        val holdLock = machine.onHoldTimeoutCheck(nowMs = 9_280L)
        assertTrue(holdLock.contains(TrackpadAction.SetLeftButtonPressed(true)))
        assertTrue(machine.isLeftButtonHeld)

        val cancelActions = machine.cancel()
        assertFalse(machine.isLeftButtonHeld)
        assertEquals(listOf(TrackpadAction.SetLeftButtonPressed(false)), cancelActions)
    }

    @Test
    fun `two finger arbiter and wheel accumulator isolate scroll from pinch and view only`() {
        // 平行同向滑动 -> 滚轮
        assertEquals(
            TwoFingerIntent.WheelScroll,
            TwoFingerGestureArbiter.resolve(
                mode = SessionControlMode.Trackpad,
                initialSpanPx = 260f,
                currentSpanPx = 266f,
                centroidTravelPx = 42f,
                density = 2.75f,
            ),
        )

        // 张合距离显著增大 -> 画布缩放
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(
                mode = SessionControlMode.DirectTouch,
                initialSpanPx = 220f,
                currentSpanPx = 310f,
                centroidTravelPx = 30f,
                density = 2.75f,
            ),
        )

        // 观看模式下任何双指移动均归属本地画布缩放平移，严禁产生滚轮意图
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(
                mode = SessionControlMode.ViewOnly,
                initialSpanPx = 260f,
                currentSpanPx = 262f,
                centroidTravelPx = 80f,
                density = 2.75f,
            ),
        )

        val wheel = WheelScrollAccumulator(dpPerWheelNotch = 34f)
        val step = wheel.consumePanDelta(dxPx = 0f, dyPx = 34f * 2.75f, density = 2.75f)
        assertEquals(0 to 120, step)
    }
}
