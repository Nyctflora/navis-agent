package dev.navis.agent.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.navis.agent.R
import dev.navis.agent.runtime.NavisRuntime
import dev.navis.agent.service.NavisAccessibilityService
import kotlin.math.roundToInt

/** 拖动滑块时直接预览，松开后只写入一次偏好。 */
@Composable
internal fun FloatingScreen(runtime: NavisRuntime, open: (Route) -> Unit) {
    val settings = runtime.floating
    val style by settings.style.collectAsStateWithLifecycle()
    val connected by NavisAccessibilityService.isConnectedFlow.collectAsStateWithLifecycle()
    Page {
        Group {
            Toggle("显示悬浮窗", R.drawable.ic_float, style.enabled) {
                settings.save(style.copy(enabled = it))
            }
            if (style.enabled) Toggle("空闲时自动收起", R.drawable.ic_right, style.autoHide) {
                settings.save(style.copy(autoHide = it))
            }
        }
        if (style.enabled && !connected) {
            Note("开启无障碍服务后即可使用悬浮窗。")
            PrimaryAction("前往权限管理") { open(Route.Access) }
        } else if (style.enabled) {
            Note("轻点输入，长按录音。拖到屏幕两侧贴边，向外推收起。")
        }
        Spacer(Modifier.height(20.dp))
        Group {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 18.dp)) {
                Adjust("大小", style.size, 48..80, "${style.size * 100 / 56}%", { settings.save() }) {
                    settings.preview(style.copy(size = it))
                }
                Spacer(Modifier.height(14.dp))
                Adjust("透明度", 100 - style.opacity, 0..70, "${100 - style.opacity}%", { settings.save() }) {
                    settings.preview(style.copy(opacity = 100 - it))
                }
            }
        }
        TextButton({ settings.save(style.copy(size = 56, opacity = 84)) }, Modifier.align(Alignment.CenterHorizontally)) {
            Text("恢复默认外观")
        }
    }
}

@Composable
private fun Adjust(title: String, value: Int, range: IntRange, label: String, done: () -> Unit, change: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontSize = 16.sp)
        Text(label, color = colors.primary)
    }
    Slider(value.toFloat(), { change(it.roundToInt()) },
        valueRange = range.first.toFloat()..range.last.toFloat(), onValueChangeFinished = done)
}
