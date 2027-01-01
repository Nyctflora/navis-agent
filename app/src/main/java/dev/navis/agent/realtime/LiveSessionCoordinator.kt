package dev.navis.agent.realtime

import android.content.Intent
import dev.navis.agent.coordinator.TaskCoordinator
import dev.navis.agent.coordinator.TaskStatus
import dev.navis.agent.planner.Planner
import dev.navis.agent.planner.TaskGoal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

enum class LiveConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ERROR
}

data class LiveTranscriptItem(
    val id: String,
    val role: String, // "user" | "assistant" | "system"
    val text: String,
    val timestampMs: Long,
    val isFinal: Boolean = true
)

data class LiveTelemetrySnapshot(
    val speechToAudioStopSamplesMs: List<Long> = emptyList(),
    val interruptToFreezeSamplesMs: List<Long> = emptyList(),
    val oldTaskActionsAfterStopCount: Int = 0,
    val reconnectCount: Int = 0,
    val muteToggleCount: Int = 0,
    val screenStopCount: Int = 0,
    val systemScreenRevokeCount: Int = 0,
    val droppedVideoFrames: Long = 0L
) {
    val speechStopP50Ms: Long? get() = percentile(speechToAudioStopSamplesMs, 0.50)
    val speechStopP95Ms: Long? get() = percentile(speechToAudioStopSamplesMs, 0.95)
    val freezeP50Ms: Long? get() = percentile(interruptToFreezeSamplesMs, 0.50)
    val freezeP95Ms: Long? get() = percentile(interruptToFreezeSamplesMs, 0.95)

    companion object {
        fun percentile(samples: List<Long>, p: Double): Long? {
            if (samples.isEmpty()) return null
            val sorted = samples.sorted()
            val idx = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
            return sorted[idx]
        }
    }
}

data class LiveSessionSnapshot(
    val connectionState: LiveConnectionState = LiveConnectionState.DISCONNECTED,
    val sessionId: String? = null,
    val modelName: String = "moss-live-1.1",
    val delegationMode: String = "none",
    val capabilityPathLabel: String = "未连接（等待协商委派路径）",
    val negotiatedVideoCodec: String? = null,
    val micEnabled: Boolean = false,
    val micMuted: Boolean = false,
    val screenSharing: Boolean = false,
    val assistantSpeaking: Boolean = false,
    val userSpeaking: Boolean = false,
    val activeDelegationId: String? = null,
    val activeToolCallId: String? = null,
    val statusDetail: String = "空闲",
    val lastError: String = "",
    val transcript: List<LiveTranscriptItem> = emptyList(),
    val telemetry: LiveTelemetrySnapshot = LiveTelemetrySnapshot()
)

data class LiveSessionParams(
    val wsUrl: String,
    val apiKey: String,
    val voiceId: String? = null,
    val allowMic: Boolean = true,
    val allowScreen: Boolean = false,
    val allowedPackages: Set<String> = emptySet(),
    val forbidSubmit: Boolean = true
)

/** 协调实时传输、音频、画面与后台任务。会话断开后不自动恢复被打断的动作。 */
class LiveSessionCoordinator(
    private val transport: RealtimeSessionTransport,
    private val audioController: RealtimeAudioController,
    private val screenController: RealtimeScreenController,
    private val taskCoordinator: TaskCoordinator,
    private val plannerFactory: () -> Planner,
    private val onForegroundServiceState: (micActive: Boolean, screenActive: Boolean) -> Unit = { _, _ -> },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val nanoClock: () -> Long = { System.nanoTime() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    companion object {
        private const val MAX_TRANSCRIPT_ITEMS = 80
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private val NAVIS_LIVE_PERSONA = """
            你是 Navis，运行在用户 Android / HyperOS 手机上的通用实时手机助手。
            你正在与用户进行实时全双工语音与屏幕协作。回答要简洁、自然、口语化、诚实。
            当用户要求你操作手机（如查资料、写便签草稿、打开设置、打开时钟、计算等）时，调用客户端委派或工具 execute_phone_task 交给后台执行器异步操作，同时继续陪伴交流；
            当用户中途喊停或改口时，立刻配合停止或调用 stop_phone_task / update_phone_task 切换目标；
            绝不编造未核实的执行结果，不主动触发发送、支付、删除等不可逆操作。
        """.trimIndent()
    }

    private val _state = MutableStateFlow(LiveSessionSnapshot())
    val state: StateFlow<LiveSessionSnapshot> = _state.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val stateLock = Any()

    private var activeParams: LiveSessionParams? = null
    private var lastSessionId: String? = null
    private var userRequestedDisconnect = AtomicBoolean(false)
    private var mediaTaggedEnabled = AtomicBoolean(false)
    private var videoNegotiated = AtomicBoolean(false)
    private var reconnectAttempt = AtomicInteger(0)
    private var pendingAudioContext: MossServerEvent.ResponseAudioContext? = null
    private var pendingToolResultCallId: String? = null
    private var lastReportedTaskStatus: TaskStatus? = null
    private var lastReportedTaskStep: String = ""
    private val speechStartNano = AtomicLong(0L)
    private var reconnectJob: Job? = null
    private var taskObserverJob: Job? = null
    private var messageSeq = AtomicLong(0L)

    init {
        observeTaskCoordinatorProgress()
    }

    fun connect(params: LiveSessionParams) {
        if (params.wsUrl.isBlank() || params.apiKey.isBlank()) {
            updateState {
                it.copy(
                    connectionState = LiveConnectionState.ERROR,
                    lastError = "请在设置中配置实时对话。"
                )
            }
            return
        }
        reconnectJob?.cancel()
        userRequestedDisconnect.set(false)
        reconnectAttempt.set(0)
        mediaTaggedEnabled.set(false)
        videoNegotiated.set(false)
        activeParams = params
        lastSessionId = null

        updateState {
            it.copy(
                connectionState = LiveConnectionState.CONNECTING,
                statusDetail = "正在连接 MOSS-Live 1.1 实时会话…",
                lastError = ""
            )
        }
        openWebSocket(params, resumeSessionId = null)
    }

    fun disconnect(reason: String = "用户结束实时会话") {
        userRequestedDisconnect.set(true)
        reconnectJob?.cancel()
        activeParams = null
        stopScreenSharingInternal(notifyServer = true, incrementUserCount = false)
        audioController.stopCapture()
        audioController.stopPlaybackImmediately("session_disconnect")
        runCatching { transport.sendText(MossLiveProtocol.sessionClose()) }
        transport.close(1000, "user_close")
        onForegroundServiceState(false, false)

        updateState {
            it.copy(
                connectionState = LiveConnectionState.DISCONNECTED,
                micEnabled = false,
                screenSharing = false,
                assistantSpeaking = false,
                userSpeaking = false,
                activeDelegationId = null,
                statusDetail = reason
            )
        }
        appendTranscript("system", reason)
    }

    fun toggleMute(): Boolean {
        val nextMuted = !audioController.isMuted
        setMuted(nextMuted)
        return nextMuted
    }

    fun setMuted(muted: Boolean) {
        audioController.setMuted(muted)
        if (_state.value.connectionState == LiveConnectionState.CONNECTED) {
            transport.sendText(MossLiveProtocol.micState(!muted))
        }
        updateState {
            it.copy(
                micMuted = muted,
                statusDetail = if (muted) "麦克风已静音（会话保持在线）" else "麦克风已取消静音",
                telemetry = it.telemetry.copy(muteToggleCount = it.telemetry.muteToggleCount + 1)
            )
        }
    }

    fun startScreenSharing(resultCode: Int, permissionData: Intent): Boolean {
        val params = activeParams
        if (_state.value.connectionState != LiveConnectionState.CONNECTED || params == null) {
            updateState { it.copy(lastError = "请先连接实时会话再开启看屏") }
            return false
        }
        if (!params.allowScreen) {
            updateState { it.copy(lastError = "已关闭“允许屏幕共享传输”许可，请在“模型”页开启") }
            return false
        }
        onForegroundServiceState(_state.value.micEnabled, true)

        val started = screenController.startSharing(
            resultCode = resultCode,
            permissionData = permissionData,
            sampleClockProvider = { audioController.samplesSent16k },
            onEncodedFrame = { frame ->
                if (_state.value.screenSharing && mediaTaggedEnabled.get()) {
                    val pkt = MossLiveProtocol.encodeTaggedScreenVideoFrame(
                        sampleClock16k = frame.sampleClock16k,
                        isKeyframe = frame.isKeyframe,
                        annexBData = frame.annexBBytes
                    )
                    transport.sendBinary(pkt, isDroppableVideo = true)
                    val dropped = transport.droppedFramesCount + screenController.droppedFrames
                    if (dropped != _state.value.telemetry.droppedVideoFrames) {
                        updateState { s -> s.copy(telemetry = s.telemetry.copy(droppedVideoFrames = dropped)) }
                    }
                }
            },
            onRevokedBySystem = { reason ->
                onSystemScreenProjectionRevoked(reason)
            }
        )

        if (!started) {
            onForegroundServiceState(_state.value.micEnabled, false)
            updateState { it.copy(lastError = "屏幕共享初始化失败（MediaProjection 或 H.264 编码器不可用）") }
            return false
        }

        if (videoNegotiated.get()) {
            transport.sendText(MossLiveProtocol.videoState(source = "screen", enabled = true))
        }
        updateState {
            it.copy(
                screenSharing = true,
                statusDetail = "实时看屏已开启（H.264 低延迟流，过期帧自动丢弃）",
                lastError = ""
            )
        }
        appendTranscript("system", "已开启屏幕共享")
        return true
    }

    fun stopScreenSharing() {
        stopScreenSharingInternal(notifyServer = true, incrementUserCount = true)
        appendTranscript("system", "已关闭屏幕共享（语音会话保持连接）")
    }

    /** 系统撤销画面权限时通知服务端并更新本地采集状态。 */
    fun onSystemScreenProjectionRevoked(reason: String = "系统已终止屏幕共享") {
        stopScreenSharingInternal(notifyServer = true, incrementUserCount = false)
        updateState {
            it.copy(
                screenSharing = false,
                statusDetail = "$reason（语音会话继续运行）",
                telemetry = it.telemetry.copy(
                    systemScreenRevokeCount = it.telemetry.systemScreenRevokeCount + 1
                )
            )
        }
        appendTranscript("system", "$reason，已自动降级为纯语音模式")
    }

    /** 用户打断时优先清空播放队列，再同步远端回执。 */
    fun interruptAssistantSpeech(reason: String = "user_barge_in"): Long {
        val startNano = speechStartNano.getAndSet(0L).takeIf { it > 0L } ?: nanoClock()
        val stopReport = audioController.stopPlaybackImmediately(reason)
        val totalStopMs = ((nanoClock() - startNano) / 1_000_000L).coerceAtLeast(stopReport.stopLatencyMs)

        if (_state.value.connectionState == LiveConnectionState.CONNECTED) {
            if (!stopReport.stoppedRunId.isNullOrBlank() && !stopReport.stoppedTurnId.isNullOrBlank()) {
                transport.sendText(
                    MossLiveProtocol.playbackStopped(
                        runId = stopReport.stoppedRunId,
                        turnId = stopReport.stoppedTurnId,
                        playedAudioMs = stopReport.playedAudioMs,
                        reason = reason
                    )
                )
                transport.sendText(MossLiveProtocol.responseCancel(runId = stopReport.stoppedRunId))
            } else {
                transport.sendText(MossLiveProtocol.responseCancel())
            }
        }

        updateState {
            it.copy(
                assistantSpeaking = false,
                statusDetail = "已打断播报（停播耗时 ${totalStopMs} ms）",
                telemetry = it.telemetry.copy(
                    speechToAudioStopSamplesMs = (it.telemetry.speechToAudioStopSamplesMs + totalStopMs).takeLast(50)
                )
            )
        }
        return totalStopMs
    }

    /** 冻结运行中的手机任务并停止旧委派。 */
    fun freezeActivePhoneTask(reason: String = "实时会话打断并冻结后台任务"): Long {
        val t0 = nanoClock()
        val prevDelegation = _state.value.activeDelegationId
        taskCoordinator.stop(reason)
        val freezeMs = ((nanoClock() - t0) / 1_000_000L).coerceAtLeast(0L)
        val lateDispatched = taskCoordinator.state.value.dispatchedAfterStopCount

        if (!prevDelegation.isNullOrBlank() && _state.value.connectionState == LiveConnectionState.CONNECTED) {
            transport.sendText(MossLiveProtocol.delegationCancel(prevDelegation))
        }

        updateState {
            it.copy(
                activeDelegationId = null,
                statusDetail = "后台执行已冻结（耗时 ${freezeMs} ms）",
                telemetry = it.telemetry.copy(
                    interruptToFreezeSamplesMs = (it.telemetry.interruptToFreezeSamplesMs + freezeMs).takeLast(50),
                    oldTaskActionsAfterStopCount = it.telemetry.oldTaskActionsAfterStopCount + lateDispatched
                )
            )
        }
        appendTranscript("system", "$reason（冻结耗时 ${freezeMs} ms）")
        return freezeMs
    }

    /** 用户修改指令时建立新修订，使旧任务的迟到响应失效。 */
    fun reviseActivePhoneTask(newInstruction: String, delegationId: String? = null): Long {
        val t0 = nanoClock()
        val goal = buildTaskGoal(newInstruction)
        val currentStatus = taskCoordinator.state.value.status
        val isActive = currentStatus.active

        if (isActive) {
            taskCoordinator.updateGoal(goal, plannerFactory())
        } else {
            taskCoordinator.startTask(goal, plannerFactory())
        }
        val freezeMs = ((nanoClock() - t0) / 1_000_000L).coerceAtLeast(0L)
        val lateDispatched = taskCoordinator.state.value.dispatchedAfterStopCount

        updateState {
            it.copy(
                activeDelegationId = delegationId ?: it.activeDelegationId,
                statusDetail = "已切换新任务目标（冻结旧任务耗时 ${freezeMs} ms）",
                telemetry = it.telemetry.copy(
                    interruptToFreezeSamplesMs = (it.telemetry.interruptToFreezeSamplesMs + freezeMs).takeLast(50),
                    oldTaskActionsAfterStopCount = it.telemetry.oldTaskActionsAfterStopCount + lateDispatched
                )
            )
        }
        appendTranscript("system", "改口切换任务：$newInstruction（冻结耗时 ${freezeMs} ms）")
        return freezeMs
    }

    /** 把用户输入的文本作为当前会话中的一条消息。 */
    fun sendTextUtterance(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        appendTranscript("user", clean)

        if (_state.value.assistantSpeaking) {
            interruptAssistantSpeech("user_text_barge_in")
        }

        if (_state.value.connectionState == LiveConnectionState.CONNECTED) {
            transport.sendText(MossLiveProtocol.conversationItemText("user", clean))
            transport.sendText(MossLiveProtocol.responseCreateInstructions("简洁回应用户刚才的消息：$clean", interrupt = true))
        }
    }

    /** 持续视频不可用时允许单帧图像输入。 */
    fun sendScreenSnapshotFallback(caption: String, jpegBase64: String): Boolean {
        if (_state.value.connectionState != LiveConnectionState.CONNECTED) return false
        return transport.sendText(MossLiveProtocol.conversationItemImage(caption, jpegBase64))
    }

    /** 网络中断与主动结束分开处理，只有前者可以重连。 */
    fun handleNetworkDrop(reason: String = "network_disconnected") {
        onTransportDisconnected(-1, reason, null)
    }

    private fun openWebSocket(params: LiveSessionParams, resumeSessionId: String?) {
        transport.connect(
            wsUrl = params.wsUrl,
            apiKey = params.apiKey,
            listener = object : RealtimeTransportListener {
                override fun onConnected() {
                    transport.sendText(
                        MossLiveProtocol.attachSession(
                            sessionId = resumeSessionId,
                            memoryScope = "session",
                            delegationType = "client"
                        )
                    )
                }

                override fun onTextMessage(text: String) {
                    handleServerEvent(MossLiveProtocol.parseServerEvent(text))
                }

                override fun onBinaryMessage(bytes: ByteArray) {
                    val ctx = pendingAudioContext
                    pendingAudioContext = null
                    if (ctx != null && bytes.isNotEmpty()) {
                        audioController.enqueuePlaybackChunk(
                            AudioPlaybackChunk(
                                runId = ctx.runId,
                                turnId = ctx.turnId,
                                chunkId = ctx.chunkId,
                                durationMs = ctx.durationMs,
                                pcmBytes = bytes
                            )
                        )
                    }
                }

                override fun onDisconnected(code: Int, reason: String, failure: Throwable?) {
                    onTransportDisconnected(code, reason, failure)
                }
            }
        )
    }

    private fun handleServerEvent(event: MossServerEvent) {
        val params = activeParams
        when (event) {
            is MossServerEvent.SessionAttached -> {
                val isResumed = lastSessionId != null && lastSessionId == event.sessionId
                lastSessionId = event.sessionId
                reconnectAttempt.set(0)

                val pathLabel = if (event.delegationMode == "client") {
                    "MOSS-Live 1.1 原生 client 委派 + 本地 DeepSeek/无障碍执行器"
                } else {
                    "本地会话协调器转交 DeepSeek/无障碍规划器（服务端 delegation=${event.delegationMode}）"
                }

                transport.sendText(MossLiveProtocol.mediaModeTaggedV1())
                mediaTaggedEnabled.set(true)
                transport.sendText(
                    MossLiveProtocol.mediaConfigure(
                        outputSampleRate = MossLiveProtocol.OUTPUT_AUDIO_SAMPLE_RATE,
                        enableVideoStream = true
                    )
                )
                params?.voiceId?.takeIf { it.isNotBlank() }?.let { vid ->
                    transport.sendText(MossLiveProtocol.changeVoice(vid))
                }
                transport.sendText(MossLiveProtocol.sessionUpdate(NAVIS_LIVE_PERSONA, registerTools = true))

                updateState {
                    it.copy(
                        connectionState = LiveConnectionState.CONNECTED,
                        sessionId = event.sessionId,
                        modelName = event.model.ifBlank { "moss-live-1.1" },
                        delegationMode = event.delegationMode,
                        capabilityPathLabel = pathLabel,
                        statusDetail = if (isResumed) "已断网重连并核对任务状态" else "实时会话已就绪",
                        lastError = ""
                    )
                }

                // 重连后重新核对后台任务状态。
                if (isResumed) {
                    val taskSnap = taskCoordinator.state.value
                    val syncMsg = "连接已恢复。当前本地手机任务状态：${taskSnap.status.name}，阶段：${taskSnap.currentStepLabel}，最后核实：${taskSnap.lastVerifiedSummary}"
                    transport.sendText(
                        MossLiveProtocol.thinkingAppend(
                            content = syncMsg,
                            delegationId = _state.value.activeDelegationId
                        )
                    )
                    appendTranscript("system", "重连成功，已重新核对本地任务状态（${taskSnap.status.name}）")
                } else {
                    appendTranscript("system", "已连接 ${event.model.ifBlank { "moss-live-1.1" }}（$pathLabel）")
                }
            }

            is MossServerEvent.MediaConfigured -> {
                if (!event.errorMessage.isNullOrBlank()) {
                    updateState { it.copy(lastError = "媒体协商失败：${event.errorMessage}") }
                    return
                }
                videoNegotiated.set(!event.negotiatedVideoCodec.isNullOrBlank())

                audioController.startPlayback(
                    sampleRateHz = event.outputSampleRate,
                    onChunkCompleted = { runId, turnId, chunkId ->
                        transport.sendText(MossLiveProtocol.playbackChunkCompleted(runId, turnId, chunkId))
                    },
                    onRunDrained = { runId, turnId ->
                        transport.sendText(MossLiveProtocol.playbackCompleted(runId, turnId))
                        updateState { it.copy(assistantSpeaking = false) }
                    }
                )

                var micStarted = false
                if (params?.allowMic == true) {
                    onForegroundServiceState(true, _state.value.screenSharing)
                    micStarted = audioController.startCapture { pcm16k ->
                        if (_state.value.connectionState == LiveConnectionState.CONNECTED) {
                            val frame = if (mediaTaggedEnabled.get()) {
                                MossLiveProtocol.encodeTaggedAudioFrame(pcm16k)
                            } else {
                                pcm16k
                            }
                            transport.sendBinary(frame, isDroppableVideo = false)
                        }
                    }
                    if (micStarted) {
                        transport.sendText(MossLiveProtocol.micState(!audioController.isMuted))
                    } else {
                        onForegroundServiceState(false, _state.value.screenSharing)
                    }
                }

                if (_state.value.screenSharing && videoNegotiated.get()) {
                    transport.sendText(MossLiveProtocol.videoState("screen", true))
                }

                updateState {
                    it.copy(
                        negotiatedVideoCodec = event.negotiatedVideoCodec,
                        micEnabled = micStarted,
                        statusDetail = if (micStarted) {
                            "全双工语音已开启（16kHz 上行 / ${event.outputSampleRate / 1000}kHz 下行）"
                        } else {
                            "会话已就绪（麦克风未开启或无录音权限）"
                        }
                    )
                }
            }

            is MossServerEvent.SessionUpdated -> {
                if (!event.errorMessage.isNullOrBlank()) {
                    updateState { it.copy(lastError = "会话配置告警：${event.errorMessage}") }
                }
            }

            MossServerEvent.InputSpeechStarted -> {
                speechStartNano.set(nanoClock())
                updateState { it.copy(userSpeaking = true) }
                if (_state.value.assistantSpeaking || audioController.isPlayingAudio) {
                    interruptAssistantSpeech("input_speech_barge_in")
                }
            }

            MossServerEvent.InputSpeechStopped -> {
                updateState { it.copy(userSpeaking = false) }
            }

            is MossServerEvent.InputTranscriptUpdated -> {
                upsertTranscript(id = "user-${event.turn.ifBlank { "live" }}", role = "user", text = event.text, isFinal = false)
            }

            is MossServerEvent.InputTranscriptDone -> {
                upsertTranscript(id = "user-${event.turn.ifBlank { messageSeq.incrementAndGet().toString() }}", role = "user", text = event.text, isFinal = true)
            }

            is MossServerEvent.OutputTranscriptUpdated -> {
                upsertTranscript(id = "asst-${event.runId.ifBlank { "live" }}", role = "assistant", text = event.text, isFinal = false)
            }

            is MossServerEvent.OutputTranscriptDone -> {
                upsertTranscript(id = "asst-${event.runId.ifBlank { messageSeq.incrementAndGet().toString() }}", role = "assistant", text = event.text, isFinal = true)
            }

            is MossServerEvent.ResponseAudioStarted -> {
                updateState { it.copy(assistantSpeaking = true) }
            }

            is MossServerEvent.ResponseAudioContext -> {
                pendingAudioContext = event
            }

            is MossServerEvent.ResponseAudioDone -> {
                audioController.markServerAudioDone(event.runId, event.turnId)
            }

            is MossServerEvent.ResponseAudioStop -> {
                interruptAssistantSpeech(event.reason)
            }

            is MossServerEvent.ResponseInterrupted -> {
                if (_state.value.assistantSpeaking || audioController.isPlayingAudio) {
                    interruptAssistantSpeech(event.reason)
                }
                if (event.heardText.isNotBlank()) {
                    upsertTranscript(
                        id = "asst-${event.runId.ifBlank { messageSeq.incrementAndGet().toString() }}",
                        role = "assistant",
                        text = "${event.heardText}（已打断）",
                        isFinal = true
                    )
                }
            }

            is MossServerEvent.ResponseEnded -> {
                if (!audioController.isPlayingAudio) {
                    updateState { it.copy(assistantSpeaking = false) }
                }
            }

            is MossServerEvent.DelegationCreated -> {
                handleDelegationCreated(event)
            }

            is MossServerEvent.DelegationCancelled -> {
                if (_state.value.activeDelegationId == event.delegationId || _state.value.activeDelegationId != null) {
                    freezeActivePhoneTask("服务端取消委派 (${event.reason})")
                }
            }

            is MossServerEvent.FunctionCallDone -> {
                handleFunctionCall(event)
            }

            is MossServerEvent.ConversationItemCreated -> {
                val pendingId = pendingToolResultCallId
                if (pendingId != null && event.callId == pendingId) {
                    pendingToolResultCallId = null
                    transport.sendText(MossLiveProtocol.responseCreateForToolCalls(listOf(pendingId)))
                }
            }

            is MossServerEvent.SessionClosing -> {
                appendTranscript("system", "服务端提示会话即将关闭：${event.reason}")
                if (!event.canReconnect) {
                    lastSessionId = null
                }
            }

            is MossServerEvent.SessionClosed -> {
                appendTranscript("system", "会话已结束（总时长 ${event.totalDurationMs} ms，视频 ${event.videoDurationMs} ms）")
            }

            is MossServerEvent.ProtocolError -> {
                updateState { it.copy(lastError = "MOSS-Live 错误 (${event.code})：${event.message}") }
            }

            else -> Unit
        }
    }

    private fun handleDelegationCreated(event: MossServerEvent.DelegationCreated) {
        val objective = event.objective.trim()
        if (objective.isEmpty()) return

        val delegationId = event.delegationId
        val wasRunning = taskCoordinator.state.value.status == TaskStatus.RUNNING
        if (wasRunning) {
            reviseActivePhoneTask(objective, delegationId = delegationId)
        } else {
            val goal = buildTaskGoal(objective)
            updateState {
                it.copy(
                    activeDelegationId = delegationId,
                    statusDetail = "收到实时委派任务，正在后台异步执行…"
                )
            }
            appendTranscript("system", "收到后台委派 [$delegationId]：$objective")
            taskCoordinator.startTask(goal, plannerFactory())
        }

        transport.sendText(
            MossLiveProtocol.commentaryAppend(
                content = "好的，我已经在手机后台开始处理：$objective，执行期间我们可以继续聊天。",
                delegationId = delegationId,
                status = "in_progress"
            )
        )
    }

    private fun handleFunctionCall(event: MossServerEvent.FunctionCallDone) {
        val args = runCatching { json.parseToJsonElement(event.argumentsJson).jsonObject }.getOrNull()
        val outputText = when (event.name) {
            "execute_phone_task" -> {
                val instruction = args?.get("instruction")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (instruction.isEmpty()) {
                    "{\"ok\":false,\"error\":\"缺少操作指令\"}"
                } else {
                    val goal = buildTaskGoal(instruction)
                    updateState { it.copy(activeToolCallId = event.callId) }
                    taskCoordinator.startTask(goal, plannerFactory())
                    appendTranscript("system", "工具调用 execute_phone_task：$instruction")
                    "{\"ok\":true,\"status\":\"started\",\"instruction\":\"$instruction\"}"
                }
            }

            "update_phone_task" -> {
                val newInst = args?.get("new_instruction")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (newInst.isEmpty()) {
                    "{\"ok\":false,\"error\":\"缺少新目标\"}"
                } else {
                    val freezeMs = reviseActivePhoneTask(newInst)
                    "{\"ok\":true,\"status\":\"revised\",\"freeze_ms\":$freezeMs,\"new_instruction\":\"$newInst\"}"
                }
            }

            "stop_phone_task" -> {
                val reason = args?.get("reason")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    .ifBlank { "用户语音要求停止手机任务" }
                val freezeMs = freezeActivePhoneTask(reason)
                "{\"ok\":true,\"status\":\"stopped\",\"freeze_ms\":$freezeMs}"
            }

            else -> "{\"ok\":false,\"error\":\"unknown_tool:${event.name}\"}"
        }

        pendingToolResultCallId = event.callId
        transport.sendText(MossLiveProtocol.conversationFunctionOutput(event.callId, outputText))
    }

    private fun observeTaskCoordinatorProgress() {
        taskObserverJob?.cancel()
        taskObserverJob = scope.launch {
            taskCoordinator.state.collect { snap ->
                val curLive = _state.value
                val delegationId = curLive.activeDelegationId
                if (curLive.connectionState != LiveConnectionState.CONNECTED) {
                    lastReportedTaskStatus = snap.status
                    lastReportedTaskStep = snap.currentStepLabel
                    return@collect
                }
                if (snap.taskId.isBlank()) return@collect

                val statusChanged = snap.status != lastReportedTaskStatus
                val stepChanged = snap.currentStepLabel != lastReportedTaskStep
                lastReportedTaskStatus = snap.status
                lastReportedTaskStep = snap.currentStepLabel

                when (snap.status) {
                    TaskStatus.RUNNING -> {
                        if (stepChanged && delegationId != null) {
                            transport.sendText(
                                MossLiveProtocol.thinkingAppend(
                                    content = "后台步骤 ${snap.stepsExecuted}：${snap.currentStepLabel}",
                                    delegationId = delegationId,
                                    status = "in_progress"
                                )
                            )
                        }
                    }

                    TaskStatus.COMPLETED -> {
                        if (statusChanged) {
                            val summary = snap.stopOrCompletionReason.ifBlank { snap.lastVerifiedSummary }
                            if (delegationId != null) {
                                transport.sendText(
                                    MossLiveProtocol.commentaryAppend(
                                        content = "任务已完成并独立核实：$summary",
                                        delegationId = delegationId,
                                        status = "completed"
                                    )
                                )
                                updateState { it.copy(activeDelegationId = null) }
                            } else {
                                transport.sendText(
                                    MossLiveProtocol.responseCreateInstructions(
                                        instructions = "用一句自然的中文告知用户后台任务已完成并已核实：$summary",
                                        interrupt = false
                                    )
                                )
                            }
                            appendTranscript("system", "后台任务完成：$summary")
                        }
                    }

                    TaskStatus.PARTIAL_COMPLETED,
                    TaskStatus.FAILED -> {
                        if (statusChanged) {
                            val reason = snap.stopOrCompletionReason.ifBlank { snap.currentStepLabel }
                            if (delegationId != null) {
                                transport.sendText(
                                    MossLiveProtocol.commentaryAppend(
                                        content = "后台任务未完全通过复核：$reason",
                                        delegationId = delegationId,
                                        status = "failed"
                                    )
                                )
                                updateState { it.copy(activeDelegationId = null) }
                            }
                            appendTranscript("system", "后台任务异常：$reason")
                        }
                    }

                    TaskStatus.WAITING_USER_CHOICE,
                    TaskStatus.WAITING_USER_CONFIRMATION,
                    TaskStatus.WAITING_USER_TAKEOVER -> {
                        if (statusChanged) {
                            val promptMsg = snap.pendingChoice?.question
                                ?: snap.pendingConfirmation?.consequenceSummary
                                ?: snap.takeoverPrompt?.reason
                                ?: snap.stopOrCompletionReason
                            if (delegationId != null) {
                                transport.sendText(
                                    MossLiveProtocol.commentaryAppend(
                                        content = "需要用户确认或接管：$promptMsg",
                                        delegationId = delegationId,
                                        status = "in_progress"
                                    )
                                )
                            }
                        }
                    }

                    else -> Unit
                }
            }
        }
    }

    private fun onTransportDisconnected(code: Int, reason: String, failure: Throwable?) {
        audioController.stopPlaybackImmediately("transport_disconnected")
        if (userRequestedDisconnect.get()) return

        val params = activeParams ?: return
        val attempt = reconnectAttempt.incrementAndGet()
        if (attempt > MAX_RECONNECT_ATTEMPTS) {
            stopScreenSharingInternal(notifyServer = false, incrementUserCount = false)
            audioController.stopCapture()
            onForegroundServiceState(false, false)
            updateState {
                it.copy(
                    connectionState = LiveConnectionState.ERROR,
                    micEnabled = false,
                    assistantSpeaking = false,
                    statusDetail = "断网重连超过上限",
                    lastError = "连接断开 ($code)：$reason"
                )
            }
            return
        }

        val backoffMs = (350L * (1L shl (attempt - 1).coerceAtMost(4))).coerceAtMost(4_000L)
        updateState {
            it.copy(
                connectionState = LiveConnectionState.RECONNECTING,
                assistantSpeaking = false,
                statusDetail = "网络波动，${backoffMs}ms 后自动重连（第 $attempt/$MAX_RECONNECT_ATTEMPTS 次）…",
                lastError = reason,
                telemetry = it.telemetry.copy(reconnectCount = it.telemetry.reconnectCount + 1)
            )
        }
        appendTranscript("system", "连接中断（$reason），正在自动重连…")

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(backoffMs)
            if (!userRequestedDisconnect.get()) {
                openWebSocket(params, resumeSessionId = lastSessionId)
            }
        }
    }

    private fun stopScreenSharingInternal(notifyServer: Boolean, incrementUserCount: Boolean) {
        val wasSharing = screenController.isSharing || _state.value.screenSharing
        screenController.stopSharing()
        if (wasSharing && notifyServer && _state.value.connectionState == LiveConnectionState.CONNECTED) {
            transport.sendText(MossLiveProtocol.videoState(source = "screen", enabled = false))
        }
        if (wasSharing) {
            onForegroundServiceState(_state.value.micEnabled, false)
        }
        updateState {
            it.copy(
                screenSharing = false,
                statusDetail = if (incrementUserCount) "屏幕共享已关闭" else it.statusDetail,
                telemetry = it.telemetry.copy(
                    screenStopCount = it.telemetry.screenStopCount + if (incrementUserCount) 1 else 0
                )
            )
        }
    }

    private fun buildTaskGoal(instruction: String): TaskGoal {
        val params = activeParams
        return TaskGoal(
            taskId = "live-task-${clockMs() % 100000}",
            title = "V0.3 实时会话委派任务",
            instruction = instruction,
            allowedPackages = params?.allowedPackages.orEmpty(),
            allowSubmit = !(params?.forbidSubmit ?: true),
            maxSteps = TaskGoal.DEFAULT_MAX_STEPS,
            maxExecutionTimeMs = TaskGoal.DEFAULT_MAX_EXECUTION_TIME_MS
        )
    }

    private fun appendTranscript(role: String, text: String) {
        if (text.isBlank()) return
        upsertTranscript(
            id = "$role-${messageSeq.incrementAndGet()}",
            role = role,
            text = text,
            isFinal = true
        )
    }

    private fun upsertTranscript(id: String, role: String, text: String, isFinal: Boolean) {
        if (text.isBlank()) return
        val item = LiveTranscriptItem(
            id = id,
            role = role,
            text = text,
            timestampMs = clockMs(),
            isFinal = isFinal
        )
        updateState { cur ->
            val list = cur.transcript.toMutableList()
            val idx = list.indexOfLast { it.id == id }
            if (idx >= 0) {
                list[idx] = item
            } else {
                list.add(item)
            }
            cur.copy(transcript = list.takeLast(MAX_TRANSCRIPT_ITEMS))
        }
    }

    private fun updateState(transform: (LiveSessionSnapshot) -> LiveSessionSnapshot) {
        synchronized(stateLock) {
            _state.value = transform(_state.value)
        }
    }
}
