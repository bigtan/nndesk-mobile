// @author kongweiguang
package com.nndesk.mobile.bridge

import android.content.Context
import android.os.Build
import android.view.WindowManager
import com.nndesk.mobile.bridge.RustCoreMappers.resolveAuthKind
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreMode
import com.nndesk.mobile.bridge.RustCoreMappers.toCorePower
import com.nndesk.mobile.core.MobileConnectRequest
import com.nndesk.mobile.core.MobileCoreRuntime
import com.nndesk.mobile.core.MobileCursorSnapshot
import com.nndesk.mobile.core.MobileQualityPreset
import com.nndesk.mobile.core.MobileSessionListener
import com.nndesk.mobile.core.MobileSessionSnapshot
import kotlin.math.roundToInt

/**
 * Rust 运行时系统屏幕刷新率查询与一次性电源指令执行辅助函数。
 */
internal object RustSystemHelpers {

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
     * 建立短生命周期控制连接并执行一次性电源指令（锁屏/重启/关机），透传完整直连地址、单设备中继提示与鉴权凭据。
     *
     * 约束：被控端 `control_router` 对 `PowerAction` 强制校验 `FullControl`，绝不可使用 `VIEW_ONLY` 握手。
     */
    suspend fun executeOneShotPower(
        runtime: MobileCoreRuntime,
        device: DeviceCardUi,
        command: RemotePowerCommand,
        pinOrPassword: String = "",
    ) {
        val req = buildOneShotPowerRequest(device = device, pinOrPassword = pinOrPassword)
        val oneShot = runtime.connectSession(req, NoOpSessionListener)
        try {
            oneShot.sendPowerAction(command.toCorePower())
        } finally {
            runCatching { oneShot.disconnect("power_command_done") }
            runCatching { oneShot.close() }
        }
    }

    /** 构造一次性电源指令连接请求（纯函数，保证强制 `FullControl` 且正确透传凭据与直连地址）。 */
    fun buildOneShotPowerRequest(
        device: DeviceCardUi,
        pinOrPassword: String = "",
    ): MobileConnectRequest {
        val cleanCred = pinOrPassword.trim()
        return MobileConnectRequest(
            ticketOrEndpoint = device.endpointId,
            deviceId = device.deviceId,
            directAddrs = device.lanAddresses,
            relayUrl = device.relayUrl?.trim()?.ifEmpty { null },
            authKind = resolveAuthKind(cleanCred),
            credential = cleanCred,
            initialInteractionMode = SessionInteractionMode.POINTER.toCoreMode(),
            qualityPreset = MobileQualityPreset.SMOOTH,
            targetFps = 30,
            audioEnabled = false,
            maxScreenFps = 60,
        )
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

/**
 * 将 UI 发起的建连参数与已匹配设备卡片组装为 Rust 内核 [MobileConnectRequest]。
 *
 * 设计原因：把全部候选直连地址（`directAddrs = matchedCard.lanAddresses`）与单设备中继提示（`relayUrl`）
 * 完整透传至内核，与 iOS `AppContainer.makeDeviceConnectRequest` 保持 1:1 对齐；拆为纯函数便于 JVM 单测直接覆盖。
 */
internal fun buildMobileConnectRequest(
    params: ConnectSessionParams,
    matchedCard: DeviceCardUi?,
    preferences: MobilePreferencesUi,
    maxScreenFps: Int,
): MobileConnectRequest {
    val initialMode = params.initialMode ?: preferences.defaultInteractionMode
    val safeMaxHz = maxScreenFps.coerceIn(30, 120)
    return MobileConnectRequest(
        ticketOrEndpoint = params.targetTicketOrEndpoint.trim(),
        deviceId = params.deviceId ?: matchedCard?.deviceId,
        directAddrs = matchedCard?.lanAddresses.orEmpty(),
        relayUrl = matchedCard?.relayUrl?.trim()?.ifEmpty { null },
        authKind = resolveAuthKind(params.pinOrPassword),
        credential = params.pinOrPassword.trim(),
        initialInteractionMode = initialMode.toCoreMode(),
        qualityPreset = MobileQualityPreset.AUTO,
        targetFps = 60.coerceAtMost(safeMaxHz),
        audioEnabled = preferences.defaultAudioEnabled,
        maxScreenFps = safeMaxHz,
    )
}
