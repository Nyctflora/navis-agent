package dev.navis.agent.service

import android.Manifest
import android.os.Build
import android.content.pm.PackageManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import dev.navis.agent.MainActivity
import dev.navis.agent.coordinator.TaskRunSnapshot
import dev.navis.agent.coordinator.TaskStatus
import dev.navis.agent.runtime.NavisRuntime

/** 通知栏提供独立的任务控制入口，不在锁屏通知中展示任务内容。 */
object AgentControlNotification {
    const val CHANNEL_ID = "navis_agent_control"
    const val NOTIFICATION_ID = 1001
    const val ACTION_EMERGENCY_STOP = "dev.navis.agent.action.EMERGENCY_STOP"
    const val ACTION_TOGGLE_PAUSE = "dev.navis.agent.action.TOGGLE_PAUSE"

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "智能体任务控制",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "提供独立于悬浮控制条的任务状态显示与紧急停止入口"
            }
            nm.createNotificationChannel(channel)
        }
    }

    fun update(context: Context, snapshot: TaskRunSnapshot) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(context)

        if (!snapshot.status.active) {
            nm.cancel(NOTIFICATION_ID)
            return
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return

        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, AgentControlReceiver::class.java).apply {
                action = ACTION_EMERGENCY_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = PendingIntent.getBroadcast(
            context,
            2,
            Intent(context, AgentControlReceiver::class.java).apply {
                action = ACTION_TOGGLE_PAUSE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val control = if (snapshot.status.needsInput) openAppIntent else pauseIntent

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Navis · "+ snapshot.status.label)
            .setContentText("已完成 " + snapshot.stepsExecuted + " 步")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(0, snapshot.status.controlLabel, control)
            .addAction(0, "紧急停止", stopIntent)
            .build()

        runCatching { nm.notify(NOTIFICATION_ID, notification) }
    }
}

/** 只处理本应用发出的暂停、继续和停止操作。 */
class AgentControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val runtime = NavisRuntime.getOrInit(context)
        when (intent?.action) {
            AgentControlNotification.ACTION_EMERGENCY_STOP -> {
                runtime.coordinator.stop("已通过通知栏独立停止入口终止任务")
            }
            AgentControlNotification.ACTION_TOGGLE_PAUSE -> {
                val status = runtime.coordinator.state.value.status
                if (status == TaskStatus.RUNNING) {
                    runtime.coordinator.pause("已通过通知栏暂停任务")
                } else if (status == TaskStatus.PAUSED || status == TaskStatus.WAITING_USER_TAKEOVER) {
                    runtime.coordinator.resume()
                }
            }
        }
    }
}

/** 快捷设置磁贴用于立即停止当前任务。 */
class NavisStopTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val runtime = NavisRuntime.getOrInit(applicationContext)
        runtime.coordinator.stop("已通过系统快捷开关停止任务")
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val status = NavisRuntime.getOrInit(applicationContext).coordinator.state.value.status
        val active = status == TaskStatus.RUNNING ||
            status == TaskStatus.PAUSED ||
            status == TaskStatus.WAITING_USER_TAKEOVER
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (active) "停止智能体" else "智能体待命"
        tile.icon = Icon.createWithResource(this, android.R.drawable.ic_media_pause)
        tile.updateTile()
    }
}
