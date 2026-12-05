// @author kongweiguang
package com.nndesk.mobile.ui.session

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nndesk.mobile.bridge.RemoteSessionController
import com.nndesk.mobile.bridge.SessionInteractionMode
import com.nndesk.mobile.bridge.SessionLifecyclePhase
import com.nndesk.mobile.theme.NnDeskTheme
import kotlinx.coroutines.launch

/**
 * 沉浸式远程桌面会话顶层视窗（`RemoteSessionScreen`）：
 * 统一编排 95%+ 纯净 `SurfaceView` 硬解画布、三态触控手势与蓝牙物理键鼠引擎、0ms 本地光标叠加层、
 * 贴边半透明吸附悬浮球、毛玻璃控制中心抽屉、电脑组合键三态粘滞扩展栏及多阶段连接/异常恢复弹层。
 */
@Composable
fun RemoteSessionScreen(
    controller: RemoteSessionController,
    onOpenFileTransfer: () -> Unit,
    onOpenTerminal: () -> Unit,
    onExitSession: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by controller.state.collectAsStateWithLifecycle()
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    // 沉浸式横竖屏与系统状态栏/挖孔屏管理
    SessionWindowImmersiveEffect(landscapeLocked = uiState.landscapeLocked)

    // 当底层会话已彻底进入 CLOSED 终态时自动退出会话页面
    LaunchedEffect(uiState.phase) {
        if (uiState.phase == SessionLifecyclePhase.CLOSED) {
            onExitSession()
        }
    }

    val deviceMaxRefreshHz = rememberDeviceMaxRefreshHz()
    val canvasFocusRequester = remember { FocusRequester() }
    val imeFocusRequester = remember { FocusRequester() }

    // 本地 0ms 光标实时单位坐标（手指滑动同帧立即更新，零网络 RTT 延迟）
    var cursorU by remember { mutableFloatStateOf(uiState.cursor.xUnit.coerceIn(0f, 1f)) }
    var cursorV by remember { mutableFloatStateOf(uiState.cursor.yUnit.coerceIn(0f, 1f)) }

    // 画布双指捏合无级缩放（1.0x - 4.0x）与平移状态；切换远端显示器时归位 1.0x
    var viewportTransform by remember(uiState.activeDisplayId) {
        mutableStateOf(ViewportTransform())
    }

    // 贴边悬浮球位置与面板显隐状态
    var dockEdge by rememberSaveable { mutableStateOf(ControlBallDockEdge.RIGHT) }
    var ballVerticalFraction by rememberSaveable { mutableFloatStateOf(0.38f) }
    var controlCenterOpen by rememberSaveable { mutableStateOf(false) }
    var shortcutBarVisible by rememberSaveable { mutableStateOf(false) }
    var showTelemetryPill by rememberSaveable { mutableStateOf(true) }
    var externalMouseActive by remember { mutableStateOf(false) }

    // 触屏直点轻量点击涟漪动画
    val rippleAnim = remember { Animatable(1f) }
    var rippleOrigin by remember { mutableStateOf<Pair<Float, Float>?>(null) }

    // 电脑扩展栏三态粘滞修饰键状态机
    val stickyMachine = remember { StickyModifierMachine() }
    var modifierStates by remember { mutableStateOf(stickyMachine.snapshot()) }

    fun dispatchKeyboardWireCommands(commands: List<KeyboardWireCommand>) {
        if (commands.isEmpty()) return
        val canSend = uiState.phase == SessionLifecyclePhase.STREAMING &&
            uiState.interactionMode != SessionInteractionMode.VIEW_ONLY
        for (cmd in commands) {
            when (cmd) {
                is KeyboardWireCommand.HidKey -> {
                    if (canSend || !cmd.pressed) {
                        controller.sendKeyHid(cmd.hidUsage, cmd.pressed, cmd.modifiersMask)
                    }
                }
                is KeyboardWireCommand.UnicodeText -> {
                    if (canSend) controller.sendText(cmd.text)
                }
                KeyboardWireCommand.ReleaseAllModifiers -> {
                    controller.releaseAllModifiers()
                }
            }
        }
        modifierStates = stickyMachine.snapshot()
    }

    fun resetAndReleaseModifiers() {
        val cmds = stickyMachine.forceReleaseAll()
        modifierStates = stickyMachine.snapshot()
        dispatchKeyboardWireCommands(cmds)
    }

    // 死守零卡键生命周期铁律
    SessionModifierReleaseGuard(
        controller = controller,
        interactionMode = uiState.interactionMode,
        phase = uiState.phase,
        onResetLocalStickyState = {
            stickyMachine.forceReleaseAll()
            modifierStates = stickyMachine.snapshot()
        },
    )

    // 观看模式自动收起底部虚拟键盘扩展栏；切回指针模式时同步最新光标落点
    LaunchedEffect(uiState.interactionMode) {
        if (uiState.interactionMode == SessionInteractionMode.VIEW_ONLY) {
            shortcutBarVisible = false
        } else if (uiState.interactionMode == SessionInteractionMode.POINTER) {
            cursorU = uiState.cursor.xUnit.coerceIn(0f, 1f)
            cursorV = uiState.cursor.yUnit.coerceIn(0f, 1f)
        }
    }

    val rippleDurationMs = NnDeskTheme.motion.transitionDurationMs.coerceAtLeast(80)

    fun gracefulExitSession() {
        resetAndReleaseModifiers()
        controller.disconnect()
        onExitSession()
    }

    // 系统返回手势分层处理：先关抽屉 -> 再收键盘扩展栏 -> 最后呼出控制中心确认或优雅退出
    BackHandler {
        when {
            controlCenterOpen -> controlCenterOpen = false
            shortcutBarVisible -> shortcutBarVisible = false
            uiState.phase != SessionLifecyclePhase.STREAMING -> gracefulExitSession()
            else -> {
                resetAndReleaseModifiers()
                controlCenterOpen = true
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(NnDeskTheme.colors.videoCanvasBackdrop),
    ) {
        val containerWidthPx = with(density) { maxWidth.toPx() }
        val containerHeightPx = with(density) { maxHeight.toPx() }

        val geometry = remember(
            containerWidthPx,
            containerHeightPx,
            uiState.videoWidth,
            uiState.videoHeight,
            viewportTransform,
        ) {
            SessionViewportGeometry(
                containerWidthPx = containerWidthPx,
                containerHeightPx = containerHeightPx,
                rawRemoteWidth = uiState.videoWidth,
                rawRemoteHeight = uiState.videoHeight,
                rawTransform = viewportTransform,
            )
        }

        val canSendInput = uiState.phase == SessionLifecyclePhase.STREAMING &&
            uiState.interactionMode != SessionInteractionMode.VIEW_ONLY

        // 第 1 & 2 层：三态手势与外设捕获 + 零拷贝 SurfaceView 视频画布 + 0ms 光标层
        TouchGestureEngine(
            controller = controller,
            interactionMode = uiState.interactionMode,
            canSendRemoteInput = canSendInput,
            activeDisplayId = uiState.activeDisplayId,
            geometry = geometry,
            cursorU = cursorU,
            cursorV = cursorV,
            activeModifiersMask = stickyMachine.activeModifierMask(),
            canvasFocusRequester = canvasFocusRequester,
            onCursorMoved = { nextU, nextV ->
                cursorU = nextU
                cursorV = nextV
            },
            onTransformChanged = { nextTf ->
                viewportTransform = nextTf
            },
            onRemoteClickCompleted = {
                dispatchKeyboardWireCommands(stickyMachine.onPointerClickCompleted())
            },
            onDirectTouchTapRipple = { rx, ry ->
                rippleOrigin = rx to ry
                scope.launch {
                    rippleAnim.snapTo(0f)
                    rippleAnim.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(rippleDurationMs),
                    )
                    rippleOrigin = null
                }
            },
            onExternalMouseDetected = {
                externalMouseActive = true
                shortcutBarVisible = false
            },
            onExternalKeyboardDetected = {
                shortcutBarVisible = false
            },
        ) {
            VideoSurfaceCanvas(
                controller = controller,
                geometry = geometry,
            )

            val activeRipple = rippleOrigin?.let { (rx, ry) ->
                DirectTouchRippleState(
                    containerX = rx,
                    containerY = ry,
                    progress = rippleAnim.value,
                )
            }
            CursorOverlay(
                interactionMode = uiState.interactionMode,
                externalMouseActive = externalMouseActive,
                cursorU = cursorU,
                cursorV = cursorV,
                remoteCursor = uiState.cursor,
                geometry = geometry,
                touchRipple = activeRipple,
            )
        }

        // 第 3 层：多阶段建连握手轻卡片 / 连接失败恢复卡（严格对齐 design-mobile.md §6）
        SessionLifecycleStateCardOverlay(
            phase = uiState.phase,
            peerName = uiState.peerName,
            errorMessage = uiState.errorMessage,
            onRetry = { controller.reconnect() },
            onCancelOrExit = ::gracefulExitSession,
        )

        // 第 4 层：顶部穿透式遥测微胶囊、观看模式锁标与断线重连提示条
        SessionTopStatusOverlay(
            showTelemetryPill = showTelemetryPill,
            interactionMode = uiState.interactionMode,
            phase = uiState.phase,
            reconnectAttempt = uiState.reconnectAttempt,
            telemetry = uiState.telemetry,
            bannerMessage = uiState.bannerMessage,
            onUnlockViewOnly = {
                controller.setInteractionMode(SessionInteractionMode.POINTER)
            },
            onRetryReconnect = { controller.reconnect() },
            onExitSession = ::gracefulExitSession,
            onDismissBanner = { controller.dismissBanner() },
        )

        // 第 5 层：贴边半透明可拖拽吸附悬浮球
        FloatingControlBall(
            containerWidthPx = containerWidthPx,
            containerHeightPx = containerHeightPx,
            dockEdge = dockEdge,
            verticalFraction = ballVerticalFraction,
            interactionMode = uiState.interactionMode,
            phase = uiState.phase,
            telemetry = uiState.telemetry,
            controlCenterOpen = controlCenterOpen,
            onDockChanged = { nextEdge, nextFrac ->
                dockEdge = nextEdge
                ballVerticalFraction = nextFrac
            },
            onClick = {
                resetAndReleaseModifiers()
                controlCenterOpen = true
            },
        )

        // 第 6 层：紧贴软键盘顶部的电脑组合键三态粘滞扩展栏
        ExtendedShortcutBar(
            visible = shortcutBarVisible && uiState.interactionMode != SessionInteractionMode.VIEW_ONLY,
            peerOs = uiState.peerOs,
            modifierStates = modifierStates,
            imeFocusRequester = imeFocusRequester,
            onModifierTap = { mod, nowMs ->
                dispatchKeyboardWireCommands(stickyMachine.onModifierTap(mod, nowMs))
            },
            onOrdinaryKeyTap = { hid ->
                dispatchKeyboardWireCommands(stickyMachine.onOrdinaryKeyTap(hid))
            },
            onChordTap = { mods, hid ->
                dispatchKeyboardWireCommands(stickyMachine.onChordTap(mods, hid))
            },
            onSoftTextCommitted = { text ->
                dispatchKeyboardWireCommands(stickyMachine.onSoftInputText(text))
            },
            onCollapseBar = {
                shortcutBarVisible = false
                runCatching { canvasFocusRequester.requestFocus() }
            },
            modifier = Modifier.align(Alignment.BottomCenter),
        )

        // 第 7 层：毛玻璃控制中心抽屉
        ControlCenterSheet(
            visible = controlCenterOpen,
            dockEdge = dockEdge,
            containerWidthPx = containerWidthPx,
            containerHeightPx = containerHeightPx,
            deviceMaxRefreshHz = deviceMaxRefreshHz,
            isCanvasZoomed = geometry.transform.isZoomed,
            showTelemetryPill = showTelemetryPill,
            uiState = uiState,
            controller = controller,
            onDismiss = { controlCenterOpen = false },
            onOpenVirtualKeyboard = {
                if (uiState.interactionMode == SessionInteractionMode.VIEW_ONLY) {
                    controller.setInteractionMode(SessionInteractionMode.POINTER)
                }
                externalMouseActive = false
                shortcutBarVisible = true
            },
            onResetCanvasZoom = {
                viewportTransform = ViewportTransform()
            },
            onToggleTelemetryPill = { showTelemetryPill = it },
            onOpenFileTransfer = {
                resetAndReleaseModifiers()
                onOpenFileTransfer()
            },
            onOpenTerminal = {
                resetAndReleaseModifiers()
                onOpenTerminal()
            },
            onExitSession = ::gracefulExitSession,
        )
    }
}

/**
 * 多阶段连接握手与终态失败恢复居中轻卡片（严格杜绝假进度条与不可取消死锁）。
 */
@Composable
private fun SessionLifecycleStateCardOverlay(
    phase: SessionLifecyclePhase,
    peerName: String,
    errorMessage: String?,
    onRetry: () -> Unit,
    onCancelOrExit: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val typography = NnDeskTheme.typography
    val shapes = NnDeskTheme.shapes
    val metrics = NnDeskTheme.metrics

    val connectingStageText = when (phase) {
        SessionLifecyclePhase.IDLE,
        SessionLifecyclePhase.RESOLVING_PEER,
        -> "正在寻址远端主机…"
        SessionLifecyclePhase.CONNECTING_TRANSPORT -> "正在建立端到端加密通道…"
        SessionLifecyclePhase.AUTHENTICATING -> "正在验证连接权限与身份凭证…"
        SessionLifecyclePhase.NEGOTIATING_STREAM -> "正在协商超低延迟硬件视频流…"
        SessionLifecyclePhase.DISCONNECTING -> "正在安全回收远控会话…"
        else -> null
    }

    if (connectingStageText == null && phase != SessionLifecyclePhase.FAILED) {
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.scrim),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 260.dp, max = 360.dp)
                .clip(shapes.card)
                .background(colors.popupSurface)
                .border(metrics.hairline, colors.popupBorder, shapes.card)
                .padding(metrics.xl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(metrics.md),
        ) {
            if (phase == SessionLifecyclePhase.FAILED) {
                Text(
                    text = "连接未能建立",
                    style = typography.heading,
                    color = colors.foreground,
                )
                Text(
                    text = errorMessage?.takeIf { it.isNotBlank() } ?: "远端主机未响应或网络不可达，请检查设备在线状态后重试。",
                    style = typography.body,
                    color = colors.muted,
                    textAlign = TextAlign.Center,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(metrics.sm)) {
                    Box(
                        modifier = Modifier
                            .heightIn(min = metrics.minTouchTarget)
                            .clip(shapes.ctrl)
                            .background(colors.surfaceSubtle)
                            .border(metrics.hairline, colors.borderStrong, shapes.ctrl)
                            .clickable(role = Role.Button, onClick = onCancelOrExit)
                            .padding(horizontal = 18.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = "返回", style = typography.bodyMedium, color = colors.foreground)
                    }
                    Box(
                        modifier = Modifier
                            .heightIn(min = metrics.minTouchTarget)
                            .clip(shapes.ctrl)
                            .background(colors.accent)
                            .clickable(role = Role.Button, onClick = onRetry)
                            .padding(horizontal = 18.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = "重新连接", style = typography.bodyMedium, color = colors.primaryForeground)
                    }
                }
            } else {
                CircularProgressIndicator(
                    color = colors.accent,
                    strokeWidth = 2.5.dp,
                    modifier = Modifier.size(30.dp),
                )
                Text(
                    text = peerName,
                    style = typography.heading,
                    color = colors.foreground,
                )
                Text(
                    text = connectingStageText ?: "",
                    style = typography.sm,
                    color = colors.muted,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Box(
                    modifier = Modifier
                        .heightIn(min = metrics.minTouchTarget)
                        .clip(shapes.ctrl)
                        .background(colors.surfaceSubtle)
                        .border(metrics.hairline, colors.borderStrong, shapes.ctrl)
                        .clickable(role = Role.Button, onClick = onCancelOrExit)
                        .padding(horizontal = 20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "取消连接", style = typography.smMedium, color = colors.foreground)
                }
            }
        }
    }
}
