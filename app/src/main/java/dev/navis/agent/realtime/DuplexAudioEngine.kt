package dev.navis.agent.realtime

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

data class AudioPlaybackChunk(
    val runId: String,
    val turnId: String,
    val chunkId: String,
    val durationMs: Long,
    val pcmBytes: ByteArray
)

data class AudioStopReport(
    val stopLatencyMs: Long,
    val playedAudioMs: Long,
    val stoppedRunId: String?,
    val stoppedTurnId: String?
)

/** 采集与播放使用独立通道，打断播报时保留用户语音。 */
interface RealtimeAudioController {
    val samplesSent16k: Long
    val isMuted: Boolean
    val isPlayingAudio: Boolean

    fun startCapture(onUplinkPcm16k: (ByteArray) -> Unit): Boolean
    fun stopCapture()
    fun setMuted(muted: Boolean)

    fun startPlayback(
        sampleRateHz: Int,
        onChunkCompleted: (runId: String, turnId: String, chunkId: String) -> Unit,
        onRunDrained: (runId: String, turnId: String) -> Unit
    )
    fun enqueuePlaybackChunk(chunk: AudioPlaybackChunk)
    fun markServerAudioDone(runId: String, turnId: String)
    fun stopPlaybackImmediately(reason: String = "barge_in"): AudioStopReport
    fun release()
}

/** 音频线程负责采集与播放；暂停、静音和释放资源由会话协调器控制。 */
class AndroidDuplexAudioEngine : RealtimeAudioController {
    companion object {
        private const val CAPTURE_SAMPLE_RATE = MossLiveProtocol.INPUT_AUDIO_SAMPLE_RATE
        private const val CAPTURE_FRAME_SAMPLES = 320 // 20 ms @ 16 kHz
        private const val CAPTURE_FRAME_BYTES = CAPTURE_FRAME_SAMPLES * 2 // 640 bytes
        private const val MAX_PLAYBACK_QUEUE_CHUNKS = 24
    }

    private val captureRunning = AtomicBoolean(false)
    private val playbackRunning = AtomicBoolean(false)
    private val mutedFlag = AtomicBoolean(false)
    private val playingFlag = AtomicBoolean(false)
    private val sentSamplesCounter = AtomicLong(0L)
    private val playbackEpoch = AtomicLong(0L)

    @Volatile
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile
    private var noiseSuppressor: NoiseSuppressor? = null
    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var playbackSampleRateHz: Int = MossLiveProtocol.OUTPUT_AUDIO_SAMPLE_RATE

    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    private val playbackQueue = ArrayBlockingQueue<QueuedPlaybackItem>(MAX_PLAYBACK_QUEUE_CHUNKS)
    private val activeRunId = AtomicReference<String?>(null)
    private val activeTurnId = AtomicReference<String?>(null)
    private val activeChunkStartMs = AtomicLong(0L)
    private val serverAudioDoneRun = AtomicReference<Pair<String, String>?>(null)

    private data class QueuedPlaybackItem(
        val epoch: Long,
        val chunk: AudioPlaybackChunk
    )

    override val samplesSent16k: Long
        get() = sentSamplesCounter.get()

    override val isMuted: Boolean
        get() = mutedFlag.get()

    override val isPlayingAudio: Boolean
        get() = playingFlag.get()

    @SuppressLint("MissingPermission")
    override fun startCapture(onUplinkPcm16k: (ByteArray) -> Unit): Boolean {
        if (captureRunning.get()) return true

        val minBuf = AudioRecord.getMinBufferSize(
            CAPTURE_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CAPTURE_FRAME_BYTES * 4)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                CAPTURE_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
        } catch (_: Throwable) {
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            return false
        }

        // 启用硬件回声消除与降噪，减小播报声音触发自我打断的概率。
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
            }
        }

        audioRecord = record
        sentSamplesCounter.set(0L)
        captureRunning.set(true)

        captureThread = thread(name = "NavisAudioCapture", isDaemon = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ByteArray(CAPTURE_FRAME_BYTES)
            val silence = ByteArray(CAPTURE_FRAME_BYTES)
            runCatching { record.startRecording() }
            while (captureRunning.get()) {
                val read = runCatching { record.read(buffer, 0, buffer.size) }.getOrDefault(-1)
                if (read > 0) {
                    sentSamplesCounter.addAndGet((read / 2).toLong())
                    val out = if (mutedFlag.get()) {
                        if (read == silence.size) silence else ByteArray(read)
                    } else {
                        buffer.copyOf(read)
                    }
                    onUplinkPcm16k(out)
                } else if (read < 0) {
                    break
                }
            }
            runCatching { record.stop() }
        }
        return true
    }

    override fun stopCapture() {
        captureRunning.set(false)
        val t = captureThread
        captureThread = null
        runCatching { t?.join(300L) }
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { audioRecord?.release() }
        audioRecord = null
    }

    override fun setMuted(muted: Boolean) {
        mutedFlag.set(muted)
    }

    override fun startPlayback(
        sampleRateHz: Int,
        onChunkCompleted: (runId: String, turnId: String, chunkId: String) -> Unit,
        onRunDrained: (runId: String, turnId: String) -> Unit
    ) {
        if (playbackRunning.get() && playbackSampleRateHz == sampleRateHz) return
        stopPlaybackThread()

        playbackSampleRateHz = sampleRateHz
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sampleRateHz / 5 * 2) // >= 200ms buffer

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRateHz)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf)
            .build()

        audioTrack = track
        playbackRunning.set(true)
        runCatching { track.play() }

        playbackThread = thread(name = "NavisAudioPlayback", isDaemon = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            while (playbackRunning.get()) {
                val item = try {
                    playbackQueue.poll(60L, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }
                if (item == null) {
                    val donePair = serverAudioDoneRun.get()
                    if (donePair != null && playbackQueue.isEmpty()) {
                        if (serverAudioDoneRun.compareAndSet(donePair, null)) {
                            playingFlag.set(false)
                            activeRunId.set(null)
                            activeTurnId.set(null)
                            onRunDrained(donePair.first, donePair.second)
                        }
                    }
                    continue
                }
                if (item.epoch != playbackEpoch.get()) continue

                val chunk = item.chunk
                activeRunId.set(chunk.runId)
                activeTurnId.set(chunk.turnId)
                activeChunkStartMs.set(System.currentTimeMillis())
                playingFlag.set(true)

                val currentTrack = audioTrack
                if (currentTrack != null && item.epoch == playbackEpoch.get()) {
                    var offset = 0
                    val step = 1920 // ~40ms at 24kHz so barge-in stops mid-chunk quickly
                    while (offset < chunk.pcmBytes.size && item.epoch == playbackEpoch.get() && playbackRunning.get()) {
                        val toWrite = minOf(step, chunk.pcmBytes.size - offset)
                        val written = runCatching {
                            currentTrack.write(chunk.pcmBytes, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                        }.getOrDefault(-1)
                        if (written <= 0) break
                        offset += written
                    }
                }

                if (item.epoch == playbackEpoch.get()) {
                    onChunkCompleted(chunk.runId, chunk.turnId, chunk.chunkId)
                }
            }
        }
    }

    override fun enqueuePlaybackChunk(chunk: AudioPlaybackChunk) {
        if (!playbackRunning.get()) return
        val item = QueuedPlaybackItem(epoch = playbackEpoch.get(), chunk = chunk)
        while (!playbackQueue.offer(item)) {
            playbackQueue.poll() // 拥塞时丢弃最旧的音频块
        }
    }

    override fun markServerAudioDone(runId: String, turnId: String) {
        serverAudioDoneRun.set(runId to turnId)
    }

    override fun stopPlaybackImmediately(reason: String): AudioStopReport {
        val t0 = System.nanoTime()
        playbackEpoch.incrementAndGet()
        playbackQueue.clear()
        serverAudioDoneRun.set(null)

        val stoppedRun = activeRunId.getAndSet(null)
        val stoppedTurn = activeTurnId.getAndSet(null)
        val chunkStart = activeChunkStartMs.getAndSet(0L)
        val playedMs = if (chunkStart > 0L) (System.currentTimeMillis() - chunkStart).coerceAtLeast(0L) else 0L

        val track = audioTrack
        if (track != null) {
            runCatching {
                track.pause()
                track.flush()
                if (playbackRunning.get()) {
                    track.play()
                }
            }
        }
        playingFlag.set(false)
        val latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        return AudioStopReport(
            stopLatencyMs = latencyMs,
            playedAudioMs = playedMs,
            stoppedRunId = stoppedRun,
            stoppedTurnId = stoppedTurn
        )
    }

    override fun release() {
        stopCapture()
        stopPlaybackThread()
    }

    private fun stopPlaybackThread() {
        playbackRunning.set(false)
        playbackEpoch.incrementAndGet()
        playbackQueue.clear()
        val t = playbackThread
        playbackThread = null
        runCatching { t?.join(300L) }
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        }
        audioTrack = null
        playingFlag.set(false)
    }
}
