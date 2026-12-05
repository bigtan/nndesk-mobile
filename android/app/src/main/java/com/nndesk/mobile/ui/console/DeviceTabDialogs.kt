// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.DeviceCardUi
import com.nndesk.mobile.bridge.RemotePowerCommand
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.components.OutlineActionButton
import com.nndesk.mobile.ui.components.PrimaryActionButton

/**
 * 设备页空状态双入口清爽引导卡片。
 */
@Composable
internal fun EmptyDevicesGuide(
    onLoginServer: () -> Unit,
    onEnterAssistCode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = NnDeskTheme.colors
    Box(
        modifier = modifier.padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(NnDeskTheme.shapes.card)
                .background(colors.surface)
                .border(1.dp, colors.border, NnDeskTheme.shapes.card)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "还没有绑定的受控电脑",
                style = NnDeskTheme.typography.title,
                color = colors.foreground,
            )
            Text(
                text = "登录自建服务器可自动同步并免验证码直连你的电脑，或直接输入对方的远程协助口令发起连接。",
                style = NnDeskTheme.typography.body,
                color = colors.muted,
            )
            Spacer(modifier = Modifier.height(4.dp))
            PrimaryActionButton(
                text = "登录自建服同步我的电脑",
                onClick = onLoginServer,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlineActionButton(
                text = "输入协助口令远控他人",
                onClick = onEnterAssistCode,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * 离线设备点击受限操作时显示的非破坏提示行。
 */
@Composable
internal fun OfflineActionHintRow(hint: String, onDismiss: () -> Unit) {
    val colors = NnDeskTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(NnDeskTheme.shapes.ctrl)
            .background(colors.surface)
            .border(1.dp, colors.border, NnDeskTheme.shapes.ctrl)
            .clickable(onClick = onDismiss)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = hint,
            style = NnDeskTheme.typography.sm,
            color = colors.muted,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "知道了",
            style = NnDeskTheme.typography.xs,
            color = colors.accent,
        )
    }
}

/**
 * Wake-on-LAN 网卡物理地址配置弹框。
 */
@Composable
internal fun WolConfigurationDialog(
    device: DeviceCardUi,
    onSave: (mac: String, broadcast: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    var mac by rememberSaveable(device.deviceId) { mutableStateOf(device.macAddress.orEmpty()) }
    var broadcast by rememberSaveable(device.deviceId) {
        mutableStateOf(device.broadcastAddr ?: "255.255.255.255")
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        shape = NnDeskTheme.shapes.card,
        title = {
            Text("配置远程开机 (WoL)", style = NnDeskTheme.typography.heading, color = colors.foreground)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "填写「${device.name}」有线网卡物理地址，用于同局域网发送魔术包开机。",
                    style = NnDeskTheme.typography.xs,
                    color = colors.muted,
                )
                OutlinedTextField(
                    value = mac,
                    onValueChange = { mac = it },
                    singleLine = true,
                    label = { Text("网卡 MAC 地址") },
                    placeholder = { Text("AA:BB:CC:DD:EE:FF") },
                    textStyle = NnDeskTheme.typography.monoSm.copy(color = colors.foreground),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = broadcast,
                    onValueChange = { broadcast = it },
                    singleLine = true,
                    label = { Text("广播地址") },
                    placeholder = { Text("255.255.255.255") },
                    textStyle = NnDeskTheme.typography.monoSm.copy(color = colors.foreground),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(mac, broadcast) }) {
                Text("保存", style = NnDeskTheme.typography.bodyMedium, color = colors.accent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", style = NnDeskTheme.typography.bodyMedium, color = colors.muted)
            }
        },
    )
}

/**
 * 在线电脑电源管理动作单。
 */
@Composable
internal fun PowerActionPickerDialog(
    device: DeviceCardUi,
    onSelectCommand: (RemotePowerCommand) -> Unit,
    onEditWol: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        shape = NnDeskTheme.shapes.card,
        title = {
            Text("电源与唤醒 · ${device.name}", style = NnDeskTheme.typography.heading, color = colors.foreground)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PowerMenuRow("锁定远端电脑屏幕", colors.foreground) {
                    onSelectCommand(RemotePowerCommand.LOCK_SCREEN)
                }
                PowerMenuRow("配置远程开机 MAC 地址", colors.foreground, onClick = onEditWol)
                HorizontalDivider(thickness = 1.dp, color = colors.border)
                PowerMenuRow("重启远端电脑…", colors.warning) {
                    onSelectCommand(RemotePowerCommand.RESTART)
                }
                PowerMenuRow("关闭远端电脑…", colors.danger) {
                    onSelectCommand(RemotePowerCommand.SHUTDOWN)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", style = NnDeskTheme.typography.bodyMedium, color = colors.muted)
            }
        },
    )
}

@Composable
private fun PowerMenuRow(
    label: String,
    textColor: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = NnDeskTheme.spacing.minTouchTarget)
            .clip(NnDeskTheme.shapes.ctrl)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(text = label, style = NnDeskTheme.typography.bodyMedium, color = textColor)
    }
}

/**
 * 格式化离线最后可见相对时间。
 */
internal fun formatOfflineRelative(lastSeenEpochSecs: Long?): String? {
    val seen = lastSeenEpochSecs ?: return null
    val nowSecs = System.currentTimeMillis() / 1000L
    val delta = (nowSecs - seen).coerceAtLeast(0L)
    return when {
        delta < 60L -> "刚刚"
        delta < 3600L -> "${delta / 60L}m前"
        delta < 86_400L -> "${delta / 3600L}h前"
        else -> "${delta / 86_400L}d前"
    }
}
