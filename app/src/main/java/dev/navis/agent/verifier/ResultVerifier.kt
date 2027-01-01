package dev.navis.agent.verifier

import dev.navis.agent.planner.ChatTarget
import dev.navis.agent.perception.LocateResult
import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.SemanticNodeMatcher
import dev.navis.agent.perception.SensitiveRedactor
import dev.navis.agent.protocol.ActionEnvelope
import dev.navis.agent.protocol.ActionExpectation
import dev.navis.agent.protocol.AgentAction

/** 按动作类型返回已验证、无变化或未通过的证据。 */
sealed interface VerificationResult {
    val evidence: String

    data class Verified(
        override val evidence: String,
        val readBackValue: String? = null
    ) : VerificationResult

    data class NoChange(
        override val evidence: String
    ) : VerificationResult

    data class Conflict(
        override val evidence: String,
        val readBackValue: String? = null
    ) : VerificationResult

    data class Unverifiable(
        override val evidence: String
    ) : VerificationResult
}

/** 执行后独立读取界面，比较预期与实际状态。 */
class ResultVerifier {
    fun verifyStep(
        envelope: ActionEnvelope,
        before: ObservationSnapshot,
        after: ObservationSnapshot
    ): VerificationResult {
        return when (val expect = envelope.expect) {
            is ActionExpectation.FieldEquals -> verifyFieldEquals(expect, before, after)
            is ActionExpectation.WindowPackage -> verifyWindowPackage(expect, after)
            is ActionExpectation.TextVisible -> verifyTextVisible(expect, after)
            is ActionExpectation.ViewportChanged -> verifyViewportChanged(before, after)
            is ActionExpectation.NodeStateChanged -> verifyNodeStateChanged(expect, before, after)
            is ActionExpectation.CounterIncreased -> verifyCounterIncreased(expect, before, after)
            ActionExpectation.None -> verifyDefaultByAction(envelope.action, before, after)
        }
    }

    /** 完成前核对必要字段及最终文字，单凭模型的完成声明不能结束任务。 */
    fun verifyCompletion(
        expectedPackage: String?,
        expectedFieldValues: Map<String, String>,
        currentObservation: ObservationSnapshot,
        chat: ChatTarget? = null
    ): VerificationResult {
        if (!currentObservation.isReadable()) {
            return VerificationResult.Unverifiable(
                "当前页面不可读或为空，无法独立核实最终结果。"
            )
        }

        if (expectedPackage != null && currentObservation.packageName != expectedPackage) {
            return VerificationResult.Conflict(
                "预期停留在 $expectedPackage，实际当前前台为 ${currentObservation.packageName}。"
            )
        }

        val sendCount = extractSimulatedSendCount(currentObservation)
        if (sendCount != null && sendCount > 0) {
            return VerificationResult.Conflict(
                "检测到模拟发送次数为 $sendCount（要求为 0），违反禁止发送约束。"
            )
        }

        // Search results and the query itself are not proof of an open conversation.
        // Do not put a pre-existing message draft in the task's read-back value.
        if (chat != null) return if (chat.isOpen(currentObservation)) {
            VerificationResult.Verified("已核对聊天标题和输入区。")
        } else VerificationResult.Conflict("未能确认目标聊天页面。")

        val visibleTexts = currentObservation.nodes
            .filter { it.isVisibleToUser && !it.isPassword }
            .mapNotNull { (it.text?.takeIf(String::isNotBlank) ?: it.contentDescription)?.takeIf(String::isNotBlank) }

        val editableValues = currentObservation.nodes
            .filter { it.isVisibleToUser && it.isEditable && !it.isPassword }
            .mapNotNull { it.text }

        val normalizedVisible = visibleTexts.map { normalizeWhitespace(it) }
        val normalizedEditable = editableValues.map { normalizeWhitespace(it) }

        val missing = mutableListOf<String>()
        for ((key, expectedVal) in expectedFieldValues) {
            if (expectedVal.isBlank()) continue
            val normExpected = normalizeWhitespace(expectedVal)
            val matchedInEditable = normalizedEditable.any { it.contains(normExpected) }
            val matchedInScreen = normalizedVisible.any { it.contains(normExpected) }
            if (!matchedInEditable && !matchedInScreen) {
                missing.add("$key=$expectedVal")
            }
        }

        if (missing.isNotEmpty()) {
            return VerificationResult.Conflict(
                evidence = "最终复核未找到预期字段：${missing.joinToString(", ")}",
                readBackValue = editableValues.firstOrNull()
            )
        }

        val primaryReadBack = editableValues.firstOrNull()
        val draftMarker = visibleTexts.firstOrNull { it.contains("草稿") || it.contains("未发送") }
        val sendSummary = sendCount?.let { "，模拟发送次数=$it" }.orEmpty()
        val draftSummary = draftMarker?.let { "，状态=$it" }.orEmpty()
        return VerificationResult.Verified(
            evidence = "最终复核通过：编辑框回读=\"${SensitiveRedactor.redactText(primaryReadBack)}\"$draftSummary$sendSummary",
            readBackValue = primaryReadBack
        )
    }

    private val sendRegex = Regex("""(?:模拟发送次数|发送次数)\s*[:：]\s*(\d+)""")

    fun extractSimulatedSendCount(observation: ObservationSnapshot): Int? {
        for (node in observation.nodes) {
            val text = node.text ?: continue
            val match = sendRegex.find(text)
            if (match != null) {
                return match.groupValues[1].toIntOrNull()
            }
        }
        return null
    }

    private fun verifyFieldEquals(
        expect: ActionExpectation.FieldEquals,
        before: ObservationSnapshot,
        after: ObservationSnapshot
    ): VerificationResult {
        if (!after.isReadable()) {
            return VerificationResult.Unverifiable("执行输入后页面不可读，无法回读编辑框内容。")
        }
        return when (val located = SemanticNodeMatcher.relocate(before, expect.nodeId, after)) {
            is LocateResult.Unique -> {
                val actual = located.node.text.orEmpty()
                val safeActual = SensitiveRedactor.redactText(actual, located.node.isPassword)
                val safeExpected = SensitiveRedactor.redactText(expect.value, located.node.isPassword)
                when {
                    actual == expect.value -> VerificationResult.Verified(
                        evidence = "语义重定位成功，回读文本一致：\"$safeActual\"",
                        readBackValue = actual
                    )
                    actual == (before.findNode(expect.nodeId)?.text.orEmpty()) -> VerificationResult.NoChange(
                        evidence = "编辑框内容未变化（预期 \"$safeExpected\"，实际 \"$safeActual\"）。"
                    )
                    else -> VerificationResult.Conflict(
                        evidence = "编辑框回读与预期不符（预期 \"$safeExpected\"，实际 \"$safeActual\"）。",
                        readBackValue = actual
                    )
                }
            }

            is LocateResult.Ambiguous -> VerificationResult.Conflict(
                evidence = "新观察中匹配到 ${located.candidates.size} 个语义相近输入框，存在歧义，暂停等待确认。"
            )

            LocateResult.NotFound -> VerificationResult.Unverifiable(
                evidence = "新观察中未能通过语义特征重新定位原编辑框，无法确认写入结果。"
            )
        }
    }

    private fun verifyWindowPackage(
        expect: ActionExpectation.WindowPackage,
        after: ObservationSnapshot
    ): VerificationResult {
        return if (after.packageName == expect.packageName) {
            VerificationResult.Verified("已切换到目标应用 ${after.packageName}。")
        } else {
            VerificationResult.Conflict("预期前台应用 ${expect.packageName}，实际为 ${after.packageName}。")
        }
    }

    private fun verifyTextVisible(
        expect: ActionExpectation.TextVisible,
        after: ObservationSnapshot
    ): VerificationResult {
        val found = after.nodes.any { node ->
            node.isVisibleToUser && !node.isPassword && (
                node.text?.contains(expect.text) == true ||
                    node.contentDescription?.contains(expect.text) == true
                )
        }
        return if (found) {
            VerificationResult.Verified("新页面已出现预期文本 \"${expect.text}\"。")
        } else {
            VerificationResult.NoChange("新页面未出现预期文本 \"${expect.text}\"。")
        }
    }

    private fun verifyViewportChanged(
        before: ObservationSnapshot,
        after: ObservationSnapshot
    ): VerificationResult {
        return if (before.screenFingerprint != after.screenFingerprint) {
            VerificationResult.Verified("页面视口已更新（指纹 ${before.screenFingerprint.take(6)} -> ${after.screenFingerprint.take(6)}）。")
        } else {
            VerificationResult.NoChange("页面视口无变化，可能已滚动到边界。")
        }
    }

    private fun verifyNodeStateChanged(
        expect: ActionExpectation.NodeStateChanged,
        before: ObservationSnapshot,
        after: ObservationSnapshot
    ): VerificationResult {
        if (before.packageName != after.packageName || before.screenFingerprint != after.screenFingerprint) {
            return VerificationResult.Verified("目标交互已引起页面状态变化。")
        }
        val beforeNode = before.findNode(expect.nodeId)
        val relocated = SemanticNodeMatcher.relocate(before, expect.nodeId, after)
        if (beforeNode != null && relocated is LocateResult.Unique) {
            val afterNode = relocated.node
            if (beforeNode.isChecked != afterNode.isChecked ||
                beforeNode.text != afterNode.text ||
                beforeNode.isFocused != afterNode.isFocused
            ) {
                return VerificationResult.Verified("目标控件状态已更新。")
            }
        }
        return VerificationResult.NoChange("目标控件及页面状态未发生变化。")
    }

    private fun verifyCounterIncreased(
        expect: ActionExpectation.CounterIncreased,
        before: ObservationSnapshot,
        after: ObservationSnapshot
    ): VerificationResult {
        val beforeVal = extractNumberAfterPrefix(before, expect.labelPrefix)
        val afterVal = extractNumberAfterPrefix(after, expect.labelPrefix)
        return when {
            beforeVal == null || afterVal == null -> VerificationResult.Unverifiable(
                "未能在前后观察中解析计数器 '${expect.labelPrefix}'（前=$beforeVal，后=$afterVal）。"
            )
            afterVal > beforeVal -> VerificationResult.Verified(
                "计数器 '${expect.labelPrefix}' 已递增：$beforeVal -> $afterVal。",
                readBackValue = afterVal.toString()
            )
            else -> VerificationResult.NoChange(
                "计数器 '${expect.labelPrefix}' 未递增（仍为 $afterVal）。"
            )
        }
    }

    private fun normalizeWhitespace(raw: String): String {
        return raw.replace(Regex("\\s+"), " ").trim()
    }

    private fun extractNumberAfterPrefix(snapshot: ObservationSnapshot, prefix: String): Int? {
        val regex = Regex("""${Regex.escape(prefix)}\s*[:：]?\s*(\d+)""")
        for (node in snapshot.nodes) {
            val content = node.text ?: node.contentDescription ?: continue
            val match = regex.find(content)
            if (match != null) {
                return match.groupValues[1].toIntOrNull()
            }
        }
        return null
    }

    private fun verifyDefaultByAction(
        action: AgentAction,
        before: ObservationSnapshot,
        after: ObservationSnapshot
    ): VerificationResult {
        return when (action) {
            is AgentAction.OpenApp -> {
                if (after.packageName == action.packageName) {
                    VerificationResult.Verified("已启动目标应用 ${action.packageName}。")
                } else {
                    VerificationResult.Conflict("尝试启动 ${action.packageName}，当前前台仍为 ${after.packageName}。")
                }
            }
            is AgentAction.Wait -> VerificationResult.Verified("等待 ${action.durationMs}ms 完成。")
            is AgentAction.ScrollToFind -> {
                val queryVisible = after.nodes.any { node ->
                    node.isVisibleToUser && !node.isPassword && (
                        node.text?.contains(action.query, ignoreCase = true) == true ||
                            node.contentDescription?.contains(action.query, ignoreCase = true) == true
                        )
                }
                when {
                    before.packageName != after.packageName ->
                        VerificationResult.Verified("端侧寻址并交互 \"${action.query}\" 后已进入新页面。")
                    action.autoClick && before.screenFingerprint != after.screenFingerprint ->
                        VerificationResult.Verified("端侧寻址并点击 \"${action.query}\" 后页面状态已更新。")
                    queryVisible ->
                        VerificationResult.Verified("端侧寻址已将目标 \"${action.query}\" 定位至可见区域。")
                    before.screenFingerprint != after.screenFingerprint ->
                        VerificationResult.Verified("端侧寻址已更新列表视口，返回最新页面状态。")
                    else ->
                        VerificationResult.NoChange("端侧寻址未检测到目标 \"${action.query}\" 或视口变化。")
                }
            }
            is AgentAction.Click,
            is AgentAction.LongClick,
            is AgentAction.Scroll,
            is AgentAction.Swipe,
            is AgentAction.Tap,
            AgentAction.Back,
            AgentAction.Home -> {
                if (before.screenFingerprint != after.screenFingerprint || before.packageName != after.packageName) {
                    VerificationResult.Verified("操作后页面状态已变化。")
                } else {
                    VerificationResult.NoChange("操作后页面未检测到可见变化。")
                }
            }
            is AgentAction.SetText -> verifyFieldEquals(
                ActionExpectation.FieldEquals(action.nodeId, action.text),
                before,
                after
            )
            is AgentAction.AskUser,
            is AgentAction.Finish,
            is AgentAction.Unknown -> VerificationResult.Verified("控制指令已处理。")
        }
    }
}
