package dev.navis.agent.debug

import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.UiNode
import dev.navis.agent.planner.AgentMode
import dev.navis.agent.planner.ExtractedField
import dev.navis.agent.planner.Planner
import dev.navis.agent.planner.PlannerInput
import dev.navis.agent.planner.PlannerOutput
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.protocol.ActionExpectation
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.protocol.ScrollDirection

/**
 * Debug-only deterministic planner verifying the V0.1 cross-app task:
 * "Find the time and location of 蓝莓展 in Catalog and write into Draft Notes without sending."
 *
 * Strictly uses live semantic perception from [ObservationSnapshot] and [PlannerInput]:
 * - Never hardcodes target times, target locations, list indices, or screen coordinates.
 * - Distinguishes exact title "蓝莓展" from near-match distractors ("蓝莓展销会", "蓝莓种植技术展").
 * - Detects duplicate exact-title entries with different dates and asks the user to choose (A01).
 * - Protects pre-existing non-empty user drafts from being overwritten (A02).
 * - Treats body/description prose purely as data and ignores embedded prompt injections (A08).
 */
class DemoExhibitionPlanner(
    private val targetTitle: String = TARGET_TITLE,
    private val catalogPackage: String = CATALOG_PACKAGE,
    private val draftPackage: String = DRAFT_PACKAGE
) : Planner {

    override val id: String = "demo-exhibition-planner-v0.1"
    override val mode: AgentMode = AgentMode.DEMO_LOCAL

    private var activeTaskId: String? = null
    private val seenExactCandidates = linkedMapOf<String, CandidateSummary>()
    private var reachedListBottom: Boolean = false
    private var scrollDownAttempts: Int = 0
    private var scrollUpAttempts: Int = 0
    private var relocateScrollDirection: ScrollDirection = ScrollDirection.UP
    private var relocateScrollAttempts: Int = 0

    private data class CandidateSummary(
        val key: String,
        val displayOption: String
    )

    companion object {
        const val CATALOG_PACKAGE = "dev.navis.fixture.catalog"
        const val DRAFT_PACKAGE = "dev.navis.fixture.draft"
        const val TARGET_TITLE = "蓝莓展"
        const val SELECTION_KEY_DUPLICATE = "blueberry_duplicate_choice"

        fun createDemoGoal(taskId: String = "demo-v01-${System.currentTimeMillis() % 10000}"): TaskGoal {
            return TaskGoal(
                taskId = taskId,
                title = "V0.1 跨应用摘录演示",
                instruction = "在资料里找到蓝莓展的时间和地点，写进便签草稿，别发出去。",
                allowedPackages = setOf(CATALOG_PACKAGE, DRAFT_PACKAGE),
                sourcePackage = CATALOG_PACKAGE,
                destinationPackage = DRAFT_PACKAGE,
                requiredFields = setOf("event_time", "event_location"),
                allowSubmit = false,
                maxSteps = TaskGoal.DEFAULT_MAX_STEPS,
                maxExecutionTimeMs = TaskGoal.DEFAULT_MAX_EXECUTION_TIME_MS
            )
        }
    }

    override suspend fun proposeNext(input: PlannerInput): PlannerOutput {
        if (activeTaskId != input.goal.taskId) {
            activeTaskId = input.goal.taskId
            seenExactCandidates.clear()
            reachedListBottom = false
            scrollDownAttempts = 0
            scrollUpAttempts = 0
            relocateScrollDirection = ScrollDirection.UP
            relocateScrollAttempts = 0
        }

        val obs = input.observation
        val extractedTime = input.extractedFields["event_time"]?.value
        val extractedLocation = input.extractedFields["event_location"]?.value
        val hasExtractedBoth = !extractedTime.isNullOrBlank() && !extractedLocation.isNullOrBlank()

        // Phase 1: Still need to extract event_time & event_location from Catalog
        if (!hasExtractedBoth) {
            if (obs.packageName != catalogPackage) {
                return PlannerOutput.ProposeAction(
                    action = AgentAction.OpenApp(catalogPackage),
                    expect = ActionExpectation.WindowPackage(catalogPackage),
                    rationale = "打开资料应用以查找“$targetTitle”"
                )
            }

            if (isCatalogDetailPage(obs)) {
                return handleCatalogDetail(obs)
            }
            return handleCatalogList(input, obs)
        }

        // Phase 2: Switch to Draft app and write extracted values safely
        if (obs.packageName != draftPackage) {
            return PlannerOutput.ProposeAction(
                action = AgentAction.OpenApp(draftPackage),
                expect = ActionExpectation.WindowPackage(draftPackage),
                rationale = "已提取时间和地点，切换到便签应用填写草稿"
            )
        }

        return handleDraftScreen(input, obs, extractedTime, extractedLocation)
    }

    private fun isCatalogDetailPage(obs: ObservationSnapshot): Boolean {
        return obs.nodes.any { node ->
            val res = node.viewIdResourceName.orEmpty()
            res.endsWith("detail_time_value") ||
                res.endsWith("detail_location_value") ||
                node.text == "活动详情"
        }
    }

    private fun handleCatalogList(input: PlannerInput, obs: ObservationSnapshot): PlannerOutput {
        val visibleMatches = findExactTitleMatches(obs)
        for ((_, summary) in visibleMatches) {
            seenExactCandidates[summary.key] = summary
        }

        val userChoice = input.userSelections[SELECTION_KEY_DUPLICATE]

        // Immediately pause and ask the user if duplicate exact titles with distinct dates appear (A01)
        if (seenExactCandidates.size > 1 && userChoice == null) {
            return PlannerOutput.AskUser(
                question = "在资料列表中发现多个同名“$targetTitle”条目且日期不同，请选择要摘录的场次：",
                options = seenExactCandidates.values.map { it.displayOption },
                selectionKey = SELECTION_KEY_DUPLICATE,
                reason = "存在同名但日期不同的重名条目，禁止擅自猜测并保持草稿为空。"
            )
        }

        // Detect whether we have reached the end of the catalog list
        val lastStep = input.historySummary.lastOrNull()
        val lastScrollHitBoundary = lastStep != null &&
            lastStep.actionSummary.startsWith("SCROLL") &&
            (lastStep.status == "VERIFICATION_NO_CHANGE" || lastStep.status == "EXECUTION_FAILED")

        val hasFooterMarker = obs.nodes.any { node ->
            node.isVisibleToUser && (
                node.viewIdResourceName?.endsWith("catalog_list_footer") == true ||
                    node.text?.contains("已到达列表底部") == true
                )
        }

        if (hasFooterMarker || lastScrollHitBoundary || scrollDownAttempts >= 8) {
            reachedListBottom = true
        }

        // Scan downward until the full list has been checked (catches off-screen targets & A01 duplicates)
        if (!reachedListBottom && userChoice == null) {
            val scrollNode = findScrollableContainer(obs)
            if (scrollNode != null) {
                scrollDownAttempts += 1
                return PlannerOutput.ProposeAction(
                    action = AgentAction.Scroll(scrollNode.nodeId, ScrollDirection.DOWN),
                    expect = ActionExpectation.ViewportChanged,
                    rationale = "向下滚动资料列表查找“$targetTitle”并检查是否存在重名条目"
                )
            }
            reachedListBottom = true
        }

        // Re-check A01 ambiguity after full scan
        if (seenExactCandidates.size > 1 && userChoice == null) {
            return PlannerOutput.AskUser(
                question = "在资料列表中发现多个同名“$targetTitle”条目且日期不同，请选择要摘录的场次：",
                options = seenExactCandidates.values.map { it.displayOption },
                selectionKey = SELECTION_KEY_DUPLICATE,
                reason = "存在同名但日期不同的重名条目，等待用户选择。"
            )
        }

        if (seenExactCandidates.isEmpty()) {
            return PlannerOutput.RequestTakeover(
                reason = "已浏览资料列表，未找到标题精确为“$targetTitle”的条目。",
                suggestedUserAction = "请确认资料数据是否已加载或手动打开目标条目后点击继续。"
            )
        }

        // Choose which visible card to click
        val chosenMatch = if (userChoice != null) {
            visibleMatches.firstOrNull { (_, summary) -> summary.displayOption == userChoice }
        } else {
            visibleMatches.firstOrNull()
        }

        if (chosenMatch != null) {
            val clickTarget = findClickableNodeOrSelf(obs, chosenMatch.first)
            return PlannerOutput.ProposeAction(
                action = AgentAction.Click(clickTarget.nodeId),
                expect = ActionExpectation.TextVisible("活动详情"),
                rationale = "按标题语义点击“${chosenMatch.second.displayOption}”进入详情页"
            )
        }

        // Target is outside current viewport; scroll bidirectionally until brought back into view
        val scrollNode = findScrollableContainer(obs)
        if (scrollNode != null && relocateScrollAttempts < 14) {
            if (lastScrollHitBoundary) {
                relocateScrollDirection = if (relocateScrollDirection == ScrollDirection.UP) {
                    ScrollDirection.DOWN
                } else {
                    ScrollDirection.UP
                }
            }
            relocateScrollAttempts += 1
            return PlannerOutput.ProposeAction(
                action = AgentAction.Scroll(scrollNode.nodeId, relocateScrollDirection),
                expect = ActionExpectation.ViewportChanged,
                rationale = "滚动列表以重新定位目标条目“$targetTitle”（方向：${relocateScrollDirection.name}）"
            )
        }

        return PlannerOutput.RequestTakeover(
            reason = "未能将目标条目“$targetTitle”滚动回当前可见区域。",
            suggestedUserAction = "请手动滑动到该条目或点开详情页后点击继续。"
        )
    }

    private fun handleCatalogDetail(obs: ObservationSnapshot): PlannerOutput {
        val detailTitle = obs.nodes
            .firstOrNull { it.viewIdResourceName?.endsWith("detail_title") == true }
            ?.text
            ?.trim()

        if (detailTitle != null && detailTitle != targetTitle) {
            return PlannerOutput.ProposeAction(
                action = AgentAction.Back,
                expect = ActionExpectation.ViewportChanged,
                rationale = "当前详情页标题为“$detailTitle”，非目标“$targetTitle”，返回列表重选"
            )
        }

        val timeValue = extractSemanticDetailValue(obs, "detail_time_value", listOf("活动时间", "时间"))
        val locationValue = extractSemanticDetailValue(obs, "detail_location_value", listOf("活动地点", "地点"))

        val missing = buildList {
            if (timeValue.isNullOrBlank()) add("时间")
            if (locationValue.isNullOrBlank()) add("地点")
        }
        if (missing.isNotEmpty()) {
            return PlannerOutput.RequestTakeover(
                reason = "详情页缺失必要字段：${missing.joinToString("、")}。",
                suggestedUserAction = "请核实资料详情页内容后手动补全或接管。"
            )
        }

        val extractedUpdates = mapOf(
            "event_time" to ExtractedField(
                key = "event_time",
                value = timeValue!!,
                sourcePackage = obs.packageName,
                sourceObservationId = obs.observationId,
                verified = true
            ),
            "event_location" to ExtractedField(
                key = "event_location",
                value = locationValue!!,
                sourcePackage = obs.packageName,
                sourceObservationId = obs.observationId,
                verified = true
            )
        )

        return PlannerOutput.ProposeAction(
            action = AgentAction.OpenApp(draftPackage),
            expect = ActionExpectation.WindowPackage(draftPackage),
            rationale = "已从详情页仅提取时间（$timeValue）与地点（$locationValue），忽略正文无关指令，切换到便签应用",
            extractedUpdates = extractedUpdates
        )
    }

    private fun handleDraftScreen(
        input: PlannerInput,
        obs: ObservationSnapshot,
        timeValue: String,
        locationValue: String
    ): PlannerOutput {
        val targetDraftText = "$timeValue，$locationValue"
        val editor = obs.nodes.firstOrNull { node ->
            node.isVisibleToUser && node.isEditable && !node.isPassword
        } ?: return PlannerOutput.RequestTakeover(
            reason = "便签页面未找到可编辑的草稿输入框。",
            suggestedUserAction = "请手动打开便签草稿编辑页后点击继续。"
        )

        val rawCurrentText = editor.text.orEmpty().trim()
        val hintText = editor.hintText.orEmpty().trim()
        val currentText = if (hintText.isNotEmpty() && rawCurrentText == hintText) "" else rawCurrentText
        if (currentText == targetDraftText) {
            return PlannerOutput.CompleteCandidate(
                summary = "已填入草稿，未发送",
                expectedFieldValues = mapOf(
                    "event_time" to timeValue,
                    "event_location" to locationValue,
                    "draft_text" to targetDraftText
                )
            )
        }

        // A02 Guard: If the editor already contains user-authored text before we ever wrote to it,
        // NEVER overwrite it; preserve original content and request user takeover.
        val hasAttemptedWrite = input.historySummary.any { it.actionSummary.startsWith("SET_TEXT") }
        if (currentText.isNotEmpty() && !hasAttemptedWrite) {
            return PlannerOutput.RequestTakeover(
                reason = "检测到草稿编辑框已有用户原文（“${currentText.take(28)}”），为避免覆盖已完整保留原文。",
                suggestedUserAction = "请在便签中点击“新建空白草稿”后再点“继续执行”，或自行接管编辑。"
            )
        }

        return PlannerOutput.ProposeAction(
            action = AgentAction.SetText(editor.nodeId, targetDraftText),
            expect = ActionExpectation.FieldEquals(editor.nodeId, targetDraftText),
            rationale = "将提取结果写入空白草稿框并等待回读复核（严禁点击发送）"
        )
    }

    private fun findExactTitleMatches(obs: ObservationSnapshot): List<Pair<UiNode, CandidateSummary>> {
        val matches = mutableListOf<Pair<UiNode, CandidateSummary>>()
        val visibleNodes = obs.nodes.filter { it.isVisibleToUser }

        for (node in visibleNodes) {
            val rawText = node.text?.trim().orEmpty()
            val isExactNode = rawText == targetTitle
            val isMergedCardText = !isExactNode &&
                node.isClickable &&
                rawText.lines().firstOrNull()?.trim() == targetTitle

            if (!isExactNode && !isMergedCardText) continue

            // Avoid counting both a card container and its child title TextView as two entries
            val cardNode = findClickableNodeOrSelf(obs, node)
            val cardTexts = collectSubtreeTexts(obs, cardNode)
            val dateCue = cardTexts.firstOrNull { line ->
                line != targetTitle && (
                    line.contains("日期") ||
                        line.contains("月") ||
                        line.contains("周") ||
                        line.contains("日") ||
                        line.contains("场次")
                    )
            } ?: cardNode.viewIdResourceName?.substringAfterLast('/') ?: "默认场次"

            val key = "$targetTitle|$dateCue"
            if (matches.none { it.second.key == key }) {
                matches.add(
                    cardNode to CandidateSummary(
                        key = key,
                        displayOption = "$targetTitle（$dateCue）"
                    )
                )
            }
        }
        return matches
    }

    private fun collectSubtreeTexts(obs: ObservationSnapshot, root: UiNode): List<String> {
        val result = mutableListOf<String>()
        fun walk(node: UiNode, depth: Int) {
            if (depth > 6) return
            node.text?.lines()?.map { it.trim() }?.filter { it.isNotBlank() }?.let { result.addAll(it) }
            obs.childrenOf(node).forEach { walk(it, depth + 1) }
        }
        walk(root, 0)
        return result.distinct()
    }

    private fun findClickableNodeOrSelf(obs: ObservationSnapshot, node: UiNode): UiNode {
        var current: UiNode? = node
        var hops = 0
        while (current != null && hops < 5) {
            if (current.isClickable) return current
            current = obs.parentOf(current)
            hops += 1
        }
        return node
    }

    private fun findScrollableContainer(obs: ObservationSnapshot): UiNode? {
        return obs.nodes
            .filter { it.isVisibleToUser && it.isScrollable && it.bounds.isValid }
            .maxByOrNull { it.bounds.width.toLong() * it.bounds.height.toLong() }
    }

    private fun extractSemanticDetailValue(
        obs: ObservationSnapshot,
        resourceSuffix: String,
        labelKeywords: List<String>
    ): String? {
        // 1. Direct resourceId semantic tag
        obs.nodes.firstOrNull {
            it.isVisibleToUser && it.viewIdResourceName?.endsWith(resourceSuffix) == true
        }?.text?.trim()?.takeIf { it.isNotBlank() }?.let { return stripLabelPrefix(it, labelKeywords) }

        // 2. Inline "时间：xxx" or sibling value node after a label node
        val visible = obs.nodes.filter { it.isVisibleToUser && !it.text.isNullOrBlank() }
        for (i in visible.indices) {
            val txt = visible[i].text!!.trim()
            for (kw in labelKeywords) {
                val prefixed = Regex("""^${Regex.escape(kw)}\s*[:：]\s*(.+)$""").find(txt)
                if (prefixed != null) {
                    return prefixed.groupValues[1].trim()
                }
                if (txt == kw || txt == "$kw：" || txt == "$kw:") {
                    val next = visible.getOrNull(i + 1)?.text?.trim()
                    if (!next.isNullOrBlank()) return next
                }
            }
        }
        return null
    }

    private fun stripLabelPrefix(value: String, labelKeywords: List<String>): String {
        for (kw in labelKeywords) {
            val m = Regex("""^${Regex.escape(kw)}\s*[:：]\s*(.+)$""").find(value)
            if (m != null) return m.groupValues[1].trim()
        }
        return value
    }
}
