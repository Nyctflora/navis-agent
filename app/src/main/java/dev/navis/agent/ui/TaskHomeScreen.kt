package dev.navis.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicTextField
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
    var offline by rememberSaveable { mutableStateOf(true) }
    var preventSubmit by rememberSaveable { mutableStateOf(true) }
    val config by runtime.modelConfigRepo.config.collectAsStateWithLifecycle()

    Page {
        Row(Modifier.padding(top = 12.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (state.status.active) "当前任务" else "新任务", Modifier.weight(1f),
                fontWeight = FontWeight.SemiBold, fontSize = 22.sp)
            Row(
                Modifier.clip(MaterialTheme.shapes.small).clickable { open(Route.Access) }
                    .heightIn(min = 48.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Dot(connected)
                Text(if (connected) "服务已连接" else "服务未连接", fontSize = 14.sp,
                    color = colors.onSurfaceVariant)
                Glyph(R.drawable.ic_right, tint = colors.outline, size = 15)
            }
        }
        if (state.status.active) {
            ActiveTask(runtime.coordinator, state, connected) { open(Route.Access) }
        } else {
            GlowCard(active = focused) {
                BasicTextField(
                    value = instruction,
                    onValueChange = { if (it.length <= 2000) instruction = it },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = colors.onSurface, fontSize = 19.sp, lineHeight = 30.sp
                    ),
                    cursorBrush = SolidColor(colors.primary),
                    modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.padding(20.dp).heightIn(min = 104.dp),
                    maxLines = 7,
                    decorationBox = { field ->
                        Box {
                            if (instruction.isEmpty()) Text("想让手机做什么？", color = colors.outline, fontSize = 19.sp, lineHeight = 30.sp)
                            field()
                        }
                    }
                )
                Row(Modifier.padding(start = 12.dp, bottom = 12.dp, end = 8.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.selectableGroup().clip(MaterialTheme.shapes.medium).background(colors.surfaceVariant).padding(3.dp)) {
                        listOf("本机", "云端").forEachIndexed { index, title ->
                            val selected = offline == (index == 0)
                            Row(Modifier.clip(MaterialTheme.shapes.small)
                                .background(if (selected) colors.primaryContainer else colors.surfaceVariant)
                                .selectable(selected, role = Role.RadioButton) { offline = index == 0 }
                                .heightIn(min = 42.dp).padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                val color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant
                                Glyph(if (index == 0) R.drawable.ic_chip else R.drawable.ic_cloud, tint = color, size = 17)
                                Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = color)
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    if (instruction.isNotEmpty()) IconButton(onClick = { instruction = "" }) {
                        Glyph(R.drawable.ic_close, "清空", colors.onSurfaceVariant, 19)
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            Group {
                Line("允许操作的应用", R.drawable.ic_apps, if (apps.loaded) "${apps.selected.size} 个" else "读取中",
                    action = { open(Route.Scope) })
                HorizontalDivider(Modifier.padding(start = 51.dp), color = colors.outlineVariant)
                Toggle("禁止发送和提交", R.drawable.ic_shield, preventSubmit) { preventSubmit = it }
            }
            Spacer(Modifier.height(24.dp))
            when {
                !connected -> PrimaryAction("开启无障碍服务", icon = R.drawable.ic_arrow) { open(Route.Access) }
                !offline && !config.isPlannerConfigured -> PrimaryAction("配置云端模型") { open(Route.Cloud) }
                !offline && !config.allowSendTree -> PrimaryAction("设置数据权限") { open(Route.Privacy) }
                apps.loaded && apps.selected.isEmpty() -> PrimaryAction("选择应用") { open(Route.Scope) }
                else -> PrimaryAction("开始任务", instruction.isNotBlank() && apps.loaded, R.drawable.ic_arrow) {
                    if (runtime.startInstruction(instruction, offline, allowSubmit = !preventSubmit)) {
                        instruction = ""
                        preventSubmit = true
                    }
                }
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
