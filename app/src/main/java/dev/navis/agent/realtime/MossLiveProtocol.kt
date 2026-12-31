package dev.navis.agent.realtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 集中处理 MOSS-Live 1.1 的控制消息与音视频分包，保持传输层和会话逻辑分离。 */
object MossLiveProtocol {
    const val DEFAULT_WS_URL = "wss://api.moss.cn/v1/realtime?model=moss-live-1.1"
    const val TAG_AUDIO_UPLINK: Byte = 0x00
    const val TAG_CAMERA_VIDEO: Byte = 0x05
    const val TAG_SCREEN_VIDEO: Byte = 0x06
    const val FLAG_KEYFRAME: Byte = 0x01
    const val FLAG_DELTA_FRAME: Byte = 0x00

    const val INPUT_AUDIO_SAMPLE_RATE = 16_000
    const val OUTPUT_AUDIO_SAMPLE_RATE = 24_000

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun attachSession(
        sessionId: String? = null,
        memoryScope: String = "session",
        delegationType: String = "client"
    ): String {
        val obj = buildJsonObject {
            put("action", "attach_session")
            if (sessionId.isNullOrBlank()) {
                put("session_id", kotlinx.serialization.json.JsonNull)
            } else {
                put("session_id", sessionId)
            }
            put("memory_scope", memoryScope)
            put(
                "delegation",
                buildJsonObject {
                    put("type", delegationType)
                }
            )
        }
        return obj.toString()
    }

    fun mediaModeTaggedV1(): String {
        return buildJsonObject {
            put("action", "media.mode")
            put("binary_protocol", "tagged-v1")
        }.toString()
    }

    fun mediaConfigure(
        outputSampleRate: Int = OUTPUT_AUDIO_SAMPLE_RATE,
        enableVideoStream: Boolean = true,
        videoFps: Int = 2,
        videoBitrateKbps: Int = 450,
        videoMaxLongSide: Int = 640
    ): String {
        val obj = buildJsonObject {
            put("action", "media.configure")
            put(
                "output_audio",
                buildJsonObject {
                    put("format", "pcm16")
                    put("sample_rate", outputSampleRate)
                }
            )
            put(
                "input_audio",
                buildJsonObject {
                    put("format", "pcm16")
                }
            )
            if (enableVideoStream) {
                put(
                    "video",
                    buildJsonObject {
                        put(
                            "stream",
                            buildJsonObject {
                                put(
                                    "codecs",
                                    buildJsonArray {
                                        add(JsonPrimitive("h264"))
                                    }
                                )
                                put("fps", videoFps.coerceIn(1, 30))
                                put("bitrate_kbps", videoBitrateKbps.coerceIn(64, 1500))
                                put("keyframe_interval_ms", 2000)
                                put("max_long_side", videoMaxLongSide.coerceIn(256, 1280))
                            }
                        )
                        put("interval_ms", 1000)
                    }
                )
            }
            put("playback", "client")
        }
        return obj.toString()
    }

    fun sessionUpdate(
        personaPrompt: String,
        registerTools: Boolean = true
    ): String {
        val obj = buildJsonObject {
            put("action", "session.update")
            put(
                "session",
                buildJsonObject {
                    put(
                        "persona",
                        buildJsonObject {
                            put("prompt", personaPrompt.take(4000))
                        }
                    )
                    if (registerTools) {
                        put("tools", buildDefaultAgentTools())
                    }
                }
            )
        }
        return obj.toString()
    }

    fun changeVoice(voiceId: String): String {
        return buildJsonObject {
            put("action", "change_voice")
            put("voice_name", voiceId)
        }.toString()
    }

    fun micState(enabled: Boolean): String {
        return buildJsonObject {
            put("action", "mic_state")
            put("enabled", enabled)
        }.toString()
    }

    fun videoState(source: String = "screen", enabled: Boolean): String {
        return buildJsonObject {
            put("action", "video.state")
            put("source", source)
            put("enabled", enabled)
        }.toString()
    }

    fun playbackChunkCompleted(runId: String, turnId: String, chunkId: String): String {
        return buildJsonObject {
            put("action", "playback.chunk.completed")
            put("run_id", runId)
            put("turn_id", turnId)
            put("chunk_id", chunkId)
        }.toString()
    }

    fun playbackCompleted(runId: String, turnId: String): String {
        return buildJsonObject {
            put("action", "playback.completed")
            put("run_id", runId)
            put("turn_id", turnId)
        }.toString()
    }

    fun playbackStopped(
        runId: String,
        turnId: String,
        playedAudioMs: Long,
        reason: String = "user_interrupt"
    ): String {
        return buildJsonObject {
            put("action", "playback.stopped")
            put("run_id", runId)
            put("turn_id", turnId)
            put("played_audio_ms", playedAudioMs.coerceAtLeast(0L))
            put("reason", reason)
        }.toString()
    }

    fun thinkingAppend(
        content: String,
        delegationId: String? = null,
        status: String? = null,
        eventId: String? = null
    ): String {
        return buildJsonObject {
            put("action", "session.thinking.append")
            put("content", content.take(1800))
            if (delegationId != null) put("delegation_id", delegationId)
            if (status != null) put("status", status)
            if (eventId != null) put("event_id", eventId)
        }.toString()
    }

    fun commentaryAppend(
        content: String,
        delegationId: String? = null,
        status: String = "completed",
        eventId: String? = null
    ): String {
        return buildJsonObject {
            put("action", "session.commentary.append")
            put("content", content.take(1800))
            if (delegationId != null) put("delegation_id", delegationId)
            put("status", status)
            if (eventId != null) put("event_id", eventId)
        }.toString()
    }

    fun delegationCancel(delegationId: String): String {
        return buildJsonObject {
            put("action", "session.delegation.cancel")
            put("delegation_id", delegationId)
        }.toString()
    }

    fun conversationItemText(role: String = "user", text: String): String {
        return buildJsonObject {
            put("action", "conversation.item.create")
            put(
                "item",
                buildJsonObject {
                    put("type", "message")
                    put("role", role)
                    put("content", text.take(4000))
                }
            )
        }.toString()
    }

    fun conversationItemImage(caption: String, jpegBase64: String): String {
        return buildJsonObject {
            put("action", "conversation.item.create")
            put(
                "item",
                buildJsonObject {
                    put("type", "message")
                    put("role", "user")
                    put(
                        "content",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "input_text")
                                    put("text", caption.take(500))
                                }
                            )
                            add(
                                buildJsonObject {
                                    put("type", "input_image")
                                    put("image_url", "data:image/jpeg;base64,$jpegBase64")
                                }
                            )
                        }
                    )
                }
            )
        }.toString()
    }

    fun conversationFunctionOutput(callId: String, output: String): String {
        return buildJsonObject {
            put("action", "conversation.item.create")
            put(
                "item",
                buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", callId)
                    put("output", output.take(4000))
                }
            )
        }.toString()
    }

    fun responseCreateSpeech(speech: String, interrupt: Boolean = false, eventId: String? = null): String {
        return buildJsonObject {
            put("action", "response.create")
            if (!eventId.isNullOrBlank()) put("event_id", eventId)
            put(
                "response",
                buildJsonObject {
                    put("speech", speech.take(1800))
                    put("interrupt", interrupt)
                }
            )
        }.toString()
    }

    fun responseCreateInstructions(instructions: String, interrupt: Boolean = false, eventId: String? = null): String {
        return buildJsonObject {
            put("action", "response.create")
            if (!eventId.isNullOrBlank()) put("event_id", eventId)
            put(
                "response",
                buildJsonObject {
                    put("instructions", instructions.take(3000))
                    put("interrupt", interrupt)
                }
            )
        }.toString()
    }

    fun responseCreateForToolCalls(callIds: List<String>, eventId: String? = null): String {
        return buildJsonObject {
            put("action", "response.create")
            if (!eventId.isNullOrBlank()) put("event_id", eventId)
            put(
                "response",
                buildJsonObject {
                    put(
                        "call_ids",
                        buildJsonArray {
                            callIds.forEach { add(JsonPrimitive(it)) }
                        }
                    )
                }
            )
        }.toString()
    }

    fun responseCancel(runId: String? = null, eventId: String? = null): String {
        return buildJsonObject {
            put("action", "response.cancel")
            if (!runId.isNullOrBlank()) put("run_id", runId)
            else if (!eventId.isNullOrBlank()) put("event_id", eventId)
        }.toString()
    }

    fun ping(timestampMs: Long = System.currentTimeMillis()): String {
        return buildJsonObject {
            put("action", "ping")
            put("timestamp", timestampMs)
        }.toString()
    }

    fun sessionClose(): String {
        return buildJsonObject {
            put("action", "session.close")
        }.toString()
    }

    fun encodeTaggedAudioFrame(pcm16Bytes: ByteArray, length: Int = pcm16Bytes.size): ByteArray {
        val out = ByteArray(1 + length)
        out[0] = TAG_AUDIO_UPLINK
        System.arraycopy(pcm16Bytes, 0, out, 1, length)
        return out
    }

    /** 封装带类型标记的视频数据包，字段顺序与服务端协议保持一致。 */
    fun encodeTaggedScreenVideoFrame(
        sampleClock16k: Long,
        isKeyframe: Boolean,
        annexBData: ByteArray,
        offset: Int = 0,
        length: Int = annexBData.size
    ): ByteArray {
        val out = ByteArray(10 + length)
        out[0] = TAG_SCREEN_VIDEO
        ByteBuffer.wrap(out, 1, 8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(sampleClock16k.coerceAtLeast(0L))
        out[9] = if (isKeyframe) FLAG_KEYFRAME else FLAG_DELTA_FRAME
        System.arraycopy(annexBData, offset, out, 10, length)
        return out
    }

    fun parseServerEvent(rawJson: String): MossServerEvent {
        val root = try {
            json.parseToJsonElement(rawJson).jsonObject
        } catch (e: Throwable) {
            return MossServerEvent.ProtocolError(
                code = "malformed_json",
                message = "Failed to parse server event: ${e.message}"
            )
        }
        val action = root["action"]?.jsonPrimitive?.contentOrNull
            ?: root["type"]?.jsonPrimitive?.contentOrNull
            ?: return MossServerEvent.UnknownEvent("missing_action", rawJson)
        val data = root["data"] as? JsonObject

        return when (action) {
            "session_attached" -> MossServerEvent.SessionAttached(
                sessionId = data?.get("session_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                delegationMode = data?.get("delegation")?.jsonPrimitive?.contentOrNull ?: "none",
                model = data?.get("actual_model_id")?.jsonPrimitive?.contentOrNull
                    ?: data?.get("model")?.jsonPrimitive?.contentOrNull.orEmpty()
            )

            "session.updated" -> {
                val errObj = data?.get("error") as? JsonObject
                MossServerEvent.SessionUpdated(
                    errorMessage = errObj?.get("message")?.jsonPrimitive?.contentOrNull
                        ?: data?.get("error")?.jsonPrimitive?.contentOrNull
                )
            }

            "media.configured" -> {
                val err = data?.get("error")?.let {
                    (it as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                        ?: it.jsonPrimitive.contentOrNull
                }
                val outputAudio = data?.get("output_audio") as? JsonObject
                val videoObj = data?.get("video") as? JsonObject
                val streamObj = videoObj?.get("stream") as? JsonObject
                MossServerEvent.MediaConfigured(
                    outputSampleRate = outputAudio?.get("sample_rate")?.jsonPrimitive?.intOrNull
                        ?: OUTPUT_AUDIO_SAMPLE_RATE,
                    negotiatedVideoCodec = streamObj?.get("codec")?.jsonPrimitive?.contentOrNull,
                    errorMessage = err
                )
            }

            "input.speech.started" -> MossServerEvent.InputSpeechStarted
            "input.speech.stopped" -> MossServerEvent.InputSpeechStopped

            "input.transcript.updated" -> MossServerEvent.InputTranscriptUpdated(
                turn = data?.get("turn")?.jsonPrimitive?.contentOrNull.orEmpty(),
                text = data?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
            )

            "input.transcript.done", "input.transcript.revised" -> MossServerEvent.InputTranscriptDone(
                turn = data?.get("turn")?.jsonPrimitive?.contentOrNull.orEmpty(),
                text = data?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
            )

            "output.transcript.updated" -> MossServerEvent.OutputTranscriptUpdated(
                runId = data?.get("run_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                turnId = data?.get("turn_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                text = data?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
            )

            "output.transcript.done" -> MossServerEvent.OutputTranscriptDone(
                runId = data?.get("run_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                turnId = data?.get("turn_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                text = data?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
            )

            "response.created" -> MossServerEvent.ResponseCreated(
                runId = data?.get("run_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                turnId = data?.get("turn_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                kind = data?.get("kind")?.jsonPrimitive?.contentOrNull ?: "speech"
            )

            "response.audio.started" -> MossServerEvent.ResponseAudioStarted(
                runId = data?.get("run_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                turnId = data?.get("turn_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                kind = data?.get("kind")?.jsonPrimitive?.contentOrNull ?: "speech"
            )

            "response.audio.context" -> MossServerEvent.ResponseAudioContext(
                runId = data?.get("run_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                turnId = data?.get("turn_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                chunkId = data?.get("chunk_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                durationMs = data?.get("duration_ms")?.jsonPrimitive?.doubleOrNull?.toLong() ?: 0L
            )

            "response.audio.done" -> MossServerEvent.ResponseAudioDone(
                runId = data?.get("run_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                turnId = data?.get("turn_id")?.jsonPrimitive?.contentOrNull.orEmpty()
            )

            "response.audio.stop" -> MossServerEvent.ResponseAudioStop(
                runId = data?.get("run_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                turnId = data?.get("turn_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                reason = data?.get("reason")?.jsonPrimitive?.contentOrNull ?: "barge_in"
            )

            "response.ended" -> MossServerEvent.ResponseEnded(
                runId = data?.get("run_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                turnId = data?.get("turn_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                status = data?.get("status")?.jsonPrimitive?.contentOrNull ?: "completed"
            )

            "response.interrupted" -> MossServerEvent.ResponseInterrupted(
                runId = data?.get("run_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                turnId = data?.get("turn_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                heardText = data?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty(),
                reason = data?.get("reason")?.jsonPrimitive?.contentOrNull ?: "interrupted"
            )

            "response.function_call_arguments.done" -> MossServerEvent.FunctionCallDone(
                callId = data?.get("call_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                name = data?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty(),
                argumentsJson = data?.get("arguments")?.jsonPrimitive?.contentOrNull ?: "{}",
                taskId = data?.get("task_id")?.jsonPrimitive?.contentOrNull
            )

            "session.delegation.created" -> {
                val delObj = data?.get("delegation") as? JsonObject
                val ctxArr = data?.get("context") as? JsonArray
                val ctxLines = ctxArr?.mapNotNull { elem ->
                    val o = elem as? JsonObject ?: return@mapNotNull null
                    val role = o["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val content = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (content.isNotBlank()) "$role: $content" else null
                }.orEmpty()
                MossServerEvent.DelegationCreated(
                    delegationId = delObj?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                    objective = data?.get("objective")?.jsonPrimitive?.contentOrNull.orEmpty(),
                    purpose = data?.get("purpose")?.jsonPrimitive?.contentOrNull ?: "task",
                    contextSummary = ctxLines.joinToString("\n")
                )
            }

            "session.delegation.cancelled" -> MossServerEvent.DelegationCancelled(
                delegationId = data?.get("delegation_id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                reason = data?.get("reason")?.jsonPrimitive?.contentOrNull ?: "cancelled"
            )

            "conversation.item.created" -> {
                val itemObj = data?.get("item") as? JsonObject
                MossServerEvent.ConversationItemCreated(
                    itemId = itemObj?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                    callId = itemObj?.get("call_id")?.jsonPrimitive?.contentOrNull
                )
            }

            "session.closing" -> MossServerEvent.SessionClosing(
                reason = data?.get("reason")?.jsonPrimitive?.contentOrNull.orEmpty(),
                canReconnect = data?.get("reconnect")?.jsonPrimitive?.booleanOrNull ?: true
            )

            "session.closed" -> {
                val usage = data?.get("usage") as? JsonObject
                MossServerEvent.SessionClosed(
                    totalDurationMs = usage?.get("total_duration_ms")?.jsonPrimitive?.longOrNull ?: 0L,
                    videoDurationMs = usage?.get("video_duration_ms")?.jsonPrimitive?.longOrNull ?: 0L
                )
            }

            "pong" -> MossServerEvent.Pong(
                clientTimestamp = data?.get("client_timestamp")?.jsonPrimitive?.longOrNull ?: 0L
            )

            "error" -> {
                val errObj = data?.get("error") as? JsonObject
                MossServerEvent.ProtocolError(
                    code = errObj?.get("code")?.jsonPrimitive?.contentOrNull ?: "unknown_error",
                    message = errObj?.get("message")?.jsonPrimitive?.contentOrNull ?: rawJson.take(240)
                )
            }

            else -> MossServerEvent.UnknownEvent(action, rawJson)
        }
    }

    private fun buildDefaultAgentTools(): JsonArray = buildJsonArray {
        add(
            buildJsonObject {
                put("type", "function")
                put("name", "execute_phone_task")
                put("description", "在 Android 手机后台异步执行一个多步操作任务（如查资料、写草稿、打开设置、计算等），执行期间你仍可继续与用户语音交流。")
                put(
                    "parameters",
                    buildJsonObject {
                        put("type", "object")
                        put(
                            "properties",
                            buildJsonObject {
                                put(
                                    "instruction",
                                    buildJsonObject {
                                        put("type", "string")
                                        put("description", "清晰完整的中文操作目标")
                                    }
                                )
                            }
                        )
                        put("required", buildJsonArray { add(JsonPrimitive("instruction")) })
                    }
                )
            }
        )
        add(
            buildJsonObject {
                put("type", "function")
                put("name", "update_phone_task")
                put("description", "用户中途改口时，立即冻结旧的手机操作任务并改执行新的操作目标。")
                put(
                    "parameters",
                    buildJsonObject {
                        put("type", "object")
                        put(
                            "properties",
                            buildJsonObject {
                                put(
                                    "new_instruction",
                                    buildJsonObject {
                                        put("type", "string")
                                        put("description", "新的操作目标")
                                    }
                                )
                            }
                        )
                        put("required", buildJsonArray { add(JsonPrimitive("new_instruction")) })
                    }
                )
            }
        )
        add(
            buildJsonObject {
                put("type", "function")
                put("name", "stop_phone_task")
                put("description", "用户要求停止或取消手机后台操作时，立即冻结当前任务。")
                put(
                    "parameters",
                    buildJsonObject {
                        put("type", "object")
                        put(
                            "properties",
                            buildJsonObject {
                                put(
                                    "reason",
                                    buildJsonObject {
                                        put("type", "string")
                                        put("description", "停止原因")
                                    }
                                )
                            }
                        )
                    }
                )
            }
        )
    }
}

sealed interface MossServerEvent {
    data class SessionAttached(
        val sessionId: String,
        val delegationMode: String,
        val model: String
    ) : MossServerEvent

    data class SessionUpdated(val errorMessage: String?) : MossServerEvent

    data class MediaConfigured(
        val outputSampleRate: Int,
        val negotiatedVideoCodec: String?,
        val errorMessage: String?
    ) : MossServerEvent

    data object InputSpeechStarted : MossServerEvent
    data object InputSpeechStopped : MossServerEvent
    data class InputTranscriptUpdated(val turn: String, val text: String) : MossServerEvent
    data class InputTranscriptDone(val turn: String, val text: String) : MossServerEvent
    data class OutputTranscriptUpdated(val runId: String, val turnId: String, val text: String) : MossServerEvent
    data class OutputTranscriptDone(val runId: String, val turnId: String, val text: String) : MossServerEvent
    data class ResponseCreated(val runId: String, val turnId: String, val kind: String) : MossServerEvent
    data class ResponseAudioStarted(val runId: String, val turnId: String, val kind: String) : MossServerEvent
    data class ResponseAudioContext(
        val runId: String,
        val turnId: String,
        val chunkId: String,
        val durationMs: Long
    ) : MossServerEvent
    data class ResponseAudioDone(val runId: String, val turnId: String) : MossServerEvent
    data class ResponseAudioStop(val runId: String, val turnId: String, val reason: String) : MossServerEvent
    data class ResponseEnded(val runId: String, val turnId: String, val status: String) : MossServerEvent
    data class ResponseInterrupted(
        val runId: String,
        val turnId: String,
        val heardText: String,
        val reason: String
    ) : MossServerEvent
    data class FunctionCallDone(
        val callId: String,
        val name: String,
        val argumentsJson: String,
        val taskId: String?
    ) : MossServerEvent
    data class DelegationCreated(
        val delegationId: String,
        val objective: String,
        val purpose: String,
        val contextSummary: String
    ) : MossServerEvent
    data class DelegationCancelled(
        val delegationId: String,
        val reason: String
    ) : MossServerEvent
    data class ConversationItemCreated(
        val itemId: String,
        val callId: String?
    ) : MossServerEvent
    data class SessionClosing(val reason: String, val canReconnect: Boolean) : MossServerEvent
    data class SessionClosed(val totalDurationMs: Long, val videoDurationMs: Long) : MossServerEvent
    data class Pong(val clientTimestamp: Long) : MossServerEvent
    data class ProtocolError(val code: String, val message: String) : MossServerEvent
    data class UnknownEvent(val action: String, val raw: String) : MossServerEvent
}
