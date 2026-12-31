package dev.navis.agent

import android.content.Intent
import dev.navis.agent.coordinator.TaskCoordinator
import dev.navis.agent.coordinator.TaskStatus
import dev.navis.agent.executor.ActionExecutor
import dev.navis.agent.executor.ExecutionContext
import dev.navis.agent.executor.ExecutionResult
import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.ObservationSource
import dev.navis.agent.perception.UiBounds
import dev.navis.agent.perception.UiNode
import dev.navis.agent.planner.AgentMode
import dev.navis.agent.planner.Planner
import dev.navis.agent.planner.PlannerInput
import dev.navis.agent.planner.PlannerOutput
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.policy.PolicyDecision
import dev.navis.agent.policy.PolicyEngine
import dev.navis.agent.protocol.ActionEnvelope
import dev.navis.agent.protocol.ActionExpectation
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.protocol.ProtocolErrorCode
import dev.navis.agent.protocol.ProtocolJson
import dev.navis.agent.providers.CloudParseOutcome
import dev.navis.agent.providers.CloudResponseParser
import dev.navis.agent.realtime.AudioPlaybackChunk
import dev.navis.agent.realtime.AudioStopReport
import dev.navis.agent.realtime.EncodedScreenFrame
import dev.navis.agent.realtime.LiveConnectionState
import dev.navis.agent.realtime.LiveSessionCoordinator
import dev.navis.agent.realtime.LiveSessionParams
import dev.navis.agent.realtime.MossLiveProtocol
import dev.navis.agent.realtime.MossServerEvent
import dev.navis.agent.realtime.OkHttpMossLiveTransport
import dev.navis.agent.realtime.RealtimeAudioController
import dev.navis.agent.realtime.RealtimeScreenController
import dev.navis.agent.realtime.RealtimeSessionTransport
import dev.navis.agent.realtime.RealtimeTransportListener
import dev.navis.agent.screen.ScreenCaptureResult
import dev.navis.agent.screen.ScreenSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Deterministic verification suite for V0.2+ (SCROLL_TO_FIND + CLICK-to-TAP fallback)
 * and V0.3 (MOSS-Live 1.1 WebSocket protocol, tagged-v1 binary framing, and 6x5 = 30
 * full-duplex interruption/reconnect/revocation acceptance rounds with P50/P95 latency checks).
 */
class V02PlusAndV03RealtimeAcceptanceTest {

    @Test
    fun scrollToFindProtocolAndPolicyGuard() {
        val listObs = ObservationSnapshot(
            observationId = "obs-list-1",
            timestampMs = 1000L,
            packageName = "dev.navis.fixture.catalog",
            windowId = 1,
            displayWidth = 1200,
            displayHeight = 2670,
            nodes = listOf(
                UiNode(
                    nodeId = "n_list",
                    role = "ScrollContainer",
                    className = "androidx.recyclerview.widget.RecyclerView",
                    isScrollable = true,
                    bounds = UiBounds(0, 300, 1200, 2400)
                )
            )
        )

        // Parse from cloud JSON
        val rawCloud = """
            {
              "decision": "ACTION",
              "rationale": "端侧快速定位蓝莓展并精准点击",
              "action": {
                "type": "SCROLL_TO_FIND",
                "containerNodeId": "n_list",
                "query": "蓝莓展",
                "exact": true,
                "autoClick": true,
                "maxPages": 8
              }
            }
        """.trimIndent()
        val parsed = CloudResponseParser.parse(rawCloud, listObs)
        assertTrue(parsed is CloudParseOutcome.Parsed)
        val propose = (parsed as CloudParseOutcome.Parsed).output as PlannerOutput.ProposeAction
        val seek = propose.action as AgentAction.ScrollToFind
        assertEquals("n_list", seek.containerNodeId)
        assertEquals("蓝莓展", seek.query)
        assertTrue(seek.exact)
        assertTrue(seek.autoClick)
        assertEquals(8, seek.maxPages)

        // Protocol roundtrip
        val env = ActionEnvelope(
            taskId = "t-seek",
            revision = 1L,
            stepId = "step-01",
            observationId = listObs.observationId,
            packageName = listObs.packageName,
            action = seek
        )
        val decoded = ProtocolJson.decodeEnvelope(ProtocolJson.encodeEnvelope(env))
        assertEquals(seek, decoded.action)

        // PolicyEngine approves valid SCROLL_TO_FIND
        val policy = PolicyEngine()
        val goal = TaskGoal(
            taskId = "t-seek",
            title = "Seek",
            instruction = "Find 蓝莓展",
            allowedPackages = setOf("dev.navis.fixture.catalog"),
            allowSubmit = false
        )
        val okDecision = policy.evaluate(env, goal, listObs, 1L, emptySet(), 20, 60_000L)
        assertEquals(PolicyDecision.Allowed, okDecision)

        // PolicyEngine blocks autoClick targeting prohibited side-effect keyword
        val dangerousEnv = env.copy(
            stepId = "step-02",
            action = seek.copy(query = "模拟发送", autoClick = true)
        )
        val denied = policy.evaluate(dangerousEnv, goal, listObs, 1L, emptySet(), 20, 60_000L)
        assertTrue(denied is PolicyDecision.Denied)
        assertEquals(ProtocolErrorCode.PROHIBITED_SIDE_EFFECT, (denied as PolicyDecision.Denied).errorCode)
    }

    @Test
    fun clickNoChangeAutomaticallyFallsBackToBoundedCenterTap() = runBlocking {
        var displayText = "0"
        val obsSeq = AtomicInteger(0)

        val observationSource = object : ObservationSource {
            override fun isConnected(): Boolean = true
            override suspend fun captureObservation(excludePackageName: String?): ObservationSnapshot {
                val id = "calc-obs-${obsSeq.incrementAndGet()}"
                return ObservationSnapshot(
                    observationId = id,
                    timestampMs = System.currentTimeMillis(),
                    packageName = "com.miui.calculator",
                    windowId = 7,
                    displayWidth = 1200,
                    displayHeight = 2670,
                    nodes = listOf(
                        UiNode(
                            nodeId = "n_expr",
                            role = "EditText",
                            className = "android.widget.EditText",
                            viewIdResourceName = "com.miui.calculator:id/expression",
                            text = displayText,
                            isEditable = true,
                            bounds = UiBounds(86, 972, 1114, 1168)
                        ),
                        UiNode(
                            nodeId = "n_digit_1",
                            role = "Text",
                            className = "android.widget.TextView",
                            viewIdResourceName = "com.miui.calculator:id/digit_1",
                            text = "1",
                            isClickable = true,
                            bounds = UiBounds(88, 2039, 317, 2268)
                        )
                    )
                )
            }

            override suspend fun awaitUiSettle(timeoutMs: Long) {}
        }

        val dispatchedActions = mutableListOf<AgentAction>()
        val customTouchExecutor = object : ActionExecutor {
            override suspend fun execute(envelope: ActionEnvelope, observation: ObservationSnapshot): ExecutionResult {
                dispatchedActions.add(envelope.action)
                return when (val a = envelope.action) {
                    // Simulate MIUI Calculator: semantic ACTION_CLICK returns true but ignores input
                    is AgentAction.Click -> ExecutionResult.Dispatched("CLICK ignored by custom onTouchEvent")
                    // Bounded physical TAP at digit_1 center updates display!
                    is AgentAction.Tap -> {
                        val px = a.point.x * observation.displayWidth
                        val py = a.point.y * observation.displayHeight
                        if (px in 88f..317f && py in 2039f..2268f) {
                            displayText = "1"
                        }
                        ExecutionResult.Dispatched("TAP($px,$py)")
                    }
                    else -> ExecutionResult.Dispatched("OK")
                }
            }
        }

        val planner = object : Planner {
            override val id: String = "calc-test-planner"
            override val mode: AgentMode = AgentMode.CLOUD_MULTI_MODEL
            override suspend fun proposeNext(input: PlannerInput): PlannerOutput {
                val expr = input.observation.findNode("n_expr")?.text.orEmpty()
                return if (expr == "1") {
                    PlannerOutput.CompleteCandidate(
                        summary = "计算器已输入 1",
                        expectedFieldValues = mapOf("result" to "1")
                    )
                } else {
                    PlannerOutput.ProposeAction(
                        action = AgentAction.Click("n_digit_1"),
                        expect = ActionExpectation.None,
                        rationale = "点击数字 1"
                    )
                }
            }
        }

        val coordinator = TaskCoordinator(
            observationSource = observationSource,
            screenSource = object : ScreenSource {
                override fun isAvailable(): Boolean = false
                override suspend fun captureFrame(): ScreenCaptureResult = ScreenCaptureResult.Unavailable("test")
            },
            policyEngine = PolicyEngine(),
            actionExecutor = customTouchExecutor
        )

        val goal = TaskGoal(
            taskId = "calc-fallback-test",
            title = "Calc Fallback",
            instruction = "点击计算器数字 1",
            allowedPackages = setOf("com.miui.calculator"),
            allowSubmit = false
        )

        coordinator.startTask(goal, planner).join()
        val snap = coordinator.state.value
        assertEquals(TaskStatus.COMPLETED, snap.status)
        assertEquals("1", displayText)
        assertTrue(dispatchedActions.any { it is AgentAction.Click })
        assertTrue(dispatchedActions.any { it is AgentAction.Tap })
        assertTrue(snap.receipts.any { it.redactedEvidence.contains("自动降级节点中心物理点击") })
    }

    @Test
    fun mossLiveProtocolTaggedV1BinaryAndJsonCodec() {
        val attach = MossLiveProtocol.attachSession(sessionId = "sess-42", delegationType = "client")
        assertTrue(attach.contains("\"action\":\"attach_session\""))
        assertTrue(attach.contains("\"session_id\":\"sess-42\""))
        assertTrue(attach.contains("\"type\":\"client\""))

        val pcm = byteArrayOf(1, 2, 3, 4)
        val audioFrame = MossLiveProtocol.encodeTaggedAudioFrame(pcm)
        assertEquals(5, audioFrame.size)
        assertEquals(MossLiveProtocol.TAG_AUDIO_UPLINK, audioFrame[0])

        val annexB = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42)
        val videoFrame = MossLiveProtocol.encodeTaggedScreenVideoFrame(
            sampleClock16k = 32_000L,
            isKeyframe = true,
            annexBData = annexB
        )
        assertEquals(10 + annexB.size, videoFrame.size)
        assertEquals(MossLiveProtocol.TAG_SCREEN_VIDEO, videoFrame[0])
        val parsedClock = ByteBuffer.wrap(videoFrame, 1, 8).order(ByteOrder.LITTLE_ENDIAN).long
        assertEquals(32_000L, parsedClock)
        assertEquals(MossLiveProtocol.FLAG_KEYFRAME, videoFrame[9])

        val attached = MossLiveProtocol.parseServerEvent(
            """{"action":"session_attached","data":{"session_id":"s-99","delegation":"client","model":"moss-live-1.1-2026-12-03"}}"""
        ) as MossServerEvent.SessionAttached
        assertEquals("s-99", attached.sessionId)
        assertEquals("client", attached.delegationMode)

        val del = MossLiveProtocol.parseServerEvent(
            """{"action":"session.delegation.created","data":{"delegation":{"id":"del-1","type":"delegation","target":"client"},"objective":"查蓝莓展","purpose":"task","context":[{"role":"user","content":"查蓝莓展"}]}}"""
        ) as MossServerEvent.DelegationCreated
        assertEquals("del-1", del.delegationId)
        assertEquals("查蓝莓展", del.objective)
    }

    @Test
    fun mockWebServerRealMossLiveProbeHandshake() = runBlocking {
        val server = MockWebServer()
        val receivedAttach = AtomicBoolean(false)
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text.contains("\"attach_session\"")) {
                            receivedAttach.set(true)
                            webSocket.send(
                                """{"action":"session_attached","data":{"session_id":"mock-s1","delegation":"client","model":"moss-live-1.1"}}"""
                            )
                        } else if (text.contains("\"session.close\"")) {
                            webSocket.send("""{"action":"session.closed","data":{"usage":{"total_duration_ms":120}}}""")
                            webSocket.close(1000, "bye")
                        }
                    }
                }
            )
        )
        server.start()
        try {
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
            val transport = OkHttpMossLiveTransport(client)
            val wsUrl = server.url("/v1/realtime?model=moss-live-1.1").toString().replace("http://", "ws://")
            val probe = transport.probeSession(wsUrl, "sk-test-token", timeoutSeconds = 5)
            assertTrue("Probe should succeed: ${probe.detail}", probe.ok)
            assertTrue(receivedAttach.get())
            assertEquals("mock-s1", probe.sessionId)
            assertEquals("client", probe.delegationMode)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun v03SixScenariosFiveRoundsEachWithLatencyTelemetry() = runBlocking {
        val fakeTransport = FakeMossTransport()
        val fakeAudio = FakeAudioController()
        val fakeScreen = FakeScreenController()

        val slowObsSource = object : ObservationSource {
            private val seq = AtomicInteger(0)
            override fun isConnected(): Boolean = true
            override suspend fun captureObservation(excludePackageName: String?): ObservationSnapshot {
                return ObservationSnapshot(
                    observationId = "live-obs-${seq.incrementAndGet()}",
                    timestampMs = System.currentTimeMillis(),
                    packageName = "dev.navis.fixture.catalog",
                    windowId = 1,
                    displayWidth = 1200,
                    displayHeight = 2670,
                    nodes = listOf(
                        UiNode(
                            nodeId = "n_title",
                            role = "Text",
                            className = "android.widget.TextView",
                            text = "测试资料库",
                            bounds = UiBounds(0, 100, 1200, 200)
                        )
                    )
                )
            }

            override suspend fun awaitUiSettle(timeoutMs: Long) {}
        }

        val executor = object : ActionExecutor {
            override suspend fun execute(envelope: ActionEnvelope, observation: ObservationSnapshot): ExecutionResult {
                return ExecutionResult.Dispatched("OK")
            }
        }

        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val taskCoordinator = TaskCoordinator(
            observationSource = slowObsSource,
            screenSource = object : ScreenSource {
                override fun isAvailable(): Boolean = false
                override suspend fun captureFrame(): ScreenCaptureResult = ScreenCaptureResult.Unavailable("test")
            },
            policyEngine = PolicyEngine(),
            actionExecutor = executor,
            scope = testScope
        )

        // Slow planner simulating cloud latency so mid-flight revision freezes in-flight work cleanly
        val slowPlanner = object : Planner {
            override val id: String = "slow-test-planner"
            override val mode: AgentMode = AgentMode.CLOUD_MULTI_MODEL
            override suspend fun proposeNext(input: PlannerInput): PlannerOutput {
                delay(400L)
                return PlannerOutput.ProposeAction(
                    action = AgentAction.Wait(50L),
                    expect = ActionExpectation.None,
                    rationale = "等待一步"
                )
            }
        }

        val liveCoordinator = LiveSessionCoordinator(
            transport = fakeTransport,
            audioController = fakeAudio,
            screenController = fakeScreen,
            taskCoordinator = taskCoordinator,
            plannerFactory = { slowPlanner },
            scope = testScope
        )

        // Connect and handshake
        liveCoordinator.connect(
            LiveSessionParams(
                wsUrl = MossLiveProtocol.DEFAULT_WS_URL,
                apiKey = "sk-unit-test",
                allowMic = true,
                allowScreen = true,
                allowedPackages = setOf("dev.navis.fixture.catalog")
            )
        )
        fakeTransport.simulateOpenAndHandshake("sess-v03")
        assertEquals(LiveConnectionState.CONNECTED, liveCoordinator.state.value.connectionState)
        assertEquals("client", liveCoordinator.state.value.delegationMode)

        // Scenario 1: Barge-in during assistant speech (5 rounds)
        repeat(5) { idx ->
            val runId = "run-$idx"
            val turnId = "turn-$idx"
            fakeTransport.emitServerJson("""{"action":"response.audio.started","data":{"run_id":"$runId","turn_id":"$turnId","kind":"speech"}}""")
            fakeTransport.emitServerJson("""{"action":"response.audio.context","data":{"run_id":"$runId","turn_id":"$turnId","chunk_id":"c-$idx","duration_ms":300}}""")
            fakeTransport.emitServerBinary(ByteArray(1280))
            assertTrue(liveCoordinator.state.value.assistantSpeaking)
            // User begins speaking -> immediate barge-in stop!
            fakeTransport.emitServerJson("""{"action":"input.speech.started"}""")
            assertFalse(liveCoordinator.state.value.assistantSpeaking)
            assertFalse(fakeAudio.isPlayingAudio)
        }

        // Scenario 2: Mid-execution goal revision (5 rounds)
        repeat(5) { idx ->
            fakeTransport.emitServerJson(
                """{"action":"session.delegation.created","data":{"delegation":{"id":"del-$idx","type":"delegation","target":"client"},"objective":"旧任务 $idx","purpose":"task"}}"""
            )
            delay(40L)
            val freezeMs = liveCoordinator.reviseActivePhoneTask("改口后的新目标 $idx")
            assertTrue("Freeze latency must be <= 200ms, got $freezeMs", freezeMs <= 200L)
        }
        liveCoordinator.freezeActivePhoneTask("结束改口验收")

        // Scenario 3: Mute / unmute toggle (5 rounds)
        repeat(5) {
            liveCoordinator.toggleMute()
        }
        assertEquals(5, liveCoordinator.state.value.telemetry.muteToggleCount)

        // Scenario 4: Stop screen sharing by user (5 rounds)
        repeat(5) {
            assertTrue(liveCoordinator.startScreenSharing(-1, Intent()))
            assertTrue(liveCoordinator.state.value.screenSharing)
            liveCoordinator.stopScreenSharing()
            assertFalse(liveCoordinator.state.value.screenSharing)
            assertEquals(LiveConnectionState.CONNECTED, liveCoordinator.state.value.connectionState)
        }
        assertEquals(5, liveCoordinator.state.value.telemetry.screenStopCount)

        // Scenario 5: System MediaProjection revocation (5 rounds)
        repeat(5) {
            assertTrue(liveCoordinator.startScreenSharing(-1, Intent()))
            fakeScreen.triggerSystemRevoke("OS revoked projection #$it")
            assertFalse(liveCoordinator.state.value.screenSharing)
            assertEquals(LiveConnectionState.CONNECTED, liveCoordinator.state.value.connectionState)
        }
        assertEquals(5, liveCoordinator.state.value.telemetry.systemScreenRevokeCount)

        // Scenario 6: Network disconnect & automatic reconnect with session resume (5 rounds)
        repeat(5) {
            liveCoordinator.handleNetworkDrop("simulated_drop_$it")
            assertEquals(LiveConnectionState.RECONNECTING, liveCoordinator.state.value.connectionState)
            // Wait for backoff reconnect attempt and simulate handshake resumption
            var waited = 0L
            while (fakeTransport.connectCount.get() < it + 2 && waited < 3_000L) {
                delay(30L)
                waited += 30L
            }
            fakeTransport.simulateOpenAndHandshake("sess-v03")
            assertEquals(LiveConnectionState.CONNECTED, liveCoordinator.state.value.connectionState)
            assertTrue(fakeTransport.sentTexts.any { msg -> msg.contains("\"session_id\":\"sess-v03\"") })
        }

        val tel = liveCoordinator.state.value.telemetry
        assertEquals(5, tel.speechToAudioStopSamplesMs.size)
        assertTrue(tel.interruptToFreezeSamplesMs.size >= 5)
        assertNotNull(tel.speechStopP50Ms)
        assertNotNull(tel.speechStopP95Ms)
        assertNotNull(tel.freezeP50Ms)
        assertNotNull(tel.freezeP95Ms)
        assertTrue("Speech stop P95 <= 200ms, got ${tel.speechStopP95Ms}", tel.speechStopP95Ms!! <= 200L)
        assertTrue("Freeze P95 <= 200ms, got ${tel.freezeP95Ms}", tel.freezeP95Ms!! <= 200L)
        assertEquals(0, tel.oldTaskActionsAfterStopCount)
        assertEquals(5, tel.reconnectCount)

        println(
            "V0.3_TELEMETRY speechStop(P50=${tel.speechStopP50Ms}ms,P95=${tel.speechStopP95Ms}ms) " +
                "freeze(P50=${tel.freezeP50Ms}ms,P95=${tel.freezeP95Ms}ms) " +
                "lateOldActions=${tel.oldTaskActionsAfterStopCount} reconnects=${tel.reconnectCount} " +
                "mutes=${tel.muteToggleCount} screenStops=${tel.screenStopCount} sysRevokes=${tel.systemScreenRevokeCount}"
        )

        liveCoordinator.disconnect("test_done")
    }

    // --- Deterministic in-memory test fakes ---

    private class FakeMossTransport : RealtimeSessionTransport {
        val sentTexts = CopyOnWriteArrayList<String>()
        val connectCount = AtomicInteger(0)
        @Volatile
        private var currentListener: RealtimeTransportListener? = null
        override val droppedFramesCount: Long = 0L

        override fun connect(wsUrl: String, apiKey: String, listener: RealtimeTransportListener) {
            currentListener = listener
            connectCount.incrementAndGet()
        }

        fun simulateOpenAndHandshake(sessionId: String) {
            val l = currentListener ?: return
            l.onConnected()
            l.onTextMessage("""{"action":"session_attached","data":{"session_id":"$sessionId","delegation":"client","model":"moss-live-1.1"}}""")
            l.onTextMessage("""{"action":"media.configured","data":{"output_audio":{"sample_rate":24000},"video":{"stream":{"codec":"h264"}}}}""")
            l.onTextMessage("""{"action":"session.updated","data":{}}""")
        }

        fun emitServerJson(json: String) {
            currentListener?.onTextMessage(json)
        }

        fun emitServerBinary(bytes: ByteArray) {
            currentListener?.onBinaryMessage(bytes)
        }

        override fun sendText(text: String): Boolean {
            sentTexts.add(text)
            return true
        }

        override fun sendBinary(bytes: ByteArray, isDroppableVideo: Boolean): Boolean = true
        override fun close(code: Int, reason: String) {}
    }

    private class FakeAudioController : RealtimeAudioController {
        private val samples = AtomicLong(16000L)
        private val muted = AtomicBoolean(false)
        private val playing = AtomicBoolean(false)
        @Volatile
        private var activeRun: String? = null
        @Volatile
        private var activeTurn: String? = null

        override val samplesSent16k: Long get() = samples.get()
        override val isMuted: Boolean get() = muted.get()
        override val isPlayingAudio: Boolean get() = playing.get()

        override fun startCapture(onUplinkPcm16k: (ByteArray) -> Unit): Boolean = true
        override fun stopCapture() {}
        override fun setMuted(muted: Boolean) { this.muted.set(muted) }

        override fun startPlayback(
            sampleRateHz: Int,
            onChunkCompleted: (String, String, String) -> Unit,
            onRunDrained: (String, String) -> Unit
        ) {}

        override fun enqueuePlaybackChunk(chunk: AudioPlaybackChunk) {
            activeRun = chunk.runId
            activeTurn = chunk.turnId
            playing.set(true)
        }

        override fun markServerAudioDone(runId: String, turnId: String) {}

        override fun stopPlaybackImmediately(reason: String): AudioStopReport {
            val r = activeRun
            val t = activeTurn
            activeRun = null
            activeTurn = null
            playing.set(false)
            return AudioStopReport(stopLatencyMs = 1L, playedAudioMs = 120L, stoppedRunId = r, stoppedTurnId = t)
        }

        override fun release() { playing.set(false) }
    }

    private class FakeScreenController : RealtimeScreenController {
        private val sharing = AtomicBoolean(false)
        @Volatile
        private var revokeCallback: ((String) -> Unit)? = null

        override val isSharing: Boolean get() = sharing.get()
        override val droppedFrames: Long = 0L

        override fun startSharing(
            resultCode: Int,
            permissionData: Intent,
            sampleClockProvider: () -> Long,
            onEncodedFrame: (EncodedScreenFrame) -> Unit,
            onRevokedBySystem: (String) -> Unit
        ): Boolean {
            sharing.set(true)
            revokeCallback = onRevokedBySystem
            onEncodedFrame(EncodedScreenFrame(sampleClockProvider(), true, byteArrayOf(0, 0, 0, 1, 0x65)))
            return true
        }

        override fun stopSharing() {
            sharing.set(false)
            revokeCallback = null
        }

        fun triggerSystemRevoke(reason: String) {
            val cb = revokeCallback
            sharing.set(false)
            revokeCallback = null
            cb?.invoke(reason)
        }
    }
}
