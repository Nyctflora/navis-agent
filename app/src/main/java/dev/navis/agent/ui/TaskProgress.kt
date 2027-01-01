package dev.navis.agent.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.navis.agent.coordinator.TaskCoordinator
import dev.navis.agent.coordinator.TaskRunSnapshot
import dev.navis.agent.coordinator.TaskStatus
import dev.navis.agent.runtime.NavisRuntime

@Composable
internal fun ActiveTask(coordinator: TaskCoordinator, state: TaskRunSnapshot, connected: Boolean, access: () -> Unit) {
    val activity = LocalActivity.current
    fun revealTarget() {
        if (state.latestObservation?.packageName in state.allowedPackages) activity?.moveTaskToBack(true)
    }
    GlowCard(state.status == TaskStatus.RUNNING) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(state.instruction, fontSize = 18.sp, lineHeight = 28.sp, maxLines = 5)
            Text("${state.status.label}  ·  ${state.stepsExecuted} 步", color = colors.primary)
            if (state.status == TaskStatus.RUNNING) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.pendingChoice?.let { p ->
                Text(p.question)
                p.options.forEach { answer ->
                    OutlinedButton({
                        revealTarget()
                        coordinator.submitUserChoice(p.selectionKey, answer)
                    }, Modifier.fillMaxWidth()) {
                        Text(answer)
                    }
                }
                if (p.options.isEmpty()) {
                    var answer by remember(p.selectionKey) { mutableStateOf("") }
                    OutlinedTextField(answer, { answer = it }, Modifier.fillMaxWidth(), label = { Text("回答") })
                    PrimaryAction("继续", answer.isNotBlank()) {
                        revealTarget()
                        coordinator.submitUserChoice(p.selectionKey, answer.trim())
                    }
                }
            }
            state.pendingConfirmation?.let { request ->
                Text("确认操作：${request.targetSummary}", fontWeight = FontWeight.SemiBold)
                Text(request.consequenceSummary, color = colors.onSurfaceVariant)
                PrimaryAction("仅允许这一次") { revealTarget(); coordinator.respondToConfirmation(true) }
                OutlinedButton({ coordinator.respondToConfirmation(false) }, Modifier.fillMaxWidth()) { Text("拒绝") }
            }
            state.takeoverPrompt?.let {
                Text(it.reason)
                if (it.suggestedUserAction.isNotEmpty()) Note(it.suggestedUserAction)
            }
            if (state.status == TaskStatus.PAUSED) Note(state.stopOrCompletionReason)
        }
    }
    Spacer(Modifier.height(20.dp))
    when (state.status) {
        TaskStatus.RUNNING -> Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledTonalButton({ coordinator.pause() }, Modifier.weight(1f)) { Text("暂停") }
            FilledTonalButton({ coordinator.requestUserTakeover() }, Modifier.weight(1f)) { Text("接管") }
        }
        TaskStatus.PAUSED, TaskStatus.WAITING_USER_TAKEOVER ->
            if (connected) PrimaryAction("继续任务") { revealTarget(); coordinator.resume() } else PrimaryAction("开启无障碍服务", onClick = access)
        else -> Unit
    }
    if (state.pendingConfirmation == null) {
        TextButton({ coordinator.stop() }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Text("停止任务", color = colors.error)
        }
    }
}

@Composable
internal fun ResultScreen(runtime: NavisRuntime, back: () -> Unit) {
    val state by runtime.coordinator.state.collectAsStateWithLifecycle()
    Page {
        if (state.taskId.isBlank()) {
            Note("暂无任务结果")
            return@Page
        }
        Group {
            SelectionContainer {
                Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(state.status.label, color = colors.primary, fontWeight = FontWeight.Medium)
                    Text(state.instruction, fontSize = 19.sp, lineHeight = 28.sp)
                    val lines = state.extractedFields.values.map { "${it.key}：${it.value}" } +
                        listOfNotNull(state.readBackFinalText, state.stopOrCompletionReason.ifBlank { state.lastVerifiedSummary })
                    lines.filter(String::isNotBlank).distinct().forEach { Text(it, color = colors.onSurfaceVariant) }
                    Text("${state.stepsExecuted} 步  ·  ${state.elapsedActiveMs / 100 / 10.0} 秒",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
        if (!state.status.active) TextButton({
            runtime.coordinator.resetToIdle()
            back()
        }, Modifier.fillMaxWidth()) {
            Text("清除本次记录")
        }
    }
}
