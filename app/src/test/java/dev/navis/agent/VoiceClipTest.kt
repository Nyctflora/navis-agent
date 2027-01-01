package dev.navis.agent

import dev.navis.agent.providers.CloudModelConfig
import dev.navis.agent.voice.Transcript
import dev.navis.agent.voice.TranscriptionClient
import dev.navis.agent.voice.Wav
import java.io.ByteArrayInputStream
import javax.sound.sampled.AudioSystem
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test

class VoiceClipTest {
    private val pcm = ByteArray(32_000) { if (it % 2 == 0) 0 else -128 }

    @Test fun wavIsDecodableAndBoundedWithSignedSamples() {
        val audio = Wav.encode(pcm)
        AudioSystem.getAudioInputStream(ByteArrayInputStream(audio)).use {
            assertEquals(1, it.format.channels)
            assertEquals(16, it.format.sampleSizeInBits)
            assertEquals(16000f, it.format.sampleRate, 0f)
            assertEquals(16000L, it.frameLength)
            assertArrayEquals(pcm, it.readBytes())
        }
        assertEquals(1f, Wav.level(pcm, pcm.size), 0.001f)
        assertEquals(0f, Wav.level(ByteArray(512), 512), 0.001f)
        for (n in listOf(0, 1, Wav.MAX_BYTES + 2)) {
            assertTrue(runCatching { Wav.encode(ByteArray(n)) }.isFailure)
        }
    }

    @Test fun explicitTranscriptionSendsOneWavAndNeverFollowsAnAudioRedirect() = runBlocking {
        val client = TranscriptionClient()
        val audio = Wav.encode(pcm)
        MockWebServer().use { server ->
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val cfg = CloudModelConfig(transcriptionUrl = "http://127.0.0.1:${server.port}/v1/audio/transcriptions",
                transcriptionModel = "fixture-asr", hasTranscriptionKey = true)
            server.enqueue(MockResponse().setBody("""{"text":"  打开设置  "}"""))
            assertEquals(Transcript.Text("打开设置"), client.transcribe(cfg, "clip-key", audio))
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/v1/audio/transcriptions", request.path)
            assertEquals("Bearer clip-key", request.getHeader("Authorization"))
            assertTrue(request.body.indexOf(audio.toByteString()) >= 0)
            val body = request.body.readUtf8()
            assertTrue("fixture-asr" in body && "audio/wav" in body && "voice.wav" in body)
            assertFalse("clip-key" in body)
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", server.url("/redirect")))
            server.enqueue(MockResponse().setBody("""{"text":{"unexpected":"payload"}}"""))
            assertTrue(client.transcribe(cfg, "clip-key", audio) is Transcript.Error)
            assertEquals(2, server.requestCount)
            assertTrue(client.transcribe(cfg, "clip-key", audio) is Transcript.Error)
            assertEquals(3, server.requestCount)
        }
    }
}
