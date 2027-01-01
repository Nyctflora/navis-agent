package dev.navis.agent.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.navis.agent.R
import dev.navis.agent.realtime.LiveConnectionState
import dev.navis.agent.realtime.LiveSessionParams
import dev.navis.agent.runtime.NavisRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LiveSessionScreen(runtime: NavisRuntime, open: (Route) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val live = runtime.liveCoordinator
    val session by live.state.collectAsStateWithLifecycle()
    val task by runtime.coordinator.state.collectAsStateWithLifecycle()
    val config by runtime.modelConfigRepo.config.collectAsStateWithLifecycle()
    val apps by runtime.directory.state.collectAsStateWithLifecycle()
    val connected = session.connectionState == LiveConnectionState.CONNECTED
    val connecting = session.connectionState in setOf(LiveConnectionState.CONNECTING, LiveConnectionState.RECONNECTING)
    var input by rememberSaveable { mutableStateOf("") }
    var revising by rememberSaveable { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    fun connect(mic: Boolean) {
        if (loading) return
        loading = true
        scope.launch {
            try {
                val key = withContext(Dispatchers.IO) { runtime.modelConfigRepo.getRealtimeApiKey().orEmpty() }
                live.connect(LiveSessionParams(
                    wsUrl = config.realtimeWsUrl, apiKey = key, voiceId = config.realtimeVoiceId.ifBlank { null },
                    allowMic = mic && config.allowRealtimeMic, allowScreen = config.allowRealtimeScreen,
                    allowedPackages = apps.selected, forbidSubmit = true
                ))
            } finally {
                loading = false
            }
        }
    }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { connect(it) }
    val projection = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (connected && result.resultCode == Activity.RESULT_OK) {
            result.data?.let { live.startScreenSharing(result.resultCode, it) }
        }
    }
    Page {
        Column(Modifier.fillMaxWidth().padding(vertical = if (connected) 18.dp else 56.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val active = connecting || session.assistantSpeaking || session.userSpeaking
            Box(Modifier.size(if (connected) 70.dp else 108.dp)
                .background(if (active) colors.primaryContainer else colors.secondaryContainer, CircleShape),
                contentAlignment = Alignment.Center) {
                Glyph(R.drawable.ic_voice, tint = if (active) colors.onPrimaryContainer else colors.onSecondaryContainer,
                    size = if (connected) 40 else 60)
            }
            Text(when {
                connecting -> "正在连接…"
                !connected -> "语音与文字"
                session.assistantSpeaking -> "正在回答"
                session.userSpeaking -> "正在听"
                session.micMuted -> "已静音"
                else -> "已连接"
            }, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        }
        if (!connected && !connecting) {
            if (!config.isRealtimeConfigured) {
                PrimaryAction("设置对话服务", icon = R.drawable.ic_arrow) { open(Route.Speech) }
            } else {
                Group {
                    Line("允许操作的应用", R.drawable.ic_apps, apps.description, { open(Route.Scope) })
                    Line("对话设置", R.drawable.ic_tune, action = { open(Route.Speech) })
                }
                Spacer(Modifier.height(24.dp))
                PrimaryAction("开始对话", apps.loaded && !loading, R.drawable.ic_mic) {
                    if (config.allowRealtimeMic && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                        PackageManager.PERMISSION_GRANTED) microphone.launch(Manifest.permission.RECORD_AUDIO)
                    else connect(config.allowRealtimeMic)
                }
            }
        }
        if (connected) {
            Group {
                if (session.micEnabled) Toggle("麦克风", R.drawable.ic_mic, !session.micMuted) { live.setMuted(!it) }
                if (config.allowRealtimeScreen || session.screenSharing) {
                    Toggle("共享屏幕", R.drawable.ic_screen, session.screenSharing) {
                        if (it) context.getSystemService(MediaProjectionManager::class.java)?.let { manager ->
                            projection.launch(manager.createScreenCaptureIntent())
                        } else live.stopScreenSharing()
                    }
                }
                if (session.assistantSpeaking) {
                    Line("打断回答", R.drawable.ic_voice, action = { live.interruptAssistantSpeech() })
                }
            }
            if (task.status.active) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ live.freezeActivePhoneTask() }) { Text("暂停任务") }
                    TextButton({ revising = !revising }) { Text(if (revising) "取消修改" else "修改任务") }
                    TextButton({ open(Route.Tasks) }) { Text("查看任务") }
                }
            } else LaunchedEffect(Unit) { revising = false }
        }
        if (connecting || connected) {
            TextButton({ live.disconnect() }, Modifier.fillMaxWidth()) {
                Text(if (connecting) "取消连接" else "结束对话", color = colors.error)
            }
        }
        if (session.lastError.isNotBlank()) Note(session.lastError.take(160), error = true)
        val messages = session.transcript.filter { it.role != "system" && it.text.isNotBlank() }.takeLast(12)
        if (messages.isNotEmpty()) {
            Section("对话记录")
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    messages.forEach {
                        Text((if (it.role == "user") "我　" else "Navis　") + it.text, lineHeight = 25.sp)
                    }
                }
            }
        }
        if (connected) {
            Spacer(Modifier.height(20.dp))
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), maxLines = 5,
                placeholder = { Text(if (revising) "修改任务指令" else "输入消息") },
                trailingIcon = {
                    IconButton({
                        if (revising) live.reviseActivePhoneTask(input.trim()) else live.sendTextUtterance(input.trim())
                        revising = false
                        input = ""
                    }, enabled = input.isNotBlank()) { Glyph(R.drawable.ic_arrow, "发送消息") }
                })
        }
    }
}
