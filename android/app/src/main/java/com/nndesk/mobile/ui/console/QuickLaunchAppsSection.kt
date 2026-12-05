// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.DeviceAppsSectionUi
import com.nndesk.mobile.bridge.RemoteAppCategoryUi
import com.nndesk.mobile.bridge.RemoteAppItemUi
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
 * 1:1 复刻网易 UU 远程设备详情页下方的「快速启动」应用网格模块：
 * - 顶栏：左侧 `快速启动` 粗体标题 + 右侧 `[⊞ 刷新应用]` 胶囊按钮；
 * - 手机默认 4 列、平板宽屏自动扩为 5 列，展示远端已安装桌面应用及末尾 `+ 添加应用`；
 * - 点击任意应用即调用 `launchRemoteApp` 并进入远程桌面；长按自定义应用支持移除。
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
) {
    val colors = NnDeskTheme.colors
    val spacing = NnDeskTheme.spacing
    val motionAllowed = NnDeskTheme.motionAllowed

    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var pendingDeleteCustom by remember { mutableStateOf<RemoteAppItemUi?>(null) }

    val normalizedEndpoint = endpointId.trim().lowercase()
    LaunchedEffect(normalizedEndpoint, isOnline) {
        if (isOnline && normalizedEndpoint.isNotEmpty() && !section.hasLoadedOnce && !section.loading) {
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
    val safeCols = columns.coerceIn(3, 6)
    val slots = remember(mergedApps) {
        mergedApps.map { QuickLaunchGridSlot.App(it) } + QuickLaunchGridSlot.AddCustom
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 标题行：快速启动 + [⊞ 刷新应用] 胶囊
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "快速启动",
                style = NnDeskTheme.typography.heading,
                color = colors.foreground,
            )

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

        // 未加载出任何应用时的安静轻引导（绝不喧宾夺主）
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
                    val remainder = safeCols - rowSlots.size
                    repeat(remainder) {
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun QuickLaunchAppTile(
    app: RemoteAppItemUi,
    dimmed: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = NnDeskTheme.colors
    val (tileBg, iconFg) = colors.remoteAppIconColors(app.category)
    val effectiveAlpha = if (dimmed) 0.55f else 1f
    val squircle = RoundedCornerShape(14.dp)

    Column(
        modifier = modifier
            .defaultMinSize(minWidth = NnDeskTheme.spacing.minTouchTarget, minHeight = 76.dp)
            .clip(NnDeskTheme.shapes.ctrl)
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(vertical = 4.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(50.dp)
                .clip(squircle)
                .background(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            tileBg.copy(alpha = 0.88f * effectiveAlpha),
                            tileBg.copy(alpha = effectiveAlpha),
                        ),
                    ),
                )
                .border(1.dp, colors.primaryForeground.copy(alpha = 0.16f), squircle),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = resolveCategoryVector(app.category),
                contentDescription = app.name,
                tint = iconFg.copy(alpha = effectiveAlpha),
                modifier = Modifier.size(25.dp),
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = app.name,
            style = NnDeskTheme.typography.xs,
            color = colors.foreground.copy(alpha = effectiveAlpha),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun AddCustomAppTile(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = NnDeskTheme.colors
    val squircle = RoundedCornerShape(25.dp)

    Column(
        modifier = modifier
            .defaultMinSize(minWidth = NnDeskTheme.spacing.minTouchTarget, minHeight = 76.dp)
            .clip(NnDeskTheme.shapes.ctrl)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(50.dp)
                .clip(squircle)
                .background(colors.hover)
                .border(1.dp, colors.borderStrong, squircle),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = "添加应用",
                tint = colors.muted,
                modifier = Modifier.size(24.dp),
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "添加应用",
            style = NnDeskTheme.typography.xs,
            color = colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun AddCustomRemoteAppDialog(
    onConfirm: (name: String, path: String, args: List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    var appName by rememberSaveable { mutableStateOf("") }
    var exePath by rememberSaveable { mutableStateOf("") }
    var rawArgs by rememberSaveable { mutableStateOf("") }

    val canSubmit = appName.isNotBlank() && exePath.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        shape = NnDeskTheme.shapes.card,
        title = {
            Text("添加自定义快速启动", style = NnDeskTheme.typography.heading, color = colors.foreground)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "输入远端电脑上的程序名称与可执行路径，点击图标即可一键拉起并进入桌面。",
                    style = NnDeskTheme.typography.xs,
                    color = colors.muted,
                )
                OutlinedTextField(
                    value = appName,
                    onValueChange = { appName = it },
                    singleLine = true,
                    label = { Text("应用显示名称") },
                    placeholder = { Text("例如：VS Code / Steam") },
                    textStyle = NnDeskTheme.typography.body.copy(color = colors.foreground),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = exePath,
                    onValueChange = { exePath = it },
                    singleLine = true,
                    label = { Text("远端可执行文件路径") },
                    placeholder = { Text("C:\\Windows\\notepad.exe") },
                    textStyle = NnDeskTheme.typography.monoSm.copy(color = colors.foreground),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = rawArgs,
                    onValueChange = { rawArgs = it },
                    singleLine = true,
                    label = { Text("启动参数（可选，空格分隔）") },
                    placeholder = { Text("留空则默认无参启动") },
                    textStyle = NnDeskTheme.typography.monoSm.copy(color = colors.foreground),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSubmit,
                onClick = {
                    val parsedArgs = rawArgs.trim()
                        .split(Regex("\\s+"))
                        .filter { it.isNotEmpty() }
                    onConfirm(appName.trim(), exePath.trim(), parsedArgs)
                },
            ) {
                Text(
                    text = "添加",
                    style = NnDeskTheme.typography.bodyMedium,
                    color = if (canSubmit) colors.accent else colors.subtle,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", style = NnDeskTheme.typography.bodyMedium, color = colors.muted)
            }
        },
    )
}

private fun resolveCategoryVector(category: RemoteAppCategoryUi): ImageVector =
    when (category) {
        RemoteAppCategoryUi.BROWSER -> Icons.Rounded.Language
        RemoteAppCategoryUi.TERMINAL -> Icons.Rounded.Terminal
        RemoteAppCategoryUi.CODE_IDE -> Icons.Rounded.Code
        RemoteAppCategoryUi.GAME -> Icons.Rounded.SportsEsports
        RemoteAppCategoryUi.FILE_EXPLORER -> Icons.Rounded.Folder
        RemoteAppCategoryUi.OFFICE_DOC -> Icons.Rounded.Description
        RemoteAppCategoryUi.MEDIA_CREATIVE -> Icons.Rounded.PlayCircle
        RemoteAppCategoryUi.CHAT_SOCIAL -> Icons.Rounded.Forum
        RemoteAppCategoryUi.SYSTEM_TOOL -> Icons.Rounded.Tune
        RemoteAppCategoryUi.GENERIC_APP -> Icons.Rounded.Apps
    }
