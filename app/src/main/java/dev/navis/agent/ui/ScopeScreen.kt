package dev.navis.agent.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.navis.agent.providers.InstalledAppResolver
import dev.navis.agent.runtime.NavisRuntime

@Composable
internal fun ScopeScreen(runtime: NavisRuntime, back: () -> Unit) {
    val directory = runtime.directory
    val state by directory.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(directory) { directory.load(refresh = true) }
    if (!state.loaded) {
        Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
        return
    }
    var draft by rememberSaveable { mutableStateOf<List<String>>(state.selected.toList()) }
    val visible = remember(query, state.apps) {
        state.apps.filter { it.label.contains(query.trim(), true) || it.packageName.contains(query.trim(), true) }
            .sortedByDescending { it.packageName in state.selected }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 22.dp)) {
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), placeholder = { Text("搜索应用") },
            shape = MaterialTheme.shapes.medium, singleLine = true)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("已选 ${draft.size} 个", Modifier.weight(1f), color = colors.onSurfaceVariant)
            TextButton({ draft = InstalledAppResolver.defaultSuggestedPackages(state.apps).toList() }) { Text("常用工具") }
            TextButton({ draft = emptyList() }) { Text("清空") }
        }
        LazyColumn(Modifier.weight(1f)) {
            if (visible.isEmpty()) item { Note("没有找到相符的应用") }
            items(visible, key = { it.packageName }) { app ->
                val checked = app.packageName in draft
                Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) {
                    draft = if (it) draft + app.packageName else draft - app.packageName
                }.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(app.label, Modifier.weight(1f))
                    Checkbox(checked, onCheckedChange = null)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        PrimaryAction("完成") { directory.select(draft.toSet()); back() }
        Spacer(Modifier.height(16.dp))
    }
}
