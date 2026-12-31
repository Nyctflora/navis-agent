package dev.navis.agent.realtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.navis.agent.MainActivity
import dev.navis.agent.runtime.NavisRuntime

/** 按当前授权启动对应类型的前台服务，并提供独立的结束入口。 */
class NavisLiveForegroundService : Service() {
    companion object {
        private const val CHANNEL_ID = "navis_live_session"
        private const val NOTIFICATION_ID = 4102
        const val ACTION_START_MIC = "dev.navis.agent.live.START_MIC"
        const val ACTION_START_PROJECTION = "dev.navis.agent.live.START_PROJECTION"
        const val ACTION_STOP_SERVICE = "dev.navis.agent.live.STOP"

        fun start(context: Context, microphone: Boolean, screen: Boolean) {
            val intent = Intent(context, NavisLiveForegroundService::class.java).apply {
                action = if (screen) ACTION_START_PROJECTION else ACTION_START_MIC
                putExtra("microphone", microphone)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, NavisLiveForegroundService::class.java))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                NavisRuntime.getOrInit(applicationContext).liveCoordinator.disconnect("用户从通知栏结束实时会话")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START_PROJECTION, ACTION_START_MIC -> {
                val screen = intent.action == ACTION_START_PROJECTION
                val mic = intent.getBooleanExtra("microphone", !screen)
                // 仅共享屏幕时无需麦克风权限，避免系统以启动条件不满足终止服务。
                val types = (if (mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or
                    (if (screen) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
                val text = when {
                    screen && mic -> "正在共享屏幕和麦克风"
                    screen -> "正在共享屏幕"
                    else -> "正在使用麦克风"
                }
                promoteForeground(text, types)
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun promoteForeground(contentText: String, serviceTypes: Int) {
        ensureChannel()
        val openIntent = PendingIntent.getActivity(
            this,
            300,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            301,
            Intent(this, NavisLiveForegroundService::class.java).setAction(ACTION_STOP_SERVICE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Navis 实时会话运行中")
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(0, "结束实时会话", stopIntent)
            .build()

        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceTypes)
        } catch (_: SecurityException) {
            NavisRuntime.getOrInit(applicationContext).liveCoordinator.disconnect("请检查录音和共享权限。")
            stopSelf()
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Navis 实时音视频会话",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "实时语音对话与屏幕共享期间保持前台运行并提供随时停止入口"
                }
            )
        }
    }
}
