// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.ConsoleBridge
import com.nndesk.mobile.bridge.ConsoleUiState
import com.nndesk.mobile.bridge.DeviceCardUi
import com.nndesk.mobile.bridge.DeviceReachability
import com.nndesk.mobile.bridge.RemotePowerCommand
import com.nndesk.mobile.bridge.SessionInteractionMode
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.components.ActionStripCell
import com.nndesk.mobile.ui.components.ConfirmActionDialog
import com.nndesk.mobile.ui.components.DeviceOsBadge
import com.nndesk.mobile.ui.components.SingleInputDialog
import com.nndesk.mobile.ui.components.StatusPill

/**
 * Tab 1「设备」页：在线优先、收藏置顶受控电脑卡片，展开 `148dp` Hero 预览与四格平衡动作条。
 */
@Composable
fun DevicesTabScreen(
    state: ConsoleUiState,
    bridge: ConsoleBridge,
    onSwitchToAccount: () -> Unit,
    onSwitchToAssist: () -> Unit,
    onEnterDesktop: (DeviceCardUi, SessionInteractionMode?) -> Unit,
    onReturnActiveSession: () -> Unit,
    onOpenTerminal: (DeviceCardUi) -> Unit,
    onOpenFileTransfer: (DeviceCardUi) -> Unit,
    modifier: Modifier = Modifier,
) {
    var renamingDevice by remember { mutableStateOf<DeviceCardUi?>(null) }
    var deletingDevice by remember { mutableStateOf<DeviceCardUi?>(null) }
    var wolEditingDevice by remember { mutableStateOf<DeviceCardUi?>(null) }
    var powerMenuDevice by remember { mutableStateOf<DeviceCardUi?>(null) }
    var pendingPowerConfirm by remember { mutableStateOf<Pair<DeviceCardUi, RemotePowerCommand>?>(null) }
    var localHint by remember { mutableStateOf<String?>(null) }

    if (state.devices.isEmpty()) {
        EmptyDevicesGuide(
            onLoginServer = onSwitchToAccount,
            onEnterAssistCode = onSwitchToAssist,
            modifier = modifier.fillMaxSize(),
        )
        return
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (localHint != null) {
            item(key = "offline-hint") {
                OfflineActionHintRow(
                    hint = localHint.orEmpty(),
                    onDismiss = { localHint = null },
                )
            }
        }

        items(items = state.devices, key = { it.deviceId }) { device ->
            val isExpanded = state.expandedDeviceId == device.deviceId
            DeviceAccordionCard(
                device = device,
                expanded = isExpanded,
                onToggleExpand = { bridge.toggleExpandedDevice(device.deviceId) },
                onEnterDesktop = { mode -> onEnterDesktop(device, mode) },
                onReturnActiveSession = onReturnActiveSession,
                onOpenFileTransfer = {
                    if (device.reachability == DeviceReachability.ONLINE) {
                        onOpenFileTransfer(device)
                    } else {
                        localHint = "「${device.name}」当前离线，无法打开文件传输"
                    }
                },
                onOpenTerminal = {
                    if (device.reachability == DeviceReachability.ONLINE) {
                        onOpenTerminal(device)
                    } else {
                        localHint = "「${device.name}」当前离线，无法打开远程终端"
                    }
                },
                onViewOnlyClick = {
                    if (device.reachability == DeviceReachability.ONLINE) {
                        onEnterDesktop(device, SessionInteractionMode.VIEW_ONLY)
                    } else {
                        localHint = "「${device.name}」当前离线，无法进入观看模式"
                    }
                },
                onPowerOrWolClick = {
                    if (device.reachability == DeviceReachability.ONLINE) {
                        powerMenuDevice = device
                    } else if (device.canWakeOnLan) {
                        bridge.wakeDevice(device.deviceId)
                    } else {
                        wolEditingDevice = device
                    }
                },
                onWakeDevice = { bridge.wakeDevice(device.deviceId) },
                onConfigureWol = { wolEditingDevice = device },
                onRenameRequest = { renamingDevice = device },
                onToggleFavorite = { bridge.setDeviceFavorite(device.deviceId, !device.favorite) },
                onDeleteRequest = { deletingDevice = device },
            )
        }
    }

    renamingDevice?.let { target ->
        SingleInputDialog(
            title = "重命名电脑",
            initialValue = target.name,
            placeholder = "输入便于识别的备注名",
            onConfirm = { newName ->
                bridge.renameDevice(target.deviceId, newName)
                renamingDevice = null
            },
            onDismiss = { renamingDevice = null },
        )
    }

    deletingDevice?.let { target ->
        ConfirmActionDialog(
            title = "删除设备",
            message = "确定将「${target.name}」从设备列表中移除吗？移除后仍可通过账号同步或协助口令重新添加。",
            confirmLabel = "删除",
            onConfirm = {
                bridge.deleteDevice(target.deviceId)
                deletingDevice = null
            },
            onDismiss = { deletingDevice = null },
        )
    }

    wolEditingDevice?.let { target ->
        WolConfigurationDialog(
            device = target,
            onSave = { mac, broadcast ->
                bridge.configureDeviceWol(target.deviceId, mac, broadcast, target.wolPort)
                wolEditingDevice = null
            },
            onDismiss = { wolEditingDevice = null },
        )
    }

    powerMenuDevice?.let { target ->
        PowerActionPickerDialog(
            device = target,
            onSelectCommand = { cmd ->
                powerMenuDevice = null
                if (cmd == RemotePowerCommand.LOCK_SCREEN) {
                    bridge.triggerRemotePower(target, cmd)
                } else {
                    pendingPowerConfirm = target to cmd
                }
            },
            onEditWol = {
                powerMenuDevice = null
                wolEditingDevice = target
            },
            onDismiss = { powerMenuDevice = null },
        )
    }

    pendingPowerConfirm?.let { (target, cmd) ->
        val actionText = if (cmd == RemotePowerCommand.RESTART) "重启" else "关闭"
        ConfirmActionDialog(
            title = "${actionText}远端电脑",
            message = "确定立即${actionText}「${target.name}」吗？远端未保存的工作可能会丢失。",
            confirmLabel = "确认$actionText",
            onConfirm = {
                bridge.triggerRemotePower(target, cmd)
                pendingPowerConfirm = null
            },
            onDismiss = { pendingPowerConfirm = null },
        )
    }
}

@Composable
private fun DeviceAccordionCard(
    device: DeviceCardUi,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onEnterDesktop: (SessionInteractionMode?) -> Unit,
    onReturnActiveSession: () -> Unit,
    onViewOnlyClick: () -> Unit,
    onOpenFileTransfer: () -> Unit,
    onOpenTerminal: () -> Unit,
    onPowerOrWolClick: () -> Unit,
    onWakeDevice: () -> Unit,
    onConfigureWol: () -> Unit,
    onRenameRequest: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDeleteRequest: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    val spacing = NnDeskTheme.spacing
    val durationMs = NnDeskTheme.motion.transitionDurationMs
    val isOnline = device.reachability == DeviceReachability.ONLINE
    var menuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shapes.card)
            .background(colors.surface)
            .border(1.dp, if (expanded) colors.borderStrong else colors.border, shapes.card)
            .animateContentSize(animationSpec = tween(durationMs)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 64.dp)
                .clickable(role = Role.Button, onClick = onToggleExpand)
                .padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DeviceOsBadge(os = device.os, online = isOnline)
            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = device.name,
                        style = NnDeskTheme.typography.heading,
                        color = colors.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (device.favorite) {
                        Icon(
                            imageVector = Icons.Rounded.Star,
                            contentDescription = "已收藏",
                            tint = colors.warning,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Text(
                    text = device.lanAddress?.let { "LAN $it" } ?: device.shortEndpointLabel(),
                    style = NnDeskTheme.typography.monoXs,
                    color = colors.subtle,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }

            StatusPill(
                reachability = device.reachability,
                offlineDetail = formatOfflineRelative(device.lastSeenEpochSecs),
            )

            Box {
                Box(
                    modifier = Modifier
                        .defaultMinSize(
                            minWidth = spacing.minTouchTarget,
                            minHeight = spacing.minTouchTarget,
                        )
                        .clickable(role = Role.Button) { menuOpen = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = "更多操作",
                        tint = colors.muted,
                        modifier = Modifier.size(20.dp),
                    )
                }

                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    containerColor = colors.popupSurface,
                ) {
                    DropdownMenuItem(
                        text = { Text("重命名设备", style = NnDeskTheme.typography.body, color = colors.foreground) },
                        onClick = {
                            menuOpen = false
                            onRenameRequest()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = if (device.favorite) "取消收藏置顶" else "设为收藏置顶",
                                style = NnDeskTheme.typography.body,
                                color = colors.foreground,
                            )
                        },
                        onClick = {
                            menuOpen = false
                            onToggleFavorite()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("配置 WoL 物理地址", style = NnDeskTheme.typography.body, color = colors.foreground) },
                        onClick = {
                            menuOpen = false
                            onConfigureWol()
                        },
                    )
                    if (!isOnline && device.canWakeOnLan) {
                        DropdownMenuItem(
                            text = { Text("发送 WoL 远程开机", style = NnDeskTheme.typography.body, color = colors.accent) },
                            onClick = {
                                menuOpen = false
                                onWakeDevice()
                            },
                        )
                    }
                    DropdownMenuItem(
                        enabled = !device.activeSessionOpen,
                        text = {
                            Text(
                                text = if (device.activeSessionOpen) "删除设备（远控中不可删）" else "删除设备",
                                style = NnDeskTheme.typography.body,
                                color = if (device.activeSessionOpen) colors.subtle else colors.danger,
                            )
                        },
                        onClick = {
                            menuOpen = false
                            onDeleteRequest()
                        },
                    )
                }
            }
        }

        if (expanded) {
            HeroDesktopPreviewBox(
                device = device,
                isOnline = isOnline,
                onEnterDesktop = { onEnterDesktop(null) },
                onReturnActiveSession = onReturnActiveSession,
                onWakeDevice = onWakeDevice,
                onConfigureWol = onConfigureWol,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
            )

            HorizontalDivider(thickness = 1.dp, color = colors.border)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(spacing.actionStripHeight),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ActionStripCell(
                    icon = Icons.Rounded.Visibility,
                    label = "观看模式",
                    dimmed = !isOnline,
                    onClick = onViewOnlyClick,
                    modifier = Modifier.weight(1f),
                )
                VerticalHairline()
                ActionStripCell(
                    icon = Icons.Rounded.FolderOpen,
                    label = "文件传输",
                    dimmed = !isOnline,
                    onClick = onOpenFileTransfer,
                    modifier = Modifier.weight(1f),
                )
                VerticalHairline()
                ActionStripCell(
                    icon = Icons.Rounded.Terminal,
                    label = "远程终端",
                    dimmed = !isOnline,
                    onClick = onOpenTerminal,
                    modifier = Modifier.weight(1f),
                )
                VerticalHairline()
                ActionStripCell(
                    icon = Icons.Rounded.PowerSettingsNew,
                    label = if (isOnline) "电源" else "WoL",
                    dimmed = false,
                    onClick = onPowerOrWolClick,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun VerticalHairline() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .fillMaxHeight()
            .background(NnDeskTheme.colors.border),
    )
}
