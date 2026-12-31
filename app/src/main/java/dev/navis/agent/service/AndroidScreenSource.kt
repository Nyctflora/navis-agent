package dev.navis.agent.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.screen.ScreenCaptureResult
import dev.navis.agent.screen.ScreenFrameMetadata
import dev.navis.agent.screen.ScreenSource
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/** 由无障碍服务按需截图；编码在后台完成，并在所有返回路径关闭硬件缓冲区。 */
class AndroidScreenSource(
    private val serviceProvider: () -> NavisAccessibilityService?
) : ScreenSource {
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    override fun isAvailable(): Boolean = serviceProvider() != null

    override suspend fun captureFrame(): ScreenCaptureResult = capture(null)

    /** 采集前后都比对目标快照，拒绝把切换后的页面当成上一步的图片。 */
    override suspend fun captureWindow(target: ObservationSnapshot): ScreenCaptureResult {
        val service = serviceProvider() ?: return ScreenCaptureResult.Unavailable("无障碍服务未连接")
        fun stillCurrent(): Boolean {
            val current = service.captureCurrentObservation(service.packageName) ?: return false
            if (!target.sameInteractiveScreen(current)) return false
            // 旧系统只能截整屏。分屏、输入法和其他悬浮窗口存在时仅使用已脱敏的文字。
            return Build.VERSION.SDK_INT >= 34 || service.windows.none {
                it.id != target.windowId && it.type != AccessibilityWindowInfo.TYPE_SYSTEM
            }
        }
        val changed = ScreenCaptureResult.Unavailable("目标窗口已变化")
        if (target.windowId < 0 || !stillCurrent()) return changed
        val result = capture(target.windowId)
        return if (result is ScreenCaptureResult.Success && !stillCurrent()) changed else result
    }

    private suspend fun capture(windowId: Int?): ScreenCaptureResult {
        val service = serviceProvider()
            ?: return ScreenCaptureResult.Unavailable("无障碍服务未连接")

        val result = withTimeoutOrNull(3_000L) {
            suspendCancellableCoroutine { cont ->
                try {
                    val callback = object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            val buffer = screenshot.hardwareBuffer
                            val colorSpace = screenshot.colorSpace
                            try {
                                if (!cont.isActive) return
                                val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                                if (hwBitmap == null) {
                                    if (cont.isActive) {
                                        cont.resume(ScreenCaptureResult.Failed("无法从 HardwareBuffer 构建位图"))
                                    }
                                    return
                                }
                                val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                hwBitmap.recycle()
                                if (swBitmap == null) {
                                    if (cont.isActive) {
                                        cont.resume(ScreenCaptureResult.Failed("无法转换为软件位图"))
                                    }
                                    return
                                }
                                val rotation = runCatching { service.display?.rotation ?: 0 }.getOrDefault(0)
                                val metadata = ScreenFrameMetadata(
                                    width = swBitmap.width,
                                    height = swBitmap.height,
                                    rotation = rotation,
                                    timestampMs = System.currentTimeMillis()
                                )
                                val bytes = ByteArrayOutputStream().use { out ->
                                    swBitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
                                    out.toByteArray()
                                }
                                swBitmap.recycle()
                                if (cont.isActive) {
                                    cont.resume(ScreenCaptureResult.Success(metadata, bytes))
                                }
                            } catch (e: Throwable) {
                                if (cont.isActive) {
                                    cont.resume(
                                        ScreenCaptureResult.Failed(e.message ?: "截图编码失败")
                                    )
                                }
                            } finally {
                                runCatching { buffer.close() }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            // API 34 的受保护窗口错误码未列入早期版本的回调枚举。
                            val failure = when {
                                errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ->
                                    ScreenCaptureResult.ProtectedWindow("系统受保护窗口禁止截图 (code=$errorCode)")
                                errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ->
                                    ScreenCaptureResult.Failed("截图调用过于频繁 (code=$errorCode)")
                                errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
                                    ScreenCaptureResult.Unavailable("无障碍截图权限未就绪 (code=$errorCode)")
                                else ->
                                    ScreenCaptureResult.Failed("系统截图返回错误码 $errorCode")
                            }
                            if (cont.isActive) cont.resume(failure)
                        }
                    }
                    if (Build.VERSION.SDK_INT >= 34 && windowId != null) {
                        service.takeScreenshotOfWindow(windowId, callbackExecutor, callback)
                    } else service.takeScreenshot(Display.DEFAULT_DISPLAY, callbackExecutor, callback)
                } catch (e: Throwable) {
                    if (cont.isActive) {
                        cont.resume(ScreenCaptureResult.Failed(e.message ?: "截图调用异常"))
                    }
                }
            }
        }
        return result ?: ScreenCaptureResult.Failed("截图超时 (>3000ms)")
    }
}
