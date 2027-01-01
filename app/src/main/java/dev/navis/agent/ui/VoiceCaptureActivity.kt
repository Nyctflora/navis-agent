package dev.navis.agent.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.navis.agent.BuildConfig
import dev.navis.agent.R
import dev.navis.agent.runtime.NavisRuntime
import dev.navis.agent.service.NavisAccessibilityService
import dev.navis.agent.voice.Phase
import dev.navis.agent.voice.VoiceSession
import java.util.Locale

private const val RESULT_TEXT = "transcript"
private const val OVERLAY = "overlay"
private const val CAPACITY = "capacity"

internal fun appendTranscript(draft: String, text: String): String =
    listOf(draft.trimEnd(), text.trim()).filter(String::isNotBlank).joinToString(" ").take(2000)

@Composable
internal fun rememberVoiceCapture(length: Int, onText: (String) -> Unit): () -> Unit {
    val context = androidx.compose.ui.platform.LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) result.data?.getStringExtra(RESULT_TEXT)?.let(onText)
    }
    return { launcher.launch(VoiceCaptureActivity.intent(context, length)) }
}

/** A visible, non-exported activity owns microphone permission and the lifetime of each clip. */
class VoiceCaptureActivity : ComponentActivity() {
    companion object {
        internal fun intent(context: Context, length: Int, token: String? = null) =
            Intent(context, VoiceCaptureActivity::class.java)
                .putExtra(CAPACITY, if (length == 0) 2000 else 1999 - length)
                .putExtra(OVERLAY, token)
    }

    private val session by viewModels<VoiceSession>()
    private var startOnResume = false
    private var denied by mutableStateOf(false)
    private var settings by mutableStateOf(false)
    private var transcript: String? = null
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        denied = !granted
        if (granted) begin()
    }

    private fun begin() {
        if (isFinishing) return
        if (!hasWindowFocus()) {
            startOnResume = true
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            denied = false
            session.record()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val runtime = NavisRuntime.getOrInit(applicationContext)
        startOnResume = savedInstanceState == null
        val display = resources.displayMetrics
        val width = minOf(display.widthPixels - 32 * display.density, 356 * display.density).toInt()
        window.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        if (!BuildConfig.DEBUG) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            NavisTheme {
                val state by session.state.collectAsStateWithLifecycle()
                val config by runtime.modelConfigRepo.config.collectAsStateWithLifecycle()
                val active = state.phase == Phase.CAPTURING
                val playing = state.phase == Phase.PLAYING
                val ready = state.phase == Phase.READY
                val fits = state.transcript.length <= intent.getIntExtra(CAPACITY, 2000)
                BackHandler(settings) { settings = false }
                Column(Modifier.fillMaxWidth().background(colors.surface.copy(.96f), MaterialTheme.shapes.extraLarge)
                    .prism(26.dp, active || playing, glass = true), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.fillMaxWidth().padding(top = 8.dp, start = 6.dp, end = 6.dp)) {
                        Text(if (settings) "录音转文字" else if (active) "正在录音" else if (playing) "正在回听" else "录音",
                            Modifier.align(Alignment.Center), style = MaterialTheme.typography.titleMedium)
                        IconButton({ if (settings) settings = false else finish() }, Modifier.align(Alignment.CenterEnd)) {
                            Glyph(R.drawable.ic_close, if (settings) "返回录音" else "关闭录音")
                        }
                    }
                    if (settings) {
                        EndpointScreen(Route.Transcription, runtime)
                    } else Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(horizontal = 22.dp).padding(bottom = 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Spacer(Modifier.height(8.dp))
                        ListeningDisc(Modifier.size(102.dp).clip(CircleShape)
                            .clickable(enabled = active || ready || playing || state.phase == Phase.EMPTY,
                                onClickLabel = when {
                                    active -> "停止录音"
                                    playing -> "停止回听"
                                    ready -> "回听"
                                    else -> "开始录音"
                                }) {
                                when {
                                    active -> session.stopRecording()
                                    playing -> session.stopPlayback()
                                    ready -> session.play()
                                    else -> begin()
                                }
                            }, level = state.level, recording = active)
                        val seconds = state.millis / 1000
                        Text(String.format(Locale.ROOT, "%02d:%02d.%d", seconds / 60, seconds % 60, state.millis / 100 % 10),
                            Modifier.padding(vertical = 12.dp), fontSize = 28.sp, fontWeight = FontWeight.Medium,
                            letterSpacing = 1.sp)
                        val visitSettings = denied && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                        if (denied) {
                            Note(if (visitSettings) "在系统权限中允许使用麦克风，再回来录音。"
                                else "请允许 Navis 使用麦克风，再点开始录音。", error = true)
                        }
                        if (state.message.isNotEmpty()) Note(state.message, error = true)
                        if (state.saved) Note("已保存到 Music/Navis")
                        if (state.transcript.isNotEmpty()) {
                            Text(state.transcript, Modifier.fillMaxWidth().heightIn(max = 140.dp)
                                .background(colors.surfaceVariant, MaterialTheme.shapes.medium)
                                .verticalScroll(rememberScrollState()).padding(14.dp))
                            if (!fits) Note("任务最多 2000 字，请缩短草稿或重新录制。", error = true)
                        }
                        when (state.phase) {
                            Phase.EMPTY -> if (visitSettings) {
                                PrimaryAction("打开权限设置", icon = R.drawable.ic_mic) {
                                    open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                                }
                            } else PrimaryAction("开始录音", icon = R.drawable.ic_mic, onClick = ::begin)
                            Phase.CAPTURING -> PrimaryAction("停止录音") { session.stopRecording() }
                            Phase.UPLOADING -> TextButton({ session.leave() }) { Text("取消转写") }
                            Phase.SAVING -> LinearProgressIndicator()
                            Phase.READY, Phase.PLAYING -> {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                    TextButton({ if (playing) session.stopPlayback() else session.play() }) {
                                        Text(if (playing) "停止回听" else "回听")
                                    }
                                    TextButton({ session.save(contentResolver) }, enabled = ready && !state.saved) {
                                        Text(if (state.saved) "已保存" else "保存")
                                    }
                                    TextButton(::begin, enabled = ready) { Text("重录") }
                                }
                                when {
                                    state.transcript.isNotEmpty() -> PrimaryAction("填入任务", ready && fits) {
                                        transcript = state.transcript
                                        finish()
                                    }
                                    config.isTranscriptionConfigured -> PrimaryAction("转文字", ready) {
                                        session.transcribe(runtime.modelConfigRepo)
                                    }
                                    else -> OutlinedButton({ settings = true }, Modifier.fillMaxWidth(), enabled = ready) {
                                        Text("配置录音转文字")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && denied && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            denied = false
        }
        if (hasFocus && startOnResume) {
            startOnResume = false
            begin()
        }
    }

    override fun onPause() {
        session.leave()
        super.onPause()
    }

    override fun finish() {
        if (!isFinishing) {
            session.leave()
            val token = intent.getStringExtra(OVERLAY)
            if (token != null) {
                NavisAccessibilityService.instance?.finishRecording(token, transcript)
            } else if (transcript != null) {
                setResult(RESULT_OK, Intent().putExtra(RESULT_TEXT, transcript))
            }
        }
        super.finish()
    }
}
