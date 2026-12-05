// @author kongweiguang
package com.nndesk.mobile.bridge

import android.content.Context
import android.os.Build
import com.nndesk.mobile.service.ClipboardBridge
import com.nndesk.mobile.service.KeystoreMasterKeyProvider
import com.nndesk.mobile.service.MulticastLockGuard
import com.nndesk.mobile.service.RemoteSessionForegroundService
import com.nndesk.mobile.service.SafUriFileBridge
import com.nndesk.mobile.theme.NnDeskThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 底层运行时后端抽象：当 Rust `MobileCoreRuntime` 绑定接入后直接由 `RustCoreBackend` 驱动，
 * 同时支持在无原生库的纯 JVM 测试环境下优雅退化。
 */
interface MobileRuntimeBackend {
    val state: StateFlow<ConsoleUiState>
    fun syncPreferences(preferences: MobilePreferencesUi)
    fun onNetworkChanged()
    fun setLanDiscoveryEnabled(enabled: Boolean)
    fun refreshDevices()
    fun renameDevice(deviceId: String, newName: String)
    fun setDeviceFavorite(deviceId: String, favorite: Boolean)
    fun configureDeviceWol(deviceId: String, macAddress: String, broadcastAddr: String, port: Int)
    fun wakeDevice(deviceId: String)
    fun deleteDevice(deviceId: String)
    fun triggerRemotePower(device: DeviceCardUi, command: RemotePowerCommand)
    fun parseAssistInput(rawText: String): ParsedAssistInputUi
    fun toggleRecentPeerFavorite(endpointId: String)
    fun removeRecentPeer(endpointId: String)
    fun clearRecentPeers()
    fun probeServer(serverUrl: String)
    fun loginAccount(serverUrl: String, username: String, password: String)
    fun registerAccount(serverUrl: String, username: String, password: String, inviteCode: String?)
    fun syncAccountDevices()
    fun logoutAccount()
    fun exportDiagnosticLogs(): String
    fun openRemoteSession(
        params: ConnectSessionParams,
        preferences: MobilePreferencesUi,
        onSessionActiveChanged: (active: Boolean, peerName: String?, micActive: Boolean) -> Unit,
    ): RemoteSessionController
    fun activeSessionController(): RemoteSessionController?
    fun openTerminal(endpointOrTicket: String, peerName: String, pinOrPassword: String): TerminalController
    fun openFileTransfer(endpointOrTicket: String, peerName: String, pinOrPassword: String): FileTransferController
    fun disconnectAllSessions(reason: String)
}

/**
 * 生产环境 Android 主控台桥接编排器：
 * 统一衔接 Android 系统级服务（Keystore、组播锁、网络监听、剪贴板、SAF 文件桥、前台通知服务）与 Rust 共享内核。
 */
class AndroidConsoleBridge(
    private val appContext: Context,
    private val keyProvider: KeystoreMasterKeyProvider,
    private val multicastLockGuard: MulticastLockGuard,
    private val clipboardBridge: ClipboardBridge,
    private val safUriBridge: SafUriFileBridge,
    backendOverride: MobileRuntimeBackend? = null,
) : ConsoleBridge {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val localStore = MobileLocalStore(appContext)
    private val backend: MobileRuntimeBackend = backendOverride ?: createDefaultBackend()

    private val _state = MutableStateFlow(
        ConsoleUiState(preferences = localStore.loadPreferences()),
    )
    override val state: StateFlow<ConsoleUiState> = _state.asStateFlow()

    @Volatile
    private var assistTabVisible: Boolean = false

    init {
        val initialPrefs = localStore.loadPreferences()
        backend.syncPreferences(initialPrefs)
        scope.launch {
            backend.state.collect { backendSnapshot ->
                _state.update { cur ->
                    backendSnapshot.copy(
                        preferences = cur.preferences,
                        lanDiscoveryActive = multicastLockGuard.isHeld,
                        bannerMessage = backendSnapshot.bannerMessage ?: cur.bannerMessage,
                        bannerIsError = if (backendSnapshot.bannerMessage != null) {
                            backendSnapshot.bannerIsError
                        } else {
                            cur.bannerIsError
                        },
                    )
                }
            }
        }
    }

    /**
     * 系统 `ConnectivityManager` 检测到 Wi-Fi / 5G 切换时调用，同步刷新组播锁并通知 Rust 重连。
     */
    fun onSystemNetworkChanged() {
        syncMulticastAndLanState()
        backend.onNetworkChanged()
    }

    override fun refreshDevices() = backend.refreshDevices()

    override fun toggleExpandedDevice(deviceId: String) {
        _state.update { cur ->
            val next = if (cur.expandedDeviceId == deviceId) null else deviceId
            cur.copy(expandedDeviceId = next)
        }
    }

    override fun renameDevice(deviceId: String, newName: String) =
        backend.renameDevice(deviceId, newName)

    override fun setDeviceFavorite(deviceId: String, favorite: Boolean) =
        backend.setDeviceFavorite(deviceId, favorite)

    override fun configureDeviceWol(
        deviceId: String,
        macAddress: String,
        broadcastAddr: String,
        port: Int,
    ) = backend.configureDeviceWol(deviceId, macAddress, broadcastAddr, port)

    override fun wakeDevice(deviceId: String) = backend.wakeDevice(deviceId)

    override fun deleteDevice(deviceId: String) = backend.deleteDevice(deviceId)

    override fun triggerRemotePower(device: DeviceCardUi, command: RemotePowerCommand) =
        backend.triggerRemotePower(device, command)

    override fun parseAssistInput(rawText: String): ParsedAssistInputUi =
        backend.parseAssistInput(rawText)

    override fun readClipboardAssistCandidate(): ParsedAssistInputUi? {
        val raw = clipboardBridge.readPrimaryText() ?: return null
        val parsed = parseAssistInput(raw)
        return parsed.takeIf { it.validTarget || it.pin.isNotEmpty() }
    }

    override fun toggleRecentPeerFavorite(endpointId: String) =
        backend.toggleRecentPeerFavorite(endpointId)

    override fun removeRecentPeer(endpointId: String) =
        backend.removeRecentPeer(endpointId)

    override fun clearRecentPeers() = backend.clearRecentPeers()

    override fun setAssistTabVisible(visible: Boolean) {
        assistTabVisible = visible
        syncMulticastAndLanState()
    }

    override fun copyTextToClipboard(label: String, text: String) {
        clipboardBridge.writeLocalText(label, text)
        postBanner("已复制$label", isError = false)
    }

    override fun probeServer(serverUrl: String) = backend.probeServer(serverUrl)

    override fun loginAccount(serverUrl: String, username: String, password: String) {
        updatePreferences { it.copy(serverUrl = serverUrl.trim()) }
        backend.loginAccount(serverUrl, username, password)
    }

    override fun registerAccount(
        serverUrl: String,
        username: String,
        password: String,
        inviteCode: String?,
    ) {
        updatePreferences { it.copy(serverUrl = serverUrl.trim()) }
        backend.registerAccount(serverUrl, username, password, inviteCode)
    }

    override fun syncAccountDevices() = backend.syncAccountDevices()

    override fun logoutAccount() = backend.logoutAccount()

    override fun updateThemeMode(mode: NnDeskThemeMode) {
        updatePreferences { it.copy(themeMode = mode) }
    }

    override fun updatePreferences(transform: (MobilePreferencesUi) -> MobilePreferencesUi) {
        val saved = localStore.savePreferences(transform(_state.value.preferences))
        _state.update { it.copy(preferences = saved) }
        backend.syncPreferences(saved)
        syncMulticastAndLanState()
    }

    override fun exportAndShareDiagnostics() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val logs = backend.exportDiagnosticLogs()
                safUriBridge.writeAndShareDiagnosticLog(logs)
            }.onFailure { err ->
                postBanner("导出诊断日志失败：${err.message ?: "未知异常"}", isError = true)
            }
        }
    }

    override fun dismissBanner() {
        _state.update { it.copy(bannerMessage = null, bannerIsError = false) }
    }

    override fun openRemoteSession(params: ConnectSessionParams): RemoteSessionController {
        val prefs = _state.value.preferences
        return backend.openRemoteSession(
            params = params,
            preferences = prefs,
            onSessionActiveChanged = { active, peerName, micActive ->
                if (active && !peerName.isNullOrBlank()) {
                    RemoteSessionForegroundService.startOrUpdate(appContext, peerName, micActive)
                } else {
                    RemoteSessionForegroundService.stop(appContext)
                }
            },
        )
    }

    override fun activeSessionController(): RemoteSessionController? =
        backend.activeSessionController()

    override fun openTerminal(
        endpointOrTicket: String,
        peerName: String,
        pinOrPassword: String,
    ): TerminalController = backend.openTerminal(endpointOrTicket, peerName, pinOrPassword)

    override fun openFileTransfer(
        endpointOrTicket: String,
        peerName: String,
        pinOrPassword: String,
    ): FileTransferController = backend.openFileTransfer(endpointOrTicket, peerName, pinOrPassword)

    override fun disconnectAllSessions(reason: String) {
        backend.disconnectAllSessions(reason)
        RemoteSessionForegroundService.stop(appContext)
    }

    private fun syncMulticastAndLanState() {
        val shouldHold = assistTabVisible && _state.value.preferences.enableLanDiscovery
        val held = multicastLockGuard.updateDesiredState(shouldHold)
        backend.setLanDiscoveryEnabled(held)
        _state.update { it.copy(lanDiscoveryActive = held) }
    }

    private fun postBanner(message: String, isError: Boolean) {
        _state.update { it.copy(bannerMessage = message, bannerIsError = isError) }
    }

    private fun createDefaultBackend(): MobileRuntimeBackend =
        runCatching {
            RustMobileCoreBackend(
                appContext = appContext,
                keystoreProvider = keyProvider,
                clipboardBridge = clipboardBridge,
                safUriBridge = safUriBridge,
            )
        }.getOrElse {
            InMemoryFallbackBackend()
        }
}

/**
 * 在尚未加载原生 `.so` 的环境（如纯 JVM 预览测试）下提供的干净无假数据兜底后端。
 */
private class InMemoryFallbackBackend : MobileRuntimeBackend {
    private val delegate = FakeConsoleBridge(
        initialState = ConsoleUiState(
            localEndpointId = "",
            devices = emptyList(),
            lanPeers = emptyList(),
            recentPeers = emptyList(),
        ),
    )

    override val state: StateFlow<ConsoleUiState> = delegate.state

    override fun syncPreferences(preferences: MobilePreferencesUi) {
        delegate.updatePreferences { preferences }
    }

    override fun onNetworkChanged() = Unit
    override fun setLanDiscoveryEnabled(enabled: Boolean) = delegate.setAssistTabVisible(enabled)
    override fun refreshDevices() = delegate.refreshDevices()
    override fun renameDevice(deviceId: String, newName: String) = delegate.renameDevice(deviceId, newName)
    override fun setDeviceFavorite(deviceId: String, favorite: Boolean) = delegate.setDeviceFavorite(deviceId, favorite)
    override fun configureDeviceWol(deviceId: String, macAddress: String, broadcastAddr: String, port: Int) =
        delegate.configureDeviceWol(deviceId, macAddress, broadcastAddr, port)
    override fun wakeDevice(deviceId: String) = delegate.wakeDevice(deviceId)
    override fun deleteDevice(deviceId: String) = delegate.deleteDevice(deviceId)
    override fun triggerRemotePower(device: DeviceCardUi, command: RemotePowerCommand) =
        delegate.triggerRemotePower(device, command)
    override fun parseAssistInput(rawText: String): ParsedAssistInputUi = delegate.parseAssistInput(rawText)
    override fun toggleRecentPeerFavorite(endpointId: String) = delegate.toggleRecentPeerFavorite(endpointId)
    override fun removeRecentPeer(endpointId: String) = delegate.removeRecentPeer(endpointId)
    override fun clearRecentPeers() = delegate.clearRecentPeers()
    override fun probeServer(serverUrl: String) = delegate.probeServer(serverUrl)
    override fun loginAccount(serverUrl: String, username: String, password: String) =
        delegate.loginAccount(serverUrl, username, password)
    override fun registerAccount(serverUrl: String, username: String, password: String, inviteCode: String?) =
        delegate.registerAccount(serverUrl, username, password, inviteCode)
    override fun syncAccountDevices() = delegate.syncAccountDevices()
    override fun logoutAccount() = delegate.logoutAccount()

    override fun exportDiagnosticLogs(): String = buildString {
        appendLine("=== nnDesk Mobile Diagnostics ===")
        appendLine("model=${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("sdk=${Build.VERSION.SDK_INT}")
        appendLine("backend=FallbackAdapter (native .so not loaded)")
    }

    override fun openRemoteSession(
        params: ConnectSessionParams,
        preferences: MobilePreferencesUi,
        onSessionActiveChanged: (active: Boolean, peerName: String?, micActive: Boolean) -> Unit,
    ): RemoteSessionController {
        val ctrl = delegate.openRemoteSession(params)
        onSessionActiveChanged(true, ctrl.state.value.peerName, false)
        return ctrl
    }

    override fun activeSessionController(): RemoteSessionController? = delegate.activeSessionController()

    override fun openTerminal(endpointOrTicket: String, peerName: String, pinOrPassword: String): TerminalController =
        delegate.openTerminal(endpointOrTicket, peerName, pinOrPassword)

    override fun openFileTransfer(endpointOrTicket: String, peerName: String, pinOrPassword: String): FileTransferController =
        delegate.openFileTransfer(endpointOrTicket, peerName, pinOrPassword)

    override fun disconnectAllSessions(reason: String) = delegate.disconnectAllSessions(reason)
}
