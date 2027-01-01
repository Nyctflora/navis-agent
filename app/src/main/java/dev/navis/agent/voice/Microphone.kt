package dev.navis.agent.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/** Voice notes and live calls are mutually exclusive, including while a call is connecting. */
internal object Microphone {
    private var owner: AudioRecord? = null

    @Synchronized
    @SuppressLint("MissingPermission")
    fun open(forCall: Boolean): AudioRecord? {
        if (owner != null) return null
        val source = if (forCall) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.MIC
        val channels = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(Wav.RATE, channels, format)
        if (minimum <= 0) return null
        val recorder = try {
            AudioRecord(source, Wav.RATE, channels, format, maxOf(minimum, 6400))
        } catch (_: RuntimeException) {
            return null
        }
        try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        } catch (_: RuntimeException) {
            recorder.release()
            return null
        }
        owner = recorder
        return recorder
    }

    @Synchronized
    fun close(recorder: AudioRecord?) {
        if (recorder == null || owner !== recorder) return
        owner = null
        runCatching { recorder.stop() }
        recorder.release()
    }
}
