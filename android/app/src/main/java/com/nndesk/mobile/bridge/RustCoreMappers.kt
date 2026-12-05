// @author kongweiguang
package com.nndesk.mobile.bridge

import android.content.Context
import android.os.Build
import android.view.WindowManager
import com.nndesk.mobile.core.MobileAccountSnapshot
import com.nndesk.mobile.core.MobileAuthKind
import com.nndesk.mobile.core.MobileColorKind
import com.nndesk.mobile.core.MobileConnectRequest
import com.nndesk.mobile.core.MobileCoreRuntime
import com.nndesk.mobile.core.MobileCursorSnapshot
import com.nndesk.mobile.core.MobileDeviceItem
import com.nndesk.mobile.core.MobileDeviceOs
import com.nndesk.mobile.core.MobileDeviceStatus
import com.nndesk.mobile.core.MobileDiscoverySource
import com.nndesk.mobile.core.MobileDisplayItem
import com.nndesk.mobile.core.MobileException
import com.nndesk.mobile.core.MobileFsEntry
import com.nndesk.mobile.core.MobileFsEntryKind
import com.nndesk.mobile.core.MobileInteractionMode
import com.nndesk.mobile.core.MobileMouseButton
import com.nndesk.mobile.core.MobileParsedAssistInput
import com.nndesk.mobile.core.MobilePowerAction
import com.nndesk.mobile.core.MobileQualityPreset
import com.nndesk.mobile.core.MobileRecentPeer
import com.nndesk.mobile.core.MobileRelayMode
import com.nndesk.mobile.core.MobileSessionListener
import com.nndesk.mobile.core.MobileSessionPhase
import com.nndesk.mobile.core.MobileSessionSnapshot
import com.nndesk.mobile.core.MobileSettings
import com.nndesk.mobile.core.MobileTerminalCell
import com.nndesk.mobile.core.MobileTerminalGridSnapshot
import com.nndesk.mobile.core.MobileTerminalSessionInfo
import com.nndesk.mobile.core.MobileThemeMode
import com.nndesk.mobile.core.MobileTransferDirection
import com.nndesk.mobile.core.MobileTransferItem
import com.nndesk.mobile.core.MobileTransferState
import com.nndesk.mobile.core.MobileTransportPath
import com.nndesk.mobile.theme.NnDeskThemeMode
import kotlin.math.roundToInt

/**
 * Rust UniFFI `com.nndesk.mobile.core` 与 Android UI `bridge` 模型之间的纯函数映射器。
 */
internal object RustCoreMappers {

    /**
     * 提取 `MobileException` 内部干净的可读中文错误原因，避免展示 UniFFI 默认 `reason=...` 前缀。
     */
    fun readableError(err: Throwable): String =
        when (err) {
            is MobileException.InvalidArgument -> err.reason
            is MobileException.AuthFailed -> err.reason
            is MobileException.PermissionDenied -> err.reason
            is MobileException.NotFound -> err.reason
            is MobileException.Conflict -> err.reason
            is MobileException.Network -> err.reason
            is MobileException.Protocol -> err.reason
            is MobileException.Storage -> err.reason
            is MobileException.Media -> err.reason
            is MobileException.Timeout -> err.reason
            is MobileException.Cancelled -> err.reason
            is MobileException.Unsupported -> err.reason
            is MobileException.Internal -> err.reason
            else -> err.message?.ifBlank { null } ?: "操作发生未知异常"
        }

    /**
     * 根据用户输入凭据推导握手鉴权类型：空凭据走同账号/已配对公钥免密，6 位纯数字走临时 PIN，其余走无人值守密码。
     */
    fun resolveAuthKind(credential: String): MobileAuthKind {
        val trimmed = credential.trim()
        return when {
            trimmed.isEmpty() -> MobileAuthKind.TRUSTED_PEER
            trimmed.length == 6 && trimmed.all(Char::isDigit) -> MobileAuthKind.TEMPORARY_PIN
            else -> MobileAuthKind.UNATTENDED_PASSWORD
        }
    }

    fun MobileDeviceOs.toUiOs(): DeviceOsKind =
        when (this) {
            MobileDeviceOs.WINDOWS -> DeviceOsKind.WINDOWS
            MobileDeviceOs.MAC_OS -> DeviceOsKind.MACOS
            MobileDeviceOs.LINUX -> DeviceOsKind.LINUX
            MobileDeviceOs.UNKNOWN -> DeviceOsKind.UNKNOWN
        }

    fun DeviceOsKind.toCoreOs(): MobileDeviceOs =
        when (this) {
            DeviceOsKind.WINDOWS -> MobileDeviceOs.WINDOWS
            DeviceOsKind.MACOS -> MobileDeviceOs.MAC_OS
            DeviceOsKind.LINUX -> MobileDeviceOs.LINUX
            DeviceOsKind.UNKNOWN -> MobileDeviceOs.UNKNOWN
        }

    fun MobileDeviceItem.toUiCard(activeEndpointId: String?): DeviceCardUi =
        DeviceCardUi(
            deviceId = deviceId,
            endpointId = endpointId,
            name = name,
            os = os.toUiOs(),
            reachability = when (status) {
                MobileDeviceStatus.ONLINE -> DeviceReachability.ONLINE
                MobileDeviceStatus.OFFLINE -> DeviceReachability.OFFLINE
                MobileDeviceStatus.BUSY -> DeviceReachability.BUSY
            },
            favorite = favorite,
            discoverySource = when (discoverySource) {
                MobileDiscoverySource.SAVED ->
                    if (sameAccountTrusted) DiscoverySourceUi.ACCOUNT_SYNC else DiscoverySourceUi.SAVED
                MobileDiscoverySource.LAN_MDNS -> DiscoverySourceUi.LAN_MDNS
                MobileDiscoverySource.QUICK_ASSIST -> DiscoverySourceUi.QUICK_ASSIST
            },
            lanAddress = lanAddresses.firstOrNull(),
            macAddress = wolMac,
            broadcastAddr = wolBroadcast,
            wolPort = wolPort ?: 9,
            lastSeenEpochSecs = lastSeenUnixSecs,
            activeSessionOpen = activeEndpointId != null && activeEndpointId.equals(endpointId, ignoreCase = true),
        )

    fun MobileRecentPeer.toUiRecent(): RecentPeerUi =
        RecentPeerUi(
            endpointId = endpointId,
            displayName = displayName,
            ticketOrId = ticketOrId,
            os = os.toUiOs(),
            favorite = starred,
            lastConnectedEpochSecs = lastConnectedUnixSecs,
        )

    fun MobileParsedAssistInput.toUiParsed(): ParsedAssistInputUi =
        ParsedAssistInputUi(
            targetTicketOrEndpoint = normalizedTicket ?: endpointId.orEmpty(),
            endpointId = endpointId,
            pin = extractedPin.orEmpty(),
            deviceHint = deviceName,
            osHint = os.toUiOs(),
            validTarget = valid,
        )

    fun MobileAccountSnapshot.toUiAccount(prev: AccountStateUi): AccountStateUi =
        prev.copy(
            loggedIn = signedIn,
            serverUrl = serverUrl.ifBlank { prev.serverUrl },
            username = username.orEmpty(),
            syncedDeviceCount = syncedHostCount,
            lastSyncEpochSecs = lastSyncedUnixSecs,
            authenticating = false,
            syncing = false,
            errorMessage = null,
        )

    fun SessionInteractionMode.toCoreMode(): MobileInteractionMode =
        when (this) {
            SessionInteractionMode.POINTER -> MobileInteractionMode.MOUSE_POINTER
            SessionInteractionMode.TOUCH -> MobileInteractionMode.DIRECT_TOUCH
            SessionInteractionMode.VIEW_ONLY -> MobileInteractionMode.VIEW_ONLY
        }

    fun MobileInteractionMode.toUiMode(): SessionInteractionMode =
        when (this) {
            MobileInteractionMode.MOUSE_POINTER -> SessionInteractionMode.POINTER
            MobileInteractionMode.DIRECT_TOUCH -> SessionInteractionMode.TOUCH
            MobileInteractionMode.VIEW_ONLY -> SessionInteractionMode.VIEW_ONLY
        }

    fun StreamQualityTier.toCorePreset(): MobileQualityPreset =
        when (this) {
            StreamQualityTier.AUTO -> MobileQualityPreset.AUTO
            StreamQualityTier.ULTRA -> MobileQualityPreset.ULTRA
            StreamQualityTier.HD -> MobileQualityPreset.HIGH
            StreamQualityTier.SMOOTH -> MobileQualityPreset.SMOOTH
        }

    fun MobileQualityPreset.toUiTier(): StreamQualityTier =
        when (this) {
            MobileQualityPreset.AUTO -> StreamQualityTier.AUTO
            MobileQualityPreset.ULTRA -> StreamQualityTier.ULTRA
            MobileQualityPreset.HIGH -> StreamQualityTier.HD
            MobileQualityPreset.SMOOTH -> StreamQualityTier.SMOOTH
        }

    fun RemoteMouseButton.toCoreButton(): MobileMouseButton =
        when (this) {
            RemoteMouseButton.LEFT -> MobileMouseButton.LEFT
            RemoteMouseButton.RIGHT -> MobileMouseButton.RIGHT
            RemoteMouseButton.MIDDLE -> MobileMouseButton.MIDDLE
            RemoteMouseButton.BACK -> MobileMouseButton.BACK
            RemoteMouseButton.FORWARD -> MobileMouseButton.FORWARD
        }

    fun RemotePowerCommand.toCorePower(): MobilePowerAction =
        when (this) {
            RemotePowerCommand.LOCK_SCREEN -> MobilePowerAction.LOCK_SCREEN
            RemotePowerCommand.SIGN_OUT -> MobilePowerAction.SIGN_OUT
            RemotePowerCommand.RESTART -> MobilePowerAction.RESTART
            RemotePowerCommand.SHUTDOWN -> MobilePowerAction.SHUTDOWN
            RemotePowerCommand.SEND_CTRL_ALT_DEL -> MobilePowerAction.SEND_CTRL_ALT_DEL
        }

    fun MobilePreferencesUi.toCoreSettings(deviceName: String): MobileSettings =
        MobileSettings(
            deviceName = deviceName,
            themeMode = when (themeMode) {
                NnDeskThemeMode.LIGHT -> MobileThemeMode.LIGHT
                NnDeskThemeMode.DARK -> MobileThemeMode.DARK
                NnDeskThemeMode.SYSTEM -> MobileThemeMode.SYSTEM
            },
            defaultInteractionMode = defaultInteractionMode.toCoreMode(),
            defaultQualityPreset = MobileQualityPreset.AUTO,
            defaultTargetFps = 60,
            defaultLandscape = defaultLandscape,
            audioEnabled = defaultAudioEnabled,
            clipboardSyncEnabled = true,
            autoReadClipboardAssist = autoReadClipboardTicket,
            relayMode = when (relayStrategy) {
                RelayStrategyUi.DEFAULT_N0 -> MobileRelayMode.DEFAULT_PUBLIC
                RelayStrategyUi.CUSTOM_RELAY -> MobileRelayMode.CUSTOM_SERVER
                RelayStrategyUi.LAN_ONLY -> MobileRelayMode.DIRECT_ONLY
            },
            customRelayUrls = customRelayUrl.trim().takeIf { it.isNotEmpty() }?.let(::listOf).orEmpty(),
        )

    fun MobileSessionSnapshot.mergeIntoUiState(
        prev: RemoteSessionUiState,
    ): RemoteSessionUiState {
        val uiDisplays = displays.map { it.toUiDisplay() }.ifEmpty { prev.displays }
        return prev.copy(
            sessionId = sessionId,
            endpointId = targetEndpoint,
            peerName = remoteHostName.ifBlank { prev.peerName },
            peerOs = remoteOs.toUiOs(),
            phase = when (phase) {
                MobileSessionPhase.IDLE -> SessionLifecyclePhase.IDLE
                MobileSessionPhase.CONNECTING -> SessionLifecyclePhase.CONNECTING_TRANSPORT
                MobileSessionPhase.AUTHENTICATING -> SessionLifecyclePhase.AUTHENTICATING
                MobileSessionPhase.NEGOTIATING -> SessionLifecyclePhase.NEGOTIATING_STREAM
                MobileSessionPhase.STREAMING -> SessionLifecyclePhase.STREAMING
                MobileSessionPhase.RECONNECTING -> SessionLifecyclePhase.RECONNECTING
                MobileSessionPhase.DISCONNECTING -> SessionLifecyclePhase.DISCONNECTING
                MobileSessionPhase.CLOSED -> SessionLifecyclePhase.CLOSED
                MobileSessionPhase.FAILED -> SessionLifecyclePhase.FAILED
            },
            reconnectAttempt = reconnectAttempt,
            interactionMode = interactionMode.toUiMode(),
            qualityTier = qualityPreset.toUiTier(),
            targetFps = targetFps,
            forceRelay = forceRelay,
            displays = uiDisplays,
            activeDisplayId = activeDisplayId,
            phoneAspectVirtualDisplayEnabled = adaptiveDisplayEnabled,
            videoWidth = videoWidth.coerceAtLeast(1),
            videoHeight = videoHeight.coerceAtLeast(1),
            localAudioMuted = localAudioMuted,
            micPassthroughEnabled = micPassthroughEnabled,
            hostAudioMuted = hostAudioMuted,
            privacyScreenEnabled = privacyCurtainEnabled,
            lockOnDisconnectEnabled = autoLockOnDisconnect,
            telemetry = SessionTelemetryUi(
                path = when (telemetry.pathKind) {
                    MobileTransportPath.CONNECTING -> TransportPathUi.CONNECTING
                    MobileTransportPath.DIRECT_LAN -> TransportPathUi.DIRECT_LAN
                    MobileTransportPath.DIRECT_WAN -> TransportPathUi.DIRECT_WAN
                    MobileTransportPath.RELAY -> TransportPathUi.RELAY
                },
                rttMs = telemetry.rttMs,
                fps = telemetry.fps,
                bitrateKbps = telemetry.bitrateKbps,
                frameDelayMs = telemetry.frameDelayMs,
                packetLossPct = telemetry.packetLossPct,
                width = videoWidth.coerceAtLeast(1),
                height = videoHeight.coerceAtLeast(1),
                codecLabel = telemetry.codecName,
                hwAccelerated = telemetry.hwAccelerated,
            ),
            capabilities = HostCapabilityUi(
                supportsVirtualDisplay = capabilities.supportsVirtualDisplay,
                supportsPrivacyScreen = capabilities.supportsPrivacyScreen,
                supportsHostMute = capabilities.supportsHostMute,
                supportsCtrlAltDel = capabilities.supportsCtrlAltDel,
                supportsMicPassthrough = capabilities.supportsMicPassthrough,
                supportsDpiScale = capabilities.supportsDisplayScaleSwitch,
                supportsRemoteTerminal = capabilities.supportsRemoteTerminal,
                missingPermissions = capabilities.missingPermissions,
            ),
            bannerMessage = adjustmentReasons.firstOrNull() ?: prev.bannerMessage,
            errorMessage = lastError ?: prev.errorMessage,
        )
    }

    private fun MobileDisplayItem.toUiDisplay(): RemoteDisplayInfo =
        RemoteDisplayInfo(
            id = id,
            name = name,
            modelName = modelName,
            width = width,
            height = height,
            refreshHz = refreshHz,
            isPrimary = isPrimary,
            isVirtual = isVirtual,
            dpiScalePercent = dpiScalePercent,
        )

    fun MobileCursorSnapshot.mergeIntoCursor(prev: RemoteCursorState): RemoteCursorState =
        prev.copy(
            shapeId = shapeId,
            visible = visible,
            width = width,
            height = height,
            hotspotX = hotspotX,
            hotspotY = hotspotY,
            rgbaBytes = rgbaPixels,
        )

    fun MobileTerminalSessionInfo.toUiTab(): TerminalSessionTabUi =
        TerminalSessionTabUi(
            sessionId = sessionId,
            name = name,
            shell = shell,
            rows = rows,
            cols = cols,
            alive = alive,
        )

    fun MobileTerminalGridSnapshot.toUiGrid(): TerminalGridUiSnapshot {
        val safeRows = rows.coerceAtLeast(1)
        val safeCols = cols.coerceAtLeast(1)
        val lines = List(safeRows) { r ->
            val offset = r * safeCols
            List(safeCols) { c ->
                cells.getOrNull(offset + c)?.toUiCell() ?: TerminalCellUi()
            }
        }
        return TerminalGridUiSnapshot(
            sessionId = sessionId,
            rows = safeRows,
            cols = safeCols,
            visibleLines = lines,
            cursor = TerminalCursorUi(row = cursorRow, col = cursorCol, visible = cursorVisible),
            scrollOffset = scrollOffset,
            scrollbackLen = scrollbackLen,
        )
    }

    private fun MobileTerminalCell.toUiCell(): TerminalCellUi {
        val ch = text.firstOrNull() ?: ' '
        val fgSpec = when (fgKind) {
            MobileColorKind.DEFAULT -> TerminalColorSpec.Default
            MobileColorKind.ANSI16 -> TerminalColorSpec.Ansi(fgAnsiIndex)
            MobileColorKind.RGB -> TerminalColorSpec.Rgb(fgR, fgG, fgB)
        }
        val bgSpec = when (bgKind) {
            MobileColorKind.DEFAULT -> TerminalColorSpec.Default
            MobileColorKind.ANSI16 -> TerminalColorSpec.Ansi(bgAnsiIndex)
            MobileColorKind.RGB -> TerminalColorSpec.Rgb(bgR, bgG, bgB)
        }
        return TerminalCellUi(
            ch = ch,
            fg = fgSpec,
            bg = bgSpec,
            bold = (flagsBitmask and (1 shl 0)) != 0,
            dim = (flagsBitmask and (1 shl 1)) != 0,
            italic = (flagsBitmask and (1 shl 2)) != 0,
            underline = (flagsBitmask and (1 shl 3)) != 0,
            inverse = (flagsBitmask and (1 shl 4)) != 0,
            strikethrough = (flagsBitmask and (1 shl 5)) != 0,
            wide = (flagsBitmask and (1 shl 6)) != 0,
            wideSpacer = (flagsBitmask and (1 shl 7)) != 0,
        )
    }

    fun MobileFsEntry.toUiEntry(): RemoteFsEntryUi =
        RemoteFsEntryUi(
            name = name,
            path = path,
            kind = when (kind) {
                MobileFsEntryKind.DRIVE -> RemoteEntryKind.DRIVE
                MobileFsEntryKind.DIRECTORY -> RemoteEntryKind.DIRECTORY
                MobileFsEntryKind.FILE -> RemoteEntryKind.FILE
            },
            sizeBytes = sizeBytes,
            modifiedUnixSecs = modifiedUnixSecs,
        )

    fun MobileTransferItem.toUiTransfer(): TransferItemUi =
        TransferItemUi(
            transferId = transferId,
            direction = when (direction) {
                MobileTransferDirection.UPLOAD -> TransferDirectionUi.UPLOAD
                MobileTransferDirection.DOWNLOAD -> TransferDirectionUi.DOWNLOAD
            },
            fileName = fileName,
            localPathOrUri = localPath,
            remotePath = remotePath,
            totalBytes = totalBytes,
            transferredBytes = transferredBytes,
            bytesPerSec = bytesPerSec,
            state = when (state) {
                MobileTransferState.QUEUED -> TransferPhaseUi.QUEUED
                MobileTransferState.IN_PROGRESS -> TransferPhaseUi.IN_PROGRESS
                MobileTransferState.PAUSED -> TransferPhaseUi.PAUSED
                MobileTransferState.VERIFYING -> TransferPhaseUi.VERIFYING
                MobileTransferState.COMPLETED -> TransferPhaseUi.COMPLETED
                MobileTransferState.CANCELLED -> TransferPhaseUi.CANCELLED
                MobileTransferState.FAILED -> TransferPhaseUi.FAILED
            },
            blake3Hex = blake3Hex,
            blake3Verified = blake3Verified,
            errorMessage = errorMessage,
        )

    /**
     * 读取手机物理屏幕支持的最高刷新率并夹紧至 `30..120Hz` 安全档位。
     */
    @Suppress("DEPRECATION")
    fun queryScreenMaxRefreshRate(context: Context): Int =
        runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.display ?: wm?.defaultDisplay
            } else {
                wm?.defaultDisplay
            }
            val hz = display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: display?.refreshRate ?: 60f
            hz.roundToInt().coerceIn(30, 120)
        }.getOrDefault(60)

    /**
     * 建立短生命周期控制连接并执行一次性电源指令（锁屏/重启/关机）。
     */
    suspend fun executeOneShotPower(
        runtime: MobileCoreRuntime,
        device: DeviceCardUi,
        command: RemotePowerCommand,
    ) {
        val req = MobileConnectRequest(
            ticketOrEndpoint = device.endpointId,
            deviceId = device.deviceId,
            directAddrs = listOfNotNull(device.lanAddress),
            relayUrl = null,
            authKind = resolveAuthKind(""),
            credential = "",
            initialInteractionMode = SessionInteractionMode.VIEW_ONLY.toCoreMode(),
            qualityPreset = MobileQualityPreset.SMOOTH,
            targetFps = 30,
            audioEnabled = false,
            maxScreenFps = 60,
        )
        val oneShot = runtime.connectSession(req, NoOpSessionListener)
        try {
            oneShot.sendPowerAction(command.toCorePower())
        } finally {
            runCatching { oneShot.disconnect("power_command_done") }
            runCatching { oneShot.close() }
        }
    }

    private object NoOpSessionListener : MobileSessionListener {
        override fun onSessionSnapshotChanged(snapshot: MobileSessionSnapshot) = Unit
        override fun onVideoSizeChanged(displayId: Int, width: Int, height: Int) = Unit
        override fun onCursorUpdated(cursor: MobileCursorSnapshot) = Unit
        override fun onRemoteClipboardText(text: String) = Unit
        override fun onSystemControlAck(action: String, accepted: Boolean, detail: String?) = Unit
        override fun onSessionError(message: String) = Unit
    }
}
