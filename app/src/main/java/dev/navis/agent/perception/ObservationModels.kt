package dev.navis.agent.perception

import java.security.MessageDigest

/** 物理像素坐标；空矩形不可作为点击目标。 */
data class UiBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2
    val isValid: Boolean get() = right > left && bottom > top
}

/** 无障碍控件的只读快照，不跨步骤保留系统节点对象。 */
data class UiNode(
    val nodeId: String,
    val role: String,
    val className: String,
    val viewIdResourceName: String? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    val hintText: String? = null,
    val isClickable: Boolean = false,
    val isLongClickable: Boolean = false,
    val isEditable: Boolean = false,
    val isScrollable: Boolean = false,
    val isCheckable: Boolean = false,
    val isChecked: Boolean = false,
    val isEnabled: Boolean = true,
    val isFocused: Boolean = false,
    val isVisibleToUser: Boolean = true,
    val isPassword: Boolean = false,
    val bounds: UiBounds = UiBounds(0, 0, 0, 0),
    val parentId: String? = null,
    val childIds: List<String> = emptyList(),
    val siblingIndex: Int = 0,
    val isSelected: Boolean = false
) {
    val displayLabel: String
        get() = text?.takeIf { it.isNotBlank() }
            ?: contentDescription?.takeIf { it.isNotBlank() }
            ?: hintText.orEmpty()

    /** 提取重定位所需的稳定特征，排除本次遍历产生的临时编号。 */
    fun toSemanticLocator(parentContext: String? = null): SemanticLocator {
        return SemanticLocator(
            viewIdResourceName = viewIdResourceName?.takeIf { it.isNotBlank() },
            role = role,
            className = className,
            contentDescription = contentDescription?.takeIf { it.isNotBlank() },
            hintText = hintText?.takeIf { it.isNotBlank() },
            staticText = if (isEditable) null else text?.takeIf { it.isNotBlank() },
            isEditable = isEditable,
            isClickable = isClickable,
            isScrollable = isScrollable,
            parentContext = parentContext?.takeIf { it.isNotBlank() },
            siblingIndex = siblingIndex
        )
    }
}

/** 控件语义定位信息，用于比较两次读屏结果。 */
data class SemanticLocator(
    val viewIdResourceName: String? = null,
    val role: String,
    val className: String,
    val contentDescription: String? = null,
    val hintText: String? = null,
    val staticText: String? = null,
    val isEditable: Boolean = false,
    val isClickable: Boolean = false,
    val isScrollable: Boolean = false,
    val parentContext: String? = null,
    val siblingIndex: Int = 0
)

sealed interface LocateResult {
    data class Unique(val node: UiNode) : LocateResult
    data class Ambiguous(val candidates: List<UiNode>) : LocateResult
    data object NotFound : LocateResult
}

/** 同一时刻的窗口和节点树，指纹只用于判断界面变化。 */
data class ObservationSnapshot(
    val observationId: String,
    val timestampMs: Long,
    val packageName: String,
    val activityName: String? = null,
    val windowId: Int = -1,
    val windowTitle: String? = null,
    val displayWidth: Int,
    val displayHeight: Int,
    val rotation: Int = 0,
    val nodes: List<UiNode>,
    val excludedSelfWindowsCount: Int = 0,
    val isProtectedWindow: Boolean = false,
    val screenshotStatus: String = "NOT_REQUESTED",
    val screenFingerprint: String = computeFingerprint(
        packageName = packageName,
        windowId = windowId,
        rotation = rotation,
        nodes = nodes
    )
) {
    private val nodesById: Map<String, UiNode> by lazy { nodes.associateBy { it.nodeId } }

    fun findNode(nodeId: String): UiNode? = nodesById[nodeId]

    fun parentOf(node: UiNode): UiNode? = node.parentId?.let { nodesById[it] }

    /** 与系统执行器对齐：标签与可点击行之间可能隔着多层布局，不跨越滚动容器。 */
    fun clickTargetOf(node: UiNode): UiNode? {
        var item = node
        for (level in 0..MAX_ACTION_PARENTS) {
            if (!item.isEnabled || !item.isVisibleToUser || item.isPassword) return null
            if (level > 0 && item.isScrollable) break
            if (item.isClickable) return item
            if (item.isScrollable || level == MAX_ACTION_PARENTS) break
            item = parentOf(item) ?: break
        }
        return null
    }

    fun childrenOf(node: UiNode): List<UiNode> = node.childIds.mapNotNull { nodesById[it] }

    fun parentContextOf(node: UiNode): String? {
        val parent = parentOf(node) ?: return null
        return parent.viewIdResourceName ?: parent.contentDescription ?: parent.text
    }

    /** 排除采集序号和时间，保留权限状态、可见性、目标位置与窗口身份。 */
    fun sameInteractiveScreen(other: ObservationSnapshot): Boolean =
        isReadable() && other.isReadable() && packageName == other.packageName &&
            windowId == other.windowId && rotation == other.rotation &&
            displayWidth == other.displayWidth && displayHeight == other.displayHeight &&
            activityName == other.activityName && windowTitle == other.windowTitle &&
            screenFingerprint == other.screenFingerprint && nodes.size == other.nodes.size &&
            nodes.indices.all { i ->
                val old = nodes[i]
                val fresh = other.nodes[i]
                old == fresh || (old.copy(nodeId = fresh.nodeId) == fresh)
            }

    fun isReadable(): Boolean = !isProtectedWindow && packageName.isNotBlank() && nodes.isNotEmpty()

    companion object {
        const val MAX_ACTION_PARENTS = 12

        fun computeFingerprint(
            packageName: String,
            windowId: Int,
            rotation: Int,
            nodes: List<UiNode>
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update("$packageName|$windowId|$rotation|${nodes.size}\n".toByteArray())
            for (n in nodes) {
                val safeText = if (n.isPassword) "***" else (n.text.orEmpty())
                val line = "${n.viewIdResourceName.orEmpty()}|${n.role}|$safeText|${n.contentDescription.orEmpty()}|${n.isChecked}|${n.isSelected}|${n.bounds.left},${n.bounds.top},${n.bounds.right},${n.bounds.bottom}\n"
                digest.update(line.toByteArray())
            }
            return digest.digest().toHexString(0, 12)
        }
    }
}

/** 按语义与几何位置重新匹配控件，保留同分歧义交给上层处理。 */
object SemanticNodeMatcher {
    fun relocate(
        sourceSnapshot: ObservationSnapshot,
        sourceNodeId: String,
        targetSnapshot: ObservationSnapshot
    ): LocateResult {
        val sourceNode = sourceSnapshot.findNode(sourceNodeId) ?: return LocateResult.NotFound
        val locator = sourceNode.toSemanticLocator(sourceSnapshot.parentContextOf(sourceNode))
        return locate(locator, targetSnapshot)
    }

    fun locate(locator: SemanticLocator, snapshot: ObservationSnapshot): LocateResult {
        val visibleNodes = snapshot.nodes.filter { it.isVisibleToUser }
        if (visibleNodes.isEmpty()) return LocateResult.NotFound

        // 优先匹配资源标识与控件能力。
        if (!locator.viewIdResourceName.isNullOrBlank()) {
            val byResource = visibleNodes.filter {
                it.viewIdResourceName == locator.viewIdResourceName &&
                    it.isEditable == locator.isEditable
            }
            if (byResource.size == 1) return LocateResult.Unique(byResource.first())
            if (byResource.size > 1) {
                val narrowed = narrowBySecondaryCues(byResource, locator, snapshot)
                return when (narrowed.size) {
                    1 -> LocateResult.Unique(narrowed.first())
                    0 -> LocateResult.Ambiguous(byResource)
                    else -> LocateResult.Ambiguous(narrowed)
                }
            }
        }

        // 输入内容会变化，编辑框按提示、描述和角色定位。
        if (locator.isEditable) {
            val editableNodes = visibleNodes.filter { it.isEditable }
            if (editableNodes.isEmpty()) return LocateResult.NotFound
            val narrowed = editableNodes.filter { candidate ->
                val hintMatch = locator.hintText == null || candidate.hintText == locator.hintText
                val descMatch = locator.contentDescription == null || candidate.contentDescription == locator.contentDescription
                val parentMatch = locator.parentContext == null || snapshot.parentContextOf(candidate) == locator.parentContext
                hintMatch && descMatch && parentMatch
            }
            return when {
                narrowed.size == 1 -> LocateResult.Unique(narrowed.first())
                narrowed.size > 1 -> LocateResult.Ambiguous(narrowed)
                editableNodes.size == 1 && locator.hintText == null && locator.contentDescription == null ->
                    LocateResult.Unique(editableNodes.first())
                else -> LocateResult.NotFound
            }
        }

        // 静态控件再尝试按文本或辅助描述匹配。
        val semanticMatches = visibleNodes.filter { candidate ->
            val roleMatch = candidate.role == locator.role || candidate.className == locator.className
            val textMatch = locator.staticText != null && candidate.text == locator.staticText
            val descMatch = locator.contentDescription != null && candidate.contentDescription == locator.contentDescription
            roleMatch && (textMatch || descMatch)
        }
        return when (semanticMatches.size) {
            1 -> LocateResult.Unique(semanticMatches.first())
            0 -> LocateResult.NotFound
            else -> {
                val narrowed = narrowBySecondaryCues(semanticMatches, locator, snapshot)
                when (narrowed.size) {
                    1 -> LocateResult.Unique(narrowed.first())
                    else -> LocateResult.Ambiguous(narrowed.ifEmpty { semanticMatches })
                }
            }
        }
    }

    private fun narrowBySecondaryCues(
        candidates: List<UiNode>,
        locator: SemanticLocator,
        snapshot: ObservationSnapshot
    ): List<UiNode> {
        var result = candidates
        if (!locator.contentDescription.isNullOrBlank()) {
            val byDesc = result.filter { it.contentDescription == locator.contentDescription }
            if (byDesc.isNotEmpty()) result = byDesc
        }
        if (!locator.hintText.isNullOrBlank()) {
            val byHint = result.filter { it.hintText == locator.hintText }
            if (byHint.isNotEmpty()) result = byHint
        }
        if (!locator.parentContext.isNullOrBlank()) {
            val byParent = result.filter { snapshot.parentContextOf(it) == locator.parentContext }
            if (byParent.isNotEmpty()) result = byParent
        }
        if (!locator.staticText.isNullOrBlank()) {
            val byText = result.filter { it.text == locator.staticText }
            if (byText.isNotEmpty()) result = byText
        }
        return result
    }
}

/** 对日志、模型输入和执行证据中的敏感字段统一脱敏。 */
object SensitiveRedactor {
    private val apiKeyRegex = Regex("""\b(sk-[A-Za-z0-9_\-]{12,}|AIza[0-9A-Za-z_\-]{20,}|Bearer\s+[A-Za-z0-9._\-]{12,})\b""")
    private val otpRegex = Regex("""(验证码|校验码|动态码|OTP|verification code)[^\d]{0,8}(\d{4,8})""", RegexOption.IGNORE_CASE)

    fun redactText(raw: String?, isPassword: Boolean = false): String {
        if (isPassword) return "[REDACTED_PASSWORD]"
        if (raw.isNullOrEmpty()) return ""
        var out = apiKeyRegex.replace(raw, "[REDACTED_SECRET]")
        out = otpRegex.replace(out) { match ->
            "${match.groupValues[1]}:[REDACTED_OTP]"
        }
        return out
    }

    fun redactSnapshotSummary(snapshot: ObservationSnapshot, maxNodes: Int = 60): List<String> {
        return snapshot.nodes.take(maxNodes).map { node ->
            val label = redactText(node.displayLabel, node.isPassword)
            val flags = buildList {
                if (node.isClickable) add("click")
                if (node.isEditable) add("edit")
                if (node.isScrollable) add("scroll")
                if (node.isPassword) add("pwd")
            }.joinToString(",")
            val resId = node.viewIdResourceName?.substringAfterLast('/') ?: "-"
            "${node.nodeId} [${node.role}|$resId] \"$label\" ($flags) @${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}"
        }
    }
}

/** 隔离系统读屏与协调器，允许在测试里注入可重复的界面序列。 */
interface ObservationSource {
    fun isConnected(): Boolean
    suspend fun captureObservation(excludePackageName: String? = null): ObservationSnapshot?
    suspend fun awaitUiSettle(timeoutMs: Long = 1_200L)

    /** 冷启动转场可短暂无窗口或只有空布局。服务仍连接时只补读，不重复动作或模型请求。 */
    suspend fun captureWhenReady(excludePackageName: String?): ObservationSnapshot? {
        var frame = captureObservation(excludePackageName)
        for (attempt in 1..3) {
            if (!isConnected()) return null
            if (frame != null) {
                val root = frame.nodes.singleOrNull() ?: return frame
                if (frame.isProtectedWindow || root.isPassword || root.isEditable || root.isClickable ||
                    root.isScrollable || root.displayLabel.isNotBlank()) return frame
            }
            awaitUiSettle(timeoutMs = 300L)
            frame = captureObservation(excludePackageName)
        }
        return frame
    }
}
