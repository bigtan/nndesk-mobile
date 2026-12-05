// @author kongweiguang
package com.nndesk.mobile.ui.session

import android.os.SystemClock
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import com.nndesk.mobile.bridge.RemoteMouseButton
import com.nndesk.mobile.bridge.RemoteSessionController
import com.nndesk.mobile.bridge.SessionInteractionMode
import kotlin.math.hypot
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 远程桌面三态触控与蓝牙/USB 物理键鼠统一交互引擎（`TouchGestureEngine`）：
 * 1. **鼠标指针模式（`POINTER`）**：单指速度加速度曲线 + 0ms 光标跟手 + 双击按住拖拽 + 双指/长按右键 + 双指滚轮；
 * 2. **触屏直点模式（`TOUCH`）**：有效视口绝对坐标直点 + 单指拖拽 + 长按右键 + 双指缩放/滚轮；
 * 3. **观看模式（`VIEW_ONLY`）**：完全阻断发往远端的键鼠事件，仅开放放大平移与双指无级缩放；
 * 4. **蓝牙/USB 物理键鼠直通**：委托 [handleExternalMousePointerEvent] 与 [handleHardwareKeyEvent] 零延迟直通。
 */
@Composable
fun TouchGestureEngine(
    controller: RemoteSessionController,
    interactionMode: SessionInteractionMode,
    canSendRemoteInput: Boolean,
    activeDisplayId: Int,
    geometry: SessionViewportGeometry,
    cursorU: Float,
    cursorV: Float,
    activeModifiersMask: Int,
    canvasFocusRequester: FocusRequester,
    onCursorMoved: (Float, Float) -> Unit,
    onTransformChanged: (ViewportTransform) -> Unit,
    onRemoteClickCompleted: () -> Unit,
    onDirectTouchTapRipple: (Float, Float) -> Unit,
    onExternalMouseDetected: () -> Unit,
    onExternalKeyboardDetected: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current.density
    val haptics = LocalHapticFeedback.current

    val latestController = rememberUpdatedState(controller)
    val latestMode = rememberUpdatedState(interactionMode)
    val latestCanSend = rememberUpdatedState(canSendRemoteInput && interactionMode != SessionInteractionMode.VIEW_ONLY)
    val latestDisplayId = rememberUpdatedState(activeDisplayId)
    val latestGeometry = rememberUpdatedState(geometry)
    val latestCursorU = rememberUpdatedState(cursorU)
    val latestCursorV = rememberUpdatedState(cursorV)
    val latestModMask = rememberUpdatedState(activeModifiersMask)
    val latestOnCursorMoved = rememberUpdatedState(onCursorMoved)
    val latestOnTransformChanged = rememberUpdatedState(onTransformChanged)
    val latestOnRemoteClickCompleted = rememberUpdatedState(onRemoteClickCompleted)
    val latestOnTapRipple = rememberUpdatedState(onDirectTouchTapRipple)
    val latestOnExtMouse = rememberUpdatedState(onExternalMouseDetected)
    val latestOnExtKeyboard = rememberUpdatedState(onExternalKeyboardDetected)

    val trackpadMachine = remember { TrackpadSingleFingerMachine() }
    val wheelAccumulator = remember { WheelScrollAccumulator() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .focusRequester(canvasFocusRequester)
            .focusable()
            .onPreviewKeyEvent { keyEvent ->
                handleHardwareKeyEvent(
                    nativeEvent = keyEvent.nativeKeyEvent,
                    canSend = latestCanSend.value,
                    baseModifiersMask = latestModMask.value,
                    controller = latestController.value,
                    onExternalKeyboard = latestOnExtKeyboard.value,
                )
            }
            .pointerInput(interactionMode) {
                coroutineScope {
                    var singleTapFlushJob: Job? = null
                    var holdCheckJob: Job? = null
                    var prevMouseButtons = PointerButtons(0)

                    var twoFingerActive = false
                    var maxTouchCountInGesture = 0
                    var twoFingerDownTimeMs = 0L
                    var initialSpanPx = 0f
                    var prevSpanPx = 0f
                    var initialCentroidX = 0f
                    var initialCentroidY = 0f
                    var prevCentroidX = 0f
                    var prevCentroidY = 0f
                    var twoFingerIntent = TwoFingerIntent.Undecided

                    var directTouchActive = false
                    var directTouchDragging = false
                    var directTouchLongPressed = false
                    var directDownX = 0f
                    var directDownY = 0f
                    var prevDirectX = 0f
                    var prevDirectY = 0f

                    fun dispatchTrackpadActions(actions: List<TrackpadAction>) {
                        if (actions.isEmpty()) return
                        val ctrl = latestController.value
                        val dispId = latestDisplayId.value
                        val allowRemote = latestCanSend.value
                        for (act in actions) {
                            when (act) {
                                is TrackpadAction.MoveCursor -> {
                                    latestOnCursorMoved.value(act.u, act.v)
                                    val geo = latestGeometry.value
                                    if (geo.transform.isZoomed) {
                                        val nextTf = geo.followCursorInZoomedViewport(act.u, act.v)
                                        if (nextTf != geo.transform) {
                                            latestOnTransformChanged.value(nextTf)
                                        }
                                    }
                                    if (allowRemote) {
                                        ctrl.sendMouseMoveUnit(dispId, act.u, act.v)
                                    }
                                }
                                is TrackpadAction.ClickButton -> {
                                    if (allowRemote) {
                                        val remoteBtn = act.button.toBridgeButton()
                                        val u = latestCursorU.value
                                        val v = latestCursorV.value
                                        repeat(act.count) {
                                            ctrl.sendMouseButtonUnit(remoteBtn, true, dispId, u, v)
                                            ctrl.sendMouseButtonUnit(remoteBtn, false, dispId, u, v)
                                        }
                                        latestOnRemoteClickCompleted.value()
                                    }
                                }
                                is TrackpadAction.SetLeftButtonPressed -> {
                                    if (allowRemote || !act.pressed) {
                                        ctrl.sendMouseButtonUnit(
                                            button = RemoteMouseButton.LEFT,
                                            pressed = act.pressed,
                                            displayId = dispId,
                                            xUnit = latestCursorU.value,
                                            yUnit = latestCursorV.value,
                                        )
                                        if (!act.pressed && allowRemote) {
                                            latestOnRemoteClickCompleted.value()
                                        }
                                    }
                                }
                                TrackpadAction.TriggerLongPressHaptic -> {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                            }
                        }
                    }

                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val firstChange = event.changes.firstOrNull() ?: continue

                            if (firstChange.type == PointerType.Mouse) {
                                prevMouseButtons = handleExternalMousePointerEvent(
                                    event = event,
                                    firstChange = firstChange,
                                    prevButtons = prevMouseButtons,
                                    canSendRemote = latestCanSend.value,
                                    displayId = latestDisplayId.value,
                                    geometry = latestGeometry.value,
                                    fallbackCursorU = latestCursorU.value,
                                    fallbackCursorV = latestCursorV.value,
                                    controller = latestController.value,
                                    onCursorMoved = latestOnCursorMoved.value,
                                    onClickCompleted = latestOnRemoteClickCompleted.value,
                                    onExternalMouseDetected = latestOnExtMouse.value,
                                )
                                continue
                            }

                            val pressedChanges = event.changes.filter { it.pressed }
                            val pointerCount = pressedChanges.size
                            val nowMs = SystemClock.uptimeMillis()
                            val mode = latestMode.value
                            val pureMode = mode.toPureMode()
                            val geo = latestGeometry.value
                            val ctrl = latestController.value
                            val dispId = latestDisplayId.value
                            val allowRemote = latestCanSend.value

                            if (pointerCount > maxTouchCountInGesture) {
                                maxTouchCountInGesture = pointerCount
                            }

                            if (pointerCount == 0) {
                                holdCheckJob?.cancel()
                                holdCheckJob = null

                                if (twoFingerActive) {
                                    if (mode == SessionInteractionMode.POINTER &&
                                        allowRemote &&
                                        maxTouchCountInGesture == 2 &&
                                        twoFingerIntent == TwoFingerIntent.Undecided &&
                                        (nowMs - twoFingerDownTimeMs) <= TWO_FINGER_TAP_MAX_MS
                                    ) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        val u = latestCursorU.value
                                        val v = latestCursorV.value
                                        ctrl.sendMouseButtonUnit(RemoteMouseButton.RIGHT, true, dispId, u, v)
                                        ctrl.sendMouseButtonUnit(RemoteMouseButton.RIGHT, false, dispId, u, v)
                                        latestOnRemoteClickCompleted.value()
                                    }
                                    if (twoFingerIntent == TwoFingerIntent.CanvasZoomPan) {
                                        val snapped = SessionViewportGeometry.snapNearIdentityTransform(geo.transform)
                                        if (snapped != geo.transform) {
                                            latestOnTransformChanged.value(snapped)
                                        }
                                    }
                                    twoFingerActive = false
                                    twoFingerIntent = TwoFingerIntent.Undecided
                                    wheelAccumulator.reset()
                                } else if (mode == SessionInteractionMode.POINTER) {
                                    dispatchTrackpadActions(trackpadMachine.onUp(nowMs))
                                    if (trackpadMachine.hasPendingSingleTap) {
                                        singleTapFlushJob?.cancel()
                                        singleTapFlushJob = launch {
                                            delay(TrackpadSingleFingerMachine.DOUBLE_TAP_TIMEOUT_MS)
                                            dispatchTrackpadActions(
                                                trackpadMachine.flushPendingSingleTap(SystemClock.uptimeMillis()),
                                            )
                                        }
                                    }
                                } else if (mode == SessionInteractionMode.TOUCH && directTouchActive) {
                                    if (directTouchDragging) {
                                        ctrl.sendMouseButton(RemoteMouseButton.LEFT, false, dispId)
                                        if (allowRemote) latestOnRemoteClickCompleted.value()
                                    } else if (!directTouchLongPressed && allowRemote) {
                                        geo.containerToNormalized(directDownX, directDownY, false)?.let { norm ->
                                            latestOnTapRipple.value(directDownX, directDownY)
                                            ctrl.sendMouseMove(dispId, norm.x, norm.y)
                                            ctrl.sendMouseButton(RemoteMouseButton.LEFT, true, dispId, norm.x, norm.y)
                                            ctrl.sendMouseButton(RemoteMouseButton.LEFT, false, dispId, norm.x, norm.y)
                                            latestOnRemoteClickCompleted.value()
                                        }
                                    }
                                }

                                directTouchActive = false
                                directTouchDragging = false
                                directTouchLongPressed = false
                                maxTouchCountInGesture = 0
                                event.changes.forEach { it.consume() }
                                continue
                            }

                            if (pointerCount >= 2) {
                                holdCheckJob?.cancel()
                                holdCheckJob = null
                                singleTapFlushJob?.cancel()
                                dispatchTrackpadActions(trackpadMachine.cancel())
                                if (directTouchDragging) {
                                    ctrl.sendMouseButton(RemoteMouseButton.LEFT, false, dispId)
                                    directTouchDragging = false
                                }
                                directTouchActive = false

                                val p0 = pressedChanges[0].position
                                val p1 = pressedChanges[1].position
                                val span = hypot(p1.x - p0.x, p1.y - p0.y)
                                val cx = (p0.x + p1.x) * 0.5f
                                val cy = (p0.y + p1.y) * 0.5f

                                if (!twoFingerActive) {
                                    twoFingerActive = true
                                    twoFingerDownTimeMs = nowMs
                                    initialSpanPx = span
                                    prevSpanPx = span
                                    initialCentroidX = cx
                                    initialCentroidY = cy
                                    prevCentroidX = cx
                                    prevCentroidY = cy
                                    twoFingerIntent = TwoFingerIntent.Undecided
                                    wheelAccumulator.reset()
                                } else {
                                    val travel = hypot(cx - initialCentroidX, cy - initialCentroidY)
                                    if (twoFingerIntent == TwoFingerIntent.Undecided) {
                                        twoFingerIntent = TwoFingerGestureArbiter.resolve(
                                            mode = pureMode,
                                            initialSpanPx = initialSpanPx,
                                            currentSpanPx = span,
                                            centroidTravelPx = travel,
                                            density = density,
                                        )
                                    }

                                    val dx = cx - prevCentroidX
                                    val dy = cy - prevCentroidY
                                    when (twoFingerIntent) {
                                        TwoFingerIntent.CanvasZoomPan -> {
                                            val zoomMul = if (prevSpanPx > 4f && span > 4f) span / prevSpanPx else 1f
                                            latestOnTransformChanged.value(
                                                geo.applyPinchAndPan(cx, cy, zoomMul, dx, dy),
                                            )
                                        }
                                        TwoFingerIntent.WheelScroll -> {
                                            if (allowRemote) {
                                                if (mode == SessionInteractionMode.TOUCH) {
                                                    geo.containerToNormalized(cx, cy, true)?.let { norm ->
                                                        ctrl.sendMouseMove(dispId, norm.x, norm.y)
                                                    }
                                                }
                                                wheelAccumulator.consumePanDelta(dx, dy, density)?.let { step ->
                                                    ctrl.sendMouseWheel(step.first, step.second, highRes = true)
                                                }
                                            }
                                        }
                                        TwoFingerIntent.Undecided -> Unit
                                    }
                                    prevSpanPx = span
                                    prevCentroidX = cx
                                    prevCentroidY = cy
                                }
                                event.changes.forEach { it.consume() }
                                continue
                            }

                            if (twoFingerActive) {
                                event.changes.forEach { it.consume() }
                                continue
                            }

                            val finger = pressedChanges[0]
                            val x = finger.position.x
                            val y = finger.position.y

                            when (mode) {
                                SessionInteractionMode.POINTER -> {
                                    if (!finger.previousPressed) {
                                        singleTapFlushJob?.cancel()
                                        dispatchTrackpadActions(trackpadMachine.onDown(x, y, nowMs))
                                        holdCheckJob?.cancel()
                                        holdCheckJob = launch {
                                            delay(TrackpadSingleFingerMachine.DOUBLE_TAP_HOLD_LOCK_MS + 5L)
                                            dispatchTrackpadActions(
                                                trackpadMachine.onHoldTimeoutCheck(SystemClock.uptimeMillis()),
                                            )
                                            val remaining = TrackpadSingleFingerMachine.LONG_PRESS_TIMEOUT_MS -
                                                TrackpadSingleFingerMachine.DOUBLE_TAP_HOLD_LOCK_MS
                                            delay(remaining)
                                            dispatchTrackpadActions(
                                                trackpadMachine.onHoldTimeoutCheck(SystemClock.uptimeMillis()),
                                            )
                                        }
                                    } else {
                                        val moveActions = trackpadMachine.onMove(
                                            x = x,
                                            y = y,
                                            nowMs = nowMs,
                                            density = density,
                                            currentCursorU = latestCursorU.value,
                                            currentCursorV = latestCursorV.value,
                                            remoteWidth = geo.remoteWidth,
                                            remoteHeight = geo.remoteHeight,
                                        )
                                        if (moveActions.isNotEmpty()) {
                                            holdCheckJob?.cancel()
                                            dispatchTrackpadActions(moveActions)
                                        }
                                    }
                                }

                                SessionInteractionMode.TOUCH -> {
                                    if (!finger.previousPressed) {
                                        if (geo.containerToNormalized(x, y, clampToBounds = false) != null) {
                                            directTouchActive = true
                                            directTouchDragging = false
                                            directTouchLongPressed = false
                                            directDownX = x
                                            directDownY = y
                                            holdCheckJob?.cancel()
                                            holdCheckJob = launch {
                                                delay(DIRECT_TOUCH_LONG_PRESS_MS)
                                                if (directTouchActive && !directTouchDragging && latestCanSend.value) {
                                                    directTouchLongPressed = true
                                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    latestGeometry.value
                                                        .containerToNormalized(directDownX, directDownY, true)
                                                        ?.let { norm ->
                                                            val c = latestController.value
                                                            val dId = latestDisplayId.value
                                                            c.sendMouseMove(dId, norm.x, norm.y)
                                                            c.sendMouseButton(RemoteMouseButton.RIGHT, true, dId, norm.x, norm.y)
                                                            c.sendMouseButton(RemoteMouseButton.RIGHT, false, dId, norm.x, norm.y)
                                                            latestOnRemoteClickCompleted.value()
                                                        }
                                                }
                                            }
                                        }
                                    } else if (directTouchActive && !directTouchLongPressed) {
                                        val dist = hypot(x - directDownX, y - directDownY)
                                        if (!directTouchDragging && dist > 8f * density && allowRemote) {
                                            holdCheckJob?.cancel()
                                            directTouchDragging = true
                                            geo.containerToNormalized(directDownX, directDownY, true)?.let { start ->
                                                ctrl.sendMouseMove(dispId, start.x, start.y)
                                                ctrl.sendMouseButton(RemoteMouseButton.LEFT, true, dispId, start.x, start.y)
                                            }
                                        }
                                        if (directTouchDragging && allowRemote) {
                                            geo.containerToNormalized(x, y, clampToBounds = true)?.let { cur ->
                                                ctrl.sendMouseMove(dispId, cur.x, cur.y)
                                            }
                                        }
                                    }
                                }

                                SessionInteractionMode.VIEW_ONLY -> {
                                    if (!finger.previousPressed) {
                                        prevDirectX = x
                                        prevDirectY = y
                                    } else if (geo.transform.isZoomed) {
                                        latestOnTransformChanged.value(
                                            geo.applyPinchAndPan(x, y, 1f, x - prevDirectX, y - prevDirectY),
                                        )
                                        prevDirectX = x
                                        prevDirectY = y
                                    }
                                }
                            }
                            event.changes.forEach { it.consume() }
                        }
                    }
                }
            },
    ) {
        content()
    }
}

private const val TWO_FINGER_TAP_MAX_MS: Long = 230L
private const val DIRECT_TOUCH_LONG_PRESS_MS: Long = 450L
