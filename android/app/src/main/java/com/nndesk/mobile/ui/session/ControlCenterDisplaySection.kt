// @author kongweiguang
package com.nndesk.mobile.ui.session

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.RemoteDisplayInfo
import com.nndesk.mobile.bridge.RemoteSessionController
import com.nndesk.mobile.bridge.RemoteSessionUiState
import com.nndesk.mobile.theme.NnDeskTheme
import kotlin.math.roundToInt

/**
 * 控制中心「屏幕管理」分区与抽屉通用高对比开关/胶囊控件（`ControlCenterDisplaySection.kt`）：
 * - 采用 `FlowRow` 流式自动换行承载多显示器型号胶囊与 `+ 虚拟屏` 按钮，彻底消除长型号名横向腰斩裁切（`qa_08` 修复）；
 * - 完整闭环多屏切换、单独销毁/新建虚拟屏、「自适应手机屏幕比例」开关与远端系统 DPI 缩放档位。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DisplayManagementSection(
    uiState: RemoteSessionUiState,
    containerWidthPx: Float,
    containerHeightPx: Float,
    deviceMaxRefreshHz: Float,
    controller: RemoteSessionController,
) {
    val colors = NnDeskTheme.colors
    val typography = NnDeskTheme.typography
    val shapes = NnDeskTheme.shapes
    val metrics = NnDeskTheme.metrics
    val density = LocalDensity.current.density.coerceAtLeast(1f)
    val activeDisplay = uiState.displays.find { it.id == uiState.activeDisplayId }
        ?: uiState.displays.firstOrNull()

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = "屏幕管理", style = typography.smMedium, color = colors.muted)

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            uiState.displays.forEach { disp ->
                DisplayTabPill(
                    display = disp,
                    selected = disp.id == uiState.activeDisplayId,
                    onSelect = { controller.switchDisplay(disp.id) },
                    onRemoveVirtual = if (disp.isVirtual) {
                        { controller.detachVirtualDisplay(disp.id) }
                    } else {
                        null
                    },
                )
            }

            if (uiState.capabilities.supportsVirtualDisplay && uiState.displays.size < 5) {
                Row(
                    modifier = Modifier
                        .heightIn(min = metrics.minTouchTarget)
                        .clip(shapes.ctrl)
                        .background(colors.surfaceSubtle)
                        .border(metrics.hairline, colors.borderStrong, shapes.ctrl)
                        .clickable(role = Role.Button) {
                            controller.attachVirtualDisplay(1920, 1080, 60)
                        }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Add,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(text = "虚拟屏", style = typography.smMedium, color = colors.accent)
                }
            }
        }

        ControlSwitchRow(
            title = "单窗就地自适应（免驱动）",
            subtitle = when {
                uiState.mobileWindowFitUserOverridden -> "检测到远端手动拖窗，已自动让出控制权"
                !uiState.mobileWindowFitDetail.isNullOrBlank() -> uiState.mobileWindowFitDetail
                uiState.mobileWindowFitActive -> "正将远端活动窗口贴合至手机画布比例"
                else -> "跨平台在原物理屏就地缩放活动窗口，无需安装虚拟屏驱动"
            },
            checked = uiState.mobileWindowFitEnabled,
            onCheckedChange = { enable ->
                val widthPt = (containerWidthPx / density).roundToInt().coerceAtLeast(320)
                val heightPt = (containerHeightPx / density).roundToInt().coerceAtLeast(240)
                val dprX100 = (density * 100f).roundToInt().coerceIn(100, 500)
                val isTablet = minOf(widthPt, heightPt) >= 600
                controller.setMobileWindowFit(
                    enabled = enable,
                    canvasWidthPt = widthPt,
                    canvasHeightPt = heightPt,
                    devicePixelRatioX100 = dprX100,
                    isTablet = isTablet,
                )
            },
        )

        // 远端活动窗口字号缩放快捷条（A- / 100% / A+）与一键还原
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SelectableChipButton(
                text = "A-",
                selected = false,
                modifier = Modifier.weight(1f),
                onClick = { controller.adjustRemoteFontZoom(-1) },
            )
            val zoomResetLabel = when {
                uiState.remoteFontZoomSteps > 0 -> "100% (+${uiState.remoteFontZoomSteps})"
                uiState.remoteFontZoomSteps < 0 -> "100% (${uiState.remoteFontZoomSteps})"
                else -> "100%"
            }
            SelectableChipButton(
                text = zoomResetLabel,
                selected = uiState.remoteFontZoomSteps == 0,
                modifier = Modifier.weight(1.3f),
                onClick = { controller.adjustRemoteFontZoom(0) },
            )
            SelectableChipButton(
                text = "A+",
                selected = false,
                modifier = Modifier.weight(1f),
                onClick = { controller.adjustRemoteFontZoom(1) },
            )
            if (uiState.mobileWindowFitEnabled || uiState.mobileWindowFitActive || uiState.remoteFontZoomSteps != 0) {
                SelectableChipButton(
                    text = "还原",
                    selected = false,
                    modifier = Modifier.weight(0.9f),
                    onClick = { controller.restoreAllRemoteWindows() },
                )
            }
        }

        ControlSwitchRow(
            title = "自适应手机屏幕比例",
            subtitle = "自动创建贴合本机全面屏比例的无黑边专属桌面",
            checked = uiState.phoneAspectVirtualDisplayEnabled,
            enabled = uiState.capabilities.supportsVirtualDisplay,
            onCheckedChange = { enable ->
                val (targetW, targetH) = SessionViewportGeometry.computeAdaptiveMobileResolution(
                    screenWidthPx = containerWidthPx.roundToInt().coerceAtLeast(1280),
                    screenHeightPx = containerHeightPx.roundToInt().coerceAtLeast(720),
                    isLandscape = uiState.landscapeLocked,
                )
                val targetHz = deviceMaxRefreshHz.roundToInt().coerceIn(30, 120)
                controller.setPhoneAspectVirtualDisplay(
                    enabled = enable,
                    widthPx = targetW,
                    heightPx = targetH,
                    refreshHz = targetHz,
                )
            },
        )

        if (uiState.capabilities.supportsDpiScale && activeDisplay != null) {
            Text(text = "远端系统缩放 (DPI)", style = typography.xs, color = colors.subtle)
            val scales = listOf(100, 125, 150, 175, 200)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                scales.forEach { pct ->
                    val selected = activeDisplay.dpiScalePercent == pct
                    SelectableChipButton(
                        text = "$pct%",
                        selected = selected,
                        modifier = Modifier.weight(1f),
                        onClick = { controller.setDisplayDpiScale(activeDisplay.id, pct) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DisplayTabPill(
    display: RemoteDisplayInfo,
    selected: Boolean,
    onSelect: () -> Unit,
    onRemoveVirtual: (() -> Unit)?,
) {
    val colors = NnDeskTheme.colors
    val typography = NnDeskTheme.typography
    val shapes = NnDeskTheme.shapes
    val metrics = NnDeskTheme.metrics

    Row(
        modifier = Modifier
            .heightIn(min = metrics.minTouchTarget)
            .widthIn(max = 296.dp)
            .clip(shapes.ctrl)
            .background(if (selected) colors.selected else colors.surfaceSubtle)
            .border(
                width = metrics.hairline,
                color = if (selected) colors.accent else colors.border,
                shape = shapes.ctrl,
            )
            .clickable(role = Role.Tab, onClick = onSelect)
            .padding(start = 12.dp, end = if (onRemoveVirtual != null) 4.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = display.displayTitle(),
            style = typography.smMedium,
            color = if (selected) colors.accent else colors.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (onRemoveVirtual != null) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(shapes.pill)
                    .clickable(role = Role.Button, onClick = onRemoveVirtual),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "移除虚拟屏",
                    tint = colors.muted,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
internal fun SelectableChipButton(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val typography = NnDeskTheme.typography
    val shapes = NnDeskTheme.shapes
    val metrics = NnDeskTheme.metrics

    Box(
        modifier = modifier
            .heightIn(min = metrics.minTouchTarget)
            .clip(shapes.ctrl)
            .background(if (selected) colors.selected else colors.surfaceSubtle)
            .border(
                width = metrics.hairline,
                color = if (selected) colors.accent else colors.border,
                shape = shapes.ctrl,
            )
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = typography.xs,
            color = if (selected) colors.accent else colors.foreground,
            maxLines = 1,
        )
    }
}

@Composable
internal fun ControlSwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = NnDeskTheme.colors
    val typography = NnDeskTheme.typography
    val shapes = NnDeskTheme.shapes
    val metrics = NnDeskTheme.metrics

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = metrics.minTouchTarget)
            .clip(shapes.ctrl)
            .clickable(enabled = enabled, role = Role.Switch) { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(
                text = title,
                style = typography.bodyMedium,
                color = if (enabled) colors.foreground else colors.subtle,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = typography.micro,
                    color = colors.muted,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = if (enabled) onCheckedChange else null,
            enabled = enabled,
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
