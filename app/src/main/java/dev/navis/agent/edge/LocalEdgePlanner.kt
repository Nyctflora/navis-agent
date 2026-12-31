package dev.navis.agent.edge

import dev.navis.agent.perception.UiNode
import dev.navis.agent.planner.AgentMode
import dev.navis.agent.planner.ExtractedField
import dev.navis.agent.planner.Planner
import dev.navis.agent.planner.PlannerInput
import dev.navis.agent.planner.PlannerOutput
import dev.navis.agent.protocol.ActionExpectation
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.protocol.ScrollDirection
import dev.navis.agent.providers.InstalledAppInfo
import kotlin.math.exp

/** 离线规划器只根据本地特征给动作、节点和已授权应用打分；低置信度时请求接管。 */
class LocalEdgePlanner(
    private val modelManager: EdgeModelManager,
    private val installedAppsProvider: () -> List<InstalledAppInfo>
) : Planner {

    override val id: String = "navis-nano-int8-edge-planner"
    override val mode: AgentMode = AgentMode.EDGE_LOCAL

    companion object {
        private const val AMBIGUITY_MARGIN = 0.08f
        private const val MIN_NODE_CONFIDENCE = 0.30f
        private val directNavigation = Regex(
            """^(?:请|帮我)?(?:打开|启动)\s*([^，,。;；\s]{1,24}?)(?:[，,\s]*(?:进入|切换到|切到|前往)\s*([^，,。;；\s]{2,20}?))?[。！!]?$"""
        )
    }

    override suspend fun proposeNext(input: PlannerInput): PlannerOutput {
        val authorizedApps = installedAppsProvider().filter { it.packageName in input.goal.allowedPackages }
        directStep(input, authorizedApps)?.let { return it }
        if (!modelManager.backend.isLoaded) {
            val loadCode = modelManager.ensureBundledModelLoaded()
            if (loadCode != EdgeLoadCode.OK) {
                val snap = modelManager.state.value
                return PlannerOutput.RequestTakeover(
                    reason = snap.statusMessage,
                    suggestedUserAction = snap.recoveryHint.ifBlank { "请在设置中检查本机模型。" }
                )
            }
        }

        val bundle = EdgeFeatureExtractor.extract(input, authorizedApps)

        val t0 = System.nanoTime()
        val actionProbs = modelManager.backend.inferAction(bundle.ctxVector)
            ?: return PlannerOutput.RequestTakeover(
                reason = "本机模型没有返回结果。",
                suggestedUserAction = "请在设置中重新加载本机模型。"
            )

        var bestActionIdx = 0
        var bestActionProb = actionProbs[0]
        for (i in 1 until actionProbs.size) {
            if (actionProbs[i] > bestActionProb) {
                bestActionProb = actionProbs[i]
                bestActionIdx = i
            }
        }
        // 动作互斥：打开应用只评估应用，点击只评估控件；其余步骤不运行排序头。
        val ambiguous = bundle.exactMatchingNodes.size >= 2 && (bestActionIdx == 1 || bestActionIdx == 7)
        val minConf = modelManager.state.value.minConfidenceThreshold

        val confident = bestActionProb.isFinite() && bestActionProb >= minConf
        val nodeLogits = if (confident && !ambiguous && bestActionIdx == 1 && bundle.candidateNodes.isNotEmpty())
            modelManager.backend.scoreNodes(bundle.ctxVector, bundle.nodeMatrixFlat, bundle.candidateNodes.size)
        else null
        val appLogits = if (confident && bestActionIdx == 0 && bundle.candidateApps.isNotEmpty())
            modelManager.backend.scoreApps(bundle.ctxVector, bundle.appMatrixFlat, bundle.candidateApps.size)
        else null
        modelManager.recordStepInference((System.nanoTime() - t0) / 1_000_000.0)

        // 置信度不足时主动交还控制，禁止盲点。
        if (!confident) {
            val msg = "暂时无法确定下一步。"
            modelManager.recordLowConfidence(msg)
            return PlannerOutput.RequestTakeover(
                reason = msg,
                suggestedUserAction = "手动完成这一步后，点“继续任务”。"
            )
        }

        // 多个同名候选无法区分时先询问用户。
        if (ambiguous) {
            return askWhich(bundle.exactMatchingNodes, input)
        }

        val extractedUpdates = buildExtractedUpdates(bundle, input)

        return when (bestActionIdx) {
            0 -> { // OPEN_APP
                if (bundle.candidateApps.isEmpty() || appLogits == null) {
                    PlannerOutput.RequestTakeover(
                        reason = "未找到可打开的应用。",
                        suggestedUserAction = "请在任务页选择允许操作的应用。"
                    )
                } else {
                    val appProbs = softmax(appLogits)
                    val topAppIdx = appProbs.indices.maxByOrNull { appProbs[it] } ?: 0
                    val chosen = bundle.candidateApps[topAppIdx]
                    val conf = appProbs[topAppIdx]
                    if (!conf.isFinite() || conf < MIN_NODE_CONFIDENCE) {
                        val msg = "无法确定要打开哪个应用。"
                        modelManager.recordLowConfidence(msg)
                        PlannerOutput.RequestTakeover(
                            reason = msg,
                            suggestedUserAction = "请手动打开目标应用后继续。"
                        )
                    } else {
                        PlannerOutput.ProposeAction(
                            action = AgentAction.OpenApp(chosen.packageName),
                            expect = ActionExpectation.WindowPackage(chosen.packageName),
                            rationale = "打开 ${chosen.label}",
                            extractedUpdates = extractedUpdates
                        )
                    }
                }
            }

            1 -> { // CLICK
                if (bundle.candidateNodes.isEmpty() || nodeLogits == null) {
                    PlannerOutput.RequestTakeover(
                        reason = "当前页面无可见候选控件可供点击。",
                        suggestedUserAction = "请手动切回目标页面后继续。"
                    )
                } else {
                    val nodeProbs = softmax(nodeLogits)
                    var topIdx = 0
                    var second = -1
                    for (i in 1 until nodeProbs.size) {
                        if (nodeProbs[i] > nodeProbs[topIdx]) {
                            second = topIdx
                            topIdx = i
                        } else if (second < 0 || nodeProbs[i] > nodeProbs[second]) second = i
                    }
                    val topProb = nodeProbs[topIdx]
                    val topNode = bundle.candidateNodes[topIdx]

                    if (!topProb.isFinite() || topProb < MIN_NODE_CONFIDENCE) {
                        val msg = "无法确定要点击哪个位置。"
                        modelManager.recordLowConfidence(msg)
                        PlannerOutput.RequestTakeover(
                            reason = msg,
                            suggestedUserAction = "请手动点击目标控件后继续执行。"
                        )
                    } else if (second >= 0 && (topProb - nodeProbs[second]) < AMBIGUITY_MARGIN &&
                        topNode.displayLabel.isNotBlank() &&
                        topNode.displayLabel == bundle.candidateNodes[second].displayLabel
                    ) {
                        askWhich(listOf(topNode, bundle.candidateNodes[second]), input)
                    } else {
                        PlannerOutput.ProposeAction(
                            action = AgentAction.Click(topNode.nodeId),
                            expect = ActionExpectation.NodeStateChanged(topNode.nodeId),
                            rationale = "点击“${topNode.displayLabel}”",
                            extractedUpdates = extractedUpdates
                        )
                    }
                }
            }

            2 -> { // SET_TEXT
                val editable = bundle.candidateNodes.firstOrNull { it.isEditable && !it.isPassword }
                val textToWrite = bundle.composedWriteText
                if (editable == null || textToWrite.isNullOrBlank()) {
                    PlannerOutput.RequestTakeover(
                        reason = "暂时找不到输入框或待填内容。",
                        suggestedUserAction = "请检查当前输入框状态或手动补充输入。"
                    )
                } else {
                    PlannerOutput.ProposeAction(
                        action = AgentAction.SetText(editable.nodeId, textToWrite),
                        expect = ActionExpectation.FieldEquals(editable.nodeId, textToWrite),
                        rationale = "填写已核对的内容",
                        extractedUpdates = extractedUpdates
                    )
                }
            }

            3 -> { // SCROLL_TO_FIND
                val container = bundle.candidateNodes.firstOrNull { it.isScrollable }
                val query = bundle.parsedGoal.targetNavQuery
                if (container == null || query.isNullOrBlank()) {
                    PlannerOutput.RequestTakeover(
                        reason = "暂时无法继续查找。",
                        suggestedUserAction = "请手动滑动到目标位置后继续。"
                    )
                } else {
                    PlannerOutput.ProposeAction(
                        action = AgentAction.ScrollToFind(
                            containerNodeId = container.nodeId,
                            query = query,
                            exact = true,
                            autoClick = true,
                            maxPages = 8
                        ),
                        expect = ActionExpectation.None,
                        rationale = "查找“$query”",
                        extractedUpdates = extractedUpdates
                    )
                }
            }

            4 -> { // SCROLL
                val container = bundle.candidateNodes.firstOrNull { it.isScrollable }
                if (container == null) {
                    PlannerOutput.RequestTakeover(
                        reason = "当前页面不可滚动且未发现匹配控件。",
                        suggestedUserAction = "请手动切换至目标界面后继续。"
                    )
                } else {
                    PlannerOutput.ProposeAction(
                        action = AgentAction.Scroll(container.nodeId, ScrollDirection.DOWN),
                        expect = ActionExpectation.ViewportChanged,
                        rationale = "向下滚动",
                        extractedUpdates = extractedUpdates
                    )
                }
            }

            5 -> { // BACK
                PlannerOutput.ProposeAction(
                    action = AgentAction.Back,
                    expect = ActionExpectation.None,
                    rationale = "返回上一页",
                    extractedUpdates = extractedUpdates
                )
            }

            6 -> { // FINISH
                val expected = linkedMapOf<String, String>()
                val fact = bundle.extractedVisibleFact
                val summary = when {
                    fact != null -> {
                        expected[fact.first] = fact.second
                        "${fact.first}：${fact.second}"
                    }
                    input.extractedFields.isNotEmpty() -> {
                        input.extractedFields.forEach { (k, f) -> expected[k] = f.value }
                        val desc = input.extractedFields.values.joinToString("，") { "${it.key}=${it.value}" }
                        "已核对：$desc"
                    }
                    bundle.parsedGoal.targetNavQuery != null -> {
                        val q = bundle.parsedGoal.targetNavQuery
                        expected["page"] = q
                        "已打开“$q”。"
                    }
                    else -> "任务已完成。"
                }
                PlannerOutput.CompleteCandidate(
                    summary = summary,
                    expectedFieldValues = expected
                )
            }

            else -> { // REQUEST_TAKEOVER (7)
                PlannerOutput.RequestTakeover(
                    reason = "这一步需要你来确认。",
                    suggestedUserAction = "核对页面后点“继续任务”。"
                )
            }
        }
    }

    /** 明确的“打开应用，进入栏目”可按名称直达。模糊目标仍由模型判断，所有点击都经策略层复核。 */
    private fun directStep(input: PlannerInput, apps: List<InstalledAppInfo>): PlannerOutput? {
        val match = directNavigation.matchEntire(input.goal.instruction.trim()) ?: return null
        val (name, destination) = match.destructured
        val app = apps.singleOrNull { it.label == name } ?: return null
        if (destination.isNotBlank()) {
            // 包含读取、写入或跨应用目标的复合指令必须交给完整规划器，不能提前报完成。
            val goal = EdgeFeatureExtractor.parseGoal(input.goal.instruction, apps)
            if (goal.targetNavQuery != destination || goal.requiresReadInfo || goal.requiresWriteText ||
                goal.secondaryAppHint != null) return null
        }
        val screen = input.observation
        if (screen.packageName != app.packageName) {
            if (input.historySummary.any { it.packageName == app.packageName }) return null
            return PlannerOutput.ProposeAction(
                AgentAction.OpenApp(app.packageName), ActionExpectation.WindowPackage(app.packageName), "打开$name"
            )
        }
        if (destination.isBlank()) return PlannerOutput.CompleteCandidate("已打开“$name”。", emptyMap())
        val targets = screen.nodes.filter { node ->
            node.isVisibleToUser && node.isEnabled && !node.isPassword && node.bounds.isValid &&
                node.displayLabel.trim() == destination
        }
        // 折叠工具栏常用无障碍描述标注页名。必须同时找到可见标题，不能只凭窗口名判断完成。
        val selected = targets.any { label ->
            val id = label.viewIdResourceName?.substringAfterLast('/').orEmpty()
            val header = screen.clickTargetOf(label) == null &&
                (screen.windowTitle?.trim() == destination ||
                    (label.bounds.centerY < screen.displayHeight * .22f &&
                        (id == "title" || id.endsWith("_title") || id.endsWith("toolbar"))))
            label.isSelected || label.isChecked || header
        }
        if (selected) return PlannerOutput.CompleteCandidate("已打开“$destination”。", mapOf("page" to destination))
        if (input.consecutiveNoProgressCount != 0) return null
        val items = targets.mapNotNull { label ->
            screen.clickTargetOf(label)?.let { it.nodeId to label }
        }.distinctBy { it.first }.map { it.second }
        if (items.size > 1) return askWhich(items, input)
        val target = items.singleOrNull() ?: return null
        return PlannerOutput.ProposeAction(
            AgentAction.Click(target.nodeId), ActionExpectation.NodeStateChanged(target.nodeId), "进入“$destination”"
        )
    }

    private fun askWhich(candidates: List<UiNode>, input: PlannerInput): PlannerOutput.AskUser {
        val ordered = candidates.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
        return PlannerOutput.AskUser(
            question = "有多个同名条目，要打开哪一个？",
            options = ordered.mapIndexed { index, node -> "第${index + 1}项 · ${node.displayLabel}" },
            selectionKey = "edge_node:${input.observation.observationId}",
            reason = "请按页面从上到下、从左到右的顺序选择。",
            nodeIds = ordered.map { it.nodeId }
        )
    }

    private fun buildExtractedUpdates(
        bundle: EdgeFeatureBundle,
        input: PlannerInput
    ): Map<String, ExtractedField> {
        val fact = bundle.extractedVisibleFact ?: return emptyMap()
        if (input.extractedFields[fact.first]?.value == fact.second) return emptyMap()
        return mapOf(
            fact.first to ExtractedField(
                key = fact.first,
                value = fact.second,
                sourcePackage = input.observation.packageName,
                sourceObservationId = input.observation.observationId,
                verified = true
            )
        )
    }

    private fun softmax(logits: FloatArray): FloatArray {
        var maxV = logits[0]
        for (i in 1 until logits.size) if (logits[i] > maxV) maxV = logits[i]
        val out = FloatArray(logits.size)
        var sum = 0.0
        for (i in logits.indices) {
            val e = exp((logits[i] - maxV).toDouble())
            out[i] = e.toFloat()
            sum += e
        }
        if (sum > 0.0) {
            for (i in out.indices) out[i] = (out[i] / sum).toFloat()
        }
        return out
    }
}
