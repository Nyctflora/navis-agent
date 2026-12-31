package dev.navis.agent.providers

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 任务页、对话和悬浮窗共用同一份授权范围。未明确选择时只推荐常用工具，绝不按安装顺序补齐。 */
data class AppScope(
    val apps: List<InstalledAppInfo> = emptyList(),
    val selected: Set<String> = emptySet(),
    val loaded: Boolean = false
)

class AppDirectory(private val context: Context) {
    private val prefs by lazy { context.getSharedPreferences("app_scope", Context.MODE_PRIVATE) }
    private val current = MutableStateFlow(AppScope())
    val state = current.asStateFlow()
    private val lock = Mutex()

    /** 应用标签的解析涉及跨进程调用，只在首次使用和主动刷新时执行。 */
    suspend fun load(refresh: Boolean = false) = lock.withLock {
        if (current.value.loaded && !refresh) return@withLock
        val (apps, saved) = withContext(Dispatchers.IO) {
            InstalledAppResolver.listLaunchableApps(context) to prefs.getStringSet("allowed", null)
        }
        val installed = apps.mapTo(hashSetOf()) { it.packageName }
        current.update { old ->
            val selected = if (old.loaded) old.selected else saved ?: InstalledAppResolver.defaultSuggestedPackages(apps)
            AppScope(apps, selected.intersect(installed), loaded = true)
        }
    }

    fun select(packages: Set<String>) {
        if (!current.value.loaded) return
        current.update { it.copy(selected = packages.intersect(it.apps.map { app -> app.packageName }.toSet())) }
        prefs.edit { putStringSet("allowed", current.value.selected) }
    }
}
