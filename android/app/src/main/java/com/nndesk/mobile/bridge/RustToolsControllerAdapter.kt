// @author kongweiguang
package com.nndesk.mobile.bridge

import android.net.Uri
import com.nndesk.mobile.bridge.RustCoreMappers.readableError
import com.nndesk.mobile.bridge.RustCoreMappers.toUiEntry
import com.nndesk.mobile.bridge.RustCoreMappers.toUiGrid
import com.nndesk.mobile.bridge.RustCoreMappers.toUiTab
import com.nndesk.mobile.bridge.RustCoreMappers.toUiTransfer
import com.nndesk.mobile.core.MobileCoreRuntime
import com.nndesk.mobile.core.MobileFileTransferClient
import com.nndesk.mobile.core.MobileTerminalClient
import com.nndesk.mobile.core.MobileTerminalListener
import com.nndesk.mobile.core.MobileTerminalSessionInfo
import com.nndesk.mobile.core.MobileToolTarget
import com.nndesk.mobile.core.MobileTransferItem
import com.nndesk.mobile.core.MobileTransferListener
import com.nndesk.mobile.core.MobileTransferState
import com.nndesk.mobile.service.ClipboardBridge
import com.nndesk.mobile.service.SafUriFileBridge
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 直连 Rust `MobileTerminalClient` 的原生远程终端控制器。
 */
internal class RustTerminalControllerAdapter(
    private val runtime: MobileCoreRuntime,
    private val target: MobileToolTarget,
    peerName: String,
    private val clipboardBridge: ClipboardBridge,
) : TerminalController, MobileTerminalListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var client: MobileTerminalClient? = null

    private val _state = MutableStateFlow(
        TerminalUiState(
            peerName = peerName,
            endpointId = target.ticketOrEndpoint,
            connecting = true,
        ),
    )
    override val state: StateFlow<TerminalUiState> = _state.asStateFlow()

    init {
        scope.launch {
            runCatching {
                runtime.openTerminalClient(target, this@RustTerminalControllerAdapter)
            }.onSuccess { termClient ->
                if (closed.get()) {
                    runCatching { termClient.closeClient() }
                    runCatching { termClient.close() }
                    return@onSuccess
                }
                client = termClient
                val existing = termClient.listSessions()
                if (existing.isEmpty()) {
                    val createdId = termClient.openSession("终端 1", null, 24, 80)
                    refreshSessionsAndGrid(termClient, preferredActiveId = createdId)
                } else {
                    val firstId = existing.first().sessionId
                    runCatching { termClient.attachSession(firstId, 24, 80) }
                    refreshSessionsAndGrid(termClient, preferredActiveId = firstId)
                }
                _state.update { it.copy(connecting = false, errorMessage = null) }
            }.onFailure { err ->
                _state.update {
                    it.copy(connecting = false, errorMessage = readableError(err))
                }
            }
        }
    }

    override fun createSession(shell: String?, name: String?, rows: Int, cols: Int) {
        val c = client ?: return
        scope.launch {
            val nextIdx = _state.value.sessions.size + 1
            val tabName = name?.trim()?.ifEmpty { null } ?: "终端 $nextIdx"
            runCatching {
                c.openSession(tabName, shell, rows, cols)
            }.onSuccess { sid ->
                refreshSessionsAndGrid(c, preferredActiveId = sid)
            }.onFailure { err ->
                _state.update { it.copy(errorMessage = readableError(err)) }
            }
        }
    }

    override fun switchSession(sessionId: String) {
        val c = client ?: return
        _state.update { cur ->
            val snap = c.gridSnapshot(sessionId)?.toUiGrid()
            cur.copy(activeSessionId = sessionId, activeGrid = snap ?: cur.activeGrid)
        }
        val grid = _state.value.activeGrid
        scope.launch {
            runCatching { c.attachSession(sessionId, grid?.rows ?: 24, grid?.cols ?: 80) }
        }
    }

    override fun attachSession(sessionId: String, rows: Int, cols: Int) {
        val c = client ?: return
        scope.launch {
            runCatching { c.attachSession(sessionId, rows, cols) }
                .onSuccess { refreshSessionsAndGrid(c, preferredActiveId = sessionId) }
                .onFailure { err -> _state.update { it.copy(errorMessage = readableError(err)) } }
        }
    }

    override fun renameSession(sessionId: String, newName: String) {
        val c = client ?: return
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        scope.launch {
            runCatching { c.renameSession(sessionId, trimmed) }
                .onFailure { err -> _state.update { it.copy(errorMessage = readableError(err)) } }
        }
    }

    override fun closeSession(sessionId: String) {
        val c = client ?: return
        scope.launch {
            runCatching { c.killSession(sessionId) }
                .onSuccess { refreshSessionsAndGrid(c, preferredActiveId = null) }
                .onFailure { err -> _state.update { it.copy(errorMessage = readableError(err)) } }
        }
    }

    override fun resize(rows: Int, cols: Int) {
        val sid = _state.value.activeSessionId ?: return
        client?.resizeSession(sid, rows, cols)
    }

    override fun sendStdin(bytes: ByteArray) {
        val sid = _state.value.activeSessionId ?: return
        client?.sendStdin(sid, bytes)
    }

    override fun sendText(text: String) {
        val sid = _state.value.activeSessionId ?: return
        client?.sendText(sid, text)
    }

    override fun scrollBy(deltaLines: Int) {
        val sid = _state.value.activeSessionId ?: return
        client?.scrollBy(sid, deltaLines)
    }

    override fun scrollToBottom() {
        val sid = _state.value.activeSessionId ?: return
        client?.scrollToBottom(sid)
    }

    override fun extractSelectionText(
        startRow: Int,
        startCol: Int,
        endRow: Int,
        endCol: Int,
    ): String {
        val sid = _state.value.activeSessionId ?: return ""
        return client?.extractSelectionText(sid, startRow, startCol, endRow, endCol).orEmpty()
    }

    override fun copyToClipboard(text: String) {
        if (text.isEmpty()) return
        clipboardBridge.writeLocalText("终端选区", text)
        _state.update { it.copy(statusMessage = "已复制选中文本") }
    }

    override fun readClipboardText(): String? = clipboardBridge.readPrimaryText()

    override fun dismissMessage() {
        _state.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val c = client
        client = null
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { c?.closeClient() }
            runCatching { c?.close() }
            scope.cancel()
        }
    }

    // ---- MobileTerminalListener ----

    override fun onSessionsUpdated(sessions: List<MobileTerminalSessionInfo>) {
        if (closed.get()) return
        val tabs = sessions.map { it.toUiTab() }
        _state.update { cur ->
            val activeId = cur.activeSessionId?.takeIf { id -> tabs.any { it.sessionId == id } }
                ?: tabs.firstOrNull()?.sessionId
            val snap = activeId?.let { client?.gridSnapshot(it)?.toUiGrid() }
            cur.copy(sessions = tabs, activeSessionId = activeId, activeGrid = snap)
        }
    }

    override fun onGridUpdated(sessionId: String) {
        if (closed.get()) return
        val curActive = _state.value.activeSessionId
        if (curActive == null || curActive == sessionId) {
            val snap = client?.gridSnapshot(sessionId)?.toUiGrid() ?: return
            _state.update { it.copy(activeSessionId = sessionId, activeGrid = snap) }
        }
    }

    override fun onSessionExited(sessionId: String, exitCode: Int, reason: String?) {
        if (closed.get()) return
        val msg = reason?.ifBlank { null } ?: "终端进程已退出（代码 $exitCode）"
        _state.update { it.copy(statusMessage = msg) }
    }

    private fun refreshSessionsAndGrid(c: MobileTerminalClient, preferredActiveId: String?) {
        val tabs = c.listSessions().map { it.toUiTab() }
        val activeId = preferredActiveId?.takeIf { id -> tabs.any { it.sessionId == id } }
            ?: _state.value.activeSessionId?.takeIf { id -> tabs.any { it.sessionId == id } }
            ?: tabs.firstOrNull()?.sessionId
        val snap = activeId?.let { c.gridSnapshot(it)?.toUiGrid() }
        _state.update {
            it.copy(
                sessions = tabs,
                activeSessionId = activeId,
                activeGrid = snap,
            )
        }
    }
}

/**
 * 直连 Rust `MobileFileTransferClient` + Android SAF 的双向流式文件传输控制器。
 */
internal class RustFileTransferControllerAdapter(
    private val runtime: MobileCoreRuntime,
    private val target: MobileToolTarget,
    peerName: String,
    private val safUriBridge: SafUriFileBridge,
) : FileTransferController, MobileTransferListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)

    private val pendingSafOutputs = ConcurrentHashMap<String, Pair<File, Uri>>()
    private val pendingShareOutputs = ConcurrentHashMap<String, File>()

    @Volatile
    private var client: MobileFileTransferClient? = null

    private val _state = MutableStateFlow(
        FileTransferUiState(
            peerName = peerName,
            endpointId = target.ticketOrEndpoint,
            loadingDirectory = true,
        ),
    )
    override val state: StateFlow<FileTransferUiState> = _state.asStateFlow()

    init {
        scope.launch {
            runCatching {
                runtime.openFileTransferClient(target, this@RustFileTransferControllerAdapter)
            }.onSuccess { transferClient ->
                if (closed.get()) {
                    runCatching { transferClient.closeClient() }
                    runCatching { transferClient.close() }
                    return@onSuccess
                }
                client = transferClient
                loadListing { transferClient.listRemoteRoots() }
            }.onFailure { err ->
                _state.update {
                    it.copy(loadingDirectory = false, directoryError = readableError(err))
                }
            }
        }
    }

    override fun navigateToRoots() {
        val c = client ?: return
        loadListing { c.listRemoteRoots() }
    }

    override fun navigateTo(path: String) {
        val c = client ?: return
        loadListing { c.listRemoteDir(path) }
    }

    override fun navigateUp() {
        val parent = _state.value.parentPath
        if (parent.isNullOrEmpty()) navigateToRoots() else navigateTo(parent)
    }

    override fun refreshDirectory() {
        val curPath = _state.value.currentPath
        if (curPath.isEmpty()) navigateToRoots() else navigateTo(curPath)
    }

    override fun createRemoteDirectory(name: String) {
        val c = client ?: return
        val curPath = _state.value.currentPath
        scope.launch {
            runCatching { c.createRemoteDir(curPath, name) }
                .onSuccess {
                    _state.update { it.copy(statusMessage = "已新建文件夹 ${name.trim()}") }
                    refreshDirectory()
                }
                .onFailure { err ->
                    _state.update { it.copy(directoryError = readableError(err)) }
                }
        }
    }

    override fun uploadUris(uris: List<Uri>) {
        val c = client ?: return
        val remoteDir = _state.value.currentPath
        if (remoteDir.isBlank()) {
            _state.update { it.copy(statusMessage = "请先进入具体磁盘或文件夹后再上传文件") }
            return
        }
        scope.launch {
            for (uri in uris) {
                runCatching {
                    val staged = safUriBridge.stageUploadUri(uri)
                    c.enqueueUpload(staged.localFile.absolutePath, staged.displayName, remoteDir)
                }.onFailure { err ->
                    _state.update { it.copy(statusMessage = "上传准备失败：${readableError(err)}") }
                }
            }
        }
    }

    override fun downloadToUri(remoteFile: RemoteFsEntryUi, destinationUri: Uri) {
        val c = client ?: return
        scope.launch {
            runCatching {
                val tempFile = safUriBridge.prepareDownloadCacheFile(remoteFile.name)
                val tid = c.enqueueDownload(remoteFile.path, tempFile.absolutePath)
                pendingSafOutputs[tid] = tempFile to destinationUri
            }.onFailure { err ->
                _state.update { it.copy(statusMessage = "发起下载失败：${readableError(err)}") }
            }
        }
    }

    override fun downloadAndShare(remoteFile: RemoteFsEntryUi) {
        val c = client ?: return
        scope.launch {
            runCatching {
                val tempFile = safUriBridge.prepareDownloadCacheFile(remoteFile.name)
                val tid = c.enqueueDownload(remoteFile.path, tempFile.absolutePath)
                pendingShareOutputs[tid] = tempFile
            }.onFailure { err ->
                _state.update { it.copy(statusMessage = "发起下载失败：${readableError(err)}") }
            }
        }
    }

    override fun cancelTransfer(transferId: String) {
        pendingSafOutputs.remove(transferId)
        pendingShareOutputs.remove(transferId)
        client?.cancelTransfer(transferId)
    }

    override fun retryTransfer(transferId: String) {
        val c = client ?: return
        scope.launch {
            runCatching { c.retryTransfer(transferId) }
                .onFailure { err -> _state.update { it.copy(statusMessage = readableError(err)) } }
        }
    }

    override fun clearCompletedTransfers() {
        client?.clearCompletedTransfers()
    }

    override fun dismissMessage() {
        _state.update { it.copy(statusMessage = null, directoryError = null) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val c = client
        client = null
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { c?.closeClient() }
            runCatching { c?.close() }
            scope.cancel()
        }
    }

    override fun onTransfersUpdated(items: List<MobileTransferItem>) {
        if (closed.get()) return
        for (item in items) {
            if (item.state == MobileTransferState.COMPLETED && item.blake3Verified) {
                pendingSafOutputs.remove(item.transferId)?.let { (staged, destUri) ->
                    scope.launch {
                        runCatching {
                            safUriBridge.copyFileToSafUri(staged, destUri)
                            staged.delete()
                            _state.update { it.copy(statusMessage = "已保存并校验通过：${item.fileName}") }
                        }.onFailure { err ->
                            _state.update { it.copy(statusMessage = "写入手机目标路径失败：${readableError(err)}") }
                        }
                    }
                }
                pendingShareOutputs.remove(item.transferId)?.let { staged ->
                    scope.launch(Dispatchers.Main) {
                        runCatching {
                            safUriBridge.shareLocalFile(staged, chooserTitle = "分享 ${item.fileName}")
                        }
                    }
                }
            }
        }
        _state.update { cur ->
            cur.copy(transfers = items.map { it.toUiTransfer() })
        }
    }

    private fun loadListing(
        fetcher: suspend () -> com.nndesk.mobile.core.MobileFsDirectoryListing,
    ) {
        _state.update { it.copy(loadingDirectory = true, directoryError = null) }
        scope.launch {
            runCatching { fetcher() }
                .onSuccess { listing ->
                    _state.update {
                        it.copy(
                            currentPath = listing.path,
                            parentPath = listing.parent,
                            entries = listing.entries.map { e -> e.toUiEntry() },
                            loadingDirectory = false,
                            directoryError = null,
                        )
                    }
                }
                .onFailure { err ->
                    _state.update {
                        it.copy(loadingDirectory = false, directoryError = readableError(err))
                    }
                }
        }
    }
}
