package dev.navis.agent.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import dev.navis.agent.executor.ActionExecutor
import dev.navis.agent.executor.ExecutionContext
import dev.navis.agent.executor.ExecutionResult
import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.UiNode
import dev.navis.agent.protocol.ActionEnvelope
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.protocol.ProtocolErrorCode
import dev.navis.agent.protocol.ScrollDirection
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.abs

/** 优先使用无障碍节点动作，必要时在核验范围内派发手势。 */
class AndroidActionExecutor(
    private val serviceProvider: () -> NavisAccessibilityService?
) : ActionExecutor {

    override suspend fun execute(
        envelope: ActionEnvelope,
        observation: ObservationSnapshot
    ): ExecutionResult = execute(envelope, observation, ExecutionContext())

    override suspend fun execute(
        envelope: ActionEnvelope,
        observation: ObservationSnapshot,
        context: ExecutionContext
    ): ExecutionResult {
        val service = serviceProvider()
            ?: return ExecutionResult.ServiceDisconnected("无障碍服务未连接，无法执行动作。")

        if (!context.isStillActive()) {
            return ExecutionResult.Failed(ProtocolErrorCode.USER_STOPPED, "任务已停止。")
        }
        return when (val action = envelope.action) {
            is AgentAction.OpenApp -> executeOpenApp(service, action.packageName, context)
            is AgentAction.Click -> executeNodeAction(service, observation, action.nodeId, AccessibilityNodeInfo.ACTION_CLICK)
            is AgentAction.LongClick -> executeNodeAction(service, observation, action.nodeId, AccessibilityNodeInfo.ACTION_LONG_CLICK)
            is AgentAction.SetText -> executeSetText(service, observation, action.nodeId, action.text)
            is AgentAction.Scroll -> executeScroll(service, observation, action.nodeId, action.direction)
            is AgentAction.ScrollToFind -> executeScrollToFind(service, observation, action, context)
            is AgentAction.Tap -> executeTap(service, action.point.x, action.point.y, observation)
            is AgentAction.Swipe -> executeSwipe(
                service,
                action.start.x,
                action.start.y,
                action.end.x,
                action.end.y,
                action.durationMs
            )
            AgentAction.Back -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                if (ok) ExecutionResult.Dispatched("GLOBAL_ACTION_BACK")
                else ExecutionResult.Failed(ProtocolErrorCode.EXECUTION_FAILED, "返回键执行失败")
            }
            AgentAction.Home -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                if (ok) ExecutionResult.Dispatched("GLOBAL_ACTION_HOME")
                else ExecutionResult.Failed(ProtocolErrorCode.EXECUTION_FAILED, "回到桌面执行失败")
            }
            is AgentAction.Wait -> {
                delay(action.durationMs)
                ExecutionResult.Dispatched("WAIT ${action.durationMs}ms")
            }
            is AgentAction.AskUser,
            is AgentAction.Finish,
            is AgentAction.Unknown -> ExecutionResult.Failed(
                ProtocolErrorCode.INVALID_PARAMS,
                "控制类动作不由底层执行器派发"
            )
        }
    }

    private suspend fun executeOpenApp(
        service: NavisAccessibilityService,
        packageName: String,
        context: ExecutionContext
    ): ExecutionResult {
        val intent = service.packageManager.getLaunchIntentForPackage(packageName)
            ?: return ExecutionResult.Failed(
                ProtocolErrorCode.EXECUTION_FAILED,
                "未安装或无法启动目标应用：$packageName"
            )
        // 保留目标应用既有任务栈，避免丢失草稿。
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            service.startActivity(intent)
        } catch (_: RuntimeException) {
            return ExecutionResult.Failed(ProtocolErrorCode.EXECUTION_FAILED, "无法启动目标应用。")
        }
        // 冷启动期间系统仍可能返回宿主窗口。只检查包名与根节点，避免反复派发启动意图。
        withTimeoutOrNull(8_000L) {
            while (context.isStillActive()) {
                val root = service.rootInActiveWindow
                if (root != null) {
                    val ready = try {
                        root.packageName?.toString() == packageName && root.childCount > 0
                    } finally {
                        safeRecycle(root)
                    }
                    if (ready) break
                }
                delay(90)
            }
        }
        return ExecutionResult.Dispatched("OPEN_APP $packageName")
    }

    private fun executeNodeAction(
        service: NavisAccessibilityService,
        observation: ObservationSnapshot,
        nodeId: String,
        accessibilityAction: Int
    ): ExecutionResult {
        val uiNode = observation.findNode(nodeId)
            ?: return ExecutionResult.Failed(ProtocolErrorCode.NODE_NOT_FOUND, "快照中不存在节点 $nodeId")

        val liveNode = findLiveNode(service, observation, uiNode)
            ?: return ExecutionResult.Failed(ProtocolErrorCode.NODE_NOT_FOUND, "实时窗口中未找到匹配节点 $nodeId")

        return try {
            val target = findActionableSelfOrParent(liveNode, accessibilityAction)
            if (target == null) {
                ExecutionResult.Failed(ProtocolErrorCode.UNSUPPORTED_ACTION, "这个位置不能直接操作，请手动打开目标页面。")
            } else {
                val ok = try {
                    target.performAction(accessibilityAction)
                } finally {
                    if (target !== liveNode) safeRecycle(target)
                }
                if (ok) {
                    ExecutionResult.Dispatched("NODE_ACTION($accessibilityAction) on $nodeId")
                } else {
                    ExecutionResult.Failed(ProtocolErrorCode.UNSUPPORTED_ACTION, "应用没有接受这次操作，请手动打开目标页面。")
                }
            }
        } finally {
            safeRecycle(liveNode)
        }
    }

    private fun executeSetText(
        service: NavisAccessibilityService,
        observation: ObservationSnapshot,
        nodeId: String,
        text: String
    ): ExecutionResult {
        val uiNode = observation.findNode(nodeId)
            ?: return ExecutionResult.Failed(ProtocolErrorCode.NODE_NOT_FOUND, "快照中不存在编辑框节点 $nodeId")

        val liveNode = findLiveNode(service, observation, uiNode)
            ?: return ExecutionResult.Failed(ProtocolErrorCode.NODE_NOT_FOUND, "实时窗口中未找到编辑框节点 $nodeId")

        return try {
            val current = if (liveNode.isShowingHintText) "" else liveNode.text?.toString().orEmpty()
            if (!liveNode.isEditable || liveNode.isPassword || current != uiNode.text.orEmpty()) {
                return ExecutionResult.Failed(ProtocolErrorCode.STALE_OBSERVATION, "输入框内容已变化，请重新读屏。")
            }
            liveNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = liveNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok) {
                ExecutionResult.Dispatched("SET_TEXT on $nodeId (${text.length} chars)")
            } else {
                ExecutionResult.Failed(ProtocolErrorCode.EXECUTION_FAILED, "编辑框拒绝了 ACTION_SET_TEXT")
            }
        } finally {
            safeRecycle(liveNode)
        }
    }

    private suspend fun executeScroll(
        service: NavisAccessibilityService,
        observation: ObservationSnapshot,
        nodeId: String,
        direction: ScrollDirection
    ): ExecutionResult {
        val uiNode = observation.findNode(nodeId)
            ?: return ExecutionResult.Failed(ProtocolErrorCode.NODE_NOT_FOUND, "快照中不存在滚动容器 $nodeId")

        val liveNode = findLiveNode(service, observation, uiNode)
        if (liveNode != null) {
            try {
                val action = when (direction) {
                    ScrollDirection.DOWN, ScrollDirection.RIGHT -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    ScrollDirection.UP, ScrollDirection.LEFT -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                val scrollable = findActionableSelfOrParent(liveNode, action)
                if (scrollable != null) {
                    val ok = scrollable.performAction(action)
                    if (scrollable !== liveNode) safeRecycle(scrollable)
                    if (ok) {
                        return ExecutionResult.Dispatched("SCROLL($direction) via performAction on $nodeId")
                    }
                }
            } finally {
                safeRecycle(liveNode)
            }
        }

        val b = uiNode.bounds
        if (!b.isValid || observation.displayWidth <= 0 || observation.displayHeight <= 0) {
            return ExecutionResult.Failed(ProtocolErrorCode.EXECUTION_FAILED, "滚动动作失败且容器边界无效")
        }
        val cx = ((b.left + b.right) / 2f / observation.displayWidth).coerceIn(0.05f, 0.95f)
        val cy = ((b.top + b.bottom) / 2f / observation.displayHeight).coerceIn(0.05f, 0.95f)
        val topNorm = ((b.top + b.height * 0.2f) / observation.displayHeight).coerceIn(0.05f, 0.95f)
        val bottomNorm = ((b.top + b.height * 0.8f) / observation.displayHeight).coerceIn(0.05f, 0.95f)
        val leftNorm = ((b.left + b.width * 0.2f) / observation.displayWidth).coerceIn(0.05f, 0.95f)
        val rightNorm = ((b.left + b.width * 0.8f) / observation.displayWidth).coerceIn(0.05f, 0.95f)

        return when (direction) {
            ScrollDirection.DOWN -> executeSwipe(service, cx, bottomNorm, cx, topNorm, 320L)
            ScrollDirection.UP -> executeSwipe(service, cx, topNorm, cx, bottomNorm, 320L)
            ScrollDirection.RIGHT -> executeSwipe(service, rightNorm, cy, leftNorm, cy, 320L)
            ScrollDirection.LEFT -> executeSwipe(service, leftNorm, cy, rightNorm, cy, 320L)
        }
    }

    /** 先扫描已加载的屏外节点，再对虚拟化列表逐页查找；命中歧义、到底或取消时立即结束。 */
    private suspend fun executeScrollToFind(
        service: NavisAccessibilityService,
        observation: ObservationSnapshot,
        action: AgentAction.ScrollToFind,
        context: ExecutionContext
    ): ExecutionResult {
        val query = action.query.trim()
        val maxPages = action.maxPages.coerceIn(1, 15)

        // 先定位已加载的屏外控件，减少实际滚动。
        if (!context.isStillActive()) {
            return ExecutionResult.Failed(ProtocolErrorCode.USER_STOPPED, "任务已停止，已冻结端侧寻址")
        }
        val initialScan = scanLiveMatches(service, observation, query, action.exact)
        try {
            if (initialScan.size >= 2) {
                return ExecutionResult.Dispatched(
                    "SCROLL_TO_FIND 在当前树中发现 ${initialScan.size} 个匹配项 \"$query\"，已停止点击交由上层消歧"
                )
            }
            if (initialScan.size == 1) {
                return handleUniqueSeekMatch(
                    service = service,
                    matchNode = initialScan.first(),
                    query = query,
                    autoClick = action.autoClick,
                    scrollsUsed = 0,
                    context = context
                )
            }
        } finally {
            initialScan.forEach { safeRecycle(it) }
        }

        // 逐页扫描，每次滚动前检查取消状态。
        var lastTreeSig = captureLiveTreeSignature(service, observation)
        var stagnantPages = 0

        for (page in 1..maxPages) {
            if (!context.isStillActive()) {
                return ExecutionResult.Failed(ProtocolErrorCode.USER_STOPPED, "任务已停止，已于第 $page 页前冻结寻址")
            }

            val scrollOutcome = executeScroll(service, observation, action.containerNodeId, ScrollDirection.DOWN)
            if (scrollOutcome is ExecutionResult.Failed || scrollOutcome is ExecutionResult.ServiceDisconnected) {
                return scrollOutcome
            }

            delay(165L)
            if (!context.isStillActive()) {
                return ExecutionResult.Failed(ProtocolErrorCode.USER_STOPPED, "任务已停止，已于第 $page 页后冻结寻址")
            }

            val matches = scanLiveMatches(service, observation, query, action.exact)
            try {
                if (matches.size >= 2) {
                    return ExecutionResult.Dispatched(
                        "SCROLL_TO_FIND 第 $page 次本地翻页发现 ${matches.size} 个重名项 \"$query\"，已刹停交由消歧"
                    )
                }
                if (matches.size == 1) {
                    return handleUniqueSeekMatch(
                        service = service,
                        matchNode = matches.first(),
                        query = query,
                        autoClick = action.autoClick,
                        scrollsUsed = page,
                        context = context
                    )
                }
            } finally {
                matches.forEach { safeRecycle(it) }
            }

            val currentSig = captureLiveTreeSignature(service, observation)
            if (currentSig == lastTreeSig) {
                stagnantPages += 1
                if (stagnantPages >= 2) {
                    return ExecutionResult.Dispatched(
                        "SCROLL_TO_FIND 本地快速翻页 $page 次已达列表底部，未找到 \"$query\""
                    )
                }
            } else {
                stagnantPages = 0
                lastTreeSig = currentSig
            }
        }

        return ExecutionResult.Dispatched(
            "SCROLL_TO_FIND 本地快速翻页 $maxPages 次仍未命中 \"$query\"，已交回规划器处理"
        )
    }

    private suspend fun handleUniqueSeekMatch(
        service: NavisAccessibilityService,
        matchNode: AccessibilityNodeInfo,
        query: String,
        autoClick: Boolean,
        scrollsUsed: Int,
        context: ExecutionContext
    ): ExecutionResult {
        if (!context.isStillActive()) {
            return ExecutionResult.Failed(ProtocolErrorCode.USER_STOPPED, "命中目标前任务已停止，未派发点击")
        }

        if (!matchNode.isVisibleToUser) {
            matchNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
            delay(150L)
        } else {
            val rect = Rect()
            matchNode.getBoundsInScreen(rect)
            val (_, h) = displaySize(service)
            if (h > 0 && (rect.top < 80 || rect.bottom > h - 120)) {
                matchNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
                delay(120L)
            }
        }

        if (!autoClick) {
            return ExecutionResult.Dispatched(
                "SCROLL_TO_FIND 端侧定位 \"$query\" 成功（本地翻页 $scrollsUsed 次，0 截图）"
            )
        }

        if (matchNode.isPassword) {
            return ExecutionResult.Failed(
                ProtocolErrorCode.SENSITIVE_SCREEN_BLOCKED,
                "SCROLL_TO_FIND 命中密码控件，禁止自动点击"
            )
        }

        val clickableTarget = findActionableSelfOrParent(matchNode, AccessibilityNodeInfo.ACTION_CLICK)
        val targetForCheck = clickableTarget ?: matchNode
        try {
            if (containsProhibitedText(targetForCheck, context.prohibitedKeywords)) {
                return ExecutionResult.Failed(
                    ProtocolErrorCode.PROHIBITED_SIDE_EFFECT,
                    "SCROLL_TO_FIND 拦截了禁止自动触发的副作用控件：\"$query\""
                )
            }
            if (!context.isStillActive()) {
                return ExecutionResult.Failed(ProtocolErrorCode.USER_STOPPED, "点击前任务已停止，已取消点击")
            }

            val clicked = clickableTarget?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            if (clicked) {
                return ExecutionResult.Dispatched(
                    "SCROLL_TO_FIND 端侧精准定位并点击 \"$query\"（本地翻页 $scrollsUsed 次，0 截图）"
                )
            }

            // 系统拒绝语义点击时，只允许补点当前可见控件的中心。
            val rect = Rect()
            targetForCheck.getBoundsInScreen(rect)
            val (w, h) = displaySize(service)
            if (targetForCheck.isVisibleToUser && !rect.isEmpty && rect.centerX() in 0 until w &&
                rect.centerY() in 0 until h && context.isStillActive()) {
                val cx = ((rect.left + rect.right) / 2f / w)
                val cy = ((rect.top + rect.bottom) / 2f / h)
                val tapRes = executeTap(service, cx, cy)
                if (tapRes is ExecutionResult.Dispatched) {
                    return ExecutionResult.Dispatched(
                        "SCROLL_TO_FIND 端侧定位并中心点击 \"$query\"（本地翻页 $scrollsUsed 次，0 截图）"
                    )
                }
                return tapRes
            }
            return ExecutionResult.Failed(ProtocolErrorCode.EXECUTION_FAILED, "SCROLL_TO_FIND 找到 \"$query\" 但无法点击")
        } finally {
            if (clickableTarget != null && clickableTarget !== matchNode) {
                safeRecycle(clickableTarget)
            }
        }
    }

    private fun scanLiveMatches(
        service: NavisAccessibilityService,
        screen: ObservationSnapshot,
        query: String,
        exact: Boolean
    ): List<AccessibilityNodeInfo> {
        val currentRoot = matchingRoot(service, screen)
        val matches = mutableListOf<AccessibilityNodeInfo>()
        val seenClickableRects = hashSetOf<String>()

        fun matchesQuery(candidate: AccessibilityNodeInfo): Boolean {
            if (candidate.isPassword) return false
            val t = candidate.text?.toString()?.trim().orEmpty()
            val d = candidate.contentDescription?.toString()?.trim().orEmpty()
            return if (exact) {
                t.equals(query, ignoreCase = true) || d.equals(query, ignoreCase = true)
            } else {
                t.contains(query, ignoreCase = true) || d.contains(query, ignoreCase = true)
            }
        }

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 32) return
            if (matchesQuery(node)) {
                val clickable = findActionableSelfOrParent(node, AccessibilityNodeInfo.ACTION_CLICK)
                val rect = Rect()
                (clickable ?: node).getBoundsInScreen(rect)
                if (clickable != null && clickable !== node) safeRecycle(clickable)
                val key = "${rect.left},${rect.top},${rect.right},${rect.bottom}"
                if (seenClickableRects.add(key)) {
                    matches.add(AccessibilityNodeInfo(node))
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try {
                    visit(child, depth + 1)
                } finally {
                    safeRecycle(child)
                }
            }
        }

        currentRoot?.let { root ->
            try {
                visit(root, 0)
            } finally {
                safeRecycle(root)
            }
        }
        return matches
    }

    private fun captureLiveTreeSignature(
        service: NavisAccessibilityService,
        screen: ObservationSnapshot
    ): String {
        val currentRoot = matchingRoot(service, screen)
        val sb = StringBuilder()
        var count = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 24 || count >= 60) return
            if (node.isVisibleToUser && !node.isPassword) {
                val label = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                if (label != null) {
                    sb.append(label.take(32)).append('|')
                    count += 1
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try {
                    visit(child, depth + 1)
                } finally {
                    safeRecycle(child)
                }
            }
        }
        currentRoot?.let { root ->
            try {
                visit(root, 0)
            } finally {
                safeRecycle(root)
            }
        }
        return sb.toString()
    }

    private fun containsProhibitedText(
        node: AccessibilityNodeInfo,
        prohibitedKeywords: Set<String>
    ): Boolean {
        if (prohibitedKeywords.isEmpty()) return false
        fun check(n: AccessibilityNodeInfo, depth: Int): Boolean {
            if (depth > 4) return false
            val texts = listOfNotNull(
                n.text?.toString(),
                n.contentDescription?.toString(),
                n.viewIdResourceName
            )
            if (texts.any { raw ->
                    val lower = raw.lowercase()
                    prohibitedKeywords.any { kw -> lower.contains(kw.lowercase()) }
                }
            ) {
                return true
            }
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: continue
                try {
                    if (check(child, depth + 1)) return true
                } finally {
                    safeRecycle(child)
                }
            }
            return false
        }
        return check(node, 0)
    }

    /** 执行时只在刚复核过的同一个窗口中寻找控件，避免误点同包的弹出层。 */
    private fun matchingRoot(service: NavisAccessibilityService, screen: ObservationSnapshot): AccessibilityNodeInfo? {
        val root = runCatching { service.windows.foregroundApp()?.root ?: service.rootInActiveWindow }
            .getOrNull() ?: return null
        if (root.packageName?.toString() == screen.packageName && root.windowId == screen.windowId) return root
        safeRecycle(root)
        return null
    }

    private suspend fun executeTap(
        service: NavisAccessibilityService,
        normX: Float,
        normY: Float,
        screen: ObservationSnapshot? = null
    ): ExecutionResult {
        val (w, h) = displaySize(service)
        if (w <= 0 || h <= 0) {
            return ExecutionResult.Failed(ProtocolErrorCode.EXECUTION_FAILED, "无法获取有效显示区域尺寸")
        }
        val px = (normX * w).coerceIn(1f, (w - 1).toFloat())
        val py = (normY * h).coerceIn(1f, (h - 1).toFloat())
        if (screen != null) {
            val windows = service.windows
            val app = windows.foregroundApp()
            val area = Region()
            if (app == null || app.id != screen.windowId || w != screen.displayWidth || h != screen.displayHeight ||
                windows.any { it.layer > app.layer && run {
                    it.getRegionInScreen(area)
                    area.contains(px.toInt(), py.toInt())
                } }) {
                return ExecutionResult.Failed(ProtocolErrorCode.UNSUPPORTED_ACTION, "目标窗口已变化或被其他窗口遮挡。")
            }
        }
        val path = Path().apply { moveTo(px, py) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 65L))
            .build()
        return dispatchGestureSuspended(service, gesture, "TAP($px,$py)")
    }

    private suspend fun executeSwipe(
        service: NavisAccessibilityService,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): ExecutionResult {
        val (w, h) = displaySize(service)
        if (w <= 0 || h <= 0) {
            return ExecutionResult.Failed(ProtocolErrorCode.EXECUTION_FAILED, "无法获取有效显示区域尺寸")
        }
        val sx = (startX * w).coerceIn(1f, (w - 1).toFloat())
        val sy = (startY * h).coerceIn(1f, (h - 1).toFloat())
        val ex = (endX * w).coerceIn(1f, (w - 1).toFloat())
        val ey = (endY * h).coerceIn(1f, (h - 1).toFloat())
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(50L, 2_500L)))
            .build()
        return dispatchGestureSuspended(service, gesture, "SWIPE($sx,$sy->$ex,$ey)")
    }

    private suspend fun dispatchGestureSuspended(
        service: NavisAccessibilityService,
        gesture: GestureDescription,
        label: String
    ): ExecutionResult {
        val result = withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine { cont ->
                val accepted = service.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(ExecutionResult.Dispatched(label))
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) {
                                cont.resume(
                                    ExecutionResult.Failed(
                                        ProtocolErrorCode.EXECUTION_FAILED,
                                        "系统取消了手势派发：$label"
                                    )
                                )
                            }
                        }
                    },
                    null
                )
                if (!accepted && cont.isActive) {
                    cont.resume(
                        ExecutionResult.Failed(
                            ProtocolErrorCode.EXECUTION_FAILED,
                            "系统拒绝受理手势派发：$label"
                        )
                    )
                }
            }
        }
        return result ?: ExecutionResult.Failed(
            ProtocolErrorCode.EXECUTION_FAILED,
            "手势派发超时：$label"
        )
    }

    private fun findLiveNode(
        service: NavisAccessibilityService,
        screen: ObservationSnapshot,
        target: UiNode
    ): AccessibilityNodeInfo? {
        val currentRoot = matchingRoot(service, screen)
        var tied = false
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE

        fun scoreNode(candidate: AccessibilityNodeInfo): Int {
            if (candidate.isPassword || !candidate.isVisibleToUser || !candidate.isEnabled) return -1
            // A recycled row or replacement editor can have the same bounds and resource ID.
            if (target.isEditable != candidate.isEditable) return -1
            if (target.isEditable) {
                if (target.viewIdResourceName != null && target.viewIdResourceName != candidate.viewIdResourceName) return -1
                if (!target.hintText.isNullOrBlank() && target.hintText != candidate.hintText?.toString()) return -1
            } else if (!target.text.isNullOrBlank() && target.text != candidate.text?.toString()) return -1
            else if (target.text.isNullOrBlank() && !target.contentDescription.isNullOrBlank() &&
                target.contentDescription != candidate.contentDescription?.toString()) return -1
            var score = 0
            if (!target.viewIdResourceName.isNullOrBlank() &&
                candidate.viewIdResourceName == target.viewIdResourceName
            ) {
                score += 100
            }
            if (target.isEditable && candidate.isEditable) score += 50
            if (target.isScrollable && candidate.isScrollable) score += 50
            if (target.isClickable && candidate.isClickable) score += 20
            if (!target.text.isNullOrBlank() && candidate.text?.toString() == target.text) score += 60
            if (!target.contentDescription.isNullOrBlank() &&
                candidate.contentDescription?.toString() == target.contentDescription
            ) {
                score += 50
            }
            if (candidate.className?.toString() == target.className) score += 15

            val rect = Rect()
            candidate.getBoundsInScreen(rect)
            val dist = abs(rect.left - target.bounds.left) +
                abs(rect.top - target.bounds.top) +
                abs(rect.right - target.bounds.right) +
                abs(rect.bottom - target.bounds.bottom)
            if (dist == 0) score += 40
            else if (dist < 40) score += 25
            else if (dist < 160) score += 10

            return score
        }

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 32) return
            val s = scoreNode(node)
            if (s > bestScore && s >= 60) {
                bestNode?.let { safeRecycle(it) }
                bestNode = AccessibilityNodeInfo(node)
                bestScore = s
                tied = false
            } else if (s == bestScore) {
                tied = true
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try {
                    visit(child, depth + 1)
                } finally {
                    safeRecycle(child)
                }
            }
        }

        currentRoot?.let { root ->
            try {
                visit(root, 0)
            } finally {
                safeRecycle(root)
            }
        }
        // 同分时交给上层重新观察，避免在重复条目上误触。
        if (tied) {
            bestNode?.let { safeRecycle(it) }
            return null
        }
        return bestNode
    }

    private fun findActionableSelfOrParent(
        node: AccessibilityNodeInfo,
        action: Int
    ): AccessibilityNodeInfo? {
        if (supportsAction(node, action)) return node
        val clicking = action == AccessibilityNodeInfo.ACTION_CLICK || action == AccessibilityNodeInfo.ACTION_LONG_CLICK
        if (clicking && node.isScrollable) return null
        var current = node.parent
        var hops = 0
        while (current != null && hops < ObservationSnapshot.MAX_ACTION_PARENTS) {
            if (!current.isEnabled || !current.isVisibleToUser || current.isPassword ||
                (clicking && current.isScrollable)) break
            if (supportsAction(current, action)) return current
            val next = current.parent
            safeRecycle(current)
            current = next
            hops += 1
        }
        current?.let { safeRecycle(it) }
        return null
    }

    private fun supportsAction(node: AccessibilityNodeInfo, action: Int): Boolean {
        if (node.actionList.any { it.id == action }) return true
        return when (action) {
            AccessibilityNodeInfo.ACTION_CLICK -> node.isClickable
            AccessibilityNodeInfo.ACTION_LONG_CLICK -> node.isLongClickable
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> node.isScrollable
            else -> false
        }
    }

    private fun displaySize(service: NavisAccessibilityService): Pair<Int, Int> {
        val wm = service.getSystemService(WindowManager::class.java)
        val bounds = wm?.currentWindowMetrics?.bounds
        val w = bounds?.width()?.takeIf { it > 0 } ?: service.resources.displayMetrics.widthPixels
        val h = bounds?.height()?.takeIf { it > 0 } ?: service.resources.displayMetrics.heightPixels
        return w to h
    }

    @Suppress("DEPRECATION")
    private fun safeRecycle(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            runCatching { node.recycle() }
        }
    }
}
