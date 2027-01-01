package dev.navis.agent.policy

import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.UiNode
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.protocol.ActionEnvelope
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.protocol.ProtocolErrorCode
import dev.navis.agent.protocol.ProtocolJson
import java.util.UUID

/** 高影响操作需向用户展示对象和后果。 */
data class ConfirmationRequest(
    val tokenId: String,
    val taskId: String,
    val revision: Long,
    val packageName: String,
    val observationId: String,
    val actionHash: String,
    val targetSummary: String,
    val contentSummary: String,
    val consequenceSummary: String
)

/** 一次性凭据绑定任务修订号、应用、快照与动作摘要。 */
data class ConfirmationGrant(
    val tokenId: String,
    val taskId: String,
    val revision: Long,
    val packageName: String,
    val observationId: String,
    val actionHash: String,
    val grantedAtMs: Long
)

sealed interface PolicyDecision {
    data object Allowed : PolicyDecision
    data class RequireConfirmation(val request: ConfirmationRequest) : PolicyDecision
    data class Denied(
        val errorCode: ProtocolErrorCode,
        val reason: String
    ) : PolicyDecision
}

/** 在本地检查授权、预算、页面新鲜度、敏感控件与提交限制。 */
class PolicyEngine(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val grants = mutableMapOf<String, ConfirmationGrant>()

    companion object {
        private const val MAX_WAIT_MS: Long = 10_000L
        private const val MIN_SWIPE_DURATION_MS: Long = 40L
        private const val MAX_SWIPE_DURATION_MS: Long = 3_000L

        private val SENSITIVE_SYSTEM_PACKAGES = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.lbe.security.miui",
            "com.miui.securitycenter",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.systemui"
        )

        private val PAYMENT_OR_AUTH_KEYWORDS = setOf(
            "输入密码", "支付密码", "指纹验证", "人脸验证", "免密支付", "立即支付",
            "enter password", "payment password", "biometric", "authorize payment"
        )
    }

    /** 只接收由本地确认流程生成的授权。 */
    @Synchronized
    fun recordUserConfirmation(request: ConfirmationRequest): ConfirmationGrant {
        val grant = ConfirmationGrant(
            tokenId = request.tokenId,
            taskId = request.taskId,
            revision = request.revision,
            packageName = request.packageName,
            observationId = request.observationId,
            actionHash = request.actionHash,
            grantedAtMs = clockMs()
        )
        grants[grant.tokenId] = grant
        return grant
    }

    /** 任务停止或被替换时清理旧授权。 */
    @Synchronized
    fun invalidateGrants(taskId: String? = null) {
        if (taskId == null) {
            grants.clear()
        } else {
            grants.entries.removeAll { it.value.taskId == taskId }
        }
    }

    @Synchronized
    fun evaluate(
        envelope: ActionEnvelope,
        goal: TaskGoal,
        currentObservation: ObservationSnapshot,
        expectedRevision: Long,
        executedStepIds: Set<String>,
        remainingSteps: Int,
        remainingTimeMs: Long
    ): PolicyDecision {
        if (envelope.version != ActionEnvelope.PROTOCOL_VERSION) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.UNSUPPORTED_VERSION,
                "Unsupported action protocol version: ${envelope.version}"
            )
        }

        if (envelope.taskId != goal.taskId) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.INVALID_PARAMS,
                "Envelope taskId (${envelope.taskId}) does not match active task (${goal.taskId})."
            )
        }

        if (envelope.revision != expectedRevision) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.REVISION_MISMATCH,
                "Stale revision ${envelope.revision}; active revision is $expectedRevision."
            )
        }

        if (envelope.stepId.isBlank() || envelope.stepId in executedStepIds) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.DUPLICATE_STEP_ID,
                "Step ID '${envelope.stepId}' is blank or already executed."
            )
        }

        if (envelope.observationId != currentObservation.observationId) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.STALE_OBSERVATION,
                "Envelope references ${envelope.observationId}, but live observation is ${currentObservation.observationId}."
            )
        }

        if (remainingSteps <= 0 || remainingTimeMs <= 0L) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.BUDGET_EXCEEDED,
                "Task execution budget exhausted (steps=$remainingSteps, timeMs=$remainingTimeMs)."
            )
        }

        val action = envelope.action
        if (action is AgentAction.Unknown) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.UNKNOWN_ACTION,
                "Unknown action type '${action.rawType}' rejected."
            )
        }

        if (action is AgentAction.AskUser || action is AgentAction.Finish) {
            return PolicyDecision.Allowed
        }

        if (action is AgentAction.OpenApp) {
            if (action.packageName.isBlank()) {
                return PolicyDecision.Denied(
                    ProtocolErrorCode.INVALID_PARAMS,
                    "OPEN_APP requires a non-empty packageName."
                )
            }
            if (action.packageName !in goal.allowedPackages) {
                return PolicyDecision.Denied(
                    ProtocolErrorCode.PACKAGE_NOT_ALLOWED,
                    "Package '${action.packageName}' is outside the authorized task scope."
                )
            }
            return PolicyDecision.Allowed
        }

        if (currentObservation.isProtectedWindow || currentObservation.packageName in SENSITIVE_SYSTEM_PACKAGES) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.SENSITIVE_SCREEN_BLOCKED,
                "Foreground window (${currentObservation.packageName}) is protected or system-restricted; user takeover required."
            )
        }

        if (containsPaymentOrAuthScreen(currentObservation)) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.SENSITIVE_SCREEN_BLOCKED,
                "Detected payment or authentication screen; user takeover required."
            )
        }

        if (action is AgentAction.Wait) {
            return if (action.durationMs in 1L..MAX_WAIT_MS) {
                PolicyDecision.Allowed
            } else {
                PolicyDecision.Denied(
                    ProtocolErrorCode.INVALID_PARAMS,
                    "WAIT durationMs (${action.durationMs}) must be within 1..$MAX_WAIT_MS."
                )
            }
        }

        if (action is AgentAction.Back || action is AgentAction.Home) {
            return PolicyDecision.Allowed
        }

        if (envelope.packageName != currentObservation.packageName) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.STALE_OBSERVATION,
                "Action targets '${envelope.packageName}', but foreground package is '${currentObservation.packageName}'."
            )
        }

        if (currentObservation.packageName !in goal.allowedPackages) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.PACKAGE_NOT_ALLOWED,
                "Foreground package '${currentObservation.packageName}' is not in authorized scope."
            )
        }

        return when (action) {
            is AgentAction.Tap -> {
                if (!action.point.isWithinBounds()) {
                    PolicyDecision.Denied(
                        ProtocolErrorCode.OUT_OF_BOUNDS,
                        "TAP normalized point (${action.point.x}, ${action.point.y}) is out of [0, 1] bounds."
                    )
                } else {
                    // 坐标操作不能跳过语义控件的密码保护和逐次确认。
                    val x = (action.point.x * currentObservation.displayWidth).toInt()
                    val y = (action.point.y * currentObservation.displayHeight).toInt()
                    val hits = currentObservation.nodes.filter {
                        it.isVisibleToUser && x in it.bounds.left until it.bounds.right &&
                            y in it.bounds.top until it.bounds.bottom
                    }
                    when {
                        x >= currentObservation.displayWidth || y >= currentObservation.displayHeight ->
                            PolicyDecision.Denied(ProtocolErrorCode.OUT_OF_BOUNDS, "点击位置超出屏幕。")
                        hits.any { it.isPassword } ->
                            PolicyDecision.Denied(ProtocolErrorCode.SENSITIVE_SCREEN_BLOCKED, "请手动操作密码框。")
                        hits.any { (it.isClickable || it.childIds.isEmpty()) &&
                            matchesProhibitedSideEffect(it, currentObservation, goal.prohibitedKeywords) } ->
                            PolicyDecision.Denied(ProtocolErrorCode.PROHIBITED_SIDE_EFFECT, "请使用控件操作并逐次确认。")
                        else -> PolicyDecision.Allowed
                    }
                }
            }

            is AgentAction.Swipe -> {
                if (!action.start.isWithinBounds() || !action.end.isWithinBounds()) {
                    PolicyDecision.Denied(
                        ProtocolErrorCode.OUT_OF_BOUNDS,
                        "SWIPE normalized points are out of [0, 1] bounds."
                    )
                } else if (action.durationMs !in MIN_SWIPE_DURATION_MS..MAX_SWIPE_DURATION_MS) {
                    PolicyDecision.Denied(
                        ProtocolErrorCode.INVALID_PARAMS,
                        "SWIPE durationMs (${action.durationMs}) is out of allowed range."
                    )
                } else {
                    PolicyDecision.Allowed
                }
            }

            is AgentAction.Click -> validateNodeInteraction(envelope, action.nodeId, goal, currentObservation, requireEditable = false)
            is AgentAction.LongClick -> validateNodeInteraction(envelope, action.nodeId, goal, currentObservation, requireEditable = false)
            is AgentAction.SetText -> validateNodeInteraction(envelope, action.nodeId, goal, currentObservation, requireEditable = true)
            is AgentAction.Scroll -> validateScrollInteraction(action.nodeId, currentObservation)
            is AgentAction.ScrollToFind -> validateScrollToFind(action, goal, currentObservation)
        }
    }

    private fun validateScrollInteraction(
        nodeId: String,
        observation: ObservationSnapshot
    ): PolicyDecision {
        val node = observation.findNode(nodeId)
            ?: return PolicyDecision.Denied(
                ProtocolErrorCode.NODE_NOT_FOUND,
                "Scroll container node '$nodeId' not found in observation ${observation.observationId}."
            )
        if (!node.isEnabled || !node.isVisibleToUser || !node.bounds.isValid) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.INVALID_PARAMS,
                "Scroll container '$nodeId' is not visible or has invalid bounds."
            )
        }
        return PolicyDecision.Allowed
    }

    private fun validateScrollToFind(
        action: AgentAction.ScrollToFind,
        goal: TaskGoal,
        observation: ObservationSnapshot
    ): PolicyDecision {
        if (action.query.isBlank()) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.INVALID_PARAMS,
                "SCROLL_TO_FIND requires a non-empty query."
            )
        }
        if (action.maxPages !in 1..15) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.INVALID_PARAMS,
                "SCROLL_TO_FIND maxPages (${action.maxPages}) must be within 1..15."
            )
        }
        if (action.autoClick) {
            val lower = action.query.lowercase()
            if (goal.prohibitedKeywords.any { kw -> lower.contains(kw.lowercase()) }) {
                return PolicyDecision.Denied(
                    ProtocolErrorCode.PROHIBITED_SIDE_EFFECT,
                    "Blocked SCROLL_TO_FIND autoClick targeting prohibited keyword '${action.query}'."
                )
            }
        }
        return validateScrollInteraction(action.containerNodeId, observation)
    }

    private fun validateNodeInteraction(
        envelope: ActionEnvelope,
        nodeId: String,
        goal: TaskGoal,
        observation: ObservationSnapshot,
        requireEditable: Boolean
    ): PolicyDecision {
        val node = observation.findNode(nodeId)
            ?: return PolicyDecision.Denied(
                ProtocolErrorCode.NODE_NOT_FOUND,
                "Target node '$nodeId' not found in observation ${observation.observationId}."
            )

        if (!node.isVisibleToUser || !node.bounds.isValid) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.INVALID_PARAMS,
                "Target node '$nodeId' is invisible or has invalid bounds."
            )
        }

        if (node.isPassword) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.SENSITIVE_SCREEN_BLOCKED,
                "Interacting with password input '$nodeId' is prohibited; user takeover required."
            )
        }

        val anchor = if (envelope.action is AgentAction.Click) observation.clickTargetOf(node) else node
        if (!node.isEnabled || anchor == null) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.UNSUPPORTED_ACTION, "这个位置不能直接操作，请手动打开目标页面。"
            )
        }

        if (requireEditable && !node.isEditable) {
            return PolicyDecision.Denied(
                ProtocolErrorCode.INVALID_PARAMS,
                "SET_TEXT target node '$nodeId' is not editable."
            )
        }

        if (!requireEditable && (matchesProhibitedSideEffect(node, observation, goal.prohibitedKeywords) ||
                (anchor !== node && matchesProhibitedSideEffect(anchor, observation, goal.prohibitedKeywords)))) {
            if (!goal.allowSubmit) {
                return PolicyDecision.Denied(
                    ProtocolErrorCode.PROHIBITED_SIDE_EFFECT,
                    "Blocked prohibited side-effect control '${node.displayLabel.ifBlank { node.viewIdResourceName.orEmpty() }}' (submit/send forbidden by task policy)."
                )
            }
            val actionHash = ProtocolJson.stableActionHash(envelope.action)
            val grant = grants.values.firstOrNull { grant ->
                grant.taskId == envelope.taskId &&
                    grant.revision == envelope.revision &&
                    grant.packageName == envelope.packageName &&
                    grant.observationId == envelope.observationId &&
                    grant.actionHash == actionHash
            }
            if (grant == null || grants.remove(grant.tokenId) == null) {
                return PolicyDecision.RequireConfirmation(
                    ConfirmationRequest(
                        tokenId = UUID.randomUUID().toString(),
                        taskId = envelope.taskId,
                        revision = envelope.revision,
                        packageName = envelope.packageName,
                        observationId = envelope.observationId,
                        actionHash = actionHash,
                        targetSummary = node.displayLabel.ifBlank { node.viewIdResourceName ?: node.nodeId },
                        contentSummary = "在 ${envelope.packageName} 中触发敏感操作",
                        consequenceSummary = "该操作可能产生外部提交、发送或不可逆修改，请逐次确认。"
                    )
                )
            }
        }

        return PolicyDecision.Allowed
    }

    private fun matchesProhibitedSideEffect(
        node: UiNode,
        observation: ObservationSnapshot,
        prohibitedKeywords: Set<String>
    ): Boolean {
        val candidateTexts = buildList {
            node.text?.let { add(it) }
            node.contentDescription?.let { add(it) }
            node.viewIdResourceName?.let { add(it) }
            observation.childrenOf(node).forEach { child ->
                child.text?.let { add(it) }
                child.contentDescription?.let { add(it) }
            }
        }
        return candidateTexts.any { raw ->
            val lower = raw.lowercase()
            prohibitedKeywords.any { kw -> lower.contains(kw.lowercase()) }
        }
    }

    private fun containsPaymentOrAuthScreen(observation: ObservationSnapshot): Boolean {
        return observation.nodes.any { node ->
            val text = node.text.orEmpty().lowercase()
            val description = node.contentDescription.orEmpty().lowercase()
            PAYMENT_OR_AUTH_KEYWORDS.any { it in text || it in description }
        }
    }
}
