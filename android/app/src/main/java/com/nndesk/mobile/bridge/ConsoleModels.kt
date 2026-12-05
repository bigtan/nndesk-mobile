// @author kongweiguang
package com.nndesk.mobile.bridge

import androidx.compose.runtime.Immutable
import com.nndesk.mobile.theme.NnDeskThemeMode

/**
 * 设备来源分类（本地设备簿、自建服账号同步、局域网 mDNS 发现、远程协助历史）。
 */
enum class DiscoverySourceUi {
    SAVED,
    ACCOUNT_SYNC,
    LAN_MDNS,
    QUICK_ASSIST,
}

/**
 * 主控台「设备」与「远程协助」局域网列表使用的设备卡片视图模型。
 */
@Immutable
data class DeviceCardUi(
    val deviceId: String,
    val endpointId: String,
    val name: String,
    val os: DeviceOsKind = DeviceOsKind.WINDOWS,
    val reachability: DeviceReachability = DeviceReachability.OFFLINE,
    val favorite: Boolean = false,
    val discoverySource: DiscoverySourceUi = DiscoverySourceUi.SAVED,
    val lanAddress: String? = null,
    val macAddress: String? = null,
    val broadcastAddr: String? = null,
    val wolPort: Int = 9,
    val lastSeenEpochSecs: Long? = null,
    val activeSessionOpen: Boolean = false,
) {
    /**
     * 生成紧凑节点公钥短标签，避免长字符串挤压移动端布局。
     */
    fun shortEndpointLabel(): String = shortenEndpointId(endpointId)

    /**
     * 判断当前设备是否已配置可用的局域网唤醒 MAC 地址。
     */
    val canWakeOnLan: Boolean
        get() = !macAddress.isNullOrBlank()
}

/**
 * 远程协助页「最近连接」快捷胶囊模型。
 */
@Immutable
data class RecentPeerUi(
    val endpointId: String,
    val displayName: String,
    val ticketOrId: String,
    val os: DeviceOsKind = DeviceOsKind.UNKNOWN,
    val favorite: Boolean = false,
    val lastConnectedEpochSecs: Long = 0L,
)

/**
 * 协助口令/剪贴板文本智能拆填结果。
 */
@Immutable
data class ParsedAssistInputUi(
    val targetTicketOrEndpoint: String = "",
    val endpointId: String? = null,
    val pin: String = "",
    val deviceHint: String? = null,
    val osHint: DeviceOsKind = DeviceOsKind.UNKNOWN,
    val validTarget: Boolean = false,
)

/**
 * Iroh 中继访问策略模型。
 */
enum class RelayStrategyUi {
    DEFAULT_N0,
    CUSTOM_RELAY,
    LAN_ONLY,
}

/**
 * 自建 `nndesk-server` 账号登录、连通探测与设备同步状态。
 */
@Immutable
data class AccountStateUi(
    val loggedIn: Boolean = false,
    val serverUrl: String = "",
    val username: String = "",
    val syncedDeviceCount: Int = 0,
    val lastSyncEpochSecs: Long? = null,
    val probing: Boolean = false,
    val probeLatencyMs: Int? = null,
    val probeRelayReady: Boolean? = null,
    val probeMessage: String? = null,
    val authenticating: Boolean = false,
    val syncing: Boolean = false,
    val errorMessage: String? = null,
)

/**
 * 移动端实时持久化偏好设置模型（零假开关，每项均绑定真实行为）。
 */
@Immutable
data class MobilePreferencesUi(
    val revision: Long = 0L,
    val themeMode: NnDeskThemeMode = NnDeskThemeMode.SYSTEM,
    val reduceMotion: Boolean = false,
    val defaultInteractionMode: SessionInteractionMode = SessionInteractionMode.POINTER,
    val defaultLandscape: Boolean = true,
    val defaultAudioEnabled: Boolean = true,
    val autoReadClipboardTicket: Boolean = true,
    val enableLanDiscovery: Boolean = true,
    val relayStrategy: RelayStrategyUi = RelayStrategyUi.DEFAULT_N0,
    val customRelayUrl: String = "",
    val serverUrl: String = "",
)

/**
 * 三栏主控台完整响应式视图状态。
 */
@Immutable
data class ConsoleUiState(
    val localEndpointId: String = "",
    val devices: List<DeviceCardUi> = emptyList(),
    val lanPeers: List<DeviceCardUi> = emptyList(),
    val recentPeers: List<RecentPeerUi> = emptyList(),
    val expandedDeviceId: String? = null,
    val activeSessionPeerName: String? = null,
    val activeSessionEndpointId: String? = null,
    val refreshingDevices: Boolean = false,
    val lanDiscoveryActive: Boolean = false,
    val account: AccountStateUi = AccountStateUi(),
    val preferences: MobilePreferencesUi = MobilePreferencesUi(),
    val deviceApps: Map<String, DeviceAppsSectionUi> = emptyMap(),
    val bannerMessage: String? = null,
    val bannerIsError: Boolean = false,
)

/**
 * 按 Unicode 安全字符边界生成前 6 位 + `…` + 后 4 位紧凑节点标识。
 */
fun shortenEndpointId(raw: String): String {
    val trimmed = raw.trim()
    val codePoints = trimmed.codePoints().toArray()
    if (codePoints.size <= 12) return trimmed
    val head = String(codePoints, 0, 6)
    val tail = String(codePoints, codePoints.size - 4, 4)
    return "$head…$tail"
}
