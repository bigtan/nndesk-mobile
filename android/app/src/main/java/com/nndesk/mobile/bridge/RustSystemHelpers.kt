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
