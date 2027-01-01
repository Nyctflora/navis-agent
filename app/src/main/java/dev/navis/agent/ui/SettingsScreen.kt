package dev.navis.agent.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.navis.agent.BuildConfig
import dev.navis.agent.R
import dev.navis.agent.runtime.NavisRuntime
import dev.navis.agent.service.NavisAccessibilityService

@Composable
internal fun SettingsScreen(runtime: NavisRuntime, open: (Route) -> Unit) {
    val config by runtime.modelConfigRepo.config.collectAsStateWithLifecycle()
    val service by NavisAccessibilityService.isConnectedFlow.collectAsStateWithLifecycle()
    val updates by runtime.updates.state.collectAsStateWithLifecycle()
    val floating by runtime.floating.style.collectAsStateWithLifecycle()
    Page {
        Group {
            Line("规划大模型", R.drawable.ic_cloud, if (config.isPlannerConfigured) config.plannerModel else "未配置",
                { open(Route.Cloud) })
            Line("图像识别", R.drawable.ic_vision, if (config.isVisionConfigured && config.allowSendVision) "已开启" else "关闭",
                { open(Route.Vision) })
            Line("录音转文字", R.drawable.ic_mic, if (config.isTranscriptionConfigured) "已配置" else "未配置",
                { open(Route.Transcription) })
            Line("实时对话", R.drawable.ic_voice, if (config.isRealtimeConfigured) "已配置" else "未配置",
                { open(Route.Speech) })
        }
        Section("操作与权限")
        Group {
            Line("悬浮窗", R.drawable.ic_float, if (floating.enabled) "已开启" else "关闭", { open(Route.Floating) })
            Line("权限管理", R.drawable.ic_shield, if (service) "" else "待开启", { open(Route.Access) })
            Line("数据与请求", R.drawable.ic_tune, action = { open(Route.Privacy) })
        }
        Section("关于 Navis")
        Group {
            Line("版本更新", R.drawable.ic_update, updates.release?.let { "发现 ${it.version}" } ?: BuildConfig.VERSION_NAME,
                { open(Route.Updates) })
            Line("更新日志", R.drawable.ic_notes, action = { open(Route.History) })
            if (runtime.debugTools.isDebugToolsEnabled) {
                Line("开发工具", R.drawable.ic_tune, action = { open(Route.Debug) })
            }
        }
    }
}

@Composable
internal fun AccessScreen() {
    val context = LocalContext.current
    val connected by NavisAccessibilityService.isConnectedFlow.collectAsStateWithLifecycle()
    val manager = remember(context) { NotificationManagerCompat.from(context) }
    var notifications by remember { mutableStateOf(manager.areNotificationsEnabled()) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notifications = manager.areNotificationsEnabled()
    }
    LifecycleResumeEffect(manager) {
        notifications = manager.areNotificationsEnabled()
        onPauseOrDispose { }
    }
    Page {
        Group {
            Line("无障碍服务", R.drawable.ic_access, if (connected) "已连接" else "去开启", {
                context.open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            })
        }
        Note("在系统的无障碍设置中选择 Navis，允许读取界面并执行操作。")
        Section("任务控制")
        Group {
            Line("通知", R.drawable.ic_bell, if (notifications) "已允许" else "去开启", {
                if (!notifications && Build.VERSION.SDK_INT >= 33) request.launch(Manifest.permission.POST_NOTIFICATIONS)
                else context.open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            })
        }
        Note("通知栏可随时暂停或停止任务。")
    }
}
