// @author kongweiguang
package com.nndesk.mobile.ui.session

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.SessionInteractionMode
import com.nndesk.mobile.bridge.SessionLifecyclePhase
import com.nndesk.mobile.bridge.SessionTelemetryUi
import com.nndesk.mobile.bridge.TransportPathUi
import com.nndesk.mobile.theme.NnDeskTheme
import kotlin.math.roundToInt

/**
 * 顶缘非阻塞状态微胶囊叠加层（`SessionTopStatusOverlay`）：
 * 1. 可选展示紧凑性能监控微胶囊（`LAN P2P · 4ms · 60fps`）；
 * 2. 观看模式（`VIEW_ONLY`）顶部防误触安全锁提示与一键解锁入口；
 * 3. 网络波动重连中或系统回执横幅；
 * 4. 当 `ControlCenterSheet` 或外部抽屉打开（[overlayOpen] 为 `true`）时自动隐藏，彻底消除抽屉背景透底重影。
 */
@Composable
fun SessionTopStatusOverlay(
    showTelemetryPill: Boolean,
    interactionMode: SessionInteractionMode,
    phase: SessionLifecyclePhase,
    reconnectAttempt: Int,
    telemetry: SessionTelemetryUi,
    bannerMessage: String?,
    onUnlockViewOnly: () -> Unit,
    onRetryReconnect: () -> Unit,
    onExitSession: () -> Unit,
    onDismissBanner: () -> Unit,
    modifier: Modifier = Modifier,
    overlayOpen: Boolean = false,
) {
    if (overlayOpen) return

    val colors = NnDeskTheme.colors
    val typography = NnDeskTheme.typography
    val shapes = NnDeskTheme.shapes
    val metrics = NnDeskTheme.metrics
    val cutout = WindowInsets.displayCutout.asPaddingValues()

    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(cutout)
            .padding(horizontal = metrics.md, vertical = metrics.sm),
    ) {
        if (showTelemetryPill && phase == SessionLifecyclePhase.STREAMING) {
            val statusDot = when {
                telemetry.rttMs >= 180 -> colors.danger
                telemetry.path == TransportPathUi.RELAY || telemetry.rttMs >= 90 -> colors.warning
                else -> colors.hudAccent
            }
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .clip(shapes.pill)
                    .background(colors.hudSurface)
                    .border(metrics.hairline, colors.hudBorder, shapes.pill)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(shapes.pill)
                        .background(statusDot),
                )
                val fpsInt = telemetry.fps.roundToInt().coerceAtLeast(0)
                Text(
                    text = "${telemetry.pathBadgeText()} · ${telemetry.rttMs}ms · ${fpsInt}fps",
                    style = typography.monoXs,
                    color = colors.hudForeground,
                )
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(metrics.xs),
        ) {
            if (interactionMode == SessionInteractionMode.VIEW_ONLY &&
                phase == SessionLifecyclePhase.STREAMING
            ) {
                Row(
                    modifier = Modifier
                        .heightIn(min = 36.dp)
                        .clip(shapes.pill)
                        .background(colors.hudSurface)
                        .border(metrics.hairline, colors.hudBorder, shapes.pill)
                        .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Lock,
                        contentDescription = null,
                        tint = colors.warning,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = "观看模式 · 防误触已锁",
                        style = typography.xs,
                        color = colors.hudForeground,
                    )
                    Row(
                        modifier = Modifier
                            .heightIn(min = 32.dp)
                            .clip(shapes.pill)
                            .background(colors.accentSoft)
                            .clickable(role = Role.Button, onClick = onUnlockViewOnly)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.LockOpen,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = "解锁操控",
                            style = typography.micro,
                            color = colors.hudForeground,
                        )
                    }
                }
            }

            if (phase == SessionLifecyclePhase.RECONNECTING) {
                Row(
                    modifier = Modifier
                        .clip(shapes.pill)
                        .background(colors.hudSurface)
                        .border(metrics.hairline, colors.warning, shapes.pill)
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val attemptLabel = if (reconnectAttempt > 0) "（第 $reconnectAttempt 次）" else ""
                    Text(
                        text = "网络波动，正在自动重连$attemptLabel…",
                        style = typography.xs,
                        color = colors.hudForeground,
                    )
                    Text(
                        text = "立即重试",
                        style = typography.smMedium,
                        color = colors.accent,
                        modifier = Modifier
                            .clip(shapes.sm)
                            .clickable(role = Role.Button, onClick = onRetryReconnect)
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                    Text(
                        text = "退出",
                        style = typography.smMedium,
                        color = colors.danger,
                        modifier = Modifier
                            .clip(shapes.sm)
                            .clickable(role = Role.Button, onClick = onExitSession)
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                }
            }

            if (!bannerMessage.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .clip(shapes.pill)
                        .background(colors.hudSurface)
                        .border(metrics.hairline, colors.hudBorder, shapes.pill)
                        .padding(start = 14.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = bannerMessage,
                        style = typography.xs,
                        color = colors.hudForeground,
                    )
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(shapes.pill)
                            .clickable(role = Role.Button, onClick = onDismissBanner),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "关闭提示",
                            tint = colors.muted,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
    }
}
