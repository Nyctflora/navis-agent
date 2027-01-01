package dev.navis.agent.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.navis.agent.R
import dev.navis.agent.runtime.NavisRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A server change requires credentials for the new destination. */
@Composable
internal fun EndpointScreen(route: Route, runtime: NavisRuntime) {
    val repo = runtime.modelConfigRepo
    val config by repo.config.collectAsStateWithLifecycle()
    val transcription = route == Route.Transcription
    val live = route == Route.Speech
    val vision = route == Route.Vision
    val savedUrl = when {
        transcription -> config.transcriptionUrl
        live -> config.realtimeWsUrl
        vision -> config.visionBaseUrl
        else -> config.plannerBaseUrl
    }
    val hasKey = when {
        transcription -> config.hasTranscriptionKey
        live -> config.hasRealtimeKey
        vision -> config.hasVisionKey
        else -> config.hasPlannerKey
    }
    var address by rememberSaveable { mutableStateOf(savedUrl) }
    var name by rememberSaveable { mutableStateOf(when {
        transcription -> config.transcriptionModel
        live -> config.realtimeVoiceId
        vision -> config.visionModel
        else -> config.plannerModel
    }) }
    // 密钥输入只驻留当前页面，不写入 Activity 状态与导航缓存。
    var secret by remember { mutableStateOf("") }
    var enabled by rememberSaveable { mutableStateOf(config.visionEnabled && config.allowSendVision) }
    var mic by rememberSaveable { mutableStateOf(config.allowRealtimeMic) }
    var share by rememberSaveable { mutableStateOf(config.allowRealtimeScreen) }
    var feedback by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val newAddress = address.trim()
    val changedServer = newAddress.trimEnd('/') != savedUrl.trim().trimEnd('/')
    val protocol = if (live) "wss://" else "https://"
    val parsed = newAddress.replaceFirst("wss://", "https://").toHttpUrlOrNull()
    val valid = newAddress.startsWith(protocol) && parsed != null && parsed.username.isEmpty() && parsed.password.isEmpty()
    val canSave = valid && (live || name.isNotBlank()) && (secret.isNotBlank() || (hasKey && !changedServer))
    fun save(probe: Boolean) {
        if (busy || !canSave) return
        busy = true
        feedback = if (probe) "连接中…" else ""
        val key = secret.trim().ifEmpty { null }
        val model = name.trim()
        scope.launch {
            try {
                feedback = withContext(Dispatchers.IO) {
                    when {
                        transcription -> repo.saveTranscriptionConfig(newAddress, model, key)
                        live -> {
                            repo.saveRealtimeConfig(newAddress, model, key)
                            repo.saveRealtimePermissions(mic, share)
                        }
                        vision -> {
                            repo.saveVisionConfig(enabled, newAddress, model, key)
                            val current = repo.config.value
                            repo.saveBudgetsAndPermissions(current.timeoutSeconds, current.maxRequestsPerTask,
                                current.allowSendTree, enabled)
                        }
                        else -> repo.savePlannerConfig(newAddress, model, key)
                    }
                    when {
                        !probe || transcription -> "已保存"
                        live -> runtime.probeRealtimeEndpoint()
                        vision -> runtime.probeVisionEndpoint()
                        else -> runtime.probePlannerEndpoint()
                    }
                }
                secret = ""
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                feedback = "操作失败，请检查地址与密钥。"
            } finally {
                busy = false
            }
        }
    }
    Page {
        Group {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                OutlinedTextField(address, { address = it; feedback = "" }, Modifier.fillMaxWidth(),
                    enabled = !busy, label = { Text("服务地址") }, maxLines = 3,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), isError = !valid)
                if (!valid) Note("请输入以 $protocol 开头的地址", error = true)
                OutlinedTextField(name, { name = it; feedback = "" }, Modifier.fillMaxWidth(),
                    enabled = !busy, label = { Text(if (live) "音色 ID（可选）" else "模型名") }, singleLine = true)
                OutlinedTextField(secret, { secret = it; feedback = "" }, Modifier.fillMaxWidth(),
                    enabled = !busy, label = { Text(if (hasKey && !changedServer) "密钥（已保存）" else "API 密钥") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                if (hasKey && changedServer) Note("更换服务地址后，请重新填写密钥。")
            }
        }
        if (live || vision) {
            Section("使用权限")
            Group {
                if (live) {
                    Toggle("使用麦克风", R.drawable.ic_mic, mic) { mic = it }
                    Toggle("允许共享屏幕", R.drawable.ic_screen, share) { share = it }
                } else Toggle("发送截图识别", R.drawable.ic_vision, enabled) { enabled = it }
            }
            if (vision) Note("仅在界面文字不足时，向图像模型发送当前截图。")
        } else if (transcription) {
            Note("填写完整的转写地址。仅点「转文字」时发送这段录音，转写结果会填入任务草稿。")
        } else Note("规划时会发送任务指令和必要的界面文字。")
        Spacer(Modifier.height(22.dp))
        PrimaryAction("保存", canSave && !busy) { save(false) }
        if (!transcription) TextButton({ save(true) }, Modifier.fillMaxWidth(), enabled = canSave && !busy) { Text("保存并测试连接") }
        Note(feedback)
    }
}
