package dev.navis.agent.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.navis.agent.R
import dev.navis.agent.runtime.NavisRuntime

@Composable
internal fun PrivacyScreen(runtime: NavisRuntime) {
    val repo = runtime.modelConfigRepo
    val config by repo.config.collectAsStateWithLifecycle()
    var clear by remember { mutableStateOf(false) }
    fun apply(timeout: Int = config.timeoutSeconds, count: Int = config.maxRequestsPerTask,
              tree: Boolean = config.allowSendTree, fast: Boolean = config.disableThinking) {
        repo.saveBudgetsAndPermissions(timeout, count, tree, config.allowSendVision, fast)
    }
    Page {
        Group {
            Toggle("发送脱敏界面文字", R.drawable.ic_notes, config.allowSendTree) { apply(tree = it) }
            Toggle("关闭深度思考", R.drawable.ic_tune, config.disableThinking) { apply(fast = it) }
        }
        Note("关闭文字发送后，云端规划将暂停。本机任务无需联网。")
        Section("云端请求限制")
        Group {
            Limit("超时", config.timeoutSeconds, "秒", 10..90) { apply(timeout = it) }
            Limit("每个任务", config.maxRequestsPerTask, "次", 5..50) { apply(count = it) }
        }
        Spacer(Modifier.height(24.dp))
        TextButton({ clear = true }, Modifier.fillMaxWidth()) { Text("清除模型配置和密钥", color = colors.error) }
        if (clear) AlertDialog(
            onDismissRequest = { clear = false },
            title = { Text("清除模型配置和密钥？") },
            text = { Text("云端模型、图像识别和实时对话都需要重新配置。") },
            confirmButton = { TextButton({
                runtime.liveCoordinator.disconnect()
                repo.clearAllSecretsAndReset()
                clear = false
            }) { Text("清除", color = colors.error) } },
            dismissButton = { TextButton({ clear = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun Limit(title: String, current: Int, unit: String, range: IntRange, save: (Int) -> Unit) {
    var value by remember(current) { mutableFloatStateOf(current.toFloat()) }
    Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
        Text("$title  ${value.toInt()} $unit")
        Slider(value, { value = it }, valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first) / 5 - 1, onValueChangeFinished = { save(value.toInt()) })
    }
}
