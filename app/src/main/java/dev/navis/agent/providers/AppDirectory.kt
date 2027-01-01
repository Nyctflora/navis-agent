package dev.navis.agent.providers

import android.content.Context
import android.content.pm.LauncherApps
import android.os.UserHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 全部模式跟随系统安装列表，手动选择的子集（包括空集）单独保存。 */
data class AppScope(
    val apps: List<InstalledAppInfo> = emptyList(),
    val selected: Set<String> = emptySet(),
    val loaded: Boolean = false,
    val all: Boolean = true
) {
    val description get() = when {
        !loaded -> "读取中"
        all && apps.isNotEmpty() -> "全部应用"
        else -> "${selected.size} 个"
    }

    fun withApps(installed: List<InstalledAppInfo>, saved: Set<String>?): AppScope {
        val available = installed.mapTo(linkedSetOf()) { it.packageName }
        val custom = if (loaded) selected.takeUnless { all } else saved
        return AppScope(installed, custom?.intersect(available) ?: available, loaded = true, all = custom == null)
    }
}

class AppDirectory(private val context: Context, private val scope: CoroutineScope) {
    private val prefs by lazy { context.getSharedPreferences("app_scope", Context.MODE_PRIVATE) }
    private val current = MutableStateFlow(AppScope())
    val state = current.asStateFlow()
    private val lock = Mutex()

    // 目录与应用进程同生命周期。悬浮窗常驻时也要识别刚安装、卸载或更换名称的应用。
    private val changes: LauncherApps.Callback = object : LauncherApps.Callback() {
        private fun refresh() { scope.launch { load(refresh = true) } }
        override fun onPackageAdded(name: String, user: UserHandle) = refresh()
        override fun onPackageRemoved(name: String, user: UserHandle) = refresh()
        override fun onPackageChanged(name: String, user: UserHandle) = refresh()
        override fun onPackagesAvailable(names: Array<String>, user: UserHandle, replacing: Boolean) = refresh()
        override fun onPackagesUnavailable(names: Array<String>, user: UserHandle, replacing: Boolean) = refresh()
    }

    /** 在首次读取时才订阅安装变更。 */
    suspend fun load(refresh: Boolean = false): Unit = lock.withLock {
        if (current.value.loaded && !refresh) return@withLock
        if (!current.value.loaded) {
            context.getSystemService(LauncherApps::class.java)?.registerCallback(changes, android.os.Handler(context.mainLooper))
        }
        val (apps, saved) = withContext(Dispatchers.IO) {
            InstalledAppResolver.listLaunchableApps(context) to prefs.getStringSet("allowed", null)
        }
        current.update { it.withApps(apps, saved) }
    }

    fun select(packages: Set<String>?) {
        if (!current.value.loaded) return
        current.update { old -> AppScope().withApps(old.apps, packages) }
        prefs.edit {
            if (packages == null) remove("allowed") else putStringSet("allowed", current.value.selected)
        }
    }
}
