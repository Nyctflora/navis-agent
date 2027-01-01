package dev.navis.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.navis.agent.R
import dev.navis.agent.coordinator.TaskStatus
import dev.navis.agent.providers.FloatingStyle
import dev.navis.agent.runtime.NavisRuntime

/** 玻璃底色独立于控件，保证透明度最低时文字仍清晰。 */
@Composable
internal fun FloatingPanel(
    runtime: NavisRuntime, style: FloatingStyle, status: TaskStatus, expanded: Boolean,
    tucked: Boolean, onRight: Boolean, blurred: Boolean,
    draft: String, change: (String) -> Unit, toggle: () -> Unit, open: () -> Unit,
    record: () -> Unit, submit: ((String) -> Unit) -> Unit
) {
    val controls = status.active
    val dark = isSystemInDarkTheme()
    val opacity = style.opacity / 100f
    if (tucked || !expanded && !controls) {
        val label = if (controls) "展开任务控制" else "打开悬浮输入框"
        ListeningDisc(
            Modifier.fillMaxWidth().height(style.size.dp).clipToBounds()
                .semantics { contentDescription = if (controls) "任务控制" else "Navis 悬浮球" }
                .combinedClickable(
                    role = Role.Button, onClickLabel = label, onClick = toggle,
                    onLongClickLabel = if (controls) null else "录音", onLongClick = if (controls) null else record
                ),
            tucked, onRight
        )
        return
    }
    val radius = if (expanded) 28.dp else 48.dp
    val tint = if (dark) Color(0xFF161527) else Color(0xFFF9FAFF)
    val tintAlpha = when {
        blurred -> .48f + .28f * opacity
        else -> .65f + .31f * opacity
    }
    val glass = Modifier.background(tint.copy(alpha = tintAlpha),
        RoundedCornerShape(radius)).prism(radius, expanded || status == TaskStatus.RUNNING, glass = true)
    when {
        controls -> Row(glass.heightIn(min = 52.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val tasks = runtime.coordinator
            IconButton(onClick = open) { Glyph(R.drawable.ic_cursor, status.label, colors.primary) }
            TextButton({
                when {
                    status.needsInput -> open()
                    status == TaskStatus.RUNNING -> tasks.pause()
                    else -> tasks.resume()
                }
            }) { Text(status.controlLabel) }
            if (status == TaskStatus.RUNNING) {
                TextButton({ tasks.requestUserTakeover() }) { Text("接管") }
            }
            TextButton({ tasks.stop("任务已停止") }) { Text("停止", color = colors.error) }
            IconButton(toggle) {
                Box(Modifier.rotate(if (onRight) 0f else 180f)) { Glyph(R.drawable.ic_right, "收至侧边", size = 18) }
            }
        }
        else -> {
            val config by runtime.modelConfigRepo.config.collectAsStateWithLifecycle()
            val scope by runtime.directory.state.collectAsStateWithLifecycle()
            val canUseCloud = config.isPlannerConfigured && config.allowSendTree
            val focus = remember { FocusRequester() }
            val keyboard = LocalSoftwareKeyboardController.current
            val ready = canUseCloud && scope.loaded && scope.selected.isNotEmpty()
            var issue by remember(draft, scope) { mutableStateOf("") }
            fun run() {
                if (!ready) open() else if (draft.isNotBlank()) submit { issue = it }
            }
            Column(glass.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 10.dp)) {
                Box(Modifier.fillMaxWidth().height(24.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(38.dp, 4.dp).background(colors.onSurface.copy(.22f), CircleShape))
                }
                BasicTextField(
                    draft, { if (it.length <= 2000) change(it) },
                    Modifier.fillMaxWidth().focusRequester(focus).padding(horizontal = 8.dp)
                        .heightIn(min = 48.dp).padding(vertical = 6.dp),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 18.sp, lineHeight = 25.sp, color = colors.onSurface),
                    maxLines = 3, cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { run() }),
                    decorationBox = { field ->
                        Box {
                            if (draft.isEmpty()) Text("想让手机做什么？", color = colors.onSurfaceVariant, fontSize = 18.sp)
                            field()
                        }
                    }
                )
                if (issue.isNotEmpty()) Box(Modifier.padding(horizontal = 8.dp)) { Note(issue, error = true) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(record) {
                        Glyph(R.drawable.ic_mic, size = 20)
                        Spacer(Modifier.width(5.dp))
                        Text("录音")
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(toggle) { Glyph(R.drawable.ic_close, "收至侧边", size = 20) }
                    if (ready) {
                        FilledIconButton(::run, enabled = draft.isNotBlank()) {
                            Glyph(R.drawable.ic_arrow, "开始任务")
                        }
                    } else TextButton(open) { Text(if (canUseCloud) "选择应用" else "去配置") }
                }
            }
            LaunchedEffect(Unit) {
                focus.requestFocus()
                withFrameNanos { }
                keyboard?.show()
            }
        }
    }
}
