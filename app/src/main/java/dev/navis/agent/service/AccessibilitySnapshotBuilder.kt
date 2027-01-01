package dev.navis.agent.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.UiBounds
import dev.navis.agent.perception.UiNode
import java.util.concurrent.atomic.AtomicLong

/** 无焦点提示气泡常在主界面上方，只有焦点相同时才按窗口层级排序。 */
internal fun List<AccessibilityWindowInfo>.foregroundApp(): AccessibilityWindowInfo? =
    asSequence().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        .maxWithOrNull(compareBy({ it.isFocused }, { it.isActive }, { it.layer }))

/** 选择前台应用窗口并按深度优先顺序采集节点，排除自身界面与无障碍悬浮窗。 */
class AccessibilitySnapshotBuilder(
    private val service: AccessibilityService
) {
    private val observationSeq = AtomicLong(0L)

    companion object {
        private const val MAX_NODES = 420
        private const val MAX_DEPTH = 32
    }

    fun capture(excludePackageName: String? = null): ObservationSnapshot? {
        val (displayWidth, displayHeight, rotation) = readDisplayMetrics()
        val windows = runCatching { service.windows }.getOrDefault(emptyList())

        val selectedWindow = windows.foregroundApp()
        var excludedCount = windows.count { it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
        val selectedRoot = runCatching { selectedWindow?.root ?: service.rootInActiveWindow }.getOrNull()
        val onlySelfWindowVisible = excludePackageName != null &&
            (selectedRoot?.packageName?.toString() == excludePackageName ||
                (selectedRoot == null && selectedWindow == null && excludedCount > 0))
        if (onlySelfWindowVisible) {
            selectedRoot?.let(::safeRecycle)
            excludedCount++
            // 只有自身窗口时返回脱敏的占位节点，允许规划器发起应用切换。
            val obsId = "obs-${observationSeq.incrementAndGet()}"
            val shellNode = UiNode(
                nodeId = "self_shell",
                role = "HostShell",
                className = "HostShell",
                text = "Navis Host Shell",
                isVisibleToUser = true,
                bounds = UiBounds(0, 0, displayWidth, displayHeight)
            )
            return ObservationSnapshot(
                observationId = obsId,
                timestampMs = System.currentTimeMillis(),
                packageName = excludePackageName,
                windowId = -1,
                windowTitle = "Navis",
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                rotation = rotation,
                nodes = listOf(shellNode),
                excludedSelfWindowsCount = excludedCount
            )
        }

        val rootNode = selectedRoot ?: return null
        return try {
            val pkgName = rootNode.packageName?.toString().orEmpty()
            val windowId = rootNode.windowId
            val windowTitle = selectedWindow?.title?.toString()
            val nodes = mutableListOf<UiNode>()
            var nextIndex = 0

            fun traverse(
                info: AccessibilityNodeInfo,
                parentId: String?,
                siblingIndex: Int,
                depth: Int
            ): String? {
                if (nodes.size >= MAX_NODES || depth > MAX_DEPTH) return null
                val myId = "n${++nextIndex}"
                val rect = Rect()
                info.getBoundsInScreen(rect)
                val uiBounds = UiBounds(rect.left, rect.top, rect.right, rect.bottom)

                val childIds = mutableListOf<String>()
                val placeholderIndex = nodes.size
                // 先占位再递归，以保持父节点在子节点之前。
                val className = info.className?.toString().orEmpty()
                val role = inferRole(className, info)
                // 空输入框会把占位符作为文本返回；密码内容不进入任务快照。
                val hint = if (info.isPassword) null else info.hintText?.toString()
                val actualText = when {
                    info.isPassword -> null
                    info.isShowingHintText -> ""
                    else -> info.text?.toString()
                }
                @Suppress("DEPRECATION")
                val checked = if (Build.VERSION.SDK_INT >= 36) {
                    info.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
                } else info.isChecked

                nodes.add(
                    UiNode(
                        nodeId = myId,
                        role = role,
                        className = className,
                        viewIdResourceName = info.viewIdResourceName,
                        text = actualText,
                        contentDescription = if (info.isPassword) null else info.contentDescription?.toString(),
                        hintText = hint,
                        isClickable = info.isClickable || info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK },
                        isLongClickable = info.isLongClickable || info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK },
                        isEditable = info.isEditable,
                        isScrollable = info.isScrollable,
                        isCheckable = info.isCheckable,
                        isChecked = checked,
                        isSelected = info.isSelected,
                        isEnabled = info.isEnabled,
                        isFocused = info.isFocused,
                        isVisibleToUser = info.isVisibleToUser,
                        isPassword = info.isPassword,
                        bounds = uiBounds,
                        parentId = parentId,
                        childIds = emptyList(),
                        siblingIndex = siblingIndex
                    )
                )

                val childCount = info.childCount
                for (i in 0 until childCount) {
                    if (nodes.size >= MAX_NODES) break
                    val child = info.getChild(i) ?: continue
                    try {
                        val childId = traverse(child, myId, i, depth + 1)
                        if (childId != null) childIds.add(childId)
                    } finally {
                        safeRecycle(child)
                    }
                }

                if (childIds.isNotEmpty()) {
                    nodes[placeholderIndex] = nodes[placeholderIndex].copy(childIds = childIds)
                }
                return myId
            }

            traverse(rootNode, parentId = null, siblingIndex = 0, depth = 0)

            val obsId = "obs-${observationSeq.incrementAndGet()}"
            ObservationSnapshot(
                observationId = obsId,
                timestampMs = System.currentTimeMillis(),
                packageName = pkgName,
                windowId = windowId,
                windowTitle = windowTitle,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                rotation = rotation,
                nodes = nodes,
                excludedSelfWindowsCount = excludedCount
            )
        } finally {
            safeRecycle(rootNode)
        }
    }

    private fun readDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = service.getSystemService(WindowManager::class.java)
        val bounds = wm?.currentWindowMetrics?.bounds
        val width = bounds?.width()?.takeIf { it > 0 } ?: service.resources.displayMetrics.widthPixels
        val height = bounds?.height()?.takeIf { it > 0 } ?: service.resources.displayMetrics.heightPixels
        val rotation = runCatching { service.display?.rotation ?: 0 }.getOrDefault(0)
        return Triple(width, height, rotation)
    }

    private fun inferRole(className: String, info: AccessibilityNodeInfo): String {
        val simple = className.substringAfterLast('.')
        return when {
            info.isEditable || simple.contains("EditText", ignoreCase = true) -> "EditText"
            info.isScrollable || simple.contains("RecyclerView", ignoreCase = true) ||
                simple.contains("ScrollView", ignoreCase = true) ||
                simple.contains("ListView", ignoreCase = true) -> "ScrollContainer"
            simple.contains("Button", ignoreCase = true) -> "Button"
            info.isCheckable || simple.contains("CheckBox", ignoreCase = true) ||
                simple.contains("Switch", ignoreCase = true) -> "Toggle"
            simple.contains("TextView", ignoreCase = true) -> "Text"
            simple.contains("Image", ignoreCase = true) -> "Image"
            info.isClickable -> "Clickable"
            else -> simple.ifBlank { "Node" }
        }
    }

    @Suppress("DEPRECATION")
    private fun safeRecycle(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            runCatching { node.recycle() }
        }
    }
}
