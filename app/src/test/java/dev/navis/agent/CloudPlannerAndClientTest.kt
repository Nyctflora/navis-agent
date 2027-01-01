package dev.navis.agent

import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.UiBounds
import dev.navis.agent.perception.UiNode
import dev.navis.agent.planner.CloudMultiModelPlanner
import dev.navis.agent.planner.CloudUsageRecorder
import dev.navis.agent.planner.PlannerInput
import dev.navis.agent.planner.PlannerOutput
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.providers.CloudCallResult
import dev.navis.agent.providers.CloudErrorKind
import dev.navis.agent.providers.CloudLlmClient
import dev.navis.agent.providers.CloudModelConfig
import dev.navis.agent.providers.CloudParseOutcome
import dev.navis.agent.providers.CloudResponseParser
import dev.navis.agent.providers.EndpointSpec
import dev.navis.agent.providers.OkHttpCloudLlmClient
import dev.navis.agent.providers.TreePromptCompressor
import dev.navis.agent.screen.ScreenCaptureResult
import dev.navis.agent.screen.ScreenFrameMetadata
import dev.navis.agent.screen.ScreenSource
import dev.navis.agent.security.SecretMasker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Proxy
import java.util.concurrent.TimeUnit

class CloudPlannerAndClientTest {

    private fun richObservation(): ObservationSnapshot = ObservationSnapshot(
        observationId = "obs-101",
        timestampMs = 1_000L,
        packageName = "dev.navis.fixture.draft",
        displayWidth = 1080,
        displayHeight = 2400,
        nodes = listOf(
            UiNode("n1", "Text", "TextView", "draft_status", "状态：草稿（未发送）", bounds = UiBounds(20, 100, 900, 180)),
            UiNode("n2", "EditText", "EditText", "draft_editor_input", "", hintText = "输入草稿", isEditable = true, bounds = UiBounds(20, 220, 1000, 520)),
            UiNode("n3", "Button", "Button", "btn_new", "新建空白草稿", isClickable = true, bounds = UiBounds(20, 560, 500, 680)),
            UiNode("n4", "Text", "TextView", null, "验证码：982341 密钥 sk-abcdef1234567890", bounds = UiBounds(20, 700, 900, 760))
        )
    )

    private fun sparseCanvasObservation(): ObservationSnapshot = ObservationSnapshot(
        observationId = "obs-102",
        timestampMs = 2_000L,
        packageName = "com.example.canvasapp",
        displayWidth = 1080,
        displayHeight = 2400,
        nodes = listOf(
            UiNode("n1", "View", "android.view.View", null, null, bounds = UiBounds(0, 0, 1080, 2400))
        )
    )

    @Test
    fun okHttpClientHandles401RateLimit500MalformedJsonAndTimeout() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val client = OkHttpCloudLlmClient(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build())
            val endpoint = EndpointSpec(server.url("/v1").toString(), "deepseek-flash")
            val secretKey = "sk-testsecretkey1234567890"

            // 1. HTTP 401 -> UNAUTHORIZED (and never leaks secret key)
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"Invalid key sk-testsecretkey1234567890"}}"""))
            val authRes = client.completeChatJson(endpoint, secretKey, "sys", "usr", 10)
            assertTrue(authRes is CloudCallResult.Failure)
            assertEquals(CloudErrorKind.UNAUTHORIZED, (authRes as CloudCallResult.Failure).kind)
            assertFalse(authRes.message.contains("sk-testsecretkey1234567890"))

            // 2. HTTP 429 -> RATE_LIMITED
            server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"Rate limit reached"}}"""))
            val rlRes = client.completeChatJson(endpoint, secretKey, "sys", "usr", 10)
            assertEquals(CloudErrorKind.RATE_LIMITED, (rlRes as CloudCallResult.Failure).kind)

            // 3. HTTP 503 -> SERVER_ERROR
            server.enqueue(MockResponse().setResponseCode(503).setBody("Service Unavailable"))
            val srvRes = client.completeChatJson(endpoint, secretKey, "sys", "usr", 10)
            assertEquals(CloudErrorKind.SERVER_ERROR, (srvRes as CloudCallResult.Failure).kind)

            // 4. HTTP 200 with malformed body -> FORMAT_ERROR
            server.enqueue(MockResponse().setResponseCode(200).setBody("not json at all"))
            val fmtRes = client.completeChatJson(endpoint, secretKey, "sys", "usr", 10)
            assertEquals(CloudErrorKind.FORMAT_ERROR, (fmtRes as CloudCallResult.Failure).kind)

            // 5. Delayed response -> TIMEOUT
            server.enqueue(MockResponse().setResponseCode(200).setHeadersDelay(1500, TimeUnit.MILLISECONDS).setBody("{}"))
            val timeoutRes = client.completeChatJson(endpoint, secretKey, "sys", "usr", 1)
            assertEquals(CloudErrorKind.TIMEOUT, (timeoutRes as CloudCallResult.Failure).kind)
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun okHttpClientProbePlannerProbeVisionAndInstantCancellation() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val client = OkHttpCloudLlmClient(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build())
            val endpoint = EndpointSpec(server.url("/v1").toString(), "deepseek-flash")

            // Planner probe success (and verifies thinking.type == disabled in payload)
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"model":"deepseek-flash","choices":[{"message":{"content":"{\"decision\":\"FINISH\",\"ok\":true}"}}],"usage":{"prompt_tokens":30,"completion_tokens":10}}"""
                )
            )
            val probePlanner = client.probePlanner(endpoint, "sk-demo", 10, disableThinking = true)
            assertTrue(probePlanner is CloudCallResult.Success)
            val plannerReqBody = server.takeRequest().body.readUtf8()
            assertTrue(plannerReqBody.contains("\"thinking\":{\"type\":\"disabled\"}"))

            // Vision probe sends valid base64 PNG image_url
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"model":"deepseek-flash","choices":[{"message":{"content":"紫色"}}],"usage":{"prompt_tokens":80,"completion_tokens":4}}"""
                )
            )
            val probeVision = client.probeVision(endpoint, "sk-demo", 10, disableThinking = true)
            assertTrue(probeVision is CloudCallResult.Success)
            val visionReqBody = server.takeRequest().body.readUtf8()
            assertTrue(visionReqBody.contains("data:image/png;base64,"))

            // Cancellation aborts stalled HTTP call cleanly
            server.enqueue(MockResponse().setResponseCode(200).setHeadersDelay(1500, TimeUnit.MILLISECONDS).setBody("{}"))
            val job = async {
                client.completeChatJson(endpoint, "sk-demo", "sys", "usr", 10)
            }
            delay(150L)
            job.cancel()
            var cancelled = false
            try {
                job.await()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue("Expected coroutine cancellation to abort in-flight HTTP call", cancelled)
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun treeCompressorRedactsSecretsAndChecksVisionSafety() {
        val rich = richObservation()
        val compressed = TreePromptCompressor.compressObservation(rich)
        assertFalse(compressed.contains("982341"))
        assertFalse(compressed.contains("sk-abcdef1234567890"))
        assertTrue(compressed.contains("[REDACTED_OTP]"))
        assertTrue(compressed.contains("[REDACTED_SECRET]"))
        assertTrue(TreePromptCompressor.isTreeSufficient(rich))
        assertTrue(TreePromptCompressor.isSafeForVisionUpload(rich))

        val sparse = sparseCanvasObservation()
        assertFalse(TreePromptCompressor.isTreeSufficient(sparse))

        val passwordScreen = rich.copy(
            nodes = rich.nodes + UiNode("n9", "EditText", "EditText", null, "hunter2", isEditable = true, isPassword = true, bounds = UiBounds(10, 10, 200, 80))
        )
        assertFalse(TreePromptCompressor.isSafeForVisionUpload(passwordScreen))
    }

    @Test
    fun cloudPlannerSkipsVisionForRichTreeEscalatesForSparseAndEnforcesConsentAndBudget() = runBlocking {
        var plannerCalls = 0
        var visionCalls = 0
        var skippedVisionCalls = 0

        val fakeClient = object : CloudLlmClient {
            override suspend fun completeChatJson(
                endpoint: EndpointSpec,
                apiKey: String,
                systemPrompt: String,
                userPrompt: String,
                timeoutSeconds: Int,
                disableThinking: Boolean
            ): CloudCallResult {
                return CloudCallResult.Success(
                    content = """{"decision":"ACTION","rationale":"点击按钮","action":{"type":"CLICK","nodeId":"n3"}}""",
                    promptTokens = 100,
                    completionTokens = 20,
                    elapsedMs = 120L,
                    modelUsed = endpoint.modelName
                )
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
                return CloudCallResult.Success(
                    content = "画布中央有一个紫色确认按钮位于 [0.5, 0.5]",
                    promptTokens = 200,
                    completionTokens = 30,
                    elapsedMs = 250L,
                    modelUsed = endpoint.modelName
                )
            }

            override suspend fun probePlanner(endpoint: EndpointSpec, apiKey: String, timeoutSeconds: Int, disableThinking: Boolean) =
                completeChatJson(endpoint, apiKey, "", "", timeoutSeconds, disableThinking)

            override suspend fun probeVision(endpoint: EndpointSpec, apiKey: String, timeoutSeconds: Int, disableThinking: Boolean) =
                completeVision(endpoint, apiKey, "", "", byteArrayOf(1), timeoutSeconds, disableThinking)
        }

        val fakeScreen = object : ScreenSource {
            override fun isAvailable(): Boolean = true
            override suspend fun captureFrame(): ScreenCaptureResult = ScreenCaptureResult.Success(
                ScreenFrameMetadata(1080, 2400, 0, timestampMs = 1L),
                byteArrayOf(1, 2, 3)
            )
        }

        val recorder = object : CloudUsageRecorder {
            override fun onPlannerCall(promptTokens: Int, completionTokens: Int, latencyMs: Long, skippedVision: Boolean) {
                plannerCalls += 1
                if (skippedVision) skippedVisionCalls += 1
            }

            override fun onVisionCall(promptTokens: Int, completionTokens: Int, latencyMs: Long) {
                visionCalls += 1
            }
        }

        var cfg = CloudModelConfig(
            hasPlannerKey = true,
            visionEnabled = true,
            hasVisionKey = true,
            allowSendTree = true,
            allowSendVision = true,
            maxRequestsPerTask = 5
        )

        val planner = CloudMultiModelPlanner(
            configProvider = { cfg },
            plannerApiKeyProvider = { "sk-planner" },
            visionApiKeyProvider = { "sk-vision" },
            llmClient = fakeClient,
            screenSource = fakeScreen,
            usageRecorder = recorder
        )

        val goal = TaskGoal(
            taskId = "cloud-t1",
            title = "Test",
            instruction = "点击新建空白草稿",
            allowedPackages = setOf("dev.navis.fixture.draft", "com.example.canvasapp")
        )

        // 1. Rich tree -> skips vision completely
        val out1 = planner.proposeNext(
            PlannerInput(goal, richObservation(), emptyMap(), emptyMap(), emptyList(), 20, 60_000L)
        )
        assertTrue(out1 is PlannerOutput.ProposeAction)
        assertEquals(1, plannerCalls)
        assertEquals(0, visionCalls)
        assertEquals(1, skippedVisionCalls)

        // 2. Sparse tree -> escalates to vision because enabled + authorized + safe
        val out2 = planner.proposeNext(
            PlannerInput(goal, sparseCanvasObservation(), emptyMap(), emptyMap(), emptyList(), 19, 60_000L)
        )
        assertTrue(out2 is PlannerOutput.ProposeAction)
        assertEquals(2, plannerCalls)
        assertEquals(1, visionCalls)

        val repeated = planner.proposeNext(
            PlannerInput(goal, sparseCanvasObservation(), emptyMap(), emptyMap(), emptyList(), 18, 60_000L)
        )
        assertTrue(repeated is PlannerOutput.ProposeAction)
        assertEquals(3, plannerCalls)
        assertEquals(1, visionCalls)

        // 3. Disabling allowSendTree immediately stops cloud calls
        cfg = cfg.copy(allowSendTree = false)
        val out3 = planner.proposeNext(
            PlannerInput(goal, richObservation(), emptyMap(), emptyMap(), emptyList(), 18, 60_000L)
        )
        assertTrue(out3 is PlannerOutput.RequestTakeover)
        assertEquals(3, plannerCalls)

        // 4. Exhausting request budget stops cloud calls
        cfg = cfg.copy(allowSendTree = true, maxRequestsPerTask = 3)
        val out4 = planner.proposeNext(
            PlannerInput(goal, richObservation(), emptyMap(), emptyMap(), emptyList(), 17, 60_000L)
        )
        assertTrue(out4 is PlannerOutput.RequestTakeover)
        assertEquals(3, plannerCalls)
    }

    @Test
    fun malformedNestedValuesNeverEscapeTheParser() {
        for (reply in listOf("""{"decision":{}}""", """{"rationale":[],"action":{}}""",
                """{"decision":"ACTION","action":{"type":[]}}""")) {
            assertTrue(CloudResponseParser.parse(reply, richObservation()) is CloudParseOutcome.Invalid)
        }
    }

    @Test
    fun cloudResponseParserHandlesMarkdownFencesAndMapsUnknownActions() {
        val obs = richObservation()
        val fenced = """
            ```json
            {"decision":"ACTION","rationale":"测试","extracted":{"model":"Xiaomi 15"},"action":{"type":"RUN_SHELL","cmd":"ls"}}
            ```
        """.trimIndent()
        val parsed = CloudResponseParser.parse(fenced, obs)
        assertTrue(parsed is CloudParseOutcome.Parsed)
        val propose = (parsed as CloudParseOutcome.Parsed).output as PlannerOutput.ProposeAction
        assertTrue(propose.action is AgentAction.Unknown)
        assertEquals("Xiaomi 15", propose.extractedUpdates["model"]?.value)

        val masked = SecretMasker.maskHint("sk-dummy00000000000000000000abcd")
        assertEquals("sk-du••••abcd", masked)
        assertFalse(masked.contains("000000"))
    }
}
