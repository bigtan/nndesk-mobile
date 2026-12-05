// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nndesk.mobile.bridge.ConnectSessionParams
import com.nndesk.mobile.bridge.ConsoleBridge
import com.nndesk.mobile.bridge.DeviceCardUi
import com.nndesk.mobile.bridge.SessionInteractionMode
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.components.NnDeskBrandMark
import com.nndesk.mobile.ui.components.StableTopBanner

/**
 * 底部三栏主控台枚举。
 */
enum class ConsoleTab(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
) {
    DEVICES("设备", Icons.Rounded.Devices, Icons.Outlined.Devices),
    ASSIST("远程协助", Icons.Rounded.SwapHoriz, Icons.Outlined.SwapHoriz),
    PROFILE("我的", Icons.Rounded.Person, Icons.Outlined.PersonOutline),
}

/**
 * 竖屏底部三栏主控台根视图：承载极简顶栏、活跃会话返回横幅、三栏正文与省电组播锁生命周期联动。
 */
@Composable
fun ConsoleRootScreen(
    bridge: ConsoleBridge,
    onNavigateToSession: (ConnectSessionParams) -> Unit,
    onReturnActiveSession: () -> Unit,
    onNavigateToTerminal: (endpointOrTicket: String, peerName: String) -> Unit,
    onNavigateToFileTransfer: (endpointOrTicket: String, peerName: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by bridge.state.collectAsStateWithLifecycle()
    val colors = NnDeskTheme.colors
    val spacing = NnDeskTheme.spacing
    var currentTab by rememberSaveable { mutableStateOf(ConsoleTab.DEVICES) }
    var assistTargetDraft by rememberSaveable { mutableStateOf("") }
    var assistPinDraft by rememberSaveable { mutableStateOf("") }
    var assistHintNameDraft by rememberSaveable { mutableStateOf<String?>(null) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, currentTab) {
        val updateVisibility = { resumed: Boolean ->
            bridge.setAssistTabVisible(resumed && currentTab == ConsoleTab.ASSIST)
        }
        updateVisibility(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> updateVisibility(true)
                Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> bridge.setAssistTabVisible(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            bridge.setAssistTabVisible(false)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.surfaceSubtle),
    ) {
        ConsoleTopBar(
            currentTab = currentTab,
            refreshing = state.refreshingDevices,
            onQuickAssistClick = { currentTab = ConsoleTab.ASSIST },
            onRefreshClick = bridge::refreshDevices,
        )

        if (!state.activeSessionPeerName.isNullOrBlank()) {
            ActiveSessionReturnStrip(
                peerName = state.activeSessionPeerName.orEmpty(),
                onReturnSession = onReturnActiveSession,
                onDisconnect = { bridge.disconnectAllSessions("console_banner_disconnect") },
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = spacing.consoleMaxWidth)
                    .fillMaxSize(),
            ) {
                when (currentTab) {
                    ConsoleTab.DEVICES -> DevicesTabScreen(
                        state = state,
                        bridge = bridge,
                        onSwitchToAccount = { currentTab = ConsoleTab.PROFILE },
                        onSwitchToAssist = { currentTab = ConsoleTab.ASSIST },
                        onEnterDesktop = { device: DeviceCardUi, mode: SessionInteractionMode? ->
                            onNavigateToSession(
                                ConnectSessionParams(
                                    targetTicketOrEndpoint = device.endpointId,
                                    deviceId = device.deviceId,
                                    displayNameHint = device.name,
                                    initialMode = mode,
                                ),
                            )
                        },
                        onReturnActiveSession = onReturnActiveSession,
                        onOpenTerminal = { device ->
                            onNavigateToTerminal(device.endpointId, device.name)
                        },
                        onOpenFileTransfer = { device ->
                            onNavigateToFileTransfer(device.endpointId, device.name)
                        },
                    )

                    ConsoleTab.ASSIST -> RemoteAssistTabScreen(
                        state = state,
                        bridge = bridge,
                        targetText = assistTargetDraft,
                        onTargetTextChange = { assistTargetDraft = it },
                        pinText = assistPinDraft,
                        onPinTextChange = { assistPinDraft = it },
                        parsedHintName = assistHintNameDraft,
                        onParsedHintNameChange = { assistHintNameDraft = it },
                        onConnectTarget = { target, pin, hintName ->
                            onNavigateToSession(
                                ConnectSessionParams(
                                    targetTicketOrEndpoint = target,
                                    pinOrPassword = pin,
                                    displayNameHint = hintName,
                                ),
                            )
                        },
                    )

                    ConsoleTab.PROFILE -> ProfileSettingsTabScreen(
                        state = state,
                        bridge = bridge,
                    )
                }
            }

            StableTopBanner(
                message = state.bannerMessage,
                isError = state.bannerIsError,
                onDismiss = bridge::dismissBanner,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .widthIn(max = spacing.consoleMaxWidth)
                    .padding(bottom = 8.dp),
            )
        }

        ConsoleBottomNavigationBar(
            selectedTab = currentTab,
            onSelectTab = { currentTab = it },
        )
    }
}

/**
 * 极简 `56dp` 顶部品牌栏：左侧 `2B` 徽标与 `nnDesk` 品牌名，右侧口令快连与静默旋转刷新。
 */
@Composable
private fun ConsoleTopBar(
    currentTab: ConsoleTab,
    refreshing: Boolean,
    onQuickAssistClick: () -> Unit,
    onRefreshClick: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val spacing = NnDeskTheme.spacing
    val motionAllowed = NnDeskTheme.motionAllowed

    val spinAngle = if (refreshing && motionAllowed) {
        val transition = rememberInfiniteTransition(label = "refresh-spin")
        val angle by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 800, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "refresh-angle",
        )
        angle
    } else {
        0f
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.sidebar)
            .windowInsetsPadding(WindowInsets.statusBars),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(spacing.topBarHeight)
                .padding(start = 16.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                NnDeskBrandMark(size = 24.dp)
                Text(
                    text = "nnDesk",
                    style = NnDeskTheme.typography.heading.copy(fontSize = 18.sp),
                    color = colors.foreground,
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (currentTab != ConsoleTab.ASSIST) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(
                                minWidth = spacing.minTouchTarget,
                                minHeight = spacing.minTouchTarget,
                            )
                            .clip(NnDeskTheme.shapes.ctrl)
                            .clickable(role = Role.Button, onClick = onQuickAssistClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Link,
                            contentDescription = "口令快连",
                            tint = colors.muted,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .defaultMinSize(
                            minWidth = spacing.minTouchTarget,
                            minHeight = spacing.minTouchTarget,
                        )
                        .clip(NnDeskTheme.shapes.ctrl)
                        .clickable(role = Role.Button, onClick = onRefreshClick),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新设备在线状态",
                        tint = colors.muted,
                        modifier = Modifier
                            .size(21.dp)
                            .rotate(spinAngle),
                    )
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = colors.border)
    }
}

/**
 * 存在后台保持远控会话时紧贴顶栏下方的返回/断开横幅。
 */
@Composable
private fun ActiveSessionReturnStrip(
    peerName: String,
    onReturnSession: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.accentSoft)
            .clickable(onClick = onReturnSession)
            .padding(start = 16.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "正在远控 $peerName · 点击返回画面",
            style = NnDeskTheme.typography.smMedium,
            color = colors.accent,
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 10.dp),
        )
        Box(
            modifier = Modifier
                .defaultMinSize(
                    minWidth = NnDeskTheme.spacing.minTouchTarget,
                    minHeight = NnDeskTheme.spacing.minTouchTarget,
                )
                .clickable(role = Role.Button, onClick = onDisconnect),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "断开",
                style = NnDeskTheme.typography.smMedium,
                color = colors.danger,
            )
        }
    }
    HorizontalDivider(thickness = 1.dp, color = colors.border)
}

/**
 * 底部 `64dp` 三栏导航栏，选中态采用 `selected` 胶囊填充与字重对比，不堆砌花哨徽章。
 */
@Composable
private fun ConsoleBottomNavigationBar(
    selectedTab: ConsoleTab,
    onSelectTab: (ConsoleTab) -> Unit,
) {
    val colors = NnDeskTheme.colors
    val spacing = NnDeskTheme.spacing

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.sidebar)
            .windowInsetsPadding(WindowInsets.navigationBars),
    ) {
        HorizontalDivider(thickness = 1.dp, color = colors.border)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(spacing.bottomBarHeight)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ConsoleTab.entries.forEach { tab ->
                val isSelected = tab == selectedTab
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = spacing.minTouchTarget)
                        .clip(NnDeskTheme.shapes.ctrl)
                        .clickable(role = Role.Tab) { onSelectTab(tab) }
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .clip(NnDeskTheme.shapes.pill)
                            .background(if (isSelected) colors.selected else colors.sidebar)
                            .padding(horizontal = 18.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (isSelected) tab.selectedIcon else tab.unselectedIcon,
                            contentDescription = tab.label,
                            tint = if (isSelected) colors.accent else colors.muted,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                    Text(
                        text = tab.label,
                        style = NnDeskTheme.typography.micro,
                        color = if (isSelected) colors.foreground else colors.muted,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
            }
        }
    }
}
