package dev.navis.agent.providers

import dev.navis.agent.perception.SensitiveRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

enum class CloudErrorKind {
    UNAUTHORIZED,
    RATE_LIMITED,
    TIMEOUT,
    FORMAT_ERROR,
    CANCELLED,
    NETWORK_ERROR,
    SERVER_ERROR,
    PERMISSION_DENIED,
    BUDGET_EXCEEDED,
    MISCONFIGURED
}

sealed interface CloudCallResult {
    data class Success(
        val content: String,
        val promptTokens: Int,
        val completionTokens: Int,
        val elapsedMs: Long,
        val modelUsed: String
    ) : CloudCallResult

    data class Failure(
        val kind: CloudErrorKind,
        val httpCode: Int? = null,
        val message: String,
        val elapsedMs: Long = 0L
    ) : CloudCallResult
}

interface CloudLlmClient {
    suspend fun completeChatJson(
        endpoint: EndpointSpec,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        timeoutSeconds: Int,
        disableThinking: Boolean = true
    ): CloudCallResult

    suspend fun completeVision(
        endpoint: EndpointSpec,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        imagePngBytes: ByteArray,
        timeoutSeconds: Int,
        disableThinking: Boolean = true
    ): CloudCallResult

    suspend fun probePlanner(
        endpoint: EndpointSpec,
        apiKey: String,
        timeoutSeconds: Int,
        disableThinking: Boolean = true
    ): CloudCallResult

    suspend fun probeVision(
        endpoint: EndpointSpec,
        apiKey: String,
        timeoutSeconds: Int,
        disableThinking: Boolean = true
    ): CloudCallResult
}

/** 复用连接池，按请求设置超时，协程取消时同步取消 HTTP 调用。 */
class OkHttpCloudLlmClient(
    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
        .retryOnConnectionFailure(true)
        .build()
) : CloudLlmClient {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val PLANNER_MAX_TOKENS = 280
        private const val VISION_MAX_TOKENS = 240

        // 连通性检查使用内置色块，避免发送实际屏幕。
        private const val SYNTHETIC_PROBE_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAEAAAABACAIAAAAlC+aJAAAAUUlEQVR42u3PMQ0AMAgAMJhV9KAVC1PB" +
                "QdI6aHZNXPbiOAEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAYF9H4naAl+Mzj4nAAAAAElFTkSuQmCC"
    }

    override suspend fun completeChatJson(
        endpoint: EndpointSpec,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        timeoutSeconds: Int,
        disableThinking: Boolean
    ): CloudCallResult {
        if (endpoint.baseUrl.isBlank() || endpoint.modelName.isBlank() || apiKey.isBlank()) {
            return CloudCallResult.Failure(
                kind = CloudErrorKind.MISCONFIGURED,
                message = "规划端点 URL、模型名或 API 密钥未配置完整。"
            )
        }

        val payload = buildJsonObject {
            put("model", endpoint.modelName)
            put("temperature", 0.0)
            put("max_tokens", PLANNER_MAX_TOKENS)
            if (disableThinking) {
                put("thinking", buildJsonObject { put("type", "disabled") })
            }
            put("response_format", buildJsonObject { put("type", "json_object") })
            put(
                "messages",
                buildJsonArray {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", userPrompt)
                    })
                }
            )
        }

        val firstAttempt = executeChatRequest(endpoint, apiKey, payload, timeoutSeconds)
        // 服务拒绝可选参数时使用基础参数重试。
        if (firstAttempt is CloudCallResult.Failure && firstAttempt.httpCode == 400) {
            val fallbackPayload = buildJsonObject {
                put("model", endpoint.modelName)
                put("temperature", 0.0)
                put("max_tokens", PLANNER_MAX_TOKENS)
                put(
                    "messages",
                    buildJsonArray {
                        add(buildJsonObject {
                            put("role", "system")
                            put("content", systemPrompt)
                        })
                        add(buildJsonObject {
                            put("role", "user")
                            put("content", userPrompt)
                        })
                    }
                )
            }
            return executeChatRequest(endpoint, apiKey, fallbackPayload, timeoutSeconds)
        }
        return firstAttempt
    }

    override suspend fun completeVision(
        endpoint: EndpointSpec,
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        imagePngBytes: ByteArray,
        timeoutSeconds: Int,
        disableThinking: Boolean
    ): CloudCallResult {
        if (endpoint.baseUrl.isBlank() || endpoint.modelName.isBlank() || apiKey.isBlank()) {
            return CloudCallResult.Failure(
                kind = CloudErrorKind.MISCONFIGURED,
                message = "视觉端点 URL、模型名或 API 密钥未配置完整。"
            )
        }
        val b64 = Base64.getEncoder().encodeToString(imagePngBytes)
        val dataUrl = "data:image/png;base64,$b64"
        val payload = buildJsonObject {
            put("model", endpoint.modelName)
            put("temperature", 0.0)
            put("max_tokens", VISION_MAX_TOKENS)
            if (disableThinking) {
                put("thinking", buildJsonObject { put("type", "disabled") })
            }
            put(
                "messages",
                buildJsonArray {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                    add(buildJsonObject {
                        put("role", "user")
                        put(
                            "content",
                            buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", userPrompt)
                                })
                                add(buildJsonObject {
                                    put("type", "image_url")
                                    put("image_url", buildJsonObject { put("url", dataUrl) })
                                })
                            }
                        )
                    })
                }
            )
        }

        val firstAttempt = executeChatRequest(endpoint, apiKey, payload, timeoutSeconds)
        if (firstAttempt is CloudCallResult.Failure && firstAttempt.httpCode == 400 && disableThinking) {
            val fallbackPayload = buildJsonObject {
                put("model", endpoint.modelName)
                put("temperature", 0.0)
                put("max_tokens", VISION_MAX_TOKENS)
                put("messages", payload["messages"]!!)
            }
            return executeChatRequest(endpoint, apiKey, fallbackPayload, timeoutSeconds)
        }
        return firstAttempt
    }

    override suspend fun probePlanner(
        endpoint: EndpointSpec,
        apiKey: String,
        timeoutSeconds: Int,
        disableThinking: Boolean
    ): CloudCallResult {
        val res = completeChatJson(
            endpoint = endpoint,
            apiKey = apiKey,
            systemPrompt = "Return valid JSON only with keys: decision (string), ok (boolean).",
            userPrompt = "Probe check. Output {\"decision\":\"FINISH\",\"ok\":true}.",
            timeoutSeconds = timeoutSeconds,
            disableThinking = disableThinking
        )
        if (res is CloudCallResult.Success) {
            val parsedOk = runCatching {
                val clean = extractJsonObjectText(res.content)
                json.parseToJsonElement(clean).jsonObject
            }.isSuccess
            if (!parsedOk) {
                return CloudCallResult.Failure(
                    kind = CloudErrorKind.FORMAT_ERROR,
                    httpCode = 200,
                    message = "端点返回 200，但内容不是有效 JSON：${SensitiveRedactor.redactText(res.content.take(80))}",
                    elapsedMs = res.elapsedMs
                )
            }
        }
        return res
    }

    override suspend fun probeVision(
        endpoint: EndpointSpec,
        apiKey: String,
        timeoutSeconds: Int,
        disableThinking: Boolean
    ): CloudCallResult {
        val pngBytes = Base64.getDecoder().decode(SYNTHETIC_PROBE_PNG_BASE64)
        return completeVision(
            endpoint = endpoint,
            apiKey = apiKey,
            systemPrompt = "You are a vision probe verifier. Reply concisely in Chinese.",
            userPrompt = "这张测试图片是什么颜色？只用几个字回答。",
            imagePngBytes = pngBytes,
            timeoutSeconds = timeoutSeconds,
            disableThinking = disableThinking
        )
    }

    private suspend fun executeChatRequest(
        endpoint: EndpointSpec,
        apiKey: String,
        payload: JsonObject,
        timeoutSeconds: Int
    ): CloudCallResult {
        val url = buildCompletionsUrl(endpoint.baseUrl)
        val client = baseClient.newBuilder()
            .connectTimeout(timeoutSeconds.toLong(), TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds.toLong(), TimeUnit.SECONDS)
            .writeTimeout(timeoutSeconds.toLong(), TimeUnit.SECONDS)
            .callTimeout(timeoutSeconds.toLong(), TimeUnit.SECONDS)
            .build()

        val body = payload.toString().toRequestBody(JSON_MEDIA_TYPE)
        val request = try {
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $apiKey")
                .header("Content-Type", "application/json")
                .post(body)
                .build()
        } catch (e: IllegalArgumentException) {
            return CloudCallResult.Failure(
                kind = CloudErrorKind.MISCONFIGURED,
                message = "端点 URL 格式无效：${endpoint.baseUrl}"
            )
        }

        val startMs = System.currentTimeMillis()
        val call = client.newCall(request)
        val cancelledByCaller = AtomicBoolean(false)

        return try {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation {
                    cancelledByCaller.set(true)
                    call.cancel()
                }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                        if (!cont.isActive) return
                        val failure = when {
                            cancelledByCaller.get() -> CloudCallResult.Failure(
                                kind = CloudErrorKind.CANCELLED,
                                message = "请求已取消",
                                elapsedMs = elapsed
                            )
                            e is SocketTimeoutException || e is InterruptedIOException -> CloudCallResult.Failure(
                                kind = CloudErrorKind.TIMEOUT,
                                message = "模型请求超时（>${timeoutSeconds}s）",
                                elapsedMs = elapsed
                            )
                            else -> CloudCallResult.Failure(
                                kind = CloudErrorKind.NETWORK_ERROR,
                                message = "网络连接失败：${SensitiveRedactor.redactText(e.message ?: e::class.java.simpleName)}",
                                elapsedMs = elapsed
                            )
                        }
                        cont.resume(failure)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                        val parsed = response.use { resp ->
                            val rawBody = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                            if (!resp.isSuccessful) {
                                mapHttpError(resp.code, rawBody, elapsed)
                            } else {
                                parseSuccessResponse(rawBody, endpoint.modelName, elapsed)
                            }
                        }
                        if (cont.isActive) cont.resume(parsed)
                    }
                })
            }
        } catch (ce: CancellationException) {
            cancelledByCaller.set(true)
            call.cancel()
            throw ce
        }
    }

    private fun buildCompletionsUrl(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
    }

    private fun mapHttpError(code: Int, rawBody: String, elapsedMs: Long): CloudCallResult.Failure {
        val snippet = SensitiveRedactor.redactText(extractApiErrorMessage(rawBody).take(140))
        return when (code) {
            401, 403 -> CloudCallResult.Failure(
                kind = CloudErrorKind.UNAUTHORIZED,
                httpCode = code,
                message = "API 密钥错误或无访问权限 (HTTP $code)${if (snippet.isNotBlank()) "：$snippet" else ""}",
                elapsedMs = elapsedMs
            )
            429 -> CloudCallResult.Failure(
                kind = CloudErrorKind.RATE_LIMITED,
                httpCode = code,
                message = "云端接口限流或余额不足 (HTTP 429)${if (snippet.isNotBlank()) "：$snippet" else ""}",
                elapsedMs = elapsedMs
            )
            in 500..599 -> CloudCallResult.Failure(
                kind = CloudErrorKind.SERVER_ERROR,
                httpCode = code,
                message = "模型服务端异常 (HTTP $code)${if (snippet.isNotBlank()) "：$snippet" else ""}",
                elapsedMs = elapsedMs
            )
            else -> CloudCallResult.Failure(
                kind = CloudErrorKind.FORMAT_ERROR,
                httpCode = code,
                message = "请求被拒绝 (HTTP $code)${if (snippet.isNotBlank()) "：$snippet" else ""}",
                elapsedMs = elapsedMs
            )
        }
    }

    private fun parseSuccessResponse(
        rawBody: String,
        fallbackModel: String,
        elapsedMs: Long
    ): CloudCallResult {
        return try {
            val root = json.parseToJsonElement(rawBody).jsonObject
            val choices = root["choices"]?.jsonArray
            val firstMsg = choices?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
            val contentElem = firstMsg?.get("content")
            val contentText = when (contentElem) {
                is JsonPrimitive -> contentElem.contentOrNull.orEmpty()
                is JsonArray -> contentElem.mapNotNull {
                    it.jsonObject["text"]?.jsonPrimitive?.contentOrNull
                }.joinToString("\n")
                else -> ""
            }.trim()

            if (contentText.isEmpty()) {
                return CloudCallResult.Failure(
                    kind = CloudErrorKind.FORMAT_ERROR,
                    httpCode = 200,
                    message = "模型返回空内容，无法解析下一步动作。",
                    elapsedMs = elapsedMs
                )
            }

            val usage = root["usage"]?.jsonObject
            val promptTokens = usage?.get("prompt_tokens")?.jsonPrimitive?.intOrNull ?: 0
            val completionTokens = usage?.get("completion_tokens")?.jsonPrimitive?.intOrNull ?: 0
            val modelUsed = root["model"]?.jsonPrimitive?.contentOrNull ?: fallbackModel

            CloudCallResult.Success(
                content = contentText,
                promptTokens = promptTokens,
                completionTokens = completionTokens,
                elapsedMs = elapsedMs,
                modelUsed = modelUsed
            )
        } catch (e: Throwable) {
            CloudCallResult.Failure(
                kind = CloudErrorKind.FORMAT_ERROR,
                httpCode = 200,
                message = "响应 JSON 格式不符：${SensitiveRedactor.redactText(e.message ?: "parse error")}",
                elapsedMs = elapsedMs
            )
        }
    }

    private fun extractApiErrorMessage(rawBody: String): String {
        return runCatching {
            val obj = json.parseToJsonElement(rawBody).jsonObject
            obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                ?: obj["message"]?.jsonPrimitive?.contentOrNull
                ?: rawBody
        }.getOrDefault(rawBody)
    }
}

/** 去除可选的代码围栏，按字符串转义与括号层级提取首个 JSON 对象。 */
fun extractJsonObjectText(raw: String): String {
    val trimmed = raw.trim()
    val unfenced = if (trimmed.startsWith("```")) {
        trimmed
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
    } else {
        trimmed
    }
    val start = unfenced.indexOf('{')
    val end = unfenced.lastIndexOf('}')
    return if (start >= 0 && end > start) {
        unfenced.substring(start, end + 1)
    } else {
        unfenced
    }
}
