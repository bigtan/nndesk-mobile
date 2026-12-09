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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.DeviceAppsSectionUi
import com.nndesk.mobile.bridge.RemoteAppItemUi
import com.nndesk.mobile.bridge.filterQuickLaunchApps
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.components.ConfirmActionDialog

/**
 * 网格单元联合类型：真实/自定义远端应用 或 末尾 `+ 添加应用` 入口。
 */
private sealed interface QuickLaunchGridSlot {
    data class App(val item: RemoteAppItemUi) : QuickLaunchGridSlot
    data object AddCustom : QuickLaunchGridSlot
}

/**
 * 设备详情页下方的「快速启动」应用网格模块：
 * - 顶栏：左侧 `快速启动` 粗体标题 + 右侧 `[⊞ 刷新应用]` 胶囊按钮；
 * - 顶部搜索框：直连 Rust 20,924 字拼音引擎（支持全拼 `weixin` / 首字母 `wx` / 英文名 / 窗口标题）并保持「运行中」应用置顶；
 * - 手机默认 4 列、平板宽屏自动扩为 5 列，点击应用即调用 `launchRemoteApp` 并进入远程桌面；长按自定义应用支持移除。
 */
@Composable
internal fun QuickLaunchAppsSection(
    endpointId: String,
    isOnline: Boolean,
    columns: Int,
    section: DeviceAppsSectionUi,
    onRefreshApps: () -> Unit,
    onLaunchApp: (RemoteAppItemUi) -> Unit,
    onAddCustomApp: (name: String, executablePath: String, args: List<String>) -> Unit,
    onRemoveCustomApp: (RemoteAppItemUi) -> Unit,
    modifier: Modifier = Modifier,
    autoRefreshOnAppear: Boolean = true,
) {
    val colors = NnDeskTheme.colors
    val spacing = NnDeskTheme.spacing
    val motionAllowed = NnDeskTheme.motionAllowed
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable(endpointId) { mutableStateOf("") }
    var pendingDeleteCustom by remember { mutableStateOf<RemoteAppItemUi?>(null) }

    val normalizedEndpoint = endpointId.trim().lowercase()
    LaunchedEffect(normalizedEndpoint, isOnline, autoRefreshOnAppear) {
        if (
            autoRefreshOnAppear &&
            isOnline &&
            normalizedEndpoint.isNotEmpty() &&
            !section.hasLoadedOnce &&
            !section.loading
        ) {
            onRefreshApps()
        }
    }

    val spinAngle = if (section.loading && motionAllowed) {
        val transition = rememberInfiniteTransition(label = "apps-refresh-spin")
        val angle by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 800, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "apps-spin-angle",
        )
        angle
    } else {
        0f
    }

    val mergedApps = section.mergedApps
    val filteredApps = remember(mergedApps, searchQuery) {
        filterQuickLaunchApps(mergedApps, searchQuery)
    }
    val safeCols = columns.coerceIn(3, 6)
    val slots = remember(filteredApps, searchQuery) {
        val base = filteredApps.map { QuickLaunchGridSlot.App(it) }
        if (searchQuery.isBlank()) base + QuickLaunchGridSlot.AddCustom else base
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 标题行：快速启动（含运行中计数）+ [⊞ 刷新应用] 胶囊
        val runningCount = mergedApps.count { it.isRunning }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "快速启动",
                    style = NnDeskTheme.typography.heading,
                    color = colors.foreground,
                )
                if (runningCount > 0) {
                    Row(
                        modifier = Modifier
                            .clip(NnDeskTheme.shapes.pill)
                            .background(colors.surface)
                            .border(1.dp, colors.border, NnDeskTheme.shapes.pill)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(NnDeskTheme.shapes.pill)
                                .background(colors.successDot),
                        )
                        Text(
                            text = "${runningCount} 项运行中",
                            style = NnDeskTheme.typography.micro,
                            color = colors.muted,
                            maxLines = 1,
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .defaultMinSize(minHeight = spacing.minTouchTarget)
                    .clip(NnDeskTheme.shapes.pill)
                    .clickable(role = Role.Button, onClick = onRefreshApps),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Row(
                    modifier = Modifier
                        .height(30.dp)
                        .clip(NnDeskTheme.shapes.pill)
                        .background(colors.surface)
                        .border(1.dp, colors.border, NnDeskTheme.shapes.pill)
                        .padding(horizontal = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = if (section.loading) Icons.Rounded.Refresh else Icons.Rounded.GridView,
                        contentDescription = null,
                        tint = colors.muted,
                        modifier = Modifier
                            .size(14.dp)
                            .rotate(spinAngle),
                    )
                    Text(
                        text = if (section.loading) "同步中…" else "刷新应用",
                        style = NnDeskTheme.typography.xs,
                        color = colors.foreground,
                    )
                }
            }
        }

        // 顶部拼音/首字母搜索框（存在任意应用时展示）
        if (mergedApps.isNotEmpty()) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                singleLine = true,
                placeholder = {
                    Text(
                        text = "搜索应用（支持全拼/首字母，如 wx 搜微信）",
                        style = NnDeskTheme.typography.xs,
                        color = colors.subtle,
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = colors.muted,
                        modifier = Modifier.size(18.dp),
                    )
                },
                trailingIcon = if (searchQuery.isNotEmpty()) {
                    {
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minWidth = spacing.minTouchTarget, minHeight = spacing.minTouchTarget)
                                .clip(NnDeskTheme.shapes.pill)
                                .clickable(role = Role.Button) { searchQuery = "" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清空搜索",
                                tint = colors.muted,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                } else {
                    null
                },
                textStyle = NnDeskTheme.typography.sm.copy(color = colors.foreground),
                shape = NnDeskTheme.shapes.ctrl,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                    },
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // 空态或搜索无结果提示
        if (mergedApps.isEmpty()) {
            val guideText = when {
                section.loading -> "正在同步电脑已安装应用列表…"
                !isOnline -> "电脑当前离线，连接或上线后点击「刷新应用」加载电脑程序；也可提前添加自定义启动路径。"
                !section.errorMessage.isNullOrBlank() -> "${section.errorMessage}，可点击「刷新应用」重试或手动添加启动路径。"
                else -> "连接或点击右上角「刷新应用」加载电脑应用，点击下方加号可添加自定义启动路径。"
            }
            Text(
                text = guideText,
                style = NnDeskTheme.typography.xs,
                color = colors.muted,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(NnDeskTheme.shapes.ctrl)
                    .background(colors.surface)
                    .border(1.dp, colors.border, NnDeskTheme.shapes.ctrl)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
            )
        } else if (filteredApps.isEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(NnDeskTheme.shapes.ctrl)
                    .background(colors.surface)
                    .border(1.dp, colors.border, NnDeskTheme.shapes.ctrl)
                    .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "未找到匹配「${searchQuery.trim()}」的应用",
                    style = NnDeskTheme.typography.xs,
                    color = colors.muted,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = spacing.minTouchTarget, minHeight = spacing.minTouchTarget)
                        .clip(NnDeskTheme.shapes.ctrl)
                        .clickable(role = Role.Button) {
                            searchQuery = ""
                            focusManager.clearFocus()
                            keyboardController?.hide()
                        }
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "清空搜索",
                        style = NnDeskTheme.typography.xs,
                        color = colors.accent,
                    )
                }
            }
        }

        // 4列/5列等宽对齐应用网格（非嵌套滚动，直接顺滑融入外层页面滚动）
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            slots.chunked(safeCols).forEach { rowSlots ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    rowSlots.forEach { slot ->
                        when (slot) {
                            is QuickLaunchGridSlot.App -> QuickLaunchAppTile(
                                app = slot.item,
                                dimmed = !isOnline,
                                onClick = { onLaunchApp(slot.item) },
                                onLongClick = if (slot.item.isCustom) {
                                    { pendingDeleteCustom = slot.item }
                                } else {
                                    null
                                },
                                modifier = Modifier.weight(1f),
                            )

                            QuickLaunchGridSlot.AddCustom -> AddCustomAppTile(
                                onClick = { showAddDialog = true },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    repeat(safeCols - rowSlots.size) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddCustomRemoteAppDialog(
            onConfirm = { name, path, args ->
                onAddCustomApp(name, path, args)
                showAddDialog = false
            },
            onDismiss = { showAddDialog = false },
        )
    }

    pendingDeleteCustom?.let { target ->
        ConfirmActionDialog(
            title = "移除自定义应用",
            message = "确定从快速启动网格中移除「${target.name}」吗？远端电脑上的原程序不受影响。",
            confirmLabel = "移除",
            onConfirm = {
                onRemoveCustomApp(target)
                pendingDeleteCustom = null
            },
            onDismiss = { pendingDeleteCustom = null },
        )
    }
}
