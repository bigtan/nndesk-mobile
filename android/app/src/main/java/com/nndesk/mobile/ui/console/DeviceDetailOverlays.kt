// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nndesk.mobile.bridge.DeviceCardUi
import com.nndesk.mobile.bridge.DeviceReachability
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.components.StatusPill

/**
 * 1:1 UU 设备详情顶栏：`<` 返回按钮 + `[● 在线]` 状态胶囊 + 粗体电脑名称 + `⋮` 三点菜单。
 */
@Composable
internal fun DeviceDetailTopBar(
    device: DeviceCardUi,
    onBack: () -> Unit,
    onRefreshAll: () -> Unit,
    onRename: () -> Unit,
    onToggleFavorite: () -> Unit,
    onConfigureWol: () -> Unit,
    onWakeDevice: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val spacing = NnDeskTheme.spacing
    val isOnline = device.reachability == DeviceReachability.ONLINE
    var menuExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.sidebar)
            .windowInsetsPadding(WindowInsets.statusBars)
            .height(spacing.topBarHeight)
            .padding(start = 4.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .defaultMinSize(minWidth = spacing.minTouchTarget, minHeight = spacing.minTouchTarget)
                .clip(NnDeskTheme.shapes.ctrl)
                .clickable(role = Role.Button, onClick = onBack),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                contentDescription = "返回设备列表",
                tint = colors.foreground,
                modifier = Modifier.size(28.dp),
            )
        }

        StatusPill(
            reachability = device.reachability,
            offlineDetail = formatOfflineRelative(device.lastSeenEpochSecs),
        )

        Spacer(modifier = Modifier.width(8.dp))

        Text(
            text = device.name,
            style = NnDeskTheme.typography.heading.copy(
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
            ),
            color = colors.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )

        if (device.favorite) {
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Rounded.Star,
                contentDescription = "已收藏",
                tint = colors.warning,
                modifier = Modifier.size(16.dp),
            )
        }

        Box {
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = spacing.minTouchTarget, minHeight = spacing.minTouchTarget)
                    .clip(NnDeskTheme.shapes.ctrl)
                    .clickable(role = Role.Button) { menuExpanded = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = "设备操作菜单",
                    tint = colors.foreground,
                    modifier = Modifier.size(20.dp),
                )
            }

            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                containerColor = colors.popupSurface,
            ) {
                DropdownMenuItem(
                    text = { Text("刷新状态与应用", style = NnDeskTheme.typography.body, color = colors.foreground) },
                    onClick = {
                        menuExpanded = false
                        onRefreshAll()
                    },
                )
                DropdownMenuItem(
                    text = { Text("重命名电脑", style = NnDeskTheme.typography.body, color = colors.foreground) },
                    onClick = {
                        menuExpanded = false
                        onRename()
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
                        menuExpanded = false
                        onToggleFavorite()
                    },
                )
                DropdownMenuItem(
                    text = { Text("配置 WoL 物理地址", style = NnDeskTheme.typography.body, color = colors.foreground) },
                    onClick = {
                        menuExpanded = false
                        onConfigureWol()
                    },
                )
                if (!isOnline && device.canWakeOnLan) {
                    DropdownMenuItem(
                        text = { Text("发送 WoL 远程开机", style = NnDeskTheme.typography.body, color = colors.accent) },
                        onClick = {
                            menuExpanded = false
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
                        menuExpanded = false
                        onDelete()
                    },
                )
            }
        }
    }
}

/**
 * 点击 `更多(⊞)` 弹出的干净操作抽屉：端口映射、锁屏、WoL 配置与二次确认重启/关机。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DeviceMoreActionsSheet(
    device: DeviceCardUi,
    isOnline: Boolean,
    onDismiss: () -> Unit,
    onOpenPortForward: () -> Unit,
    onLockRemoteScreen: () -> Unit,
    onWakeOnLan: () -> Unit,
    onConfigureWol: () -> Unit,
    onRequestRestart: () -> Unit,
    onRequestShutdown: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = NnDeskTheme.shapes.bottomSheet,
        containerColor = colors.surface,
        scrimColor = colors.scrim,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 16.dp, end = 16.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "更多功能 · ${device.name}",
                style = NnDeskTheme.typography.heading,
                color = colors.foreground,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            )

            MoreSheetActionRow(
                icon = Icons.Outlined.SwapHoriz,
                title = "端口映射",
                subtitle = "将远端本地 Web / SSH / 数据库端口映射到手机访问",
                tint = if (isOnline) colors.accent else colors.subtle,
                titleColor = if (isOnline) colors.foreground else colors.subtle,
                onClick = onOpenPortForward,
            )

            MoreSheetActionRow(
                icon = Icons.Outlined.Lock,
                title = "锁定远端桌面",
                subtitle = "立即锁定被控电脑系统屏幕防旁人窥视",
                tint = if (isOnline) colors.muted else colors.subtle,
                titleColor = if (isOnline) colors.foreground else colors.subtle,
                onClick = onLockRemoteScreen,
            )

            if (!isOnline && device.canWakeOnLan) {
                MoreSheetActionRow(
                    icon = Icons.Outlined.PowerSettingsNew,
                    title = "发送远程开机 (WoL)",
                    subtitle = "向网卡 ${device.macAddress} 广播唤醒魔术包",
                    tint = colors.accent,
                    titleColor = colors.accent,
                    onClick = onWakeOnLan,
                )
            }

            MoreSheetActionRow(
                icon = Icons.Outlined.PowerSettingsNew,
                title = "配置远程开机 MAC 地址",
                subtitle = device.macAddress?.let { "当前已配置：$it" } ?: "设置局域网有线网卡物理地址",
                tint = colors.muted,
                titleColor = colors.foreground,
                onClick = onConfigureWol,
            )

            HorizontalDivider(
                thickness = 1.dp,
                color = colors.border,
                modifier = Modifier.padding(vertical = 4.dp),
            )

            MoreSheetActionRow(
                icon = Icons.Outlined.RestartAlt,
                title = "重启远端电脑…",
                subtitle = "需二次确认，重启后等待主机重新上线",
                tint = if (isOnline) colors.warning else colors.subtle,
                titleColor = if (isOnline) colors.warning else colors.subtle,
                onClick = onRequestRestart,
            )

            MoreSheetActionRow(
                icon = Icons.Outlined.PowerSettingsNew,
                title = "关闭远端电脑…",
                subtitle = "需二次确认，关机后需物理或 WoL 唤醒",
                tint = if (isOnline) colors.danger else colors.subtle,
                titleColor = if (isOnline) colors.danger else colors.subtle,
                onClick = onRequestShutdown,
            )
        }
    }
}

@Composable
private fun MoreSheetActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tint: Color,
    titleColor: Color,
    onClick: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .clip(NnDeskTheme.shapes.ctrl)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = NnDeskTheme.typography.bodyMedium, color = titleColor)
            Text(
                text = subtitle,
                style = NnDeskTheme.typography.xs,
                color = colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
