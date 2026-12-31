package dev.navis.agent.ui

import android.content.Intent
import androidx.core.net.toUri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.navis.agent.BuildConfig
import dev.navis.agent.R
import dev.navis.agent.update.AppUpdates
import dev.navis.agent.update.Project
import dev.navis.agent.update.UpdatePhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Composable
internal fun UpdatesScreen(updates: AppUpdates, open: (Route) -> Unit) {
    val context = LocalContext.current
    val state by updates.state.collectAsStateWithLifecycle()
    var denied by remember { mutableStateOf(false) }
    fun install() = updates.installIntent()?.let { context.open(it) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        denied = !updates.canInstall()
        if (!denied) install()
    }
    Page {
        Column(Modifier.fillMaxWidth().padding(top = 32.dp, bottom = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Glyph(R.drawable.ic_cursor, tint = colors.primary, size = 58)
            Text("Navis", fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text("当前版本 ${BuildConfig.VERSION_NAME}", color = colors.onSurfaceVariant)
        }
        state.release?.let { release ->
            Group {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("新版本 ${release.version}", fontWeight = FontWeight.SemiBold)
                    if (release.notes.isNotBlank()) Text(release.notes, lineHeight = 24.sp)
                    Text("${release.size / 100_000 / 10.0} MB", color = colors.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(20.dp))
        }
        when (state.phase) {
            UpdatePhase.IDLE -> PrimaryAction("检查更新") { updates.check() }
            UpdatePhase.CHECKING -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(updates::cancel, Modifier.fillMaxWidth()) { Text("取消检查") }
            }
            UpdatePhase.CURRENT -> {
                Text("已是最新版本", Modifier.align(Alignment.CenterHorizontally), color = colors.tertiary)
                TextButton(updates::check, Modifier.fillMaxWidth()) { Text("重新检查") }
            }
            UpdatePhase.AVAILABLE -> PrimaryAction("下载更新", icon = R.drawable.ic_update) { updates.download() }
            UpdatePhase.DOWNLOADING -> {
                LinearProgressIndicator(progress = { state.percent / 100f }, modifier = Modifier.fillMaxWidth())
                TextButton(updates::cancel, Modifier.fillMaxWidth()) { Text("${state.percent}%  ·  取消下载") }
            }
            UpdatePhase.READY -> {
                PrimaryAction("安装更新") {
                    if (updates.canInstall()) install()
                    else runCatching { permission.launch(updates.permissionIntent()) }.onFailure { denied = true }
                }
                if (denied) Note("请在系统设置中允许 Navis 安装应用，再点安装更新。")
            }
            UpdatePhase.ERROR -> {
                Note(state.error, error = true)
                PrimaryAction(if (state.release == null) "重新检查" else "重新下载") {
                    if (state.release == null) updates.check() else updates.download()
                }
                TextButton({ context.open(Intent(Intent.ACTION_VIEW, "${Project.URL}/releases/latest".toUri())) },
                    Modifier.fillMaxWidth()) { Text("在 GitHub 查看发布页") }
            }
        }
        Spacer(Modifier.height(28.dp))
        Group {
            Line("更新日志", R.drawable.ic_notes, action = { open(Route.History) })
            Line("GitHub", R.drawable.ic_github, "Nyctflora", { context.openRepository() })
        }
    }
}

/** 更新日志随安装包提供，离线时也能阅读。 */
@Composable
internal fun ChangelogScreen() {
    val context = LocalContext.current
    val entries by produceState<List<Change>>(emptyList(), context) {
        value = withContext(Dispatchers.IO) {
            context.assets.open("changelog.json").bufferedReader().use {
                Json.decodeFromString<List<Change>>(it.readText())
            }
        }
    }
    Page { entries.forEach { Entry(it.version, it.changes) } }
}

@Serializable
private data class Change(val version: String, val changes: List<String>)

@Composable
private fun Entry(version: String, changes: List<String>) {
    Group {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("v$version", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = colors.primary)
            changes.forEach { Text(it, lineHeight = 24.sp) }
        }
    }
    Spacer(Modifier.height(14.dp))
}
