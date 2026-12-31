package dev.navis.agent.realtime

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

data class EncodedScreenFrame(
    val sampleClock16k: Long,
    val isKeyframe: Boolean,
    val annexBBytes: ByteArray
)

/** 屏幕采集接口区分主动停止与系统撤销授权。 */
interface RealtimeScreenController {
    val isSharing: Boolean
    val droppedFrames: Long

    fun startSharing(
        resultCode: Int,
        permissionData: Intent,
        sampleClockProvider: () -> Long,
        onEncodedFrame: (EncodedScreenFrame) -> Unit,
        onRevokedBySystem: (String) -> Unit
    ): Boolean

    fun stopSharing()
}

/** 将系统授权的虚拟屏幕直接接入视频编码器，停止时释放投影和编码资源。 */
class MediaProjectionScreenStreamer(
    private val context: Context
) : RealtimeScreenController {

    companion object {
        private const val MIME_AVC = "video/avc"
        private const val MAX_LONG_SIDE = 640
        private const val TARGET_FPS = 2
        private const val TARGET_BITRATE = 450_000
        private const val I_FRAME_INTERVAL_SEC = 2
    }

    private val sharingFlag = AtomicBoolean(false)
    private val droppedCounter = AtomicLong(0L)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var mediaProjection: MediaProjection? = null
    @Volatile
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    private var encoder: MediaCodec? = null
    @Volatile
    private var inputSurface: Surface? = null
    @Volatile
    private var drainThread: Thread? = null
    @Volatile
    private var cachedSpsPps: ByteArray? = null

    override val isSharing: Boolean
        get() = sharingFlag.get()

    override val droppedFrames: Long
        get() = droppedCounter.get()

    override fun startSharing(
        resultCode: Int,
        permissionData: Intent,
        sampleClockProvider: () -> Long,
        onEncodedFrame: (EncodedScreenFrame) -> Unit,
        onRevokedBySystem: (String) -> Unit
    ): Boolean {
        stopSharing()

        val mgr = context.getSystemService(MediaProjectionManager::class.java) ?: return false
        val projection = try {
            mgr.getMediaProjection(resultCode, permissionData)
        } catch (_: Throwable) {
            return false
        } ?: return false

        val (encW, encH, dpi) = computeEncoderDimensions()
        val format = MediaFormat.createVideoFormat(MIME_AVC, encW, encH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, TARGET_BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, TARGET_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }

        val codec = try {
            MediaCodec.createEncoderByType(MIME_AVC).also {
                it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        } catch (_: Throwable) {
            runCatching { projection.stop() }
            return false
        }

        val surface = try {
            codec.createInputSurface()
        } catch (_: Throwable) {
            runCatching { codec.release() }
            runCatching { projection.stop() }
            return false
        }

        projection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    val wasSharing = sharingFlag.getAndSet(false)
                    cleanupResources(stopProjection = false)
                    if (wasSharing) {
                        onRevokedBySystem("系统已终止屏幕共享授权")
                    }
                }
            },
            mainHandler
        )

        val display = try {
            projection.createVirtualDisplay(
                "NavisLiveScreen",
                encW,
                encH,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                mainHandler
            )
        } catch (_: Throwable) {
            runCatching { surface.release() }
            runCatching { codec.release() }
            runCatching { projection.stop() }
            return false
        }

        if (display == null) {
            runCatching { surface.release() }
            runCatching { codec.release() }
            runCatching { projection.stop() }
            return false
        }

        mediaProjection = projection
        encoder = codec
        inputSurface = surface
        virtualDisplay = display
        cachedSpsPps = null
        sharingFlag.set(true)

        runCatching { codec.start() }

        drainThread = thread(name = "NavisScreenEncoder", isDaemon = true) {
            val info = MediaCodec.BufferInfo()
            val minFrameIntervalMs = (1000L / TARGET_FPS).coerceAtLeast(200L)
            var lastSentWallMs = 0L

            while (sharingFlag.get()) {
                val outIdx = try {
                    codec.dequeueOutputBuffer(info, 120_000L)
                } catch (_: Throwable) {
                    break
                }
                if (outIdx < 0) continue

                try {
                    val outBuf = codec.getOutputBuffer(outIdx) ?: continue
                    if (info.size <= 0) continue

                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    val raw = ByteArray(info.size)
                    outBuf.get(raw)

                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (isConfig) {
                        cachedSpsPps = raw
                        continue
                    }

                    val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                    val now = System.currentTimeMillis()
                    // 限制视频帧率，拥塞时优先保留关键帧。
                    if (!isKey && now - lastSentWallMs < minFrameIntervalMs) {
                        droppedCounter.incrementAndGet()
                        continue
                    }
                    lastSentWallMs = now

                    val payload = if (isKey) {
                        val spsPps = cachedSpsPps
                        if (spsPps != null && !startsWithSpsPps(raw, spsPps)) {
                            spsPps + raw
                        } else {
                            raw
                        }
                    } else {
                        raw
                    }

                    onEncodedFrame(
                        EncodedScreenFrame(
                            sampleClock16k = sampleClockProvider(),
                            isKeyframe = isKey,
                            annexBBytes = payload
                        )
                    )
                } finally {
                    runCatching { codec.releaseOutputBuffer(outIdx, false) }
                }
            }
        }
        return true
    }

    override fun stopSharing() {
        sharingFlag.set(false)
        cleanupResources(stopProjection = true)
    }

    private fun cleanupResources(stopProjection: Boolean) {
        val t = drainThread
        drainThread = null
        runCatching { t?.join(300L) }
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching {
            encoder?.stop()
            encoder?.release()
        }
        encoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        if (stopProjection) {
            runCatching { mediaProjection?.stop() }
        }
        mediaProjection = null
        cachedSpsPps = null
    }

    private fun computeEncoderDimensions(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(WindowManager::class.java)
        val bounds = wm?.currentWindowMetrics?.bounds
        val rawW = bounds?.width()?.takeIf { it > 0 } ?: 1080
        val rawH = bounds?.height()?.takeIf { it > 0 } ?: 2400
        val dpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)

        val longSide = maxOf(rawW, rawH).toFloat()
        val scale = (MAX_LONG_SIDE.toFloat() / longSide).coerceAtMost(1f)
        // 宽高按 16 对齐，适配硬件编码器。
        val w = (((rawW * scale).toInt() / 16) * 16).coerceAtLeast(160)
        val h = (((rawH * scale).toInt() / 16) * 16).coerceAtLeast(160)
        return Triple(w, h, dpi)
    }

    private fun startsWithSpsPps(frame: ByteArray, spsPps: ByteArray): Boolean {
        if (frame.size < spsPps.size) return false
        for (i in spsPps.indices) {
            if (frame[i] != spsPps[i]) return false
        }
        return true
    }
}
