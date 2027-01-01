package dev.navis.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.navis.agent.R
import dev.navis.agent.runtime.NavisRuntime
import dev.navis.agent.service.NavisAccessibilityService

@Composable
internal fun TaskHomeScreen(runtime: NavisRuntime, open: (Route) -> Unit) {
    val connected by NavisAccessibilityService.isConnectedFlow.collectAsStateWithLifecycle()
    val state by runtime.coordinator.state.collectAsStateWithLifecycle()
    val apps by runtime.directory.state.collectAsStateWithLifecycle()
    var instruction by rememberSaveable { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    var issue by remember(instruction, apps.selected) { mutableStateOf("") }
    var offline by rememberSaveable { mutableStateOf(true) }
    var preventSubmit by rememberSaveable { mutableStateOf(true) }
    val config by runtime.modelConfigRepo.config.collectAsStateWithLifecycle()

    val focus = LocalFocusManager.current
    val compact = LocalWindowInfo.current.containerSize.height < with(LocalDensity.current) { 735.dp.toPx() }
    val next = when {
        !connected -> "开启无障碍服务" to Route.Access
        !offline && !config.isPlannerConfigured -> "配置云端模型" to Route.Cloud
        !offline && !config.allowSendTree -> "设置数据权限" to Route.Privacy
        apps.loaded && apps.selected.isEmpty() -> "选择应用" to Route.Scope
        else -> null
    }
    fun start() {
        if (instruction.isBlank() || !apps.loaded || state.status.active) return
        if (next != null) {
            focus.clearFocus()
            open(next.second)
        } else if (runtime.startInstruction(instruction, offline, allowSubmit = !preventSubmit) { issue = it }) {
            focus.clearFocus()
            instruction = ""
            preventSubmit = true
        }
    }

    Page {
        Spacer(Modifier.height(if (compact || state.status.active) 4.dp else 22.dp))
        if (state.status.active) {
            ActiveTask(runtime.coordinator, state, connected) { open(Route.Access) }
        } else {
            val shape = MaterialTheme.shapes.extraLarge
            Column(Modifier.fillMaxWidth().background(colors.surface.copy(.86f), shape)
                .border(if (focused) 1.5.dp else 1.dp, if (focused) colors.primary.copy(.48f) else colors.surface, shape)) {
                BasicTextField(
                    value = instruction,
                    onValueChange = { if (it.length <= 2000) instruction = it },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = colors.onSurface, fontSize = 19.sp, lineHeight = 30.sp
                    ),
                    cursorBrush = SolidColor(colors.primary),
                    modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }
                        .padding(horizontal = 21.dp, vertical = 20.dp).heightIn(min = if (compact) 72.dp else 108.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { start() }),
                    maxLines = 7,
                    decorationBox = { field ->
                        Box {
                            if (instruction.isEmpty()) Text("想让手机做什么？", color = colors.onSurfaceVariant, fontSize = 19.sp, lineHeight = 30.sp)
                            field()
                        }
                    }
                )
                if (issue.isNotEmpty()) Box(Modifier.padding(horizontal = 18.dp)) { Note(issue, error = true) }
                Row(Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically) {
                    val large = LocalDensity.current.fontScale > 1.12f
                    Row(Modifier.weight(1f).selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
                        listOf("本机", "云端").forEachIndexed { index, title ->
                            val selected = offline == (index == 0)
                            val color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant
                            Row(Modifier.clip(CircleShape)
                                .then(if (selected) Modifier.background(colors.primaryContainer) else Modifier)
                                .selectable(selected, role = Role.RadioButton) { offline = index == 0 }
                                .heightIn(min = 44.dp).padding(horizontal = if (large) 8.dp else 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                if (!large) Glyph(if (index == 0) R.drawable.ic_chip else R.drawable.ic_cloud, tint = color, size = 17)
                                Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = color, maxLines = 1)
                            }
                        }
                    }
                    if (instruction.isNotEmpty()) IconButton({ instruction = "" }) {
                        Glyph(R.drawable.ic_close, "清空", colors.onSurfaceVariant, 18)
                    }
                    FilledIconButton(
                        onClick = ::start, enabled = instruction.isNotBlank() && apps.loaded,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = colors.onSurface, contentColor = colors.surface,
                            disabledContainerColor = colors.primaryContainer, disabledContentColor = colors.onPrimaryContainer
                        ), modifier = Modifier.size(48.dp)
                    ) { Glyph(R.drawable.ic_arrow, next?.first ?: "开始任务", size = 23) }
                }
            }
            Spacer(Modifier.height(20.dp))
            Group {
                Line("应用范围", R.drawable.ic_apps, apps.description,
                    action = { open(Route.Scope) })
                HorizontalDivider(Modifier.padding(start = 51.dp), color = colors.outlineVariant)
                Toggle("禁止发送和提交", R.drawable.ic_shield, preventSubmit) { preventSubmit = it }
            }
            if (next != null) {
                Spacer(Modifier.height(20.dp))
                PrimaryAction(next.first, icon = R.drawable.ic_arrow) { open(next.second) }
            }
            if (state.taskId.isNotEmpty()) {
                Section("上次任务")
                Group {
                    Line(state.instruction.take(28), R.drawable.ic_history, state.status.label, action = { open(Route.Result) })
                    state.extractedFields.values.firstOrNull()?.let {
                        Text(it.value, Modifier.padding(start = 51.dp, end = 18.dp, bottom = 18.dp),
                            color = colors.onSurfaceVariant, maxLines = 3)
                    }
                }
            }
        }
    }
}
