package dev.navis.agent.voice

import dev.navis.agent.providers.CloudModelConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal sealed interface Transcript {
    data class Text(val value: String) : Transcript
    data class Error(val message: String) : Transcript
}

/** Explicit, single-clip uploads. Never forward credentials or replay audio across redirects. */
internal class TranscriptionClient {
    private val http = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    suspend fun transcribe(config: CloudModelConfig, key: String, wav: ByteArray): Transcript {
        require(config.isTranscriptionConfigured && key.isNotBlank())
        require(wav.size in Wav.HEADER + 2..Wav.MAX_BYTES + Wav.HEADER)
        val url = config.transcriptionUrl.toHttpUrl()
        require((url.isHttps || url.host in setOf("localhost", "127.0.0.1", "::1")) &&
            url.username.isEmpty() && url.password.isEmpty())
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $key")
            .post(MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("model", config.transcriptionModel)
                .addFormDataPart("file", "voice.wav", wav.toRequestBody("audio/wav".toMediaType()))
                .build())
            .build()
        return suspendCancellableCoroutine { pending ->
            val call = http.newCall(request)
            call.timeout().timeout(config.timeoutSeconds.coerceIn(15, 90).toLong(), TimeUnit.SECONDS)
            pending.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    pending.resume(Transcript.Error("转写连接失败，请检查网络和服务地址。"))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = response.use {
                        if (!it.isSuccessful) {
                            return@use Transcript.Error(when (it.code) {
                                401, 403 -> "请检查转写服务的密钥与权限。"
                                429 -> "转写服务繁忙或额度不足。"
                                else -> "转写失败（${it.code}），请检查地址和模型名。"
                            })
                        }
                        val text = runCatching {
                            val root = Json.parseToJsonElement(it.peekBody(65_536).string()) as? JsonObject
                            val value = root?.get("text") as? JsonPrimitive
                            value?.takeIf { part -> part.isString }?.content?.trim()
                        }.getOrNull()
                        if (text.isNullOrBlank()) Transcript.Error("没有识别到文字，请检查录音。")
                        else Transcript.Text(text)
                    }
                    pending.resume(result)
                }
            })
        }
    }
}
