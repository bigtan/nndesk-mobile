// @author kongweiguang
package com.nndesk.mobile.ui.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nndesk.mobile.bridge.FakeTerminalController
import com.nndesk.mobile.bridge.TerminalController
import com.nndesk.mobile.bridge.TerminalSessionTabUi
import com.nndesk.mobile.bridge.TerminalUiState
import com.nndesk.mobile.theme.NnDeskTheme

/**
 * 原生高性能远程终端页 / 会话内终端覆盖层：
 * - 零 WebView，组合顶部 5 会话持久化标签栏、[TerminalCanvas] 字符网格与底部 [TerminalShortcutBar]；
 * - 既可从主控台首页免视频流轻量直开，也可在横屏远控会话内作为覆盖层呼出（`inSessionOverlay = true`）；
 * - 严格遵守 `48dp` 触控热区、零硬编码色值与退后台自动重置粘滞修饰状态铁律。
 */
@Composable
fun RemoteTerminalScreen(
    controller: TerminalController,
    onBack: () -> Unit,
    inSessionOverlay: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val uiState by controller.state.collectAsStateWithLifecycle()
    val colors = NnDeskTheme.colors
    val spacing = NnDeskTheme.spacing
    val clipboardManager = LocalClipboardManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current

    val imeFocusRequester = remember { FocusRequester() }
    val isImeOpen = WindowInsets.ime.getBottom(density) > 0

    var fontSizeSp by rememberSaveable { mutableFloatStateOf(DEFAULT_TERMINAL_FONT_SP) }
    var ctrlLatchState by remember { mutableStateOf(TerminalCtrlLatchState.IDLE) }
    var selection by remember { mutableStateOf<TerminalSelectionRange?>(null) }
    var inputFocused by remember { mutableStateOf(false) }
    var lastViewportRows by remember { mutableIntStateOf(24) }
    var lastViewportCols by remember { mutableIntStateOf(80) }

    var renamingTab by remember { mutableStateOf<TerminalSessionTabUi?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var confirmingKillTab by remember { mutableStateOf<TerminalSessionTabUi?>(null) }

    LaunchedEffect(uiState.activeSessionId) {
        selection = null
        if (ctrlLatchState == TerminalCtrlLatchState.LATCHED) {
            ctrlLatchState = TerminalCtrlLatchState.IDLE
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                ctrlLatchState = TerminalCtrlLatchState.IDLE
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val activeTab = remember(uiState.sessions, uiState.activeSessionId) {
        uiState.sessions.find { it.sessionId == uiState.activeSessionId }
            ?: uiState.sessions.firstOrNull()
    }

    val containerModifier = if (inSessionOverlay) {
        modifier
            .fillMaxSize()
            .background(colors.sidebar)
            .displayCutoutPadding()
            .navigationBarsPadding()
            .imePadding()
    } else {
        modifier
            .fillMaxSize()
            .background(colors.sidebar)
            .statusBarsPadding()
            .displayCutoutPadding()
            .navigationBarsPadding()
            .imePadding()
    }

    Column(modifier = containerModifier) {
        TerminalSessionTopBar(
            uiState = uiState,
            onNavigateBack = onBack,
            onSelectSession = controller::switchSession,
            onRequestRename = { tab ->
                renamingTab = tab
                renameDraft = tab.name
            },
            onRequestKill = { tab -> confirmingKillTab = tab },
            onCreateSession = { shell ->
                controller.createSession(
                    shell = shell,
                    rows = lastViewportRows,
                    cols = lastViewportCols,
                )
            },
            onPasteClipboard = {
                val clipText = controller.readClipboardText()
                    ?: clipboardManager.getText()?.text
                if (!clipText.isNullOrEmpty()) {
                    controller.sendText(clipText)
                }
            },
        )

        TerminalNoticeBanner(
            uiState = uiState,
            onRetryAttach = {
                val targetId = activeTab?.sessionId
                if (targetId != null) {
                    controller.attachSession(targetId, lastViewportRows, lastViewportCols)
                } else {
                    controller.createSession(rows = lastViewportRows, cols = lastViewportCols)
                }
            },
            onDismiss = controller::dismissMessage,
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(colors.termBg),
        ) {
            if (uiState.sessions.isEmpty() && !uiState.connecting) {
                EmptyTerminalState(
                    peerName = uiState.peerName,
                    onCreateDefault = {
                        controller.createSession(
                            shell = null,
                            rows = lastViewportRows,
                            cols = lastViewportCols,
                        )
                    },
                )
            } else {
                TerminalCanvas(
                    grid = uiState.activeGrid,
                    isSessionAlive = activeTab?.alive == true,
                    fontSizeSp = fontSizeSp,
                    selection = selection,
                    ctrlLatchState = ctrlLatchState,
                    imeFocusRequester = imeFocusRequester,
                    onFontSizeChange = { fontSizeSp = it },
                    onSelectionChange = { selection = it },
                    onCopySelection = {
                        val sel = selection ?: return@TerminalCanvas
                        val extracted = extractSelectionFromControllerOrGrid(controller, uiState, sel)
                        if (extracted.isNotEmpty()) controller.copyToClipboard(extracted)
                        selection = null
                    },
                    onResizeDebounced = { rows, cols ->
                        lastViewportRows = rows
                        lastViewportCols = cols
                        controller.resize(rows, cols)
                    },
                    onScrollByLines = controller::scrollBy,
                    onScrollToBottom = controller::scrollToBottom,
                    onSendStdin = controller::sendStdin,
                    onConsumeCtrlAfterCombo = {
                        ctrlLatchState = ctrlLatchState.afterComboConsumed()
                    },
                    onRequestShowKeyboard = {
                        runCatching { imeFocusRequester.requestFocus() }
                        keyboardController?.show()
                    },
                    onInputFocusChanged = { focused -> inputFocused = focused },
                )
            }
        }

        TerminalShortcutBar(
            ctrlLatchState = ctrlLatchState,
            isKeyboardVisible = isImeOpen && inputFocused,
            enabled = activeTab != null && activeTab.alive,
            onCtrlLatchChanged = { ctrlLatchState = it },
            onSendBytes = controller::sendStdin,
            onToggleKeyboard = {
                if (isImeOpen && inputFocused) {
                    keyboardController?.hide()
                } else {
                    runCatching { imeFocusRequester.requestFocus() }
                    keyboardController?.show()
                }
            },
        )
    }

    val targetRename = renamingTab
    if (targetRename != null) {
        AlertDialog(
            onDismissRequest = { renamingTab = null },
            title = { Text("重命名终端会话", style = NnDeskTheme.typography.heading) },
            text = {
                OutlinedTextField(
                    value = renameDraft,
                    onValueChange = { renameDraft = it.take(32) },
                    singleLine = true,
                    label = { Text("会话标签名称") },
                    modifier = Modifier.fillMaxWidth().padding(top = spacing.xs),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val clean = renameDraft.trim()
                        if (clean.isNotEmpty()) {
                            controller.renameSession(targetRename.sessionId, clean)
                        }
                        renamingTab = null
                    },
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingTab = null }) { Text("取消") }
            },
        )
    }

    val targetKill = confirmingKillTab
    if (targetKill != null) {
        AlertDialog(
            onDismissRequest = { confirmingKillTab = null },
            title = { Text("关闭并终止终端会话？", style = NnDeskTheme.typography.heading) },
            text = {
                Text(
                    text = "将终止远端「${targetKill.name}」(${targetKill.shell}) 进程。若仅想后台保留输出，直接点左上角返回即可。",
                    style = NnDeskTheme.typography.body,
                    color = colors.muted,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        controller.closeSession(targetKill.sessionId)
                        confirmingKillTab = null
                    },
                ) {
                    Text("终止会话", color = colors.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingKillTab = null }) { Text("保留") }
            },
        )
    }
}

/** 优先通过 [TerminalController.extractSelectionText] 提取选区，为空时回退本地可见网格提取。 */
private fun extractSelectionFromControllerOrGrid(
    controller: TerminalController,
    uiState: TerminalUiState,
    selection: TerminalSelectionRange,
): String {
    val (first, second) = selection.normalized()
    val fromBridge = controller.extractSelectionText(
        startRow = first.row,
        startCol = first.col,
        endRow = second.row,
        endCol = second.col,
    )
    if (fromBridge.isNotEmpty()) return fromBridge
    val grid = uiState.activeGrid ?: return ""
    return selection.extractText(totalRows = grid.rows) { row ->
        grid.visibleLines.getOrNull(row).orEmpty().map { cell ->
            TerminalSelectableCell(ch = cell.ch, wideSpacer = cell.wideSpacer)
        }
    }
}

@Preview(showBackground = true, widthDp = 390, heightDp = 760)
@Composable
private fun RemoteTerminalScreenPreview() {
    NnDeskTheme {
        RemoteTerminalScreen(
            controller = remember { FakeTerminalController() },
            onBack = {},
        )
    }
}
