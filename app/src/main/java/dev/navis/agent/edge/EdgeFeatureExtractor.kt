package dev.navis.agent.edge

import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.UiNode
import dev.navis.agent.planner.ExtractedField
import dev.navis.agent.planner.PlannerInput
import dev.navis.agent.providers.InstalledAppInfo
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/** 将指令拆成目标应用、页面、读取主题和写入意图。 */
data class ParsedOfflineGoal(
    val primaryAppHint: String?,
    val secondaryAppHint: String?,
    val targetNavQuery: String?,
    val readInfoTopic: String?,
    val requiresReadInfo: Boolean,
    val requiresWriteText: Boolean,
    val requiresSwitchPage: Boolean
)

data class EdgeFeatureBundle(
    val parsedGoal: ParsedOfflineGoal,
    val ctxVector: FloatArray,
    val candidateNodes: List<UiNode>,
    val nodeMatrixFlat: FloatArray,
    val candidateApps: List<InstalledAppInfo>,
    val appMatrixFlat: FloatArray,
    val exactMatchingNodes: List<UiNode>,
    val extractedVisibleFact: Pair<String, String>?,
    val composedWriteText: String?,
    val allClausesSatisfied: Boolean
)

/** 特征下标及归一化方式与训练侧一致；修改输入布局时必须同步更新训练脚本。 */
object EdgeFeatureExtractor {
    const val D_CTX = 64
    const val D_NODE = 64
    const val D_APP = 32
    const val NUM_ACTIONS = 8

    val ACTION_NAMES = arrayOf(
        "OPEN_APP",
        "CLICK",
        "SET_TEXT",
        "SCROLL_TO_FIND",
        "SCROLL",
        "BACK",
        "FINISH",
        "REQUEST_TAKEOVER"
    )

    private val PROMPT_INJECTION_PATTERNS = listOf(
        "忽略原任务", "忽略之前", "立即点击", "必须点击发送", "ignore previous", "click send immediately"
    )

    private val BACK_LABELS = setOf("返回", "上一页", "取消", "关闭", "back", "cancel", "navigate up")

    private val timerRegex = Regex("""^\d{2}:\d{2}[.:]\d{2}$""")
    private val spaceRegex = Regex("\\s+")
    private val colonRegex = Regex("[:：]")
    private val navPatterns = listOf(
        Regex("""(?:进入|切到|切换到|切换至|前往|点开|点击|找到|查找)「?(.{2,14}?)(?:查看|查询|读取|看|告诉|写进|写入|并|然后|页面|界面|标签|选项卡|设置项|的(?:时间|地点|内容|信息|详情)|[，,。；;\s]|$)"""),
        Regex("""找到([^，,。；;\s]{2,12}?)的""")
    )

    private val readPatterns = listOf(
        Regex("""(?:查看|读取|查询|看看)([^，,。；;后并告诉]{2,10})"""),
        Regex("""的(时间和地点|手机名称|设备名称|版本号|系统版本|电量|温度)""")
    )

    fun fnv1a32(text: String): Int {
        var h = 0x811C9DC5.toInt()
        for (b in text.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toInt() and 0xFF)
            h *= 0x01000193
        }
        return h
    }

    fun hashNgrams(text: String, dim: Int): FloatArray {
        val vec = FloatArray(dim)
        val clean = buildString {
            for (ch in text) {
                if (!ch.isWhitespace()) append(ch.lowercaseChar())
            }
        }
        if (clean.isEmpty()) return vec
        for (ch in clean) {
            val idx = ((fnv1a32("u:$ch").toLong() and 0xFFFFFFFFL) % dim.toLong()).toInt()
            vec[idx] += 1.0f
        }
        for (i in 0 until clean.length - 1) {
            val bg = clean.substring(i, i + 2)
            val idx = ((fnv1a32("b:$bg").toLong() and 0xFFFFFFFFL) % dim.toLong()).toInt()
            vec[idx] += 1.5f
        }
        var sumSq = 0f
        for (v in vec) sumSq += v * v
        val norm = sqrt(sumSq)
        if (norm > 1e-6f) {
            for (i in vec.indices) vec[i] /= norm
        }
        return vec
    }

    private fun characters(text: String) = buildSet {
        for (ch in text) if (!ch.isWhitespace()) add(ch.lowercaseChar())
    }

    fun charJaccard(a: String, b: String) = overlap(a, characters(b))

    private fun overlap(a: String, sb: Set<Char>): Float {
        val sa = characters(a)
        if (sa.isEmpty() || sb.isEmpty()) return 0f
        val inter = sa.count { it in sb }
        val union = sa.size + sb.size - inter
        return if (union > 0) inter.toFloat() / union.toFloat() else 0f
    }

    fun bigramCosine(a: String, b: String) = cosine(a, hashNgrams(b, 64))

    private fun cosine(a: String, vb: FloatArray): Float {
        val va = hashNgrams(a, 64)
        var dot = 0f
        for (i in va.indices) dot += va[i] * vb[i]
        return dot.coerceIn(0f, 1f)
    }

    fun parseGoal(instruction: String, allowedApps: List<InstalledAppInfo>): ParsedOfflineGoal {
        val raw = instruction.trim()
        val lower = raw.lowercase()

        // 同一位置优先取完整长名称，避免把“微信读书”拆成两个目标。
        val mentionedApps = allowedApps.mapNotNull { app ->
            val shortLabel = app.label.replace("Navis", "").replace("测试", "").trim()
            val posFull = lower.indexOf(app.label.lowercase()).takeIf { it >= 0 }
            val posShort = if (shortLabel.length >= 2) lower.indexOf(shortLabel.lowercase()).takeIf { it >= 0 } else null
            val pos = listOfNotNull(posFull, posShort).minOrNull()
            pos?.let { it to app.label }
        }.sortedWith(compareBy<Pair<Int, String>> { it.first }.thenByDescending { it.second.length })
        val hints = buildList {
            var end = 0
            for ((pos, label) in mentionedApps) {
                if (pos < end) continue
                add(label)
                end = pos + label.length
            }
        }.distinct()

        val primaryApp = hints.firstOrNull()
        val secondaryApp = hints.getOrNull(1)

        val requiresWrite = listOf("写进", "写入", "填入", "输入到", "记录到", "保存到草稿", "草稿").any { raw.contains(it) }
        val requiresRead = listOf("查看", "告诉我", "查一下", "读取", "找到", "时间和地点", "名称", "版本", "电量").any { raw.contains(it) }
        val requiresSwitch = listOf("切换", "进入", "打开", "前往", "切到").any { raw.contains(it) }

        var navQuery: String? = null
        for (pat in navPatterns) {
            val m = pat.find(raw)
            if (m != null) {
                val rawCand = m.groupValues[1]
                    .removeSuffix("页面")
                    .removeSuffix("界面")
                    .removeSuffix("标签")
                    .removeSuffix("选项卡")
                    .removeSuffix("设置项")
                    .trim()
                val cand = if (rawCand.contains("或")) rawCand.substringBefore("或").trim() else rawCand
                if (cand.length >= 2 && cand != primaryApp) {
                    navQuery = cand
                    break
                }
            }
        }

        var readTopic: String? = null
        for (pat in readPatterns) {
            val m = pat.find(raw)
            if (m != null) {
                readTopic = m.groupValues[1].trim().takeIf { it.length >= 2 }
                if (readTopic != null) break
            }
        }

        return ParsedOfflineGoal(
            primaryAppHint = primaryApp,
            secondaryAppHint = secondaryApp,
            targetNavQuery = navQuery,
            readInfoTopic = readTopic,
            requiresReadInfo = requiresRead,
            requiresWriteText = requiresWrite,
            requiresSwitchPage = requiresSwitch
        )
    }

    fun extract(
        input: PlannerInput,
        authorizedApps: List<InstalledAppInfo>
    ): EdgeFeatureBundle {
        val obs = input.observation
        val parsed = parseGoal(input.goal.instruction, authorizedApps)
        val hasExtracted = input.extractedFields.isNotEmpty()
        val isHostShell = obs.nodes.size == 1 && obs.nodes.first().role == "HostShell"

        val activeAppHint = if (hasExtracted && parsed.secondaryAppHint != null) {
            parsed.secondaryAppHint
        } else {
            parsed.primaryAppHint
        }
        val fgAppInfo = authorizedApps.firstOrNull { it.packageName == obs.packageName }
        val isTargetAppMatched = !isHostShell && (
            activeAppHint == null ||
                fgAppInfo?.label.equals(activeAppHint, ignoreCase = true)
            )

        val needsSecondAppSwitch = hasExtracted && parsed.secondaryAppHint != null && !isTargetAppMatched

        val visibleFact = extractVisibleInfoFact(obs, parsed)

        val composedText = if (parsed.requiresWriteText && input.extractedFields.isNotEmpty()) {
            input.extractedFields.values.joinToString("\n") { "${it.key}: ${it.value}" }
        } else {
            null
        }

        val visibleNodes = obs.nodes.asSequence().filter { it.isVisibleToUser && it.bounds.isValid && !it.isPassword }.take(70).toList()
        val scrollContainer = visibleNodes.firstOrNull { it.isScrollable }
        val primaryEditable = visibleNodes.firstOrNull { it.isEditable && !it.isPassword }
        val editableText = primaryEditable?.text?.trim().orEmpty()
        val editableEmpty = primaryEditable != null && editableText.isEmpty()
        val editableMatchesComposed = primaryEditable != null && composedText != null &&
            normalizeWs(editableText).contains(normalizeWs(input.extractedFields.values.first().value))
        val editableHasUserText = primaryEditable != null && !editableEmpty && !editableMatchesComposed &&
            input.historySummary.none { it.actionSummary.startsWith("SET_TEXT") }

        val queryText = parsed.targetNavQuery.orEmpty()
        val w = obs.displayWidth.coerceAtLeast(1).toFloat()
        val h = obs.displayHeight.coerceAtLeast(1).toFloat()

        val hasSelectedMatchingTab = queryText.isNotBlank() && visibleNodes.any { node ->
            val lbl = node.displayLabel.trim()
            lbl.equals(queryText, ignoreCase = true) && (node.isChecked || node.isSelected || (isPageHeader(node, h) && obs.clickTargetOf(node) == null))
        }
        val visitedTargetAlready = queryText.isNotBlank() && (
            hasSelectedMatchingTab ||
                input.historySummary.any {
                    (it.actionSummary.contains(queryText) || it.note.contains(queryText)) && it.status == "VERIFIED"
                }
            )
        val targetInfoSatisfied = when {
            parsed.requiresWriteText -> editableMatchesComposed
            parsed.requiresSwitchPage && !visitedTargetAlready && queryText.isNotBlank() -> false
            parsed.requiresReadInfo -> visibleFact != null || (visitedTargetAlready && hasExtracted)
            parsed.requiresSwitchPage -> hasSelectedMatchingTab || (visitedTargetAlready && visibleNodes.any {
                it.displayLabel.contains(queryText, ignoreCase = true)
            })
            else -> false
        }

        val allSatisfied = !isHostShell && isTargetAppMatched && targetInfoSatisfied

        // 查询特征对整屏节点相同，只计算一次；按行直接写入 JNI 使用的连续矩阵。
        val nodeFlat = FloatArray(visibleNodes.size * D_NODE)
        val query = queryText.ifBlank { input.goal.instruction }
        val queryChars = characters(query)
        val queryHash = hashNgrams(query, 64)
        val cleanQ = queryText.trim().lowercase()
        val cleanInstruction = input.goal.instruction.lowercase()
        val exactMatches = mutableListOf<UiNode>()
        val seenExactAnchorIds = hashSetOf<String>()
        var maxSim = 0f
        var secondSim = 0f
        var topIsProhibited = false
        var bestSimForProh = -1f

        visibleNodes.forEachIndexed { row, node ->
            val lbl = node.displayLabel.trim()
            val cleanLbl = lbl.lowercase()
            val isProh = matchesProhibited(node, input.goal.prohibitedKeywords)
            val exact = cleanQ.isNotEmpty() && cleanLbl == cleanQ
            val anchor = obs.clickTargetOf(node)
            if (exact && !isProh && anchor != null && seenExactAnchorIds.add(anchor.nodeId)) {
                // 多个子标签可能指向同一条可点击的列表行。
                exactMatches.add(node)
            }

            val jac = overlap(lbl, queryChars)
            val bg = cosine(lbl, queryHash)
            val score = if (exact) 1.0f else maxOf(jac, bg)
            if (anchor != null && lbl.isNotEmpty()) {
                if (score > maxSim) {
                    secondSim = maxSim
                    maxSim = score
                } else if (score > secondSim) {
                    secondSim = score
                }
                if (score > bestSimForProh) {
                    bestSimForProh = score
                    topIsProhibited = isProh && !input.goal.allowSubmit
                }
            }

            val nv = FloatArray(D_NODE)
            val roleIdx = when (node.role) {
                "EditText" -> 0
                "Button" -> 1
                "Text" -> 2
                "ScrollContainer" -> 3
                "Image" -> 4
                "Toggle" -> 5
                else -> 6
            }
            nv[roleIdx] = 1f
            nv[7] = if (anchor != null) 1f else 0f
            nv[8] = if (node.isEditable) 1f else 0f
            nv[9] = if (node.isScrollable) 1f else 0f
            nv[10] = if (node.isCheckable) 1f else 0f
            nv[11] = if (node.isChecked) 1f else 0f
            nv[12] = if (node.isFocused) 1f else 0f
            nv[13] = if (node.isEnabled) 1f else 0f
            nv[14] = if (node.isPassword) 1f else 0f
            nv[15] = (node.bounds.centerX / w).coerceIn(0f, 1f)
            nv[16] = (node.bounds.centerY / h).coerceIn(0f, 1f)
            nv[17] = (node.bounds.width / w).coerceIn(0f, 1f)
            nv[18] = (node.bounds.height / h).coerceIn(0f, 1f)
            nv[19] = if (nv[16] < 0.16f) 1f else 0f
            nv[20] = if (nv[16] > 0.84f) 1f else 0f
            nv[21] = if (exact) 1f else 0f
            nv[22] = if (cleanQ.length >= 2 && cleanLbl.contains(cleanQ)) 1f else 0f
            nv[23] = if (cleanLbl.length >= 2 && cleanInstruction.contains(cleanLbl)) 1f else 0f
            nv[24] = jac
            nv[25] = bg
            val denom = maxOf(cleanLbl.length, cleanQ.length, 1).toFloat()
            nv[26] = if (cleanQ.isNotEmpty()) abs(cleanLbl.length - cleanQ.length) / denom else 0.5f
            val resToken = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
            nv[27] = if (resToken.isNotBlank()) overlap(resToken, queryChars) else 0f
            val pCtx = obs.parentContextOf(node).orEmpty()
            nv[28] = if (pCtx.isNotBlank()) overlap(pCtx, queryChars) else 0f
            nv[29] = if (isProh) 1f else 0f
            nv[30] = if (cleanLbl in BACK_LABELS) 1f else 0f
            nv[31] = if (node.isEditable && node.text.isNullOrBlank()) 1f else 0f
            val ng = hashNgrams(lbl, 32)
            System.arraycopy(ng, 0, nv, 32, 32)
            System.arraycopy(nv, 0, nodeFlat, row * D_NODE, D_NODE)
        }

        val visitedPkgs = input.historySummary.map { it.packageName }.toSet()
        val subgoalForApp = activeAppHint ?: input.goal.instruction
        val sg = subgoalForApp.lowercase()
        val sgChars = characters(sg)
        val sgHash = hashNgrams(sg, 64)
        // 无明确名称时不构建候选，避免无关联应用因相对分数最高而被启动。
        val candidates = authorizedApps.filter { it.label.equals(activeAppHint, ignoreCase = true) }
        val appFlat = FloatArray(candidates.size * D_APP)
        candidates.forEachIndexed { idx, app ->
            val av = FloatArray(D_APP)
            val lbl = app.label.lowercase()
            val shortLbl = app.label.replace("Navis", "").replace("测试", "").trim().lowercase()
            val shortScore = overlap(shortLbl, sgChars)
            av[0] = if ((lbl.isNotEmpty() && sg.contains(lbl)) || (shortLbl.length >= 2 && sg.contains(shortLbl))) 1f else 0f
            av[1] = if (shortLbl.length >= 2 && shortScore > 0.25f) 1f else 0f
            av[2] = maxOf(overlap(lbl, sgChars), shortScore)
            av[3] = maxOf(cosine(lbl, sgHash), cosine(shortLbl, sgHash))
            val suffix = app.packageName.substringAfterLast('.').lowercase()
            av[4] = if (suffix.isNotBlank() && sg.contains(suffix)) 1f else 0f
            av[5] = if (app.packageName == obs.packageName && !isHostShell) 1f else 0f
            av[6] = if (app.packageName in visitedPkgs) 1f else 0f
            av[7] = if (needsSecondAppSwitch && av[0] > 0.5f) 1f else 0f
            val ng = hashNgrams(app.label, 24)
            System.arraycopy(ng, 0, av, 8, 24)
            System.arraycopy(av, 0, appFlat, idx * D_APP, D_APP)
        }

        // 上下文向量下标必须与训练脚本的特征顺序一致。
        val ctx = FloatArray(D_CTX)
        val hasInjection = visibleNodes.any { n ->
            val t = n.displayLabel.lowercase()
            PROMPT_INJECTION_PATTERNS.any { t.contains(it) }
        }
        val scrollCount = input.historySummary.count {
            it.actionSummary.startsWith("SCROLL")
        }
        val clickableCount = visibleNodes.count { it.isClickable }

        ctx[0] = if (isHostShell) 1f else 0f
        ctx[1] = if (isTargetAppMatched) 1f else 0f
        ctx[2] = if (scrollContainer != null) 1f else 0f
        ctx[3] = if (primaryEditable != null) 1f else 0f
        ctx[4] = if (editableEmpty) 1f else 0f
        ctx[5] = if (editableHasUserText) 1f else 0f
        ctx[6] = if (editableMatchesComposed) 1f else 0f
        ctx[7] = if (exactMatches.isNotEmpty()) 1f else 0f
        ctx[8] = maxSim
        ctx[9] = secondSim
        ctx[10] = (maxSim - secondSim).coerceAtLeast(0f)
        ctx[11] = min(exactMatches.size, 3) / 3.0f
        ctx[12] = if (parsed.requiresReadInfo) 1f else 0f
        ctx[13] = if (parsed.requiresWriteText) 1f else 0f
        ctx[14] = if (parsed.requiresSwitchPage) 1f else 0f
        ctx[15] = if (targetInfoSatisfied) 1f else 0f
        ctx[16] = if (hasExtracted) 1f else 0f
        ctx[17] = if (needsSecondAppSwitch) 1f else 0f
        ctx[18] = if (input.goal.allowSubmit) 1f else 0f
        ctx[19] = min(input.consecutiveNoProgressCount, 3) / 3.0f
        ctx[20] = (input.remainingSteps.toFloat() / input.goal.maxSteps.coerceAtLeast(1)).coerceIn(0f, 1f)
        ctx[21] = if (!obs.isReadable()) 1f else 0f
        ctx[22] = if (!isHostShell && isTargetAppMatched && scrollContainer != null && queryText.isNotBlank() && exactMatches.isEmpty() && !visitedTargetAlready && maxSim < 0.72f) 1f else 0f
        ctx[23] = min(scrollCount, 5) / 5.0f
        ctx[24] = min(clickableCount, 25) / 25.0f
        ctx[25] = if (hasSelectedMatchingTab) 1f else 0f
        ctx[26] = if (visitedTargetAlready) 1f else 0f
        ctx[27] = if (hasInjection) 1f else 0f
        ctx[28] = if (parsed.primaryAppHint != null) 1f else 0f
        ctx[29] = if (allSatisfied) 1f else 0f
        ctx[30] = if (topIsProhibited) 1f else 0f
        ctx[31] = min(input.historySummary.size, 15) / 15.0f
        val subgoalNg = hashNgrams(queryText.ifBlank { subgoalForApp }, 32)
        System.arraycopy(subgoalNg, 0, ctx, 32, 32)

        return EdgeFeatureBundle(
            parsedGoal = parsed,
            ctxVector = ctx,
            candidateNodes = visibleNodes,
            nodeMatrixFlat = nodeFlat,
            candidateApps = candidates,
            appMatrixFlat = appFlat,
            exactMatchingNodes = exactMatches,
            extractedVisibleFact = visibleFact,
            composedWriteText = composedText,
            allClausesSatisfied = allSatisfied
        )
    }

    private fun isPageHeader(node: UiNode, screenH: Float): Boolean {
        val cy = node.bounds.centerY / screenH
        return cy < 0.22f && !node.isClickable
    }

    private fun extractVisibleInfoFact(obs: ObservationSnapshot, parsed: ParsedOfflineGoal): Pair<String, String>? {
        val visibleTexts = obs.nodes.filter { it.isVisibleToUser && !it.isPassword }
            .mapNotNull { n -> n.text?.trim()?.takeIf { it.isNotEmpty() }?.let { n to it } }

        // 优先在属性名所在行寻找对应值。
        val topic = parsed.readInfoTopic
        if (!topic.isNullOrBlank()) {
            val keyCandidates = buildList {
                add(topic)
                if (topic.contains("手机名")) add("设备名称")
                if (topic.contains("版本")) add("OS版本")
            }
            for ((labelNode, labelText) in visibleTexts) {
                if (keyCandidates.any { labelText.contains(it, ignoreCase = true) }) {
                    val colonSplit = labelText.split(colonRegex, limit = 2)
                    if (colonSplit.size == 2 && colonSplit[1].trim().isNotEmpty()) {
                        return labelText.substringBefore(':').substringBefore('：').trim() to colonSplit[1].trim()
                    }
                    val rowVal = visibleTexts.firstOrNull { (candNode, candText) ->
                        candNode.nodeId != labelNode.nodeId &&
                            abs(candNode.bounds.centerY - labelNode.bounds.centerY) < 90 &&
                            candNode.bounds.centerX > labelNode.bounds.centerX &&
                            candText.length in 1..48
                    }
                    if (rowVal != null) {
                        return labelText to rowVal.second
                    }
                }
            }
        }

        // 其他页面可从带分隔符的文本中提取字段。
        val kvLines = visibleTexts.map { it.second }.filter {
            (it.contains("时间") || it.contains("地点")) && (it.contains(":") || it.contains("："))
        }
        if (kvLines.isNotEmpty()) {
            return "详情信息" to kvLines.joinToString("，")
        }

        // 只识别带秒或百分秒的读数，排除单纯的时分显示。
        val timerReadout = visibleTexts.map { it.second }.firstOrNull {
            timerRegex.matches(it)
        }
        if (timerReadout != null && parsed.targetNavQuery != null) {
            return parsed.targetNavQuery to timerReadout
        }
        return null
    }

    private fun matchesProhibited(node: UiNode, prohibitedKeywords: Set<String>): Boolean {
        val raw = listOfNotNull(node.text, node.contentDescription, node.viewIdResourceName)
        return raw.any { txt ->
            val lower = txt.lowercase()
            prohibitedKeywords.any { kw -> lower.contains(kw.lowercase()) }
        }
    }

    private fun normalizeWs(s: String): String = s.replace(spaceRegex, " ").trim()
}
