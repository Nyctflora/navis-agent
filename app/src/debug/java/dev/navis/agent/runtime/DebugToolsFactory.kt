package dev.navis.agent.runtime

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.navis.agent.coordinator.CoordinatorHooks
import dev.navis.agent.coordinator.NoOpCoordinatorHooks
import dev.navis.agent.debug.DemoExhibitionPlanner
import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.perception.SensitiveRedactor
import dev.navis.agent.planner.Planner
import dev.navis.agent.planner.TaskGoal
import dev.navis.agent.protocol.ActionEnvelope
import dev.navis.agent.protocol.AgentAction
import dev.navis.agent.protocol.NormalizedPoint
import dev.navis.agent.protocol.ScrollDirection
import dev.navis.agent.screen.ScreenCaptureResult
import kotlinx.coroutines.launch

/**
 * Debug-build implementation providing the Demo Planner, Single-Step Primitive Lab,
 * non-clickable Gesture Hit Canvas, Redacted Node Viewer, and A04/A06 fault toggles.
 * Physically excluded from release builds via source-set separation.
 */
object DebugToolsFactory {
    fun create(): DebugToolsContract = DebugToolsImpl()
}

private class DebugToolsImpl : DebugToolsContract {
    override val isDebugToolsEnabled: Boolean = true

    override fun createDemoGoal(): TaskGoal = DemoExhibitionPlanner.createDemoGoal()

    override fun createDemoPlanner(): Planner = DemoExhibitionPlanner()

    override fun getCoordinatorHooks(): CoordinatorHooks = NoOpCoordinatorHooks

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun DebugLabContent(runtime: NavisRuntime) {
        val scope = rememberCoroutineScope()
        var lastSnapshot by remember { mutableStateOf<ObservationSnapshot?>(null) }
        var labStatus by remember { mutableStateOf("选择下方能力进行单步验证") }
        var previewBytes by remember { mutableStateOf<ByteArray?>(null) }
        var previewMeta by remember { mutableStateOf<String?>(null) }

        var sampleInput by remember { mutableStateOf("") }
        var sampleClickCount by remember { mutableIntStateOf(0) }
        var gestureTapCount by remember { mutableIntStateOf(0) }
        var gestureSwipeCount by remember { mutableIntStateOf(0) }
        var lastTouchPos by remember { mutableStateOf<Offset?>(null) }
        var canvasCenterNorm by remember { mutableStateOf(NormalizedPoint(0.5f, 0.5f)) }

        var delayFaultEnabled by remember { mutableStateOf(runtime.faultInjectPlannerDelayMs > 0L) }
        var screenshotFaultEnabled by remember { mutableStateOf(runtime.faultInjectScreenshotFailure) }

        val canvasLineColor = MaterialTheme.colorScheme.outlineVariant
        val canvasDotColor = MaterialTheme.colorScheme.primary

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // 1. Fault injection toggles (grouped M3 settings card)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("异常用例开关", style = MaterialTheme.typography.titleMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("A04 延迟规划（+2500ms）", style = MaterialTheme.typography.bodyMedium)
                            Text("等待期间点停止，验证迟到回复作废", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = delayFaultEnabled,
                            onCheckedChange = { enabled ->
                                delayFaultEnabled = enabled
                                runtime.faultInjectPlannerDelayMs = if (enabled) 2_500L else 0L
                            }
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("A06 模拟截图失败", style = MaterialTheme.typography.bodyMedium)
                            Text("验证截图失败时降级仅用组件树继续", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = screenshotFaultEnabled,
                            onCheckedChange = { enabled ->
                                screenshotFaultEnabled = enabled
                                runtime.faultInjectScreenshotFailure = enabled
                            }
                        )
                    }
                }
            }

            // 2. Single-step primitive tester + non-clickable Gesture Canvas
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("单步能力实测", style = MaterialTheme.typography.titleMedium)
                    Text(labStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilledTonalButton(
                            onClick = { sampleClickCount += 1 },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.semantics { contentDescription = "debug_target_button" }
                        ) {
                            Text("点击靶点 ($sampleClickCount)")
                        }
                        OutlinedTextField(
                            value = sampleInput,
                            onValueChange = { sampleInput = it },
                            label = { Text("输入靶点") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f)
                        )
                    }

                    Text(
                        "无语义绘制手势区 · 点击命中：$gestureTapCount · 滑动命中：$gestureSwipeCount",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(104.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clearAndSetSemantics { }
                            .onGloballyPositioned { coords ->
                                val rect = coords.boundsInRoot()
                                val dm = runtime.appContext.resources.displayMetrics
                                if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                                    canvasCenterNorm = NormalizedPoint(
                                        x = ((rect.left + rect.right) / 2f / dm.widthPixels).coerceIn(0.05f, 0.95f),
                                        y = ((rect.top + rect.bottom) / 2f / dm.heightPixels).coerceIn(0.05f, 0.95f)
                                    )
                                }
                            }
                            .pointerInput(Unit) {
                                detectTapGestures { pos ->
                                    gestureTapCount += 1
                                    lastTouchPos = pos
                                }
                            }
                            .pointerInput(Unit) {
                                detectDragGestures(
                                    onDragEnd = { gestureSwipeCount += 1 },
                                    onDrag = { change, _ -> lastTouchPos = change.position }
                                )
                            }
                    ) {
                        Canvas(modifier = Modifier.matchParentSize()) {
                            drawLine(
                                color = canvasLineColor,
                                start = Offset(0f, size.height / 2f),
                                end = Offset(size.width, size.height / 2f),
                                strokeWidth = 1.5f
                            )
                            drawLine(
                                color = canvasLineColor,
                                start = Offset(size.width / 2f, 0f),
                                end = Offset(size.width / 2f, size.height),
                                strokeWidth = 1.5f
                            )
                            lastTouchPos?.let { p ->
                                drawCircle(color = canvasDotColor, radius = 14f, center = p)
                            }
                        }
                        Text(
                            text = "无点击语义画布（仅响应真实坐标手势）",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.align(Alignment.Center)
                        )
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        LabChip("读屏快照") {
                            scope.launch {
                                val obs = runtime.observationSource.captureObservation(excludePackageName = null)
                                lastSnapshot = obs
                                labStatus = if (obs != null) {
                                    "已读屏 ${obs.observationId} · ${obs.packageName} · ${obs.nodes.size} 节点"
                                } else {
                                    "读屏失败：请先启用 Navis 无障碍服务"
                                }
                            }
                        }
                        LabChip("节点点击") {
                            scope.launch {
                                val obs = runtime.observationSource.captureObservation(excludePackageName = null)
                                if (obs == null) {
                                    labStatus = "无障碍服务未连接"
                                    return@launch
                                }
                                val target = obs.nodes.firstOrNull {
                                    it.contentDescription == "debug_target_button" ||
                                        it.text?.startsWith("点击靶点") == true
                                }
                                if (target == null) {
                                    labStatus = "未找到点击靶点节点"
                                    return@launch
                                }
                                val env = ActionEnvelope(
                                    taskId = "debug-lab",
                                    revision = 1,
                                    stepId = "dbg-click-${System.currentTimeMillis() % 1000}",
                                    observationId = obs.observationId,
                                    packageName = obs.packageName,
                                    action = AgentAction.Click(target.nodeId)
                                )
                                labStatus = "点击：${runtime.actionExecutor.execute(env, obs)}"
                            }
                        }
                        LabChip("文本输入") {
                            scope.launch {
                                val obs = runtime.observationSource.captureObservation(excludePackageName = null)
                                if (obs == null) {
                                    labStatus = "无障碍服务未连接"
                                    return@launch
                                }
                                val editor = obs.nodes.firstOrNull { it.isEditable && it.isVisibleToUser }
                                if (editor == null) {
                                    labStatus = "未找到可编辑节点"
                                    return@launch
                                }
                                val env = ActionEnvelope(
                                    taskId = "debug-lab",
                                    revision = 1,
                                    stepId = "dbg-text-${System.currentTimeMillis() % 1000}",
                                    observationId = obs.observationId,
                                    packageName = obs.packageName,
                                    action = AgentAction.SetText(editor.nodeId, "Navis 实测输入")
                                )
                                labStatus = "输入：${runtime.actionExecutor.execute(env, obs)}"
                            }
                        }
                        LabChip("滚动") {
                            scope.launch {
                                val obs = runtime.observationSource.captureObservation(excludePackageName = null)
                                if (obs == null) {
                                    labStatus = "无障碍服务未连接"
                                    return@launch
                                }
                                val scroller = obs.nodes.firstOrNull { it.isScrollable && it.isVisibleToUser }
                                if (scroller == null) {
                                    labStatus = "当前页无滚动容器"
                                    return@launch
                                }
                                val env = ActionEnvelope(
                                    taskId = "debug-lab",
                                    revision = 1,
                                    stepId = "dbg-scroll-${System.currentTimeMillis() % 1000}",
                                    observationId = obs.observationId,
                                    packageName = obs.packageName,
                                    action = AgentAction.Scroll(scroller.nodeId, ScrollDirection.DOWN)
                                )
                                labStatus = "滚动：${runtime.actionExecutor.execute(env, obs)}"
                            }
                        }
                        LabChip("手势点击") {
                            scope.launch {
                                val obs = runtime.observationSource.captureObservation(excludePackageName = null)
                                if (obs == null) {
                                    labStatus = "无障碍服务未连接"
                                    return@launch
                                }
                                val env = ActionEnvelope(
                                    taskId = "debug-lab",
                                    revision = 1,
                                    stepId = "dbg-tap-${System.currentTimeMillis() % 1000}",
                                    observationId = obs.observationId,
                                    packageName = obs.packageName,
                                    action = AgentAction.Tap(canvasCenterNorm)
                                )
                                labStatus = "手势点击：${runtime.actionExecutor.execute(env, obs)}"
                            }
                        }
                        LabChip("手势滑动") {
                            scope.launch {
                                val obs = runtime.observationSource.captureObservation(excludePackageName = null)
                                if (obs == null) {
                                    labStatus = "无障碍服务未连接"
                                    return@launch
                                }
                                val start = NormalizedPoint((canvasCenterNorm.x - 0.18f).coerceIn(0.05f, 0.95f), canvasCenterNorm.y)
                                val end = NormalizedPoint((canvasCenterNorm.x + 0.18f).coerceIn(0.05f, 0.95f), canvasCenterNorm.y)
                                val env = ActionEnvelope(
                                    taskId = "debug-lab",
                                    revision = 1,
                                    stepId = "dbg-swipe-${System.currentTimeMillis() % 1000}",
                                    observationId = obs.observationId,
                                    packageName = obs.packageName,
                                    action = AgentAction.Swipe(start, end, 280L)
                                )
                                labStatus = "手势滑动：${runtime.actionExecutor.execute(env, obs)}"
                            }
                        }
                        LabChip("返回键") {
                            scope.launch {
                                val obs = runtime.observationSource.captureObservation(excludePackageName = null)
                                if (obs == null) {
                                    labStatus = "无障碍服务未连接"
                                    return@launch
                                }
                                val env = ActionEnvelope(
                                    taskId = "debug-lab",
                                    revision = 1,
                                    stepId = "dbg-back-${System.currentTimeMillis() % 1000}",
                                    observationId = obs.observationId,
                                    packageName = obs.packageName,
                                    action = AgentAction.Back
                                )
                                labStatus = "返回：${runtime.actionExecutor.execute(env, obs)}"
                            }
                        }
                        LabChip("内存截图") {
                            scope.launch {
                                when (val cap = runtime.screenSource.captureFrame()) {
                                    is ScreenCaptureResult.Success -> {
                                        previewBytes = cap.pngBytes
                                        previewMeta = "${cap.metadata.width}x${cap.metadata.height} · ${cap.pngBytes.size / 1024} KB"
                                        labStatus = "截图成功（不落盘）：$previewMeta"
                                    }
                                    is ScreenCaptureResult.ProtectedWindow -> {
                                        previewBytes = null
                                        labStatus = "受保护窗口：${cap.reason}"
                                    }
                                    is ScreenCaptureResult.Unavailable -> {
                                        previewBytes = null
                                        labStatus = "不可用：${cap.reason}"
                                    }
                                    is ScreenCaptureResult.Failed -> {
                                        previewBytes = null
                                        labStatus = "失败：${cap.reason}"
                                    }
                                }
                            }
                        }
                    }

                    previewBytes?.let { bytes ->
                        val bitmap = remember(bytes) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                        if (bitmap != null) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(previewMeta.orEmpty(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                TextButton(onClick = { previewBytes = null }) { Text("关闭预览") }
                            }
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = "按需内存截图预览",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(210.dp)
                                    .clip(RoundedCornerShape(14.dp)),
                                contentScale = ContentScale.Fit
                            )
                        }
                    }
                }
            }

            // 3. Redacted node viewer
            val obsToInspect = lastSnapshot ?: runtime.coordinator.state.value.latestObservation
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("脱敏组件树摘要", style = MaterialTheme.typography.titleMedium)
                    if (obsToInspect == null) {
                        Text("点击“读屏快照”或运行任务后查看", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text(
                            "${obsToInspect.observationId} · ${obsToInspect.packageName} · ${obsToInspect.displayWidth}x${obsToInspect.displayHeight}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        val lines = remember(obsToInspect) {
                            SensitiveRedactor.redactSnapshotSummary(obsToInspect, maxNodes = 45)
                        }
                        lines.forEach { line ->
                            Text(
                                text = line,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LabChip(label: String, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp)
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}
