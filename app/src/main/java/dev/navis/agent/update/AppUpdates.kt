package dev.navis.agent.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.navis.agent.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

class UpdateFileProvider : FileProvider()

enum class UpdatePhase { IDLE, CHECKING, CURRENT, AVAILABLE, DOWNLOADING, READY, ERROR }

data class UpdateState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val release: Release? = null,
    val percent: Int = 0,
    val error: String = ""
)

/** 进程内只保留一个下载任务。只有用户点击才会联网，页面切换与旋转不会重启下载。 */
class AppUpdates(private val context: Context, private val scope: CoroutineScope) {
    private val transport = lazy { ReleaseClient() }
    private val client by transport
    private val status = MutableStateFlow(UpdateState())
    val state = status.asStateFlow()
    private val apk get() = File(context.cacheDir, "updates/navis.apk")
    private var work: Job? = null

    fun check() = run(UpdateState(UpdatePhase.CHECKING)) {
        val latest = client.latest { ensureActive() }
        if (latest.code > BuildConfig.VERSION_CODE) UpdateState(UpdatePhase.AVAILABLE, latest)
        else UpdateState(UpdatePhase.CURRENT)
    }

    fun download() {
        val release = status.value.release ?: return
        run(UpdateState(UpdatePhase.DOWNLOADING, release)) {
            val temp = File.createTempFile("navis-", ".apk", context.cacheDir)
            try {
                client.download(release, temp) { progress ->
                    ensureActive()
                    status.value = UpdateState(UpdatePhase.DOWNLOADING, release, progress)
                }
                verifyPackage(temp, release)
                ensureActive()
                apk.parentFile?.mkdirs()
                if (!temp.renameTo(apk)) throw IOException()
                UpdateState(UpdatePhase.READY, release)
            } finally {
                temp.delete()
            }
        }
    }

    private fun run(initial: UpdateState, block: CoroutineScope.() -> UpdateState) {
        if (work?.isCompleted == false) return
        status.value = initial
        work = scope.launch(Dispatchers.IO) {
            try {
                val result = block()
                ensureActive()
                status.value = result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                ensureActive()
                val message = when {
                    e is ReleaseUnavailable -> "发布文件暂不可用，请稍后再试。"
                    e !is IOException -> "版本信息或安装包校验失败。"
                    initial.release == null -> "无法连接 GitHub，请检查网络。"
                    else -> "下载中断，请检查网络和存储空间。"
                }
                status.value = UpdateState(UpdatePhase.ERROR, initial.release, error = message)
            }
        }
        // 任务被立即取消时，IO 协程体可能尚未开始，完成回调仍需复位页面。
        work?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                status.value = initial.release?.let { UpdateState(UpdatePhase.AVAILABLE, it) } ?: UpdateState()
            }
        }
    }

    fun cancel() {
        work?.cancel()
        if (transport.isInitialized()) client.cancel()
    }

    // 仅允许与当前安装包同签名、同包名且版本严格递增的 APK。
    @Suppress("DEPRECATION")
    private fun verifyPackage(file: File, release: Release) {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val installed = pm.getPackageInfo(context.packageName, flags)
        val archive = requireNotNull(pm.getPackageArchiveInfo(file.path, flags))
        require(archive.packageName == installed.packageName && archive.versionName == release.version)
        require(archive.longVersionCode == release.code.toLong() && archive.longVersionCode > installed.longVersionCode)
        val expected = requireNotNull(installed.signingInfo).apkContentsSigners
        val actual = requireNotNull(archive.signingInfo).apkContentsSigners
        require(expected.isNotEmpty() && actual.toSet() == expected.toSet())
    }

    fun canInstall() = context.packageManager.canRequestPackageInstalls()

    fun permissionIntent() = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())

    fun installIntent(): Intent? {
        if (status.value.phase != UpdatePhase.READY) return null
        if (!apk.isFile) {
            status.value = status.value.copy(phase = UpdatePhase.ERROR, error = "安装包已清理，请重新下载。")
            return null
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
