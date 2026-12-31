package dev.navis.agent.screen

import dev.navis.agent.perception.ObservationSnapshot

/** 图像的尺寸、方向与采集时间。 */
data class ScreenFrameMetadata(
    val width: Int,
    val height: Int,
    val rotation: Int,
    val scale: Float = 1.0f,
    val cropLeft: Int = 0,
    val cropTop: Int = 0,
    val cropRight: Int = width,
    val cropBottom: Int = height,
    val timestampMs: Long
)

/** 静态截图结果区分不可用、窗口受保护与执行失败。 */
sealed interface ScreenCaptureResult {
    data class Success(
        val metadata: ScreenFrameMetadata,
        val pngBytes: ByteArray
    ) : ScreenCaptureResult {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Success) return false
            return metadata == other.metadata && pngBytes.contentEquals(other.pngBytes)
        }

        override fun hashCode(): Int {
            return 31 * metadata.hashCode() + pngBytes.contentHashCode()
        }
    }

    data class Unavailable(val reason: String) : ScreenCaptureResult
    data class ProtectedWindow(val reason: String) : ScreenCaptureResult
    data class Failed(val reason: String) : ScreenCaptureResult
}

/** 截图能力与无障碍节点采集独立，调用方按需请求。 */
interface ScreenSource {
    fun isAvailable(): Boolean
    suspend fun captureFrame(): ScreenCaptureResult
    suspend fun captureWindow(target: ObservationSnapshot): ScreenCaptureResult = captureFrame()
}
