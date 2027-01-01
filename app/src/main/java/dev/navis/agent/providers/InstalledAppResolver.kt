package dev.navis.agent.providers

import android.content.Context
import android.content.Intent

data class InstalledAppInfo(
    val packageName: String,
    val label: String
)

/** 只查询带启动入口的应用，供用户授权与名称匹配。 */
object InstalledAppResolver {
    private val EXCLUDED_SYSTEM_PACKAGES = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.lbe.security.miui",
        "com.miui.securitycenter",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.systemui"
    )

    fun listLaunchableApps(context: Context): List<InstalledAppInfo> {
        val pm = context.packageManager
        val selfPkg = context.packageName
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())

        val byPackage = linkedMapOf<String, InstalledAppInfo>()
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == selfPkg || pkg in EXCLUDED_SYSTEM_PACKAGES) continue
            if (pkg in byPackage) continue
            val label = runCatching { info.loadLabel(pm).toString().trim() }
                .getOrDefault(pkg)
                .ifBlank { pkg }
            byPackage[pkg] = InstalledAppInfo(packageName = pkg, label = label)
        }
        return byPackage.values.sortedBy { it.label.lowercase() }
    }

}
