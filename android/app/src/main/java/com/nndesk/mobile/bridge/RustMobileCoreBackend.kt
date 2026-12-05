// @author kongweiguang
package com.nndesk.mobile.bridge

import android.content.Context
import android.os.Build
import com.nndesk.mobile.bridge.RustCoreMappers.executeOneShotPower
import com.nndesk.mobile.bridge.RustCoreMappers.queryScreenMaxRefreshRate
import com.nndesk.mobile.bridge.RustCoreMappers.readableError
import com.nndesk.mobile.bridge.RustCoreMappers.resolveAuthKind
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreMode
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreOs
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreSettings
import com.nndesk.mobile.bridge.RustCoreMappers.toUiAccount
import com.nndesk.mobile.bridge.RustCoreMappers.toUiCard
import com.nndesk.mobile.bridge.RustCoreMappers.toUiParsed
import com.nndesk.mobile.bridge.RustCoreMappers.toUiRecent
import com.nndesk.mobile.core.MobileConnectRequest
import com.nndesk.mobile.core.MobileCoreRuntime
import com.nndesk.mobile.core.MobileMasterKeyProvider
import com.nndesk.mobile.core.MobileQualityPreset
import com.nndesk.mobile.core.MobileRuntimeConfig
import com.nndesk.mobile.core.MobileToolTarget
import com.nndesk.mobile.core.NnDeskNativeBridge
import com.nndesk.mobile.service.ClipboardBridge
import com.nndesk.mobile.service.KeystoreMasterKeyProvider
import com.nndesk.mobile.service.SafUriFileBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 生产环境 Rust `MobileCoreRuntime` 后端实现，由 `AndroidConsoleBridge` 自动装配。
 */
class RustMobileCoreBackend(
    private val appContext: Context,
    private val keystoreProvider: KeystoreMasterKeyProvider,
    private val clipboardBridge: ClipboardBridge,
    private val safUriBridge: SafUriFileBridge,
) : MobileRuntimeBackend {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runtime: MobileCoreRuntime

    @Volatile
    private var activeSession: RustSessionControllerAdapter? = null

    private val _state: MutableStateFlow<ConsoleUiState>
    override val state: StateFlow<ConsoleUiState>

    init {
        NnDeskNativeBridge.ensureInitialized(appContext)

        val foreignKeyProvider = object : MobileMasterKeyProvider {
            override fun loadMasterKey(): ByteArray? = keystoreProvider.loadMasterKey()
            override fun storeMasterKey(key: ByteArray) { keystoreProvider.storeMasterKey(key) }
            override fun deleteMasterKey() { keystoreProvider.deleteMasterKey() }
        }
        val friendlyDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifEmpty { "nnDesk Android" }
        runtime = MobileCoreRuntime.create(
            config = MobileRuntimeConfig(
                filesDir = appContext.filesDir.absolutePath,
                cacheDir = appContext.cacheDir.absolutePath,
                deviceName = friendlyDeviceName,
            ),
            keyProvider = foreignKeyProvider,
        )
        _state = MutableStateFlow(ConsoleUiState(localEndpointId = runtime.localEndpointId()))
        state = _state.asStateFlow()
        reloadSnapshotFromCore(autoSelectFirstOnline = true)
    }

    override fun syncPreferences(preferences: MobilePreferencesUi) {
        scope.launch {
            runCatching {
                val friendlyName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifEmpty { "nnDesk Android" }
                runtime.saveSettings(preferences.toCoreSettings(friendlyName))
            }
        }
    }

    override fun onNetworkChanged() {
        scope.launch {
            runCatching { runtime.notifyNetworkChanged() }
            reloadSnapshotFromCore(autoSelectFirstOnline = false)
        }
    }

    override fun setLanDiscoveryEnabled(enabled: Boolean) {
        scope.launch {
            runCatching { runtime.setLanDiscoveryEnabled(enabled) }
            if (enabled) {
                reloadSnapshotFromCore(autoSelectFirstOnline = false)
            }
        }
    }

    override fun refreshDevices() {
        _state.update { it.copy(refreshingDevices = true) }
        scope.launch {
            if (runtime.accountSnapshot().signedIn) {
                runCatching { runtime.syncAccountDevices() }
            }
            reloadSnapshotFromCore(autoSelectFirstOnline = false)
            _state.update { it.copy(refreshingDevices = false) }
        }
    }

    override fun renameDevice(deviceId: String, newName: String) {
        scope.launch {
            runCatching { runtime.renameDevice(deviceId, newName) }
                .onSuccess {
                    reloadSnapshotFromCore(autoSelectFirstOnline = false)
                    emitBanner("已重命名电脑", isError = false)
                }
                .onFailure { emitBanner(readableError(it), isError = true) }
        }
    }

    override fun setDeviceFavorite(deviceId: String, favorite: Boolean) {
        scope.launch {
            runCatching { runtime.setDeviceFavorite(deviceId, favorite) }
                .onSuccess { reloadSnapshotFromCore(autoSelectFirstOnline = false) }
                .onFailure { emitBanner(readableError(it), isError = true) }
        }
    }

    override fun configureDeviceWol(
        deviceId: String,
        macAddress: String,
        broadcastAddr: String,
        port: Int,
    ) {
        scope.launch {
            val macOpt = macAddress.trim().ifEmpty { null }
            val bcastOpt = broadcastAddr.trim().ifEmpty { null }
            runCatching { runtime.configureDeviceWol(deviceId, macOpt, bcastOpt, port) }
                .onSuccess {
                    reloadSnapshotFromCore(autoSelectFirstOnline = false)
                    emitBanner("已保存远程开机物理地址", isError = false)
                }
                .onFailure { emitBanner(readableError(it), isError = true) }
        }
    }

    override fun wakeDevice(deviceId: String) {
        scope.launch {
            runCatching { runtime.wakeDevice(deviceId) }
                .onSuccess { emitBanner("已发送 WoL 唤醒指令，等待电脑上线…", isError = false) }
                .onFailure { emitBanner(readableError(it), isError = true) }
        }
    }

    override fun deleteDevice(deviceId: String) {
        val current = _state.value.devices.find { it.deviceId == deviceId }
        if (current?.activeSessionOpen == true) {
            emitBanner("正在远控该电脑，请先断开连接后再删除", isError = true)
            return
        }
        scope.launch {
            runCatching { runtime.deleteDevice(deviceId) }
                .onSuccess {
                    reloadSnapshotFromCore(autoSelectFirstOnline = true)
                    emitBanner("已移除设备", isError = false)
                }
                .onFailure { emitBanner(readableError(it), isError = true) }
        }
    }

    override fun triggerRemotePower(device: DeviceCardUi, command: RemotePowerCommand) {
        val live = activeSession
        if (live != null && live.state.value.endpointId.equals(device.endpointId, ignoreCase = true)) {
            live.sendPowerCommand(command)
            return
        }
        scope.launch {
            runCatching {
                executeOneShotPower(runtime, device, command)
                emitBanner("已向「${device.name}」发送电源指令", isError = false)
            }.onFailure { emitBanner(readableError(it), isError = true) }
        }
    }

    override fun parseAssistInput(rawText: String): ParsedAssistInputUi {
        val coreParsed = runCatching { runtime.parseAssistInput(rawText).toUiParsed() }
            .getOrElse { return AssistTicketParser.parse(rawText) }
        if (coreParsed.pin.isNotEmpty()) return coreParsed
        val fallbackPin = AssistTicketParser.parse(rawText).pin
        return if (fallbackPin.isNotEmpty()) coreParsed.copy(pin = fallbackPin) else coreParsed
    }

    override fun toggleRecentPeerFavorite(endpointId: String) {
        val cur = _state.value.recentPeers.find { it.endpointId == endpointId } ?: return
        scope.launch {
            runCatching {
                runtime.saveRecentPeer(
                    endpointId = cur.endpointId,
                    displayName = cur.displayName,
                    ticketOrId = cur.ticketOrId,
                    os = cur.os.toCoreOs(),
                    starred = !cur.favorite,
                )
                reloadSnapshotFromCore(autoSelectFirstOnline = false)
            }
        }
    }

    override fun removeRecentPeer(endpointId: String) {
        scope.launch {
            runCatching {
                runtime.removeRecentPeer(endpointId)
                reloadSnapshotFromCore(autoSelectFirstOnline = false)
            }
        }
    }

    override fun clearRecentPeers() {
        scope.launch {
            runCatching {
                runtime.clearRecentPeers()
                reloadSnapshotFromCore(autoSelectFirstOnline = false)
                emitBanner("已清空最近连接记录", isError = false)
            }
        }
    }

    override fun probeServer(serverUrl: String) {
        val clean = serverUrl.trim()
        if (clean.isEmpty()) {
            _state.update {
                it.copy(account = it.account.copy(probeMessage = "请输入服务器地址", probeLatencyMs = null))
            }
            return
        }
        _state.update { it.copy(account = it.account.copy(probing = true, probeMessage = null)) }
        scope.launch {
            runCatching { runtime.probeServer(clean) }
                .onSuccess { probe ->
                    _state.update {
                        it.copy(
                            account = it.account.copy(
                                serverUrl = clean,
                                probing = false,
                                probeLatencyMs = probe.latencyMs,
                                probeRelayReady = probe.relayUrl != null,
                                probeMessage = "连通正常 · ${probe.latencyMs} ms（${probe.relayStatus}）",
                                errorMessage = null,
                            ),
                        )
                    }
                }
                .onFailure { err ->
                    _state.update {
                        it.copy(
                            account = it.account.copy(
                                probing = false,
                                probeLatencyMs = null,
                                probeMessage = "探测失败：${readableError(err)}",
                            ),
                        )
                    }
                }
        }
    }

    override fun loginAccount(serverUrl: String, username: String, password: String) {
        _state.update { it.copy(account = it.account.copy(authenticating = true, errorMessage = null)) }
        scope.launch {
            runCatching { runtime.loginAccount(serverUrl.trim(), username.trim(), password) }
                .onSuccess { snap ->
                    _state.update { it.copy(account = snap.toUiAccount(it.account)) }
                    reloadSnapshotFromCore(autoSelectFirstOnline = true)
                    emitBanner("登录成功，已同步 ${snap.syncedHostCount} 台受控电脑", isError = false)
                }
                .onFailure { err ->
                    _state.update {
                        it.copy(account = it.account.copy(authenticating = false, errorMessage = readableError(err)))
                    }
                }
        }
    }

    override fun registerAccount(
        serverUrl: String,
        username: String,
        password: String,
        inviteCode: String?,
    ) {
        _state.update { it.copy(account = it.account.copy(authenticating = true, errorMessage = null)) }
        scope.launch {
            runCatching {
                runtime.registerAccount(serverUrl.trim(), username.trim(), password, inviteCode)
            }.onSuccess { snap ->
                _state.update { it.copy(account = snap.toUiAccount(it.account)) }
                reloadSnapshotFromCore(autoSelectFirstOnline = true)
                emitBanner("注册并登录成功", isError = false)
            }.onFailure { err ->
                _state.update {
                    it.copy(account = it.account.copy(authenticating = false, errorMessage = readableError(err)))
                }
            }
        }
    }

    override fun syncAccountDevices() {
        _state.update { it.copy(account = it.account.copy(syncing = true, errorMessage = null)) }
        scope.launch {
            runCatching { runtime.syncAccountDevices() }
                .onSuccess {
                    reloadSnapshotFromCore(autoSelectFirstOnline = false)
                    emitBanner("已同步最新电脑列表", isError = false)
                }
                .onFailure { err ->
                    _state.update { it.copy(account = it.account.copy(syncing = false)) }
                    emitBanner(readableError(err), isError = true)
                }
        }
    }

    override fun logoutAccount() {
        scope.launch {
            runCatching { runtime.logoutAccount() }
                .onSuccess {
                    reloadSnapshotFromCore(autoSelectFirstOnline = true)
                    emitBanner("已退出登录并从服务端解绑本机免密信任", isError = false)
                }
                .onFailure { emitBanner(readableError(it), isError = true) }
        }
    }

    override fun exportDiagnosticLogs(): String = runtime.exportDiagnosticLogs()

    override fun openRemoteSession(
        params: ConnectSessionParams,
        preferences: MobilePreferencesUi,
        onSessionActiveChanged: (active: Boolean, peerName: String?, micActive: Boolean) -> Unit,
    ): RemoteSessionController {
        val existing = activeSession
        if (
            existing != null &&
            existing.state.value.endpointId.equals(params.targetTicketOrEndpoint, ignoreCase = true)
        ) {
            return existing
        }
        existing?.disconnect()

        val savedCard = _state.value.devices.find {
            it.deviceId == params.deviceId || it.endpointId.equals(params.targetTicketOrEndpoint, ignoreCase = true)
        }
        val peerLabel = params.displayNameHint
            ?: savedCard?.name
            ?: shortenEndpointId(params.targetTicketOrEndpoint)
        val initialMode = params.initialMode ?: preferences.defaultInteractionMode
        val maxHz = queryScreenMaxRefreshRate(appContext)

        val req = MobileConnectRequest(
            ticketOrEndpoint = params.targetTicketOrEndpoint.trim(),
            deviceId = params.deviceId ?: savedCard?.deviceId,
            directAddrs = listOfNotNull(savedCard?.lanAddress),
            relayUrl = null,
            authKind = resolveAuthKind(params.pinOrPassword),
            credential = params.pinOrPassword.trim(),
            initialInteractionMode = initialMode.toCoreMode(),
            qualityPreset = MobileQualityPreset.AUTO,
            targetFps = 60.coerceAtMost(maxHz),
            audioEnabled = preferences.defaultAudioEnabled,
            maxScreenFps = maxHz,
        )

        val controller = RustSessionControllerAdapter(
            runtime = runtime,
            connectRequest = req,
            initialDisplayName = peerLabel,
            initialDeviceId = req.deviceId,
            defaultLandscape = preferences.defaultLandscape,
            clipboardBridge = clipboardBridge,
            onForegroundStateChanged = onSessionActiveChanged,
            onSessionClosed = { closedCtrl ->
                if (activeSession === closedCtrl) {
                    activeSession = null
                    reloadSnapshotFromCore(autoSelectFirstOnline = false)
                }
            },
        )
        activeSession = controller
        reloadSnapshotFromCore(autoSelectFirstOnline = false)
        return controller
    }

    override fun activeSessionController(): RemoteSessionController? = activeSession

    override fun openTerminal(
        endpointOrTicket: String,
        peerName: String,
        pinOrPassword: String,
    ): TerminalController =
        RustTerminalControllerAdapter(
            runtime = runtime,
            target = buildToolTarget(endpointOrTicket, pinOrPassword),
            peerName = peerName,
            clipboardBridge = clipboardBridge,
        )

    override fun openFileTransfer(
        endpointOrTicket: String,
        peerName: String,
        pinOrPassword: String,
    ): FileTransferController =
        RustFileTransferControllerAdapter(
            runtime = runtime,
            target = buildToolTarget(endpointOrTicket, pinOrPassword),
            peerName = peerName,
            safUriBridge = safUriBridge,
        )

    override fun disconnectAllSessions(reason: String) {
        activeSession?.disconnect()
        activeSession = null
        scope.launch {
            runCatching { runtime.disconnectAllSessions(reason) }
            reloadSnapshotFromCore(autoSelectFirstOnline = false)
        }
    }

    private fun buildToolTarget(endpointOrTicket: String, pinOrPassword: String): MobileToolTarget {
        val currentSession = activeSession
        val reuseHandle = if (
            currentSession != null &&
            currentSession.state.value.endpointId.equals(endpointOrTicket, ignoreCase = true)
        ) {
            currentSession.activeNativeHandleOrNull()
        } else {
            null
        }
        val savedCard = _state.value.devices.find {
            it.endpointId.equals(endpointOrTicket, ignoreCase = true)
        }
        return MobileToolTarget(
            activeSessionHandle = reuseHandle,
            ticketOrEndpoint = endpointOrTicket.trim(),
            deviceId = savedCard?.deviceId,
            directAddrs = listOfNotNull(savedCard?.lanAddress),
            relayUrl = null,
            authKind = resolveAuthKind(pinOrPassword),
            credential = pinOrPassword.trim(),
        )
    }

    private fun reloadSnapshotFromCore(autoSelectFirstOnline: Boolean) {
        scope.launch {
            runCatching {
                val activeEp = activeSession?.state?.value?.endpointId
                val allCards = runtime.listDevices().map { it.toUiCard(activeEp) }
                val savedOrAccount = allCards.filter { it.discoverySource != DiscoverySourceUi.LAN_MDNS }
                val lanOnly = allCards.filter {
                    it.discoverySource == DiscoverySourceUi.LAN_MDNS || it.lanAddress != null
                }
                val recents = runtime.listRecentPeers().map { it.toUiRecent() }
                val acct = runtime.accountSnapshot()

                _state.update { cur ->
                    val nextExpanded = if (
                        autoSelectFirstOnline ||
                        cur.expandedDeviceId == null ||
                        savedOrAccount.none { it.deviceId == cur.expandedDeviceId }
                    ) {
                        savedOrAccount.firstOrNull { it.reachability == DeviceReachability.ONLINE }?.deviceId
                            ?: savedOrAccount.firstOrNull()?.deviceId
                    } else {
                        cur.expandedDeviceId
                    }
                    cur.copy(
                        localEndpointId = runtime.localEndpointId(),
                        devices = savedOrAccount,
                        lanPeers = lanOnly,
                        recentPeers = recents,
                        expandedDeviceId = nextExpanded,
                        activeSessionPeerName = activeSession?.state?.value?.peerName,
                        activeSessionEndpointId = activeEp,
                        account = acct.toUiAccount(cur.account),
                    )
                }
            }
        }
    }

    private fun emitBanner(message: String, isError: Boolean) {
        _state.update { it.copy(bannerMessage = message, bannerIsError = isError) }
    }
}
