// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.OndemandVideo
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.ConsoleBridge
import com.nndesk.mobile.bridge.DeviceAppsSectionUi
import com.nndesk.mobile.bridge.DeviceCardUi
import com.nndesk.mobile.bridge.DeviceReachability
import com.nndesk.mobile.bridge.RemoteAppItemUi
import com.nndesk.mobile.bridge.RemotePowerCommand
import com.nndesk.mobile.bridge.SessionInteractionMode
import com.nndesk.mobile.bridge.requiresCredentialForQuickLaunch
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.components.ActionStripCell
import com.nndesk.mobile.ui.components.ConfirmActionDialog
import com.nndesk.mobile.ui.components.SingleInputDialog

/**
 * 移动端独立设备详情页：
 * 1. 顶栏：`<` 返回 + `[● 在线]` / `[○ 离线]` 状态胶囊 + 粗体电脑名称 + `⋮` 三点菜单；
 * 2. 一体化大圆角桌面预览卡：Windows 11 流光丝带画布 + `进入桌面 ›` + 4 格/宽屏 5 格平衡白底动作条；
 * 3. `更多(⊞)` 干净底部抽屉：端口映射、锁定远端桌面、配置 WoL MAC、重启/关机二次确认；
 * 4. 下方「快速启动」4 列/宽屏 5 列远端已安装应用网格与自定义启动路径添加：非同账号且无缓存凭据/活跃会话时
 *    先弹出 [QuickLaunchCredentialSheet] 收集验证码或密码后再建连启动，同账号或已缓存凭据设备保持直启。
 */
@Composable
internal fun DeviceDetailScreen(
    device: DeviceCardUi,
    appsSection: DeviceAppsSectionUi,
    activeSessionPeerName: String?,
    bridge: ConsoleBridge,
    onBack: () -> Unit,
    onEnterDesktop: (mode: SessionInteractionMode?, launchApp: RemoteAppItemUi?, pinOrPassword: String) -> Unit,
    onReturnActiveSession: () -> Unit,
    onOpenFileTransfer: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenPortForward: () -> Unit,
    modifier: Modifier = Modifier,
    activeSessionEndpointId: String? = null,
    cachedCredential: String? = null,
    legacyServerMode: Boolean = false,
    onCacheCredential: (String) -> Unit = {},
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    val isOnline = device.reachability == DeviceReachability.ONLINE
    val activeSessionForThisPeer = device.activeSessionOpen ||
        (activeSessionEndpointId != null && activeSessionEndpointId.equals(device.endpointId, ignoreCase = true))
    val needsQuickLaunchCredential = requiresCredentialForQuickLaunch(
        device = device,
        cachedCredential = cachedCredential,
        hasActiveSession = activeSessionForThisPeer,
    )
    val reusableCredential = if (device.isSameAccountTrusted || activeSessionForThisPeer) {
        ""
    } else {
        cachedCredential.orEmpty().trim()
    }

    var showMoreDrawer by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showWolDialog by remember { mutableStateOf(false) }
    var pendingPowerConfirm by remember { mutableStateOf<RemotePowerCommand?>(null) }
    var pendingCredentialLaunch by remember(device.endpointId) {
        mutableStateOf<Pair<SessionInteractionMode?, RemoteAppItemUi?>?>(null)
    }
    var offlineHint by remember { mutableStateOf<String?>(null) }

    fun requireOnlineOrHint(featureName: String, action: () -> Unit) {
        if (isOnline) {
            offlineHint = null
            action()
        } else {
            offlineHint = "「${device.name}」当前离线，无法打开$featureName"
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.sidebar),
    ) {
        DeviceDetailTopBar(
            device = device,
            onBack = onBack,
            onRefreshAll = {
                bridge.refreshDevices()
                if (isOnline) {
                    bridge.refreshRemoteApps(device)
                }
            },
            onRename = { showRenameDialog = true },
            onToggleFavorite = { bridge.setDeviceFavorite(device.deviceId, !device.favorite) },
            onConfigureWol = { showWolDialog = true },
            onWakeDevice = { bridge.wakeDevice(device.deviceId) },
            onDelete = { showDeleteConfirm = true },
        )

        if (!activeSessionPeerName.isNullOrBlank()) {
            ActiveSessionReturnStrip(
                peerName = activeSessionPeerName,
                onReturnSession = onReturnActiveSession,
                onDisconnect = { bridge.disconnectAllSessions("detail_banner_disconnect") },
            )
        }

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            val isWideTablet = maxWidth >= 560.dp
            val contentMaxWidth = if (isWideTablet) 760.dp else NnDeskTheme.spacing.consoleMaxWidth
            val heroHeight = if (isWideTablet) 216.dp else 184.dp
            val appGridCols = if (isWideTablet) 5 else 4

            Column(
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                if (offlineHint != null) {
                    OfflineActionHintRow(
                        hint = offlineHint.orEmpty(),
                        onDismiss = { offlineHint = null },
                    )
                }

                // 一体化大圆角桌面预览 + 底部四格/五格平衡白底动作条
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shapes.card)
                        .background(colors.surface)
                        .border(1.dp, colors.border, shapes.card),
                ) {
                    HeroBloomWallpaperBox(
                        device = device,
                        isOnline = isOnline,
                        previewHeight = heroHeight,
                        topCornerRadius = 12.dp,
                        onEnterDesktop = {
                            if (needsQuickLaunchCredential) {
                                pendingCredentialLaunch = null to null
                            } else {
                                onEnterDesktop(null, null, reusableCredential)
                            }
                        },
                        onReturnActiveSession = onReturnActiveSession,
                        onWakeDevice = { bridge.wakeDevice(device.deviceId) },
                        onConfigureWol = { showWolDialog = true },
                    )

                    HorizontalDivider(thickness = 1.dp, color = colors.border)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(60.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ActionStripCell(
                            icon = Icons.Outlined.FolderOpen,
                            label = "文件传输",
                            dimmed = !isOnline,
                            onClick = { requireOnlineOrHint("文件传输", onOpenFileTransfer) },
                            modifier = Modifier.weight(1f),
                        )
                        CenteredActionDivider()
                        ActionStripCell(
                            icon = Icons.Outlined.OndemandVideo,
                            label = "观看模式",
                            dimmed = !isOnline,
                            onClick = {
                                requireOnlineOrHint("观看模式") {
                                    if (needsQuickLaunchCredential) {
                                        pendingCredentialLaunch = SessionInteractionMode.VIEW_ONLY to null
                                    } else {
                                        onEnterDesktop(SessionInteractionMode.VIEW_ONLY, null, reusableCredential)
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        CenteredActionDivider()
                        ActionStripCell(
                            icon = Icons.Outlined.Terminal,
                            label = "终端",
                            dimmed = !isOnline,
                            onClick = { requireOnlineOrHint("终端", onOpenTerminal) },
                            modifier = Modifier.weight(1f),
                        )
                        if (isWideTablet) {
                            CenteredActionDivider()
                            ActionStripCell(
                                icon = Icons.Outlined.SwapHoriz,
                                label = "端口映射",
                                dimmed = !isOnline,
                                onClick = { requireOnlineOrHint("端口映射", onOpenPortForward) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        CenteredActionDivider()
                        ActionStripCell(
                            icon = Icons.Outlined.GridView,
                            label = "更多",
                            dimmed = false,
                            onClick = { showMoreDrawer = true },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                // 下方 1:1 UU「快速启动」远端应用网格
                QuickLaunchAppsSection(
                    endpointId = device.endpointId,
                    isOnline = isOnline,
                    columns = appGridCols,
                    section = appsSection,
                    autoRefreshOnAppear = !needsQuickLaunchCredential,
                    onRefreshApps = {
                        if (isOnline) {
                            bridge.refreshRemoteApps(device)
                        } else {
                            offlineHint = "「${device.name}」当前离线，待电脑上线后即可刷新加载应用"
                        }
                    },
                    onLaunchApp = { app ->
                        requireOnlineOrHint("应用「${app.name}」") {
                            if (needsQuickLaunchCredential) {
                                pendingCredentialLaunch = null to app
                            } else {
                                onEnterDesktop(null, app, reusableCredential)
                            }
                        }
                    },
                    onAddCustomApp = { name, path, args ->
                        bridge.addCustomRemoteApp(device.endpointId, name, path, args)
                    },
                    onRemoveCustomApp = { app ->
                        bridge.removeCustomRemoteApp(device.endpointId, app.executablePath)
                    },
                )
            }
        }
    }

    if (showMoreDrawer) {
        DeviceMoreActionsSheet(
            device = device,
            isOnline = isOnline,
            onDismiss = { showMoreDrawer = false },
            onOpenPortForward = {
                showMoreDrawer = false
                requireOnlineOrHint("端口映射", onOpenPortForward)
            },
            onLockRemoteScreen = {
                showMoreDrawer = false
                requireOnlineOrHint("远程锁屏") {
                    bridge.triggerRemotePower(device, RemotePowerCommand.LOCK_SCREEN)
                }
            },
            onWakeOnLan = {
                showMoreDrawer = false
                bridge.wakeDevice(device.deviceId)
            },
            onConfigureWol = {
                showMoreDrawer = false
                showWolDialog = true
            },
            onRequestRestart = {
                showMoreDrawer = false
                requireOnlineOrHint("重启指令") {
                    pendingPowerConfirm = RemotePowerCommand.RESTART
                }
            },
            onRequestShutdown = {
                showMoreDrawer = false
                requireOnlineOrHint("关机指令") {
                    pendingPowerConfirm = RemotePowerCommand.SHUTDOWN
                }
            },
        )
    }

    if (showRenameDialog) {
        SingleInputDialog(
            title = "重命名电脑",
            initialValue = device.name,
            placeholder = "输入便于识别的备注名",
            onConfirm = { newName ->
                bridge.renameDevice(device.deviceId, newName)
                showRenameDialog = false
            },
            onDismiss = { showRenameDialog = false },
        )
    }

    if (showDeleteConfirm) {
        ConfirmActionDialog(
            title = "删除设备",
            message = "确定将「${device.name}」从设备列表中移除吗？移除后仍可通过账号同步或协助口令重新添加。",
            confirmLabel = "删除",
            onConfirm = {
                showDeleteConfirm = false
                bridge.deleteDevice(device.deviceId)
                onBack()
            },
            onDismiss = { showDeleteConfirm = false },
        )
    }

    if (showWolDialog) {
        WolConfigurationDialog(
            device = device,
            onSave = { mac, broadcast ->
                bridge.configureDeviceWol(device.deviceId, mac, broadcast, device.wolPort)
                showWolDialog = false
            },
            onDismiss = { showWolDialog = false },
        )
    }

    pendingCredentialLaunch?.let { (targetMode, targetApp) ->
        val actionTitle = when {
            targetApp != null -> "连接并启动"
            targetMode == SessionInteractionMode.VIEW_ONLY -> "进入观看模式"
            else -> "进入远程桌面"
        }
        QuickLaunchCredentialSheet(
            deviceName = device.name,
            appName = targetApp?.name.orEmpty(),
            initialCredential = cachedCredential.orEmpty(),
            actionTitle = actionTitle,
            legacyServerMode = legacyServerMode,
            onDismiss = { pendingCredentialLaunch = null },
            onConfirm = { enteredCredential ->
                onCacheCredential(enteredCredential)
                pendingCredentialLaunch = null
                onEnterDesktop(targetMode, targetApp, enteredCredential)
            },
        )
    }

    pendingPowerConfirm?.let { cmd ->
        val actionText = if (cmd == RemotePowerCommand.RESTART) "重启" else "关闭"
        ConfirmActionDialog(
            title = "${actionText}远端电脑",
            message = "确定立即${actionText}「${device.name}」吗？远端未保存的工作可能会丢失。",
            confirmLabel = "确认$actionText",
            onConfirm = {
                bridge.triggerRemotePower(device, cmd)
                pendingPowerConfirm = null
            },
            onDismiss = { pendingPowerConfirm = null },
        )
    }
}

@Composable
private fun CenteredActionDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(26.dp)
            .background(NnDeskTheme.colors.border),
    )
}
