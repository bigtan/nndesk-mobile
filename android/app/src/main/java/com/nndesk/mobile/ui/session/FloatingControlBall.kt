// @author kongweiguang
package com.nndesk.mobile.ui.session

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.SessionInteractionMode
import com.nndesk.mobile.bridge.SessionLifecyclePhase
import com.nndesk.mobile.bridge.SessionTelemetryUi
import com.nndesk.mobile.bridge.TransportPathUi
import com.nndesk.mobile.theme.CONTROL_BALL_IDLE_DELAY_MS
import com.nndesk.mobile.theme.NnDeskTheme
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * 悬浮球贴边吸附侧枚举（决定松手吸附边与控制中心横屏侧滑抽屉弹出方向）。
 */
enum class ControlBallDockEdge {
    LEFT,
    RIGHT,
}

/**
 * 贴边半透明可吸附悬浮球（`FloatingControlBall`，严格对齐 `design-mobile.md` §4.3）：
 * - 视觉直径 `44.dp`，外围保证 `48.dp × 48.dp` 触控热区，安全避让摄像头挖孔区；
 * - 支持全画布自由拖拽调整高度，松手后以 `140ms` 平滑吸附至左/右最近屏幕边缘；
 * - 闲置 `3000ms` 自动降为 `0.42f` 轻透态并向贴边方向内缩 `10.dp`，触碰瞬间恢复 `0.94f` 清晰态；
 * - 观看模式下中心切换为醒目安全锁图标，右下角嵌 `8.dp` 实时链路状态圆点。
 */
@Composable
fun FloatingControlBall(
    containerWidthPx: Float,
    containerHeightPx: Float,
    dockEdge: ControlBallDockEdge,
    verticalFraction: Float,
    interactionMode: SessionInteractionMode,
    phase: SessionLifecyclePhase,
    telemetry: SessionTelemetryUi,
    controlCenterOpen: Boolean,
    onDockChanged: (ControlBallDockEdge, Float) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (containerWidthPx <= 0f || containerHeightPx <= 0f) return

    val colors = NnDeskTheme.colors
    val typography = NnDeskTheme.typography
    val shapes = NnDeskTheme.shapes
    val metrics = NnDeskTheme.metrics
    val transitionMs = NnDeskTheme.motion.transitionDurationMs
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current

    val cutoutPadding = WindowInsets.displayCutout.asPaddingValues()
    val safeLeftPx = with(density) {
        (cutoutPadding.calculateLeftPadding(layoutDirection) + 6.dp).toPx()
    }
    val safeRightPx = with(density) {
        (cutoutPadding.calculateRightPadding(layoutDirection) + 6.dp).toPx()
    }
    val safeTopPx = with(density) { (cutoutPadding.calculateTopPadding() + 12.dp).toPx() }
    val safeBottomPx = with(density) { (cutoutPadding.calculateBottomPadding() + 16.dp).toPx() }
    val hitSizePx = with(density) { metrics.minTouchTarget.toPx() }

    val minX = safeLeftPx
    val maxX = (containerWidthPx - safeRightPx - hitSizePx).coerceAtLeast(minX)
    val minY = safeTopPx
    val maxY = (containerHeightPx - safeBottomPx - hitSizePx).coerceAtLeast(minY)

    var isDragging by remember { mutableStateOf(false) }
    var dragRawX by remember { mutableFloatStateOf(0f) }
    var dragRawY by remember { mutableFloatStateOf(0f) }
    var interactionTick by remember { mutableIntStateOf(0) }
    var isIdleDimmed by remember { mutableStateOf(false) }

    // 3000ms 无交互自动进入半隐轻透态；抽屉展开或正在拖拽期间保持高亮
    LaunchedEffect(interactionTick, isDragging, controlCenterOpen) {
        if (isDragging || controlCenterOpen) {
            isIdleDimmed = false
        } else {
            isIdleDimmed = false
            delay(CONTROL_BALL_IDLE_DELAY_MS)
            isIdleDimmed = true
        }
    }

    val dockedTargetX = if (dockEdge == ControlBallDockEdge.LEFT) minX else maxX
    val dockedTargetY = (minY + (maxY - minY) * verticalFraction.coerceIn(0.05f, 0.92f))
        .coerceIn(minY, maxY)

    val animatedSnapX by animateFloatAsState(
        targetValue = if (isDragging) dragRawX else dockedTargetX,
        animationSpec = tween(durationMillis = if (isDragging) 0 else transitionMs, easing = FastOutSlowInEasing),
        label = "ballSnapX",
    )
    val animatedSnapY by animateFloatAsState(
        targetValue = if (isDragging) dragRawY else dockedTargetY,
        animationSpec = tween(durationMillis = if (isDragging) 0 else transitionMs, easing = FastOutSlowInEasing),
        label = "ballSnapY",
    )
    val ballAlpha by animateFloatAsState(
        targetValue = if (isIdleDimmed) 0.42f else 0.94f,
        animationSpec = tween(durationMillis = transitionMs),
        label = "ballAlpha",
    )
    val tuckOffsetDp by animateDpAsState(
        targetValue = when {
            !isIdleDimmed || isDragging -> 0.dp
            dockEdge == ControlBallDockEdge.LEFT -> (-10).dp
            else -> 10.dp
        },
        animationSpec = tween(durationMillis = transitionMs),
        label = "ballTuckOffset",
    )

    val linkDotColor = when {
        phase == SessionLifecyclePhase.RECONNECTING || phase == SessionLifecyclePhase.FAILED ->
            colors.danger
        telemetry.path == TransportPathUi.RELAY -> colors.warning
        telemetry.path == TransportPathUi.DIRECT_LAN || telemetry.path == TransportPathUi.DIRECT_WAN ->
            colors.successDot
        else -> colors.warning
    }

    Box(
        modifier = modifier
            .offset {
                IntOffset(
                    x = (animatedSnapX + with(density) { tuckOffsetDp.toPx() }).roundToInt(),
                    y = animatedSnapY.roundToInt(),
                )
            }
            .size(metrics.minTouchTarget)
            .alpha(ballAlpha)
            .semantics { contentDescription = "打开远控控制中心" }
            .pointerInput(minX, maxX, minY, maxY, dockEdge, verticalFraction) {
                detectDragGestures(
                    onDragStart = {
                        interactionTick++
                        dragRawX = dockedTargetX
                        dragRawY = dockedTargetY
                        isDragging = true
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        dragRawX = (dragRawX + dragAmount.x).coerceIn(minX, maxX)
                        dragRawY = (dragRawY + dragAmount.y).coerceIn(minY, maxY)
                    },
                    onDragEnd = {
                        isDragging = false
                        interactionTick++
                        val center = dragRawX + hitSizePx * 0.5f
                        val nextEdge = if (center < containerWidthPx * 0.5f) {
                            ControlBallDockEdge.LEFT
                        } else {
                            ControlBallDockEdge.RIGHT
                        }
                        val spanY = (maxY - minY).coerceAtLeast(1f)
                        val nextFrac = ((dragRawY - minY) / spanY).coerceIn(0.05f, 0.92f)
                        onDockChanged(nextEdge, nextFrac)
                    },
                    onDragCancel = {
                        isDragging = false
                        interactionTick++
                    },
                )
            }
            .clickable(role = Role.Button) {
                interactionTick++
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(metrics.controlBallVisualSize)
                .clip(shapes.pill)
                .background(colors.controlBallSurface)
                .border(metrics.hairline, colors.controlBallBorder, shapes.pill),
            contentAlignment = Alignment.Center,
        ) {
            if (interactionMode == SessionInteractionMode.VIEW_ONLY) {
                Icon(
                    imageVector = Icons.Outlined.Lock,
                    contentDescription = "观看模式已锁定",
                    tint = colors.warning,
                    modifier = Modifier.size(20.dp),
                )
            } else {
                Text(
                    text = "2B",
                    style = typography.smMedium.copy(fontWeight = FontWeight.Bold),
                    color = colors.controlBallForeground,
                )
            }
        }

        // 右下角实时链路状态圆点
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(3.dp)
                .size(9.dp)
                .clip(shapes.pill)
                .background(linkDotColor)
                .border(metrics.hairline, colors.videoCanvasBackdrop, shapes.pill),
        )
    }
}

/**
 * 顶缘非阻塞状态微胶囊叠加层：
 * 1. 可选展示紧凑性能监控微胶囊（`LAN P2P · 4ms · 60fps`，纯穿透不阻挡下层远端点击）；
 * 2. 观看模式（`VIEW_ONLY`）顶部防误触安全锁提示与一键解锁入口；
 * 3. 网络切换重连中或系统回执横幅（支持立即重试、退出或关闭提示）。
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
) {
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
        // 右上角紧凑穿透式网络遥测微胶囊（P2P/Relay · RTT ms · fps）
        if (showTelemetryPill && phase == SessionLifecyclePhase.STREAMING) {
            val statusDot = when {
                telemetry.path == TransportPathUi.RELAY || telemetry.rttMs >= 90 -> colors.warning
                telemetry.rttMs >= 180 -> colors.danger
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

        // 顶部居中状态栈：观看模式锁标 / 断线重连横幅 / 系统回执提示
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
