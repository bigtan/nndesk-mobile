// @author kongweiguang
package com.nndesk.mobile.ui.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.KeyboardHide
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.theme.NnDeskTheme

private val SHORTCUT_BAR_HEIGHT = 42.dp
private val KEY_CAP_HEIGHT = 34.dp
private val KEY_CAP_MIN_WIDTH = 44.dp

/** 按频率排序的底部极客终端快捷栏键位表（对齐 `design-mobile.md` §5.1）。 */
private val ORDERED_TERMINAL_SHORTCUTS: List<TerminalShortcutKey> = listOf(
    TerminalShortcutKey.ESC,
    TerminalShortcutKey.TAB,
    TerminalShortcutKey.CTRL,
    TerminalShortcutKey.CTRL_C,
    TerminalShortcutKey.CTRL_D,
    TerminalShortcutKey.CTRL_L,
    TerminalShortcutKey.ARROW_UP,
    TerminalShortcutKey.ARROW_DOWN,
    TerminalShortcutKey.ARROW_LEFT,
    TerminalShortcutKey.ARROW_RIGHT,
    TerminalShortcutKey.SLASH,
    TerminalShortcutKey.DASH,
    TerminalShortcutKey.PIPE,
    TerminalShortcutKey.TILDE,
    TerminalShortcutKey.UNDERSCORE,
    TerminalShortcutKey.ASTERISK,
    TerminalShortcutKey.AMPERSAND,
    TerminalShortcutKey.GREATER_THAN,
)

/**
 * 远程终端底部专属极客快捷栏：紧贴系统软键盘上方，提供 `Esc/Tab/三态Ctrl/Ctrl+C/方向键/常用符号` 与软键盘显隐开关。
 *
 * 设计约束：
 * 1. 横向滚动区承载全部高频终端按键，右侧固定分隔线与软键盘切换键避免被滚出视野；
 * 2. 全部色值严格读取 [NnDeskTheme.colors]，零硬编码色彩，完美适配浅色与深色双主题；
 * 3. `Ctrl` 支持单击单次粘滞（`LATCHED`）与 `300ms` 双击常驻锁定（`LOCKED`）。
 */
@Composable
fun TerminalShortcutBar(
    ctrlLatchState: TerminalCtrlLatchState,
    isKeyboardVisible: Boolean,
    enabled: Boolean,
    onCtrlLatchChanged: (TerminalCtrlLatchState) -> Unit,
    onSendBytes: (ByteArray) -> Unit,
    onToggleKeyboard: () -> Unit,
    modifier: Modifier = Modifier,
    appCursorMode: Boolean = false,
) {
    val colors = NnDeskTheme.colors
    val spacing = NnDeskTheme.spacing
    val haptic = LocalHapticFeedback.current
    val scrollState = rememberScrollState()
    var lastCtrlTapAtMs by remember { mutableLongStateOf(0L) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(SHORTCUT_BAR_HEIGHT)
            .background(colors.sidebar)
            .border(width = spacing.hairline, color = colors.border),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(scrollState)
                .padding(horizontal = spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ORDERED_TERMINAL_SHORTCUTS.forEach { key ->
                TerminalKeyCap(
                    key = key,
                    ctrlLatchState = ctrlLatchState,
                    enabled = enabled,
                    onClick = {
                        if (!enabled) return@TerminalKeyCap
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        if (key == TerminalShortcutKey.CTRL) {
                            val now = System.currentTimeMillis()
                            val elapsed = if (lastCtrlTapAtMs == 0L) Long.MAX_VALUE else now - lastCtrlTapAtMs
                            lastCtrlTapAtMs = now
                            onCtrlLatchChanged(nextTerminalCtrlLatchState(ctrlLatchState, elapsed))
                        } else {
                            val encoded = encodeShortcutKey(key = key, appCursorMode = appCursorMode)
                            if (encoded != null) {
                                onSendBytes(encoded)
                                if (ctrlLatchState == TerminalCtrlLatchState.LATCHED) {
                                    onCtrlLatchChanged(TerminalCtrlLatchState.IDLE)
                                }
                            }
                        }
                    },
                )
            }
        }

        Spacer(
            modifier = Modifier
                .width(spacing.hairline)
                .height(24.dp)
                .background(colors.border),
        )

        KeyboardToggleAction(
            isKeyboardVisible = isKeyboardVisible,
            onToggleKeyboard = {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onToggleKeyboard()
            },
        )
    }
}

/**
 * 渲染单枚终端快捷按键胶囊：对 `Ctrl` 三态粘滞与 `Ctrl+C` 信号中断做清晰语义视觉区分。
 */
@Composable
private fun TerminalKeyCap(
    key: TerminalShortcutKey,
    ctrlLatchState: TerminalCtrlLatchState,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val typography = NnDeskTheme.typography
    val shapes = NnDeskTheme.shapes
    val spacing = NnDeskTheme.spacing

    val isCtrlModifier = key == TerminalShortcutKey.CTRL
    val isInterruptKey = key == TerminalShortcutKey.CTRL_C

    val containerBg = when {
        isCtrlModifier && ctrlLatchState == TerminalCtrlLatchState.LOCKED -> colors.accent
        isCtrlModifier && ctrlLatchState == TerminalCtrlLatchState.LATCHED -> colors.accentSoft
        isInterruptKey -> colors.dangerSoft
        else -> colors.surface
    }
    val borderColor = when {
        isCtrlModifier && ctrlLatchState.isActive -> colors.accent
        isInterruptKey -> colors.danger.copy(alpha = 0.35f)
        else -> colors.borderStrong
    }
    val contentColor = when {
        !enabled -> colors.subtle
        isCtrlModifier && ctrlLatchState == TerminalCtrlLatchState.LOCKED -> colors.primaryForeground
        isCtrlModifier && ctrlLatchState == TerminalCtrlLatchState.LATCHED -> colors.accent
        isInterruptKey -> colors.danger
        else -> colors.foreground
    }

    Box(
        modifier = Modifier
            .height(KEY_CAP_HEIGHT)
            .widthIn(min = KEY_CAP_MIN_WIDTH)
            .clip(shapes.ctrl)
            .background(containerBg)
            .border(width = spacing.hairline, color = borderColor, shape = shapes.ctrl)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { contentDescription = key.contentDescription }
            .padding(horizontal = spacing.sm),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.xxs),
        ) {
            Text(
                text = key.label,
                style = typography.monoSm.copy(
                    fontWeight = if (isCtrlModifier && ctrlLatchState.isActive) {
                        FontWeight.Bold
                    } else {
                        FontWeight.Medium
                    },
                ),
                color = contentColor,
                maxLines = 1,
            )
            if (isCtrlModifier && ctrlLatchState == TerminalCtrlLatchState.LOCKED) {
                Icon(
                    imageVector = Icons.Outlined.Lock,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(11.dp),
                )
            }
        }
        if (isCtrlModifier && ctrlLatchState == TerminalCtrlLatchState.LATCHED) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 3.dp, end = 3.dp)
                    .size(5.dp)
                    .clip(shapes.pill)
                    .background(colors.accent),
            )
        }
    }
}

/**
 * 右侧固定软键盘显隐切换按钮（保证 >= 48dp 水平触控热区，随时唤起中文/语音输入法或收起看全屏输出）。
 */
@Composable
private fun KeyboardToggleAction(
    isKeyboardVisible: Boolean,
    onToggleKeyboard: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val spacing = NnDeskTheme.spacing
    val desc = if (isKeyboardVisible) "收起软键盘" else "唤起软键盘与语音输入"

    Box(
        modifier = Modifier
            .width(spacing.minTouchTarget)
            .fillMaxHeight()
            .clickable(role = Role.Button, onClick = onToggleKeyboard)
            .semantics { contentDescription = desc },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (isKeyboardVisible) {
                Icons.Outlined.KeyboardHide
            } else {
                Icons.Outlined.Keyboard
            },
            contentDescription = desc,
            tint = if (isKeyboardVisible) colors.accent else colors.muted,
            modifier = Modifier.size(20.dp),
        )
    }
}
