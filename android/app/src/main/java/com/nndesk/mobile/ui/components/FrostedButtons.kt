// @author kongweiguang
package com.nndesk.mobile.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.theme.NnDeskTheme

/**
 * Hero 桌面预览区居中的毛玻璃主行动胶囊按钮（外扩满足 `>=48dp` 触控热区）。
 */
@Composable
fun FrostedHeroButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    solidAccent: Boolean = false,
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    val bg = if (solidAccent) colors.accent else colors.heroCtaBg
    val border = if (solidAccent) colors.accent else colors.heroCtaBorder

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 148.dp, minHeight = NnDeskTheme.spacing.minTouchTarget)
            .clip(shapes.pill)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .height(44.dp)
                .clip(shapes.pill)
                .background(bg)
                .border(1.dp, border, shapes.pill)
                .padding(horizontal = 22.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = colors.primaryForeground,
                    modifier = Modifier.size(18.dp),
                )
            }
            Text(
                text = text,
                style = NnDeskTheme.typography.bodyMedium,
                color = colors.primaryForeground,
            )
        }
    }
}

/**
 * 主控台唯一主提交动作按钮（实心苹果蓝 `accent`，强制 `48dp` 触控高度）。
 */
@Composable
fun PrimaryActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isDanger: Boolean = false,
) {
    val colors = NnDeskTheme.colors
    val bg = when {
        !enabled -> colors.hover
        isDanger -> colors.danger
        else -> colors.accent
    }
    val fg = if (enabled) colors.primaryForeground else colors.subtle

    Box(
        modifier = modifier
            .defaultMinSize(minHeight = NnDeskTheme.spacing.minTouchTarget)
            .clip(NnDeskTheme.shapes.ctrl)
            .background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = NnDeskTheme.typography.bodyMedium,
            color = fg,
        )
    }
}

/**
 * 次级轮廓按钮（克制中性描边，不与主操作争抢视觉焦点，满足 `48dp` 触控高度）。
 */
@Composable
fun OutlineActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isDanger: Boolean = false,
) {
    val colors = NnDeskTheme.colors
    val fg = when {
        !enabled -> colors.subtle
        isDanger -> colors.danger
        else -> colors.foreground
    }
    val borderColor = if (isDanger && enabled) colors.danger.copy(alpha = 0.45f) else colors.borderStrong
    val bgColor = if (isDanger && enabled) colors.dangerSoft else colors.surface

    Box(
        modifier = modifier
            .defaultMinSize(minHeight = NnDeskTheme.spacing.minTouchTarget)
            .clip(NnDeskTheme.shapes.ctrl)
            .background(bgColor)
            .border(1.dp, borderColor, NnDeskTheme.shapes.ctrl)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = NnDeskTheme.typography.bodyMedium,
            color = fg,
        )
    }
}

/**
 * 设备展开卡底部的四格平衡动作单元（`观看模式 | 文件传输 | 远程终端 | 电源/WoL`）。
 * 离线降透时依然保留点击回调以便弹出友好的中文离线说明，绝不做死默无响应按钮。
 */
@Composable
fun ActionStripCell(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    dimmed: Boolean = false,
) {
    val colors = NnDeskTheme.colors
    Column(
        modifier = modifier
            .fillMaxHeight()
            .defaultMinSize(minHeight = NnDeskTheme.spacing.minTouchTarget)
            .clickable(role = Role.Button, onClick = onClick)
            .alpha(if (dimmed) 0.45f else 1f)
            .padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = colors.muted,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = label,
            style = NnDeskTheme.typography.sm,
            color = colors.foreground,
            modifier = Modifier.padding(top = 3.dp),
        )
    }
}
