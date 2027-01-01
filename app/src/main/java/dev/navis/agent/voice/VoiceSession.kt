package dev.navis.agent.voice

import android.content.ContentResolver
import android.media.MediaPlayer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.navis.agent.providers.ModelConfigRepository
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class Phase { EMPTY, CAPTURING, READY, PLAYING, SAVING, UPLOADING }

internal data class VoiceState(
    val phase: Phase = Phase.EMPTY,
    val millis: Int = 0,
    val level: Float = 0f,
    val saved: Boolean = false,
    val message: String = "",
    val transcript: String = ""
)

internal class VoiceSession : ViewModel() {
    private val mutable = MutableStateFlow(VoiceState())
    val state = mutable.asStateFlow()
    private var clip: ByteArray? = null
    private val stop = AtomicBoolean()
    private var player: MediaPlayer? = null
    private var upload: Job? = null
    private val client by lazy { TranscriptionClient() }

    fun record() {
        val before = state.value
        if (before.phase != Phase.EMPTY && before.phase != Phase.READY) return
        mutable.value = VoiceState(phase = Phase.CAPTURING)
        stop.set(false)
        viewModelScope.launch {
            val audio = try {
                withContext(Dispatchers.IO) { readMic() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (audio == null) {
                mutable.value = before.copy(message = "未录到声音，请检查麦克风权限或结束通话后重试。")
            } else {
                clip = audio
                mutable.value = VoiceState(phase = Phase.READY, millis = (audio.size - Wav.HEADER) / (Wav.RATE / 500))
            }
        }
    }

    private suspend fun readMic(): ByteArray? {
        if (stop.get()) return null
        val input = Microphone.open(forCall = false) ?: return null
        val pcm = ByteArrayOutputStream()
        try {
            val chunk = ByteArray(2048)
            while (currentCoroutineContext().isActive && !stop.get() && pcm.size() < Wav.MAX_BYTES) {
                val n = input.read(chunk, 0, minOf(chunk.size, Wav.MAX_BYTES - pcm.size()))
                if (n <= 0) break
                pcm.write(chunk, 0, n)
                mutable.value = VoiceState(Phase.CAPTURING, pcm.size() / (Wav.RATE / 500), Wav.level(chunk, n))
            }
        } finally {
            Microphone.close(input)
        }
        return if (pcm.size() == 0) null else Wav.encode(pcm.toByteArray())
    }

    fun stopRecording() = stop.set(true)

    fun play() {
        if (state.value.phase != Phase.READY) return
        val audio = clip ?: return
        mutable.update { it.copy(phase = Phase.PLAYING, message = "") }
        try {
            val next = MediaPlayer()
            player = next
            next.setDataSource(ClipSource(audio))
            next.setOnPreparedListener { if (it === player) it.start() }
            next.setOnCompletionListener { if (it === player) stopPlayback() }
            next.setOnErrorListener { mp, _, _ ->
                if (mp === player) stopPlayback("无法播放，请重新录制。")
                true
            }
            next.prepareAsync()
        } catch (_: Exception) {
            stopPlayback("无法播放，请重新录制。")
        }
    }

    fun stopPlayback(message: String = "") {
        val previous = player
        player = null
        previous?.release()
        if (state.value.phase == Phase.PLAYING) mutable.update { it.copy(phase = Phase.READY, message = message) }
    }

    fun save(resolver: ContentResolver) {
        val audio = clip ?: return
        if (state.value.phase != Phase.READY || state.value.saved) return
        mutable.update { it.copy(phase = Phase.SAVING, message = "") }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { exportClip(resolver, audio) }
                mutable.update { it.copy(phase = Phase.READY, saved = true) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mutable.update { it.copy(phase = Phase.READY, message = "保存失败，请检查剩余空间。") }
            }
        }
    }

    fun transcribe(repo: ModelConfigRepository) {
        val audio = clip ?: return
        val expected = repo.config.value
        if (!expected.isTranscriptionConfigured || state.value.phase != Phase.READY) return
        mutable.update { it.copy(phase = Phase.UPLOADING, message = "") }
        upload = viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val key = checkNotNull(repo.transcriptionSecret(expected))
                    client.transcribe(expected, key, audio)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Transcript.Error("请检查录音转写配置。")
            }
            mutable.update { old ->
                val ready = old.copy(phase = Phase.READY)
                when {
                    repo.config.value != expected -> ready.copy(message = "配置已更新，请重新转写。")
                    result is Transcript.Text -> ready.copy(transcript = result.value)
                    result is Transcript.Error -> ready.copy(message = result.message)
                    else -> ready
                }
            }
        }
    }

    fun leave() {
        stopRecording()
        stopPlayback()
        upload?.cancel()
        if (state.value.phase == Phase.UPLOADING) mutable.update { it.copy(phase = Phase.READY) }
    }

    override fun onCleared() {
        leave()
        clip = null
    }
}
