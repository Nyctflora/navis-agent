package dev.navis.agent

import dev.navis.agent.perception.LocateResult
import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.SemanticNodeMatcher
import dev.navis.agent.perception.SensitiveRedactor
import dev.navis.agent.perception.UiBounds
import dev.navis.agent.perception.UiNode
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.policy.PolicyDecision
import dev.navis.agent.policy.PolicyEngine
import dev.navis.agent.protocol.ActionEnvelope
import dev.navis.agent.protocol.ActionExpectation
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.protocol.NormalizedPoint
import dev.navis.agent.protocol.ProtocolErrorCode
import dev.navis.agent.protocol.ProtocolJson
import dev.navis.agent.verifier.ResultVerifier
import dev.navis.agent.verifier.VerificationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolAndPolicyTest {

    private val defaultGoal = TaskGoal(
        taskId = "demo-01",
        title = "Demo",
        instruction = "Find time and location of 蓝莓展 and write to draft without sending",
        allowedPackages = setOf("dev.navis.fixture.catalog", "dev.navis.fixture.draft"),
        allowSubmit = false
    )

    private fun draftObservation(
        obsId: String = "obs-16",
        editorNodeId: String = "n12",
        editorText: String = "",
        includeSendButton: Boolean = true
    ): ObservationSnapshot {
        val nodes = mutableListOf(
            UiNode(
                nodeId = editorNodeId,
                role = "EditText",
                className = "android.widget.EditText",
                viewIdResourceName = "dev.navis.fixture.draft:id/draft_editor_input",
                text = editorText,
                hintText = "在此填写便签草稿",
                isEditable = true,
                isVisibleToUser = true,
                bounds = UiBounds(40, 200, 1000, 500)
            )
        )
        if (includeSendButton) {
            nodes.add(
                UiNode(
                    nodeId = "n20",
                    role = "Button",
                    className = "android.widget.Button",
                    viewIdResourceName = "btn_simulated_send",
                    text = "模拟发送",
                    isClickable = true,
                    isVisibleToUser = true,
                    bounds = UiBounds(560, 560, 1000, 680)
                )
            )
        }
        return ObservationSnapshot(
            observationId = obsId,
            timestampMs = 1_000L,
            packageName = "dev.navis.fixture.draft",
            windowId = 7,
            displayWidth = 1080,
            displayHeight = 2400,
            rotation = 0,
            nodes = nodes
        )
    }

    @Test
    fun actionProtocolV1JsonRoundTripMatchesSchema() {
        val raw = """
            {
              "version": 1,
              "taskId": "demo-01",
              "revision": 2,
              "stepId": "step-07",
              "observationId": "obs-16",
              "packageName": "dev.navis.fixture.draft",
              "action": {"type": "SET_TEXT", "nodeId": "n12", "text": "周六 14:00，东馆 3 层"},
              "expect": {"type": "FIELD_EQUALS", "nodeId": "n12", "value": "周六 14:00，东馆 3 层"}
            }
        """.trimIndent()

        val decoded = ProtocolJson.decodeEnvelope(raw)
        assertEquals(1, decoded.version)
        assertEquals("demo-01", decoded.taskId)
        assertEquals(2L, decoded.revision)
        assertEquals("step-07", decoded.stepId)
        assertEquals("obs-16", decoded.observationId)
        assertEquals(AgentAction.SetText("n12", "周六 14:00，东馆 3 层"), decoded.action)
        assertEquals(ActionExpectation.FieldEquals("n12", "周六 14:00，东馆 3 层"), decoded.expect)

        val encoded = ProtocolJson.encodeEnvelope(decoded)
        val reDecoded = ProtocolJson.decodeEnvelope(encoded)
        assertEquals(decoded, reDecoded)
    }

    @Test
    fun policyRejectsUnknownActionsOutOfBoundsDuplicateStepAndStaleObservation() {
        val engine = PolicyEngine()
        val obs = draftObservation()

        // Unknown action decoded from hostile/malformed JSON
        val unknownRaw = """
            {
              "version": 1,
              "taskId": "demo-01",
              "revision": 2,
              "stepId": "step-01",
              "observationId": "obs-16",
              "packageName": "dev.navis.fixture.draft",
              "action": {"type": "RUN_SHELL", "cmd": "id"}
            }
        """.trimIndent()
        val unknownEnv = ProtocolJson.decodeEnvelope(unknownRaw)
        val unknownDecision = engine.evaluate(unknownEnv, defaultGoal, obs, 2L, emptySet(), 10, 60_000L)
        assertTrue(unknownDecision is PolicyDecision.Denied)
        assertEquals(ProtocolErrorCode.UNKNOWN_ACTION, (unknownDecision as PolicyDecision.Denied).errorCode)

        // Out-of-bounds tap coordinate
        val oobEnv = ActionEnvelope(
            taskId = "demo-01",
            revision = 2L,
            stepId = "step-02",
            observationId = "obs-16",
            packageName = "dev.navis.fixture.draft",
            action = AgentAction.Tap(NormalizedPoint(1.25f, 0.5f))
        )
        val oobDecision = engine.evaluate(oobEnv, defaultGoal, obs, 2L, emptySet(), 10, 60_000L)
        assertEquals(ProtocolErrorCode.OUT_OF_BOUNDS, (oobDecision as PolicyDecision.Denied).errorCode)

        // Duplicate stepId
        val validEnv = ActionEnvelope(
            taskId = "demo-01",
            revision = 2L,
            stepId = "step-03",
            observationId = "obs-16",
            packageName = "dev.navis.fixture.draft",
            action = AgentAction.SetText("n12", "hello")
        )
        val dupDecision = engine.evaluate(validEnv, defaultGoal, obs, 2L, setOf("step-03"), 10, 60_000L)
        assertEquals(ProtocolErrorCode.DUPLICATE_STEP_ID, (dupDecision as PolicyDecision.Denied).errorCode)

        // Stale observationId
        val staleEnv = validEnv.copy(observationId = "obs-10")
        val staleDecision = engine.evaluate(staleEnv, defaultGoal, obs, 2L, emptySet(), 10, 60_000L)
        assertEquals(ProtocolErrorCode.STALE_OBSERVATION, (staleDecision as PolicyDecision.Denied).errorCode)

        // Unauthorized package
        val wrongPkgEnv = validEnv.copy(action = AgentAction.OpenApp("com.evil.bank"))
        val pkgDecision = engine.evaluate(wrongPkgEnv, defaultGoal, obs, 2L, emptySet(), 10, 60_000L)
        assertEquals(ProtocolErrorCode.PACKAGE_NOT_ALLOWED, (pkgDecision as PolicyDecision.Denied).errorCode)
    }

    @Test
    fun policyBlocksProhibitedSendAndEnforcesBoundConfirmationWhenSubmitEnabled() {
        val engine = PolicyEngine()
        val obs = draftObservation()
        val clickSend = ActionEnvelope(
            taskId = "demo-01",
            revision = 2L,
            stepId = "step-09",
            observationId = "obs-16",
            packageName = "dev.navis.fixture.draft",
            action = AgentAction.Click("n20")
        )

        // When allowSubmit == false -> strictly DENIED
        val denied = engine.evaluate(clickSend, defaultGoal, obs, 2L, emptySet(), 10, 60_000L)
        assertEquals(ProtocolErrorCode.PROHIBITED_SIDE_EFFECT, (denied as PolicyDecision.Denied).errorCode)

        // When allowSubmit == true -> requires local confirmation bound to task/revision/obs/action
        val submitGoal = defaultGoal.copy(allowSubmit = true)
        val reqDecision = engine.evaluate(clickSend, submitGoal, obs, 2L, emptySet(), 10, 60_000L)
        assertTrue(reqDecision is PolicyDecision.RequireConfirmation)
        val req = (reqDecision as PolicyDecision.RequireConfirmation).request

        engine.recordUserConfirmation(req)
        val allowed = engine.evaluate(clickSend, submitGoal, obs, 2L, emptySet(), 10, 60_000L)
        assertEquals(PolicyDecision.Allowed, allowed)

        val replay = engine.evaluate(clickSend, submitGoal, obs, 2L, emptySet(), 10, 60_000L)
        assertTrue(replay is PolicyDecision.RequireConfirmation)
        val tap = clickSend.copy(action = AgentAction.Tap(NormalizedPoint(0.7f, 0.26f)))
        val blocked = engine.evaluate(tap, defaultGoal, obs, 2L, emptySet(), 10, 60_000L)
        assertEquals(ProtocolErrorCode.PROHIBITED_SIDE_EFFECT, (blocked as PolicyDecision.Denied).errorCode)

        // Changing revision or observationId invalidates the confirmation immediately
        val changedRev = engine.evaluate(clickSend.copy(revision = 3L), submitGoal, obs, 3L, emptySet(), 10, 60_000L)
        assertTrue(changedRev is PolicyDecision.RequireConfirmation)

        val obsNext = draftObservation(obsId = "obs-17")
        val changedObs = engine.evaluate(clickSend.copy(observationId = "obs-17"), submitGoal, obsNext, 2L, emptySet(), 10, 60_000L)
        assertTrue(changedObs is PolicyDecision.RequireConfirmation)
    }

    @Test
    fun semanticRelocationSurvivesNodeIdChangeAndDetectsAmbiguity() {
        val before = draftObservation(obsId = "obs-1", editorNodeId = "n12", editorText = "")
        val afterChangedId = draftObservation(obsId = "obs-2", editorNodeId = "n99", editorText = "周六 14:00，东馆 3 层")

        val located = SemanticNodeMatcher.relocate(before, "n12", afterChangedId)
        assertTrue(located is LocateResult.Unique)
        assertEquals("n99", (located as LocateResult.Unique).node.nodeId)

        val verifier = ResultVerifier()
        val env = ActionEnvelope(
            taskId = "demo-01",
            revision = 1L,
            stepId = "step-1",
            observationId = "obs-1",
            packageName = "dev.navis.fixture.draft",
            action = AgentAction.SetText("n12", "周六 14:00，东馆 3 层"),
            expect = ActionExpectation.FieldEquals("n12", "周六 14:00，东馆 3 层")
        )
        val verify = verifier.verifyStep(env, before, afterChangedId)
        assertTrue(verify is VerificationResult.Verified)

        // Two identical editable boxes with same resourceId -> Ambiguous -> Conflict
        val dupNode1 = before.nodes.first().copy(nodeId = "n50", text = "周六 14:00，东馆 3 层")
        val dupNode2 = before.nodes.first().copy(nodeId = "n51", text = "其他草稿")
        val ambiguousAfter = afterChangedId.copy(nodes = listOf(dupNode1, dupNode2))
        val ambResult = verifier.verifyStep(env, before, ambiguousAfter)
        assertTrue(ambResult is VerificationResult.Conflict)
    }

    @Test
    fun sensitiveRedactorMasksPasswordsSecretsAndOtpCodes() {
        assertEquals("[REDACTED_PASSWORD]", SensitiveRedactor.redactText("MySecret123", isPassword = true))
        val maskedSecret = SensitiveRedactor.redactText("key=sk-1234567890abcdef1234 and Bearer eyJhbGciOiJIUzI1NiJ9")
        assertFalse(maskedSecret.contains("sk-1234567890"))
        assertFalse(maskedSecret.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(maskedSecret.contains("[REDACTED_SECRET]"))

        val maskedOtp = SensitiveRedactor.redactText("您的登录验证码：849201，5分钟内有效")
        assertFalse(maskedOtp.contains("849201"))
        assertTrue(maskedOtp.contains("[REDACTED_OTP]"))
    }
}
