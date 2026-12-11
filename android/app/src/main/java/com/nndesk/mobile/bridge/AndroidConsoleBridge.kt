// @author kongweiguang
package com.nndesk.mobile.bridge

import android.content.Context
import android.os.Build
import android.util.Log
import com.nndesk.mobile.bridge.RustCoreMappers.readableError
import com.nndesk.mobile.service.ClipboardBridge
import com.nndesk.mobile.service.KeystoreMasterKeyProvider
import com.nndesk.mobile.service.MulticastLockGuard
import com.nndesk.mobile.service.RemoteSessionForegroundService
import com.nndesk.mobile.service.SafUriFileBridge
import com.nndesk.mobile.theme.NnDeskThemeMode
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 底层运行时后端抽象：生产环境统一由后台线程初始化的 [RustMobileCoreBackend] 驱动，支持单测显式注入。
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
    fun triggerRemotePower(device: DeviceCardUi, command: RemotePowerCommand, pinOrPassword: String = "")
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
    fun openTerminal(endpointOrTicket: String, peerName: String, pinOrPassword: String, deviceId: String?): TerminalController
    fun openFileTransfer(endpointOrTicket: String, peerName: String, pinOrPassword: String, deviceId: String?): FileTransferController
    fun openPortForward(endpointOrTicket: String, peerName: String, pinOrPassword: String, deviceId: String?): PortForwardController
    fun refreshRemoteApps(device: DeviceCardUi, pinOrPassword: String = "")
    fun runLocalLinkDiagnosis()
    fun disconnectAllSessions(reason: String)
}

/**
 * 生产环境 Android 主控台桥接编排器：
 * 1. 冷启动在 `Dispatchers.IO` 异步创建 [RustMobileCoreBackend]，主线程零阻塞；
 * 2. 禁止静默降级为空内存假后端：初始化失败时输出完整 `Log.e("NnDeskCore", ...)` 堆栈，
 *    并在横幅与账号卡片显式展示错误原因与「点击右上角刷新 / 立即同步重试初始化」入口。
 */
class AndroidConsoleBridge(
    private val appContext: Context,
    private val keyProvider: KeystoreMasterKeyProvider,
    private val multicastLockGuard: MulticastLockGuard,
    private val clipboardBridge: ClipboardBridge,
    private val safUriBridge: SafUriFileBridge,
    backendOverride: MobileRuntimeBackend? = null,
) : ConsoleBridge {
    override val deviceCredentials = DeviceCredentialCache()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val localStore = MobileLocalStore(appContext)
    private val customAppsCache = MutableStateFlow(localStore.loadAllCustomApps())
    private val initializingBackend = AtomicBoolean(false)

    @Volatile
    private var backendRef: MobileRuntimeBackend? = backendOverride

    @Volatile
    private var lastInitFailure: Throwable? = null

    private var backendCollectJob: Job? = null

    @Volatile
    private var assistTabVisible: Boolean = false

    private val _state = MutableStateFlow(
        ConsoleUiState(
            preferences = localStore.loadPreferences(),
            refreshingDevices = backendOverride == null,
            deviceApps = mergeCustomAndBackendApps(emptyMap(), customAppsCache.value),
        ),
    )
    override val state: StateFlow<ConsoleUiState> = _state.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            runCatching { safUriBridge.cleanupStaleTransferCache() }
        }
        if (backendOverride != null) {
            attachReadyBackend(backendOverride)
        } else {
            ensureBackendInitializedAsync()
        }
    }

    /**
     * 在 `Dispatchers.IO` 异步创建或重试初始化 Rust 核心后端，完成后切换响应式状态流。
     */
    private fun ensureBackendInitializedAsync(afterReady: ((MobileRuntimeBackend) -> Unit)? = null) {
        backendRef?.let { ready ->
            afterReady?.invoke(ready)
            return
        }
        if (!initializingBackend.compareAndSet(false, true)) return
        _state.update {
            it.copy(
                refreshingDevices = true,
                bannerMessage = if (lastInitFailure != null) "正在重试初始化远控内核…" else it.bannerMessage,
                bannerIsError = false,
            )
        }
        scope.launch(Dispatchers.IO) {
            try {
                val created = RustMobileCoreBackend(
                    appContext = appContext,
                    keystoreProvider = keyProvider,
                    clipboardBridge = clipboardBridge,
                    safUriBridge = safUriBridge,
                    deviceCredentials = deviceCredentials,
                )
                lastInitFailure = null
                attachReadyBackend(created)
                afterReady?.invoke(created)
            } catch (err: Throwable) {
                Log.e(LOG_TAG, "MobileCoreRuntime.create failed", err)
                lastInitFailure = err
                val reason = runCatching { readableError(err) }
                    .getOrElse { err.message ?: err.javaClass.simpleName }
                _state.update { cur ->
                    cur.copy(
                        refreshingDevices = false,
                        bannerMessage = "内核初始化失败：$reason（点右上角刷新重试初始化）",
                        bannerIsError = true,
                        account = cur.account.copy(
                            authenticating = false,
                            syncing = false,
                            probing = false,
                            errorMessage = "内核初始化失败：$reason（点击立即同步或右上角刷新重试初始化）",
                        ),
                    )
                }
            } finally {
                initializingBackend.set(false)
            }
        }
    }

    private fun attachReadyBackend(readyBackend: MobileRuntimeBackend) {
        backendRef = readyBackend
        readyBackend.syncPreferences(_state.value.preferences)
        val shouldHoldLan = assistTabVisible && _state.value.preferences.enableLanDiscovery
        val held = multicastLockGuard.updateDesiredState(shouldHoldLan)
        readyBackend.setLanDiscoveryEnabled(held)

        backendCollectJob?.cancel()
        backendCollectJob = scope.launch {
            readyBackend.state.collect { backendSnapshot ->
                val prior = _state.value.account
                val account = backendSnapshot.account
                if (prior.loggedIn != account.loggedIn || prior.username != account.username || prior.serverUrl != account.serverUrl) {
                    deviceCredentials.retain(emptyList())
                } else deviceCredentials.retain(backendSnapshot.devices + backendSnapshot.lanPeers)
                _state.update { cur ->
                    val mergedApps = mergeCustomAndBackendApps(backendSnapshot.deviceApps, customAppsCache.value)
                    val wasInitBanner = cur.bannerMessage?.startsWith("内核初始化失败") == true ||
                        cur.bannerMessage == "正在重试初始化远控内核…"
                    val nextBanner = backendSnapshot.bannerMessage ?: cur.bannerMessage.takeUnless { wasInitBanner }
                    backendSnapshot.copy(
                        preferences = cur.preferences,
                        deviceApps = mergedApps,
                        lanDiscoveryActive = multicastLockGuard.isHeld,
                        bannerMessage = nextBanner,
                        bannerIsError = when {
                            backendSnapshot.bannerMessage != null -> backendSnapshot.bannerIsError
                            nextBanner == null -> false
                            else -> cur.bannerIsError
                        },
                    )
                }
            }
        }
    }

    private inline fun withBackendOrRetry(crossinline action: (MobileRuntimeBackend) -> Unit) {
        val current = backendRef
        if (current != null) action(current) else ensureBackendInitializedAsync { action(it) }
    }

    fun onSystemNetworkChanged() {
        syncMulticastAndLanState()
        backendRef?.onNetworkChanged() ?: ensureBackendInitializedAsync()
    }

    override fun refreshDevices() = withBackendOrRetry { it.refreshDevices() }

    override fun toggleExpandedDevice(deviceId: String) {
        _state.update { cur ->
            cur.copy(expandedDeviceId = if (cur.expandedDeviceId == deviceId) null else deviceId)
        }
    }

    override fun renameDevice(deviceId: String, newName: String) =
        withBackendOrRetry { it.renameDevice(deviceId, newName) }

    override fun setDeviceFavorite(deviceId: String, favorite: Boolean) =
        withBackendOrRetry { it.setDeviceFavorite(deviceId, favorite) }

    override fun configureDeviceWol(deviceId: String, macAddress: String, broadcastAddr: String, port: Int) =
        withBackendOrRetry { it.configureDeviceWol(deviceId, macAddress, broadcastAddr, port) }

    override fun wakeDevice(deviceId: String) = withBackendOrRetry { it.wakeDevice(deviceId) }
    override fun deleteDevice(deviceId: String) = withBackendOrRetry { it.deleteDevice(deviceId) }

    override fun triggerRemotePower(device: DeviceCardUi, command: RemotePowerCommand, pinOrPassword: String) =
        withBackendOrRetry { it.triggerRemotePower(device, command, pinOrPassword) }

    override fun parseAssistInput(rawText: String): ParsedAssistInputUi =
        backendRef?.parseAssistInput(rawText) ?: AssistTicketParser.parse(rawText)

    override fun readClipboardAssistCandidate(): ParsedAssistInputUi? {
        val raw = clipboardBridge.readPrimaryText() ?: return null
        return parseAssistInput(raw).takeIf { it.validTarget || it.pin.isNotEmpty() }
    }

    override fun toggleRecentPeerFavorite(endpointId: String) =
        withBackendOrRetry { it.toggleRecentPeerFavorite(endpointId) }

    override fun removeRecentPeer(endpointId: String) =
        withBackendOrRetry { it.removeRecentPeer(endpointId) }

    override fun clearRecentPeers() = withBackendOrRetry { it.clearRecentPeers() }

    override fun setAssistTabVisible(visible: Boolean) {
        assistTabVisible = visible
        syncMulticastAndLanState()
    }

    override fun copyTextToClipboard(label: String, text: String) {
        clipboardBridge.writeLocalText(label, text)
        postBanner("已复制$label", isError = false)
    }

    override fun probeServer(serverUrl: String) = withBackendOrRetry { it.probeServer(serverUrl) }

    override fun loginAccount(serverUrl: String, username: String, password: String) {
        updatePreferences { it.copy(serverUrl = serverUrl.trim()) }
        withBackendOrRetry { it.loginAccount(serverUrl, username, password) }
    }

    override fun registerAccount(serverUrl: String, username: String, password: String, inviteCode: String?) {
        updatePreferences { it.copy(serverUrl = serverUrl.trim()) }
        withBackendOrRetry { it.registerAccount(serverUrl, username, password, inviteCode) }
    }

    override fun syncAccountDevices() = withBackendOrRetry { it.syncAccountDevices() }
    override fun logoutAccount() = withBackendOrRetry { it.logoutAccount() }

    override fun updateThemeMode(mode: NnDeskThemeMode) = updatePreferences { it.copy(themeMode = mode) }

    override fun updatePreferences(transform: (MobilePreferencesUi) -> MobilePreferencesUi) {
        val saved = localStore.savePreferences(transform(_state.value.preferences))
        _state.update { it.copy(preferences = saved) }
        backendRef?.syncPreferences(saved)
        syncMulticastAndLanState()
    }

    override fun exportAndShareDiagnostics() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val logs = backendRef?.exportDiagnosticLogs() ?: buildUnreadyDiagnosticLog()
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
        backendRef?.let { current ->
            return current.openRemoteSession(
                params = params,
                preferences = _state.value.preferences,
                onSessionActiveChanged = { active, peerName, micActive ->
                    if (active && !peerName.isNullOrBlank()) {
                        RemoteSessionForegroundService.startOrUpdate(appContext, peerName, micActive)
                    } else {
                        RemoteSessionForegroundService.stop(appContext)
                    }
                },
            )
        }
        ensureBackendInitializedAsync()
        val msg = unavailableBackendMessage()
        postBanner(msg, isError = true)
        val failedFlow = MutableStateFlow(
            RemoteSessionUiState(
                deviceId = params.deviceId,
                endpointId = params.targetTicketOrEndpoint,
                peerName = params.displayNameHint ?: shortenEndpointId(params.targetTicketOrEndpoint),
                phase = SessionLifecyclePhase.FAILED,
                errorMessage = msg,
            ),
        )
        return unreadyControllerProxy(failedFlow.asStateFlow()) { method, _ ->
            if (method == "disconnect") failedFlow.update { it.copy(phase = SessionLifecyclePhase.CLOSED) }
            Unit
        }
    }

    override fun activeSessionController(): RemoteSessionController? = backendRef?.activeSessionController()

    override fun openTerminal(endpointOrTicket: String, peerName: String, pinOrPassword: String, deviceId: String?): TerminalController =
        backendRef?.openTerminal(endpointOrTicket, peerName, pinOrPassword, deviceId) ?: run {
            ensureBackendInitializedAsync()
            val msg = unavailableBackendMessage()
            unreadyControllerProxy(
                MutableStateFlow(TerminalUiState(peerName = peerName, endpointId = endpointOrTicket, errorMessage = msg)).asStateFlow(),
            )
        }

    override fun openFileTransfer(endpointOrTicket: String, peerName: String, pinOrPassword: String, deviceId: String?): FileTransferController =
        backendRef?.openFileTransfer(endpointOrTicket, peerName, pinOrPassword, deviceId) ?: run {
            ensureBackendInitializedAsync()
            val msg = unavailableBackendMessage()
            unreadyControllerProxy(
                MutableStateFlow(FileTransferUiState(peerName = peerName, endpointId = endpointOrTicket, directoryError = msg)).asStateFlow(),
            )
        }

    override fun openPortForward(endpointOrTicket: String, peerName: String, pinOrPassword: String, deviceId: String?): PortForwardController =
        backendRef?.openPortForward(endpointOrTicket, peerName, pinOrPassword, deviceId) ?: run {
            ensureBackendInitializedAsync()
            val msg = unavailableBackendMessage()
            unreadyControllerProxy(
                MutableStateFlow(PortForwardUiState(peerName = peerName, endpointId = endpointOrTicket, errorMessage = msg)).asStateFlow(),
            ) { method, args ->
                val portArg = (args?.firstOrNull() as? Int) ?: 8080
                when (method) {
                    "checkLocalPort" -> LocalPortCheckUi(portArg, false, PortForwardPresetUi.defaultSuggestedLocalPort(portArg), msg)
                    "suggestLocalPort" -> PortForwardPresetUi.defaultSuggestedLocalPort(portArg)
                    else -> Unit
                }
            }
        }

    override fun refreshRemoteApps(device: DeviceCardUi, pinOrPassword: String) =
        withBackendOrRetry { it.refreshRemoteApps(device, pinOrPassword) }

    override fun addCustomRemoteApp(endpointId: String, name: String, executablePath: String, args: List<String>) {
        val cleanName = name.trim()
        val cleanPath = executablePath.trim()
        if (cleanName.isEmpty() || cleanPath.isEmpty()) {
            postBanner("请填写完整的应用名称与可执行文件路径", isError = true)
            return
        }
        val epKey = endpointId.trim().lowercase()
        val newItem = RemoteAppItemUi(
            name = cleanName,
            executablePath = cleanPath,
            args = args.map(String::trim).filter(String::isNotEmpty),
            isCustom = true,
        )
        val deduped = listOf(newItem) + customAppsCache.value[epKey].orEmpty().filterNot { it.stableKey == newItem.stableKey }
        val updatedMap = localStore.saveCustomAppsForEndpoint(epKey, deduped)
        customAppsCache.value = updatedMap
        _state.update { cur ->
            cur.copy(
                deviceApps = mergeCustomAndBackendApps(cur.deviceApps, updatedMap),
                bannerMessage = "已添加快速启动应用「$cleanName」",
                bannerIsError = false,
            )
        }
    }

    override fun removeCustomRemoteApp(endpointId: String, executablePath: String) {
        val epKey = endpointId.trim().lowercase()
        val targetKey = executablePath.trim().lowercase()
        val nextList = customAppsCache.value[epKey].orEmpty().filterNot { it.stableKey == targetKey }
        val updatedMap = localStore.saveCustomAppsForEndpoint(epKey, nextList)
        customAppsCache.value = updatedMap
        _state.update { cur -> cur.copy(deviceApps = mergeCustomAndBackendApps(cur.deviceApps, updatedMap)) }
    }

    override fun runLocalLinkDiagnosis() = withBackendOrRetry { it.runLocalLinkDiagnosis() }

    override fun disconnectAllSessions(reason: String) {
        backendRef?.disconnectAllSessions(reason)
        RemoteSessionForegroundService.stop(appContext)
    }

    private fun syncMulticastAndLanState() {
        val shouldHold = assistTabVisible && _state.value.preferences.enableLanDiscovery
        val held = multicastLockGuard.updateDesiredState(shouldHold)
        backendRef?.setLanDiscoveryEnabled(held)
        _state.update { it.copy(lanDiscoveryActive = held) }
    }

    private fun postBanner(message: String, isError: Boolean) {
        _state.update { it.copy(bannerMessage = message, bannerIsError = isError) }
    }

    private fun unavailableBackendMessage(): String =
        lastInitFailure?.let { "远控内核初始化失败（${it.message ?: it.javaClass.simpleName}），正在重试初始化" }
            ?: "正在初始化远控内核，请稍候再试"

    private fun buildUnreadyDiagnosticLog(): String = buildString {
        appendLine("=== nnDesk Mobile Diagnostics (Core Unready) ===")
        appendLine("model=${Build.MANUFACTURER} ${Build.MODEL}, sdk=${Build.VERSION.SDK_INT}")
        lastInitFailure?.let { appendLine("initError=${it.stackTraceToString()}") }
    }

    private fun mergeCustomAndBackendApps(
        backendApps: Map<String, DeviceAppsSectionUi>,
        customAppsByEp: Map<String, List<RemoteAppItemUi>>,
    ): Map<String, DeviceAppsSectionUi> {
        val allKeys = (backendApps.keys.map(String::lowercase) + customAppsByEp.keys.map(String::lowercase)).toSet()
        if (allKeys.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, DeviceAppsSectionUi>(allKeys.size)
        for (epKey in allKeys) {
            val base = backendApps.entries.firstOrNull { it.key.equals(epKey, ignoreCase = true) }?.value
                ?: DeviceAppsSectionUi()
            out[epKey] = base.copy(customApps = customAppsByEp[epKey].orEmpty())
        }
        return out
    }

    companion object {
        private const val LOG_TAG = "NnDeskCore"
    }
}

/**
 * 为尚未完成内核初始化前被调用的独立控制器生成安全只读错误代理（绝不返回虚假设备或目录数据）。
 */
private inline fun <reified T : Any> unreadyControllerProxy(
    stateFlow: StateFlow<*>,
    noinline customHandler: ((methodName: String, args: Array<out Any?>?) -> Any?)? = null,
): T =
    Proxy.newProxyInstance(
        T::class.java.classLoader,
        arrayOf(T::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getState" -> stateFlow
            "equals" -> false
            "hashCode" -> System.identityHashCode(stateFlow)
            "toString" -> "UnreadyController(${T::class.java.simpleName})"
            else -> customHandler?.invoke(method.name, args) ?: when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                String::class.java -> ""
                else -> Unit
            }
        }
    } as T
