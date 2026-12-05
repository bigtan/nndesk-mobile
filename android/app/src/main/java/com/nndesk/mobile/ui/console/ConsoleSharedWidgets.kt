// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.DeviceCardUi
import com.nndesk.mobile.bridge.RecentPeerUi
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.components.AccentTagPill
import com.nndesk.mobile.ui.components.DeviceOsBadge
import com.nndesk.mobile.ui.components.FrostedHeroButton
import com.nndesk.mobile.ui.components.OutlineActionButton

/**
 * `148dp` 同心圆角（`10dp`）Hero 桌面预览区：在线呈现多层同心蓝晕与毛玻璃主按钮，离线呈现安静唤醒引导。
 */
@Composable
internal fun HeroDesktopPreviewBox(
    device: DeviceCardUi,
    isOnline: Boolean,
    onEnterDesktop: () -> Unit,
    onReturnActiveSession: () -> Unit,
    onWakeDevice: () -> Unit,
    onConfigureWol: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    val bgColor = if (isOnline) colors.heroCanvasBg else colors.heroCanvasOfflineBg

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(NnDeskTheme.spacing.heroPreviewHeight)
            .clip(shapes.panel)
            .background(bgColor)
            .border(1.dp, colors.heroOrbBorder, shapes.panel),
        contentAlignment = Alignment.Center,
    ) {
        if (isOnline) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width * 0.5f, size.height * 0.5f)
                val baseR = size.minDimension * 0.46f
                drawCircle(color = colors.heroOrbOuter, radius = baseR * 1.55f, center = center)
                drawCircle(color = colors.heroOrbFill, radius = baseR * 1.08f, center = center)
                drawCircle(color = colors.heroOrbInner, radius = baseR * 0.66f, center = center)
                drawCircle(
                    color = colors.heroOrbBorder,
                    radius = baseR * 1.08f,
                    center = center,
                    style = Stroke(width = 1.dp.toPx()),
                )
            }
            if (device.activeSessionOpen) {
                FrostedHeroButton(
                    text = "返回远控画面",
                    solidAccent = true,
                    onClick = onReturnActiveSession,
                )
            } else {
                FrostedHeroButton(text = "进入桌面 →", onClick = onEnterDesktop)
            }
        } else if (device.canWakeOnLan) {
            FrostedHeroButton(
                text = "远程开机 (WoL)",
                leadingIcon = Icons.Rounded.PowerSettingsNew,
                onClick = onWakeDevice,
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "电脑当前不在线",
                    style = NnDeskTheme.typography.smMedium,
                    color = colors.hudForeground.copy(alpha = 0.78f),
                )
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = NnDeskTheme.spacing.minTouchTarget)
                        .clip(shapes.pill)
                        .clickable(role = Role.Button, onClick = onConfigureWol)
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "配置远程开机 MAC →",
                        style = NnDeskTheme.typography.xs,
                        color = colors.hudForeground.copy(alpha = 0.62f),
                    )
                }
            }
        }
    }
}

/**
 * 远程协助页最近连接胶囊：点击一键回填，左右附带 `48dp` 星标与单条移除热区。
 */
@Composable
internal fun RecentPeerCapsule(
    peer: RecentPeerUi,
    onFill: () -> Unit,
    onToggleStar: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val spacing = NnDeskTheme.spacing
    Row(
        modifier = Modifier
            .defaultMinSize(minHeight = spacing.minTouchTarget)
            .clip(NnDeskTheme.shapes.pill)
            .background(colors.surfaceSubtle)
            .border(1.dp, colors.border, NnDeskTheme.shapes.pill)
            .clickable(role = Role.Button, onClick = onFill)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(spacing.minTouchTarget)
                .clickable(role = Role.Button, onClick = onToggleStar),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (peer.favorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                contentDescription = "星标",
                tint = if (peer.favorite) colors.warning else colors.muted,
                modifier = Modifier.size(17.dp),
            )
        }
        Text(
            text = peer.displayName,
            style = NnDeskTheme.typography.smMedium,
            color = colors.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Box(
            modifier = Modifier
                .size(spacing.minTouchTarget)
                .clickable(role = Role.Button, onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "移除记录",
                tint = colors.subtle,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/**
 * 局域网 mDNS 发现设备单行展示组件。
 */
@Composable
internal fun LanPeerRow(
    peer: DeviceCardUi,
    onConnect: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 58.dp)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(colors.successDot),
        )
        Spacer(modifier = Modifier.width(10.dp))
        DeviceOsBadge(os = peer.os, online = true, size = 34.dp)
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = peer.name,
                    style = NnDeskTheme.typography.bodyMedium,
                    color = colors.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                AccentTagPill(text = "LAN 直连")
            }
            Text(
                text = peer.lanAddress ?: peer.shortEndpointLabel(),
                style = NnDeskTheme.typography.monoXs,
                color = colors.subtle,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        OutlineActionButton(text = "连接", onClick = onConnect)
    }
}

/**
 * 设置页分段单选切换条。
 */
@Composable
internal fun <T> SegmentedOptionRow(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shapes.ctrl)
            .background(colors.surfaceSubtle)
            .border(1.dp, colors.border, shapes.ctrl)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEach { (value, label) ->
            val isSelected = value == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 42.dp)
                    .clip(shapes.sm)
                    .background(if (isSelected) colors.selected else colors.surfaceSubtle)
                    .clickable(role = Role.RadioButton) { onSelect(value) }
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = NnDeskTheme.typography.smMedium,
                    color = if (isSelected) colors.accent else colors.muted,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * 设置页整行可点击开关组件（满足 `>=48dp` 触控热区）。
 */
@Composable
internal fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = NnDeskTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = NnDeskTheme.spacing.minTouchTarget)
            .clip(NnDeskTheme.shapes.ctrl)
            .clickable(role = Role.Switch) { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, style = NnDeskTheme.typography.bodyMedium, color = colors.foreground)
            Text(
                text = subtitle,
                style = NnDeskTheme.typography.xs,
                color = colors.muted,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = colors.primaryForeground,
                checkedTrackColor = colors.accent,
                uncheckedThumbColor = colors.muted,
                uncheckedTrackColor = colors.hover,
                uncheckedBorderColor = colors.borderStrong,
            ),
        )
    }
}
