// @author kongweiguang
package com.nndesk.mobile.ui.session

import android.view.InputDevice
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.isBackPressed
import androidx.compose.ui.input.pointer.isForwardPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import com.nndesk.mobile.bridge.RemoteMouseButton
import com.nndesk.mobile.bridge.RemoteSessionController
import com.nndesk.mobile.bridge.SessionInteractionMode

/**
 * 蓝牙 / USB 物理鼠标与实体硬件键盘直通桥接器（`ExternalPeripheralBridge.kt`）：
 * 1. 检测外接鼠标悬停、五键按下抬起与滚轮滚动，精准映射至视口归一化坐标并自动通知上层收起软键盘栏；
 * 2. 识别外接实体全键盘 `KeyEvent`（排除虚拟软键盘与系统音量键），转换为 USB HID Usage Page `0x07` 成对转发；
 * 3. 在观看模式（`VIEW_ONLY`）或非推流阶段严格阻断一切远端输入注入。
 */
internal fun handleExternalMousePointerEvent(
    event: PointerEvent,
    firstChange: PointerInputChange,
    prevButtons: PointerButtons,
    canSendRemote: Boolean,
    displayId: Int,
    geometry: SessionViewportGeometry,
    fallbackCursorU: Float,
    fallbackCursorV: Float,
    controller: RemoteSessionController,
    onCursorMoved: (Float, Float) -> Unit,
    onClickCompleted: () -> Unit,
    onExternalMouseDetected: () -> Unit,
): PointerButtons {
    onExternalMouseDetected()
    val pos = firstChange.position
    val mapped = geometry.containerToUnit(pos.x, pos.y, clampToBounds = true)
    if (mapped != null) {
        onCursorMoved(mapped.first, mapped.second)
        if (canSendRemote && event.type == PointerEventType.Move) {
            controller.sendMouseMoveUnit(displayId, mapped.first, mapped.second)
        }
    }

    if (!canSendRemote) {
        event.changes.forEach { it.consume() }
        return PointerButtons(0)
    }

    val targetU = mapped?.first ?: fallbackCursorU
    val targetV = mapped?.second ?: fallbackCursorV
    dispatchExternalMouseButtons(
        prev = prevButtons,
        curr = event.buttons,
        displayId = displayId,
        u = targetU,
        v = targetV,
        controller = controller,
        onClickCompleted = onClickCompleted,
    )

    if (event.type == PointerEventType.Scroll) {
        val scroll = firstChange.scrollDelta
        val wx = (-scroll.x * 120f).toInt()
        val wy = (-scroll.y * 120f).toInt()
        if (wx != 0 || wy != 0) {
            controller.sendMouseWheel(wx, wy, highRes = true)
        }
    }

    event.changes.forEach { it.consume() }
    return event.buttons
}

/**
 * 对比外接物理鼠标前后两帧按键位图，将左/右/中/侧键按下与抬起成对转发至远端。
 */
internal fun dispatchExternalMouseButtons(
    prev: PointerButtons,
    curr: PointerButtons,
    displayId: Int,
    u: Float,
    v: Float,
    controller: RemoteSessionController,
    onClickCompleted: () -> Unit,
) {
    fun syncBtn(was: Boolean, now: Boolean, btn: RemoteMouseButton) {
        if (was != now) {
            controller.sendMouseButtonUnit(btn, now, displayId, u, v)
            if (!now) onClickCompleted()
        }
    }
    syncBtn(prev.isPrimaryPressed, curr.isPrimaryPressed, RemoteMouseButton.LEFT)
    syncBtn(prev.isSecondaryPressed, curr.isSecondaryPressed, RemoteMouseButton.RIGHT)
    syncBtn(prev.isTertiaryPressed, curr.isTertiaryPressed, RemoteMouseButton.MIDDLE)
    syncBtn(prev.isBackPressed, curr.isBackPressed, RemoteMouseButton.BACK)
    syncBtn(prev.isForwardPressed, curr.isForwardPressed, RemoteMouseButton.FORWARD)
}

/**
 * 拦截并直通蓝牙/USB 物理键盘硬件按键，系统音量键与返回键放行交由系统或上层回退守卫处理。
 */
internal fun handleHardwareKeyEvent(
    nativeEvent: AndroidKeyEvent,
    canSend: Boolean,
    baseModifiersMask: Int,
    controller: RemoteSessionController,
    onExternalKeyboard: () -> Unit,
): Boolean {
    val dev = nativeEvent.device
    val isPhysicalKeyboard = dev != null &&
        !dev.isVirtual &&
        (dev.sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD &&
        dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC

    if (!isPhysicalKeyboard) return false
    if (nativeEvent.keyCode == AndroidKeyEvent.KEYCODE_VOLUME_UP ||
        nativeEvent.keyCode == AndroidKeyEvent.KEYCODE_VOLUME_DOWN ||
        nativeEvent.keyCode == AndroidKeyEvent.KEYCODE_VOLUME_MUTE ||
        nativeEvent.keyCode == AndroidKeyEvent.KEYCODE_BACK
    ) {
        return false
    }

    onExternalKeyboard()
    if (!canSend) return true

    val hid = HidKeyCatalog.androidKeyCodeToHid(nativeEvent.keyCode) ?: return false
    val action = nativeEvent.action
    if (action != AndroidKeyEvent.ACTION_DOWN && action != AndroidKeyEvent.ACTION_UP) {
        return false
    }
    var mask = baseModifiersMask
    if (nativeEvent.isShiftPressed) mask = mask or SessionModifierKey.Shift.flagBit
    if (nativeEvent.isCtrlPressed) mask = mask or SessionModifierKey.Ctrl.flagBit
    if (nativeEvent.isAltPressed) mask = mask or SessionModifierKey.Alt.flagBit
    if (nativeEvent.isMetaPressed) mask = mask or SessionModifierKey.Win.flagBit

    controller.sendKeyHid(
        hidUsage = hid,
        pressed = action == AndroidKeyEvent.ACTION_DOWN,
        modifiersMask = mask,
    )
    return true
}

internal fun SessionInteractionMode.toPureMode(): SessionControlMode =
    when (this) {
        SessionInteractionMode.POINTER -> SessionControlMode.Trackpad
        SessionInteractionMode.TOUCH -> SessionControlMode.DirectTouch
        SessionInteractionMode.VIEW_ONLY -> SessionControlMode.ViewOnly
    }

internal fun SessionMouseButton.toBridgeButton(): RemoteMouseButton =
    when (this) {
        SessionMouseButton.Left -> RemoteMouseButton.LEFT
        SessionMouseButton.Right -> RemoteMouseButton.RIGHT
        SessionMouseButton.Middle -> RemoteMouseButton.MIDDLE
        SessionMouseButton.Back -> RemoteMouseButton.BACK
        SessionMouseButton.Forward -> RemoteMouseButton.FORWARD
    }
