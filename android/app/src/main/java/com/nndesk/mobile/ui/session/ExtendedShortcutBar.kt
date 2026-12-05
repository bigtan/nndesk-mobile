// @author kongweiguang
package com.nndesk.mobile.ui.session

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardHide
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.nndesk.mobile.bridge.DeviceOsKind
import com.nndesk.mobile.bridge.RemoteSessionController
import com.nndesk.mobile.bridge.SessionInteractionMode
import com.nndesk.mobile.bridge.SessionLifecyclePhase
import com.nndesk.mobile.theme.NnDeskTheme

private const val IME_ZERO_WIDTH_SENTINEL = "\u200B"

/**
 * 死守「零卡键（Zero Stuck Keys）」铁律的全局生命周期与状态守卫：
 * 监听组件销毁、`ON_PAUSE` / `ON_STOP`、窗口失焦、切换至 `VIEW_ONLY` 观看模式以及非 `STREAMING` 阶段，
 * 一旦命中任一条件立即无条件清空本地粘滞状态并调用 `controller.releaseAllModifiers()`！
 */
@Composable
fun SessionModifierReleaseGuard(
    controller: RemoteSessionController,
    interactionMode: SessionInteractionMode,
    phase: SessionLifecyclePhase,
    onResetLocalStickyState: () -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val windowInfo = LocalWindowInfo.current
    val latestController = rememberUpdatedState(controller)
    val latestReset = rememberUpdatedState(onResetLocalStickyState)

    fun triggerFullRelease() {
        latestReset.value()
        latestController.value.releaseAllModifiers()
    }

    // 1. 组件销毁与 Activity 前后台生命周期监听
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE ||
                event == Lifecycle.Event.ON_STOP ||
                event == Lifecycle.Event.ON_DESTROY
            ) {
                triggerFullRelease()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            triggerFullRelease()
        }
    }

    // 2. 窗口焦点丢失（如系统弹窗、分屏失焦）立即释放
    LaunchedEffect(windowInfo.isWindowFocused) {
        if (!windowInfo.isWindowFocused) {
            triggerFullRelease()
        }
    }

    // 3. 切入观看模式或脱离活跃推流阶段立即释放
    LaunchedEffect(interactionMode, phase) {
        if (interactionMode == SessionInteractionMode.VIEW_ONLY ||
            phase != SessionLifecyclePhase.STREAMING
        ) {
            triggerFullRelease()
        }
    }
}

/**
 * 电脑专属组合键三态粘滞扩展栏与软键盘中英文输入桥接宿主（`ExtendedShortcutBar`）：
 * - 紧贴输入法顶缘（`imePadding()`），行高 `42.dp`，单键视觉高 `34.dp`、最小宽 `44.dp`；
 * - 完整覆盖：`Ctrl | Alt | Win(Cmd) | Shift | Esc | Tab | ↑ ↓ ← → | Del | Enter | Ctrl+C | Ctrl+V | Ctrl+X | Ctrl+Z | Ctrl+A | Alt+Tab | F1-F12 | 收起`；
 * - 内置零宽哨兵字符 `"\u200B"` 隐藏输入捕获框，确保国产与原生中文输入法下按退格键、单字符 ASCII 与中文整句上屏 100% 可靠工作。
 */
@Composable
fun ExtendedShortcutBar(
    visible: Boolean,
    peerOs: DeviceOsKind,
    modifierStates: Map<SessionModifierKey, StickyModifierState>,
    imeFocusRequester: FocusRequester,
    onModifierTap: (SessionModifierKey, Long) -> Unit,
    onOrdinaryKeyTap: (Int) -> Unit,
    onChordTap: (List<SessionModifierKey>, Int) -> Unit,
    onSoftTextCommitted: (String) -> Unit,
    onCollapseBar: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    val haptics = LocalHapticFeedback.current
    val colors = NnDeskTheme.colors
    val typography = NnDeskTheme.typography
    val shapes = NnDeskTheme.shapes
    val metrics = NnDeskTheme.metrics
    val cutout = WindowInsets.displayCutout.asPaddingValues()
    val isMacRemote = peerOs == DeviceOsKind.MACOS

    // 维护带零宽哨兵的隐藏输入框值，以便在空白状态下也能精准捕获软键盘 Backspace
    var imeField by remember {
        mutableStateOf(
            TextFieldValue(
                text = IME_ZERO_WIDTH_SENTINEL,
                selection = TextRange(IME_ZERO_WIDTH_SENTINEL.length),
            ),
        )
    }

    // 隐藏软键盘捕获锚点（尺寸 1dp 且完全透明，仅在 visible 时请求输入法焦点）
    BasicTextField(
        value = imeField,
        onValueChange = { next ->
            val raw = next.text
            when {
                // 正在拼音组词（composition != null）期间暂不截断，等候选词确认上屏后再整句发送
                next.composition != null -> {
                    imeField = next
                }
                raw.isEmpty() -> {
                    onOrdinaryKeyTap(HidKeyCatalog.BACKSPACE)
                    imeField = sentinelFieldValue()
                }
                raw != IME_ZERO_WIDTH_SENTINEL -> {
                    val added = raw.replace(IME_ZERO_WIDTH_SENTINEL, "")
                    if (added.isNotEmpty()) {
                        onSoftTextCommitted(added)
                    } else if (raw.length < IME_ZERO_WIDTH_SENTINEL.length) {
                        onOrdinaryKeyTap(HidKeyCatalog.BACKSPACE)
                    }
                    imeField = sentinelFieldValue()
                }
                else -> {
                    imeField = sentinelFieldValue()
                }
            }
        },
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Send,
        ),
        keyboardActions = KeyboardActions(
            onSend = { onOrdinaryKeyTap(HidKeyCatalog.ENTER) },
            onDone = { onOrdinaryKeyTap(HidKeyCatalog.ENTER) },
        ),
        modifier = Modifier
            .size(1.dp)
            .alpha(0f)
            .focusRequester(imeFocusRequester),
    )

    LaunchedEffect(visible) {
        if (visible) {
            imeField = sentinelFieldValue()
            runCatching { imeFocusRequester.requestFocus() }
            keyboardController?.show()
        } else {
            keyboardController?.hide()
        }
    }

    if (!visible) return

    Row(
        modifier = modifier
            .fillMaxWidth()
            .imePadding()
            .navigationBarsPadding()
            .background(colors.hudSurface)
            .border(width = metrics.hairline, color = colors.hudBorder)
            .padding(
                start = cutout.calculateLeftPadding(androidx.compose.ui.platform.LocalLayoutDirection.current) + 6.dp,
                end = cutout.calculateRightPadding(androidx.compose.ui.platform.LocalLayoutDirection.current) + 6.dp,
            )
            .height(metrics.shortcutBarHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // 1. 基础高频键 Esc / Tab
            ShortcutKeyChip(label = "Esc", onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onOrdinaryKeyTap(HidKeyCatalog.ESCAPE)
            })
            ShortcutKeyChip(label = "Tab", onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onOrdinaryKeyTap(HidKeyCatalog.TAB)
            })

            ShortcutBarDivider()

            // 2. 三态粘滞修饰键区 Ctrl / Alt / Win(Cmd) / Shift
            SessionModifierKey.entries.forEach { modKey ->
                val state = modifierStates[modKey] ?: StickyModifierState.Idle
                StickyModifierChip(
                    label = modKey.displayLabel(isMacRemote),
                    state = state,
                    onClick = {
                        haptics.performHapticFeedback(
                            if (state == StickyModifierState.Latched) {
                                HapticFeedbackType.LongPress
                            } else {
                                HapticFeedbackType.TextHandleMove
                            },
                        )
                        onModifierTap(modKey, SystemClock.uptimeMillis())
                    },
                )
            }

            ShortcutBarDivider()

            // 3. 方向键与编辑键 ↑ ↓ ← → / Del / Enter
            ShortcutKeyChip("↑") { onOrdinaryKeyTap(HidKeyCatalog.ARROW_UP) }
            ShortcutKeyChip("↓") { onOrdinaryKeyTap(HidKeyCatalog.ARROW_DOWN) }
            ShortcutKeyChip("←") { onOrdinaryKeyTap(HidKeyCatalog.ARROW_LEFT) }
            ShortcutKeyChip("→") { onOrdinaryKeyTap(HidKeyCatalog.ARROW_RIGHT) }
            ShortcutKeyChip("Del") { onOrdinaryKeyTap(HidKeyCatalog.DELETE) }
            ShortcutKeyChip("Enter") { onOrdinaryKeyTap(HidKeyCatalog.ENTER) }

            ShortcutBarDivider()

            // 4. 高频一键组合胶囊
            val primaryChordMod = if (isMacRemote) SessionModifierKey.Win else SessionModifierKey.Ctrl
            val chordPrefix = if (isMacRemote) "Cmd+" else "Ctrl+"
            ShortcutKeyChip("${chordPrefix}C") {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onChordTap(listOf(primaryChordMod), HidKeyCatalog.KEY_C)
            }
            ShortcutKeyChip("${chordPrefix}V") {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onChordTap(listOf(primaryChordMod), HidKeyCatalog.KEY_V)
            }
            ShortcutKeyChip("${chordPrefix}X") {
                onChordTap(listOf(primaryChordMod), HidKeyCatalog.KEY_X)
            }
            ShortcutKeyChip("${chordPrefix}Z") {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onChordTap(listOf(primaryChordMod), HidKeyCatalog.KEY_Z)
            }
            ShortcutKeyChip("${chordPrefix}A") {
                onChordTap(listOf(primaryChordMod), HidKeyCatalog.KEY_A)
            }
            ShortcutKeyChip("Alt+Tab") {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onChordTap(listOf(SessionModifierKey.Alt), HidKeyCatalog.TAB)
            }

            ShortcutBarDivider()

            // 5. F1 - F12 全套功能键
            for (fnIndex in 1..12) {
                ShortcutKeyChip("F$fnIndex") {
                    onOrdinaryKeyTap(HidKeyCatalog.functionKey(fnIndex))
                }
            }
        }

        // 右端常驻收起键盘按钮
        Box(
            modifier = Modifier
                .padding(start = 6.dp)
                .height(34.dp)
                .widthIn(min = 44.dp)
                .clip(shapes.sm)
                .background(colors.surfaceSubtle.copy(alpha = 0.24f))
                .border(metrics.hairline, colors.hudBorder, shapes.sm)
                .clickable(role = Role.Button) {
                    keyboardController?.hide()
                    onCollapseBar()
                }
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.KeyboardHide,
                contentDescription = "收起扩展键盘栏",
                tint = colors.hudForeground,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun StickyModifierChip(
    label: String,
    state: StickyModifierState,
    onClick: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val typography = NnDeskTheme.typography
    val shapes = NnDeskTheme.shapes
    val metrics = NnDeskTheme.metrics

    val bg = when (state) {
        StickyModifierState.Idle -> colors.surfaceSubtle.copy(alpha = 0.22f)
        StickyModifierState.Latched -> colors.accentSoft
        StickyModifierState.Locked -> colors.accent
    }
    val borderColor = when (state) {
        StickyModifierState.Idle -> colors.hudBorder
        StickyModifierState.Latched, StickyModifierState.Locked -> colors.accent
    }
    val textColor = when (state) {
        StickyModifierState.Locked -> colors.primaryForeground
        StickyModifierState.Idle, StickyModifierState.Latched -> colors.hudForeground
    }

    Box(
        modifier = Modifier
            .height(34.dp)
            .widthIn(min = 46.dp)
            .clip(shapes.sm)
            .background(bg)
            .border(metrics.hairline, borderColor, shapes.sm)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = typography.monoXs,
            color = textColor,
        )
        if (state != StickyModifierState.Idle) {
            val dotColor = if (state == StickyModifierState.Locked) {
                colors.primaryForeground
            } else {
                colors.accent
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 3.dp, end = 3.dp)
                    .size(5.dp)
                    .clip(shapes.pill)
                    .background(dotColor),
            )
        }
    }
}

@Composable
private fun ShortcutKeyChip(
    label: String,
    onClick: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val typography = NnDeskTheme.typography
    val shapes = NnDeskTheme.shapes
    val metrics = NnDeskTheme.metrics

    Box(
        modifier = Modifier
            .height(34.dp)
            .widthIn(min = 44.dp)
            .clip(shapes.sm)
            .background(colors.surfaceSubtle.copy(alpha = 0.18f))
            .border(metrics.hairline, colors.hudBorder, shapes.sm)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = typography.monoXs,
            color = colors.hudForeground,
        )
    }
}

@Composable
private fun ShortcutBarDivider() {
    Box(
        modifier = Modifier
            .padding(horizontal = 2.dp)
            .width(1.dp)
            .height(20.dp)
            .background(NnDeskTheme.colors.hudBorder),
    )
}

private fun sentinelFieldValue(): TextFieldValue =
    TextFieldValue(
        text = IME_ZERO_WIDTH_SENTINEL,
        selection = TextRange(IME_ZERO_WIDTH_SENTINEL.length),
    )
