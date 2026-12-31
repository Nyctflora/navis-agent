package dev.navis.agent.providers

import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.SensitiveRedactor
import dev.navis.agent.perception.UiNode
import kotlin.math.roundToInt

/** 将界面树压缩为有数量上限的控件摘要。 */
object TreePromptCompressor {
    private const val MAX_OUTPUT_NODES = 85

    /** 可操作控件与文本足够时跳过视觉请求。 */
    fun isTreeSufficient(snapshot: ObservationSnapshot, consecutiveNoProgress: Int = 0): Boolean {
        if (!snapshot.isReadable()) return false
        if (consecutiveNoProgress >= 2) return false

        val visible = snapshot.nodes.filter { it.isVisibleToUser && it.bounds.isValid }
        if (visible.isEmpty()) return false

        // 应用自身页面只用于启动目标应用，不发送截图。
        if (visible.size == 1 && visible.first().role == "HostShell") return true

        val labeledCount = visible.count { node ->
            !node.text.isNullOrBlank() ||
                !node.contentDescription.isNullOrBlank() ||
                !node.hintText.isNullOrBlank() ||
                node.isEditable
        }
        val interactiveCount = visible.count { node ->
            node.isClickable || node.isEditable || node.isScrollable || node.isCheckable
        }
        return labeledCount >= 2 && (interactiveCount >= 1 || labeledCount >= 4)
    }

    /** 受保护窗口和可见密码输入框禁止图像外发。 */
    fun isSafeForVisionUpload(snapshot: ObservationSnapshot): Boolean {
        if (snapshot.isProtectedWindow) return false
        return snapshot.nodes.none { it.isVisibleToUser && it.isPassword }
    }

    /** 只编码可见的有效控件，坐标归一化到千分位。 */
    fun compressObservation(snapshot: ObservationSnapshot): String {
        val w = snapshot.displayWidth.coerceAtLeast(1)
        val h = snapshot.displayHeight.coerceAtLeast(1)

        val kept = snapshot.nodes.filter { node ->
            node.isVisibleToUser &&
                node.bounds.isValid &&
                isInformativeNode(node)
        }.take(MAX_OUTPUT_NODES)

        val sb = StringBuilder()
        sb.appendLine("observationId=${snapshot.observationId} package=${snapshot.packageName} size=${w}x${h} rot=${snapshot.rotation} nodes=${kept.size}/${snapshot.nodes.size}")
        for (node in kept) {
            val resShort = node.viewIdResourceName?.substringAfterLast('/')?.take(36)
            val roleTag = if (resShort.isNullOrBlank()) node.role else "${node.role}|$resShort"
            val flags = buildList {
                if (node.isClickable) add("click")
                if (node.isLongClickable) add("long")
                if (node.isEditable) add("edit")
                if (node.isScrollable) add("scroll")
                if (node.isCheckable) add(if (node.isChecked) "checked" else "unchecked")
                if (node.isFocused) add("focus")
                if (!node.isEnabled) add("disabled")
            }.joinToString(",")

            val safeText = SensitiveRedactor.redactText(node.text, node.isPassword)
                .replace('\n', ' ')
                .trim()
                .take(120)
            val safeDesc = SensitiveRedactor.redactText(node.contentDescription, node.isPassword)
                .replace('\n', ' ')
                .trim()
                .take(80)
            val safeHint = SensitiveRedactor.redactText(node.hintText, node.isPassword)
                .replace('\n', ' ')
                .trim()
                .take(60)

            val x1 = ((node.bounds.left.toFloat() / w) * 1000f).roundToInt().coerceIn(0, 1000)
            val y1 = ((node.bounds.top.toFloat() / h) * 1000f).roundToInt().coerceIn(0, 1000)
            val x2 = ((node.bounds.right.toFloat() / w) * 1000f).roundToInt().coerceIn(0, 1000)
            val y2 = ((node.bounds.bottom.toFloat() / h) * 1000f).roundToInt().coerceIn(0, 1000)

            sb.append(node.nodeId).append(" [").append(roleTag).append("]")
            if (safeText.isNotEmpty()) sb.append(" text=\"").append(escapeQuote(safeText)).append('"')
            if (safeDesc.isNotEmpty() && safeDesc != safeText) {
                sb.append(" desc=\"").append(escapeQuote(safeDesc)).append('"')
            }
            if (safeHint.isNotEmpty()) sb.append(" hint=\"").append(escapeQuote(safeHint)).append('"')
            if (flags.isNotEmpty()) sb.append(" flags=").append(flags)
            sb.append(" rect=[").append(x1).append(',').append(y1).append(',').append(x2).append(',').append(y2).append(']')
            sb.appendLine()
        }
        return sb.toString().trimEnd()
    }

    private fun isInformativeNode(node: UiNode): Boolean {
        if (node.role == "HostShell") return true
        if (node.isEditable || node.isScrollable || node.isCheckable) return true
        val hasLabel = !node.text.isNullOrBlank() ||
            !node.contentDescription.isNullOrBlank() ||
            !node.hintText.isNullOrBlank()
        if (hasLabel) return true
        if (node.isClickable && !node.viewIdResourceName.isNullOrBlank()) return true
        return false
    }

    private fun escapeQuote(value: String): String = value.replace("\"", "'")
}
