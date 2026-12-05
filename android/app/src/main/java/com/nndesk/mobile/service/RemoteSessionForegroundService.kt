// @author kongweiguang
package com.nndesk.mobile.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.nndesk.mobile.MainActivity
import com.nndesk.mobile.NnDeskApplication
import com.nndesk.mobile.R

/**
 * 远程桌面活跃会话轻量前台保活服务（适配 Android 14/15 `foregroundServiceType` 强校验）。
 *
 * 核心职责：
 * 1. 在远控活跃期维持 QUIC 连接与低延迟音频不被系统后台冻结；
 * 2. 常驻通知提供「返回远控」与「立即断开」两个一键动作；
 * 3. 在 `onTaskRemoved`（用户从最近任务划掉 App）时立即通知 Rust 断开会话，确保释放被控端修饰键与自适应虚拟屏。
 */
class RemoteSessionForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_DISCONNECT_NOW -> {
                NnDeskApplication.from(this)
                    .consoleBridge
                    .disconnectAllSessions("user_notification_disconnect")
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                val peerName = intent?.getStringExtra(EXTRA_PEER_NAME)?.ifBlank { null } ?: "远端电脑"
                val micActive = intent?.getBooleanExtra(EXTRA_MIC_ACTIVE, false) == true
                ensureNotificationChannel()
                val notification = buildSessionNotification(peerName)
                startForegroundCompat(notification, micActive)
                return START_NOT_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户从系统多任务卡片划掉进程时，同步触发底层断开以防被控端卡键或残留虚拟屏
        runCatching {
            NnDeskApplication.from(this)
                .consoleBridge
                .disconnectAllSessions("android_task_removed")
        }
        stopForegroundCompat()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    private fun startForegroundCompat(notification: Notification, micActive: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (
                micActive &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIFICATION_ID, notification, serviceType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_session_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_session_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildSessionNotification(peerName: String): Notification {
        val returnIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_RETURN_TO_SESSION, true)
        }
        val returnPending = PendingIntent.getActivity(
            this,
            1001,
            returnIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val disconnectIntent = Intent(this, RemoteSessionForegroundService::class.java).apply {
            action = ACTION_DISCONNECT_NOW
        }
        val disconnectPending = PendingIntent.getService(
            this,
            1002,
            disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_remote)
            .setContentTitle("正在远控 $peerName")
            .setContentText("端到端加密低延迟连接保持中")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(returnPending)
            .addAction(0, getString(R.string.notif_action_return), returnPending)
            .addAction(0, getString(R.string.notif_action_disconnect), disconnectPending)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "nndesk_remote_session"
        private const val NOTIFICATION_ID = 4201

        const val ACTION_START_OR_UPDATE = "com.nndesk.mobile.action.START_OR_UPDATE_SESSION"
        const val ACTION_STOP_SERVICE = "com.nndesk.mobile.action.STOP_SESSION_SERVICE"
        const val ACTION_DISCONNECT_NOW = "com.nndesk.mobile.action.DISCONNECT_SESSION_NOW"

        private const val EXTRA_PEER_NAME = "extra_peer_name"
        private const val EXTRA_MIC_ACTIVE = "extra_mic_active"

        /**
         * 启动或更新远控前台通知状态。
         */
        fun startOrUpdate(context: Context, peerName: String, micActive: Boolean = false) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, RemoteSessionForegroundService::class.java).apply {
                action = ACTION_START_OR_UPDATE
                putExtra(EXTRA_PEER_NAME, peerName)
                putExtra(EXTRA_MIC_ACTIVE, micActive)
            }
            runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }
        }

        /**
         * 远控结束时立即停止并移除通知栏常驻卡片。
         */
        fun stop(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                appCtx.stopService(Intent(appCtx, RemoteSessionForegroundService::class.java))
            }
        }
    }
}
