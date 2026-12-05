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
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.DeviceCardUi
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.components.FrostedHeroButton

/**
 * 1:1 复刻网易 UU 远程设备详情页顶部的 Windows 11 Bloom 流光丝带桌面预览画布：
 * - 在线态：多层三次贝塞尔流光丝带叠加底部细腻暗色渐变遮罩，整卡热区与底部 `进入桌面 ›` 一触即入；
 * - 远控活跃态：居中展示醒目 `返回远控画面 ›`；
 * - 离线态：降饱和深灰画布，已配 MAC 时居中提供 `远程开机 (WoL)`，未配时提供轻量配置入口。
 */
@Composable
internal fun HeroBloomWallpaperBox(
    device: DeviceCardUi,
    isOnline: Boolean,
    previewHeight: Dp,
    topCornerRadius: Dp = 12.dp,
    onEnterDesktop: () -> Unit,
    onReturnActiveSession: () -> Unit,
    onWakeDevice: () -> Unit,
    onConfigureWol: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = NnDeskTheme.colors
    val topShape = RoundedCornerShape(topStart = topCornerRadius, topEnd = topCornerRadius)

    val clickModifier = when {
        isOnline && device.activeSessionOpen ->
            Modifier.clickable(role = Role.Button, onClick = onReturnActiveSession)
        isOnline ->
            Modifier.clickable(role = Role.Button, onClick = onEnterDesktop)
        device.canWakeOnLan ->
            Modifier.clickable(role = Role.Button, onClick = onWakeDevice)
        else -> Modifier
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(previewHeight)
            .clip(topShape)
            .background(if (isOnline) colors.heroCanvasBg else colors.heroCanvasOfflineBg)
            .then(clickModifier),
    ) {
        if (isOnline) {
            BloomSilkRibbonCanvas(modifier = Modifier.fillMaxSize())

            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                val ctaLabel = if (device.activeSessionOpen) "返回远控画面" else "进入桌面"
                val ctaBg = if (device.activeSessionOpen) colors.accent else colors.heroCtaBg
                val ctaBorder = if (device.activeSessionOpen) colors.accent else colors.heroCtaBorder
                val targetAction = if (device.activeSessionOpen) onReturnActiveSession else onEnterDesktop

                Row(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 136.dp, minHeight = NnDeskTheme.spacing.minTouchTarget)
                        .clip(NnDeskTheme.shapes.pill)
                        .clickable(role = Role.Button, onClick = targetAction)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Row(
                        modifier = Modifier
                            .height(38.dp)
                            .clip(NnDeskTheme.shapes.pill)
                            .background(ctaBg)
                            .border(1.dp, ctaBorder, NnDeskTheme.shapes.pill)
                            .padding(start = 18.dp, end = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = ctaLabel,
                            style = NnDeskTheme.typography.bodyMedium,
                            color = colors.primaryForeground,
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = colors.primaryForeground,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            }
        } else {
            OfflineBloomBackdropCanvas(modifier = Modifier.fillMaxSize())

            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                if (device.canWakeOnLan) {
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
                            style = NnDeskTheme.typography.bodyMedium,
                            color = colors.hudForeground.copy(alpha = 0.82f),
                        )
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minHeight = NnDeskTheme.spacing.minTouchTarget)
                                .clip(NnDeskTheme.shapes.pill)
                                .clickable(role = Role.Button, onClick = onConfigureWol)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "配置远程开机 MAC ›",
                                style = NnDeskTheme.typography.xs,
                                color = colors.hudForeground.copy(alpha = 0.65f),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 绘制多层立体蓝调流光丝带与底部柔和渐变遮罩，全部色值取自 `NnDeskTheme.colors` 单一色板。
 */
@Composable
private fun BloomSilkRibbonCanvas(modifier: Modifier = Modifier) {
    val colors = NnDeskTheme.colors

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height

        // 1. 清透天空渐变衬底
        drawRect(
            brush = Brush.linearGradient(
                colors = listOf(colors.heroSkyTop, colors.heroSkyBottom),
                start = Offset(0f, 0f),
                end = Offset(w * 0.85f, h),
            ),
        )

        // 2. 右下承托深蓝丝瓣
        val rightPetal = Path().apply {
            moveTo(w * 0.44f, h * 1.06f)
            cubicTo(w * 0.56f, h * 0.54f, w * 0.82f, h * 0.42f, w * 0.96f, h * 0.78f)
            cubicTo(w * 1.02f, h * 0.92f, w * 0.96f, h * 1.06f, w * 0.84f, h * 1.08f)
            close()
        }
        drawPath(
            path = rightPetal,
            brush = Brush.linearGradient(
                colors = listOf(colors.heroRibbonPrimary, colors.heroRibbonDeep),
                start = Offset(w * 0.52f, h * 0.48f),
                end = Offset(w * 0.95f, h),
            ),
        )

        // 3. 外层大弧度皇家蓝主花瓣
        val outerRibbon = Path().apply {
            moveTo(w * 0.08f, h * 1.05f)
            cubicTo(w * 0.02f, h * 0.46f, w * 0.28f, h * 0.04f, w * 0.68f, h * 0.06f)
            cubicTo(w * 0.84f, h * 0.08f, w * 0.78f, h * 0.66f, w * 0.62f, h * 1.06f)
            close()
        }
        drawPath(
            path = outerRibbon,
            brush = Brush.linearGradient(
                colors = listOf(colors.heroRibbonSecondary, colors.heroRibbonPrimary, colors.heroRibbonDeep),
                start = Offset(w * 0.18f, h * 0.08f),
                end = Offset(w * 0.68f, h),
            ),
        )

        // 4. 中层立体折叠流光丝带
        val midFold = Path().apply {
            moveTo(w * 0.16f, h * 1.04f)
            cubicTo(w * 0.12f, h * 0.48f, w * 0.36f, h * 0.14f, w * 0.64f, h * 0.18f)
            cubicTo(w * 0.74f, h * 0.22f, w * 0.64f, h * 0.72f, w * 0.50f, h * 1.04f)
            close()
        }
        drawPath(
            path = midFold,
            brush = Brush.linearGradient(
                colors = listOf(colors.heroRibbonHighlight, colors.heroRibbonSecondary, colors.heroRibbonDeep),
                start = Offset(w * 0.24f, h * 0.16f),
                end = Offset(w * 0.56f, h * 0.98f),
            ),
        )

        // 5. 核心高光丝脊与细亮边描边
        val innerCrest = Path().apply {
            moveTo(w * 0.24f, h * 1.02f)
            cubicTo(w * 0.22f, h * 0.58f, w * 0.40f, h * 0.28f, w * 0.58f, h * 0.32f)
            cubicTo(w * 0.66f, h * 0.36f, w * 0.54f, h * 0.78f, w * 0.42f, h * 1.02f)
            close()
        }
        drawPath(
            path = innerCrest,
            brush = Brush.linearGradient(
                colors = listOf(
                    colors.heroRibbonHighlight.copy(alpha = 0.92f),
                    colors.heroRibbonPrimary,
                    colors.heroRibbonDeep,
                ),
                start = Offset(w * 0.30f, h * 0.28f),
                end = Offset(w * 0.46f, h),
            ),
        )
        drawPath(
            path = midFold,
            brush = Brush.linearGradient(
                colors = listOf(colors.heroRibbonHighlight.copy(alpha = 0.55f), colors.heroOrbBorder),
                start = Offset(w * 0.20f, h * 0.12f),
                end = Offset(w * 0.65f, h * 0.90f),
            ),
            style = Stroke(width = 1.2.dp.toPx()),
        )

        // 6. 底部细腻暗角遮罩，承托居中「进入桌面 ›」高可读对比度
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(
                    colors.heroBottomScrim.copy(alpha = 0f),
                    colors.heroBottomScrim,
                ),
                startY = h * 0.46f,
                endY = h,
            ),
            topLeft = Offset(0f, h * 0.46f),
            size = Size(w, h * 0.54f),
        )
    }
}

@Composable
private fun OfflineBloomBackdropCanvas(modifier: Modifier = Modifier) {
    val colors = NnDeskTheme.colors
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val subtleFold = Path().apply {
            moveTo(w * 0.10f, h * 1.05f)
            cubicTo(w * 0.08f, h * 0.45f, w * 0.34f, h * 0.14f, w * 0.72f, h * 0.18f)
            cubicTo(w * 0.84f, h * 0.24f, w * 0.76f, h * 0.78f, w * 0.60f, h * 1.05f)
            close()
        }
        drawPath(
            path = subtleFold,
            color = colors.hudBorder.copy(alpha = 0.08f),
        )
        drawPath(
            path = subtleFold,
            color = colors.hudBorder,
            style = Stroke(width = 1.dp.toPx()),
        )
    }
}
