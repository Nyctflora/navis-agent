package dev.navis.agent.ui

import android.animation.ValueAnimator
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.cos
import kotlin.math.sin

/** 四片柔光共用缓存的渐变画笔。独立绘制层只刷新背景，文字、输入和分页不参与重排。 */
@Composable
internal fun AmbientBackground() {
    val night = isSystemInDarkTheme()
    val base = colors.background
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!ValueAnimator.areAnimatorsEnabled()) return@repeatOnLifecycle
            var last = 0L
            while (isActive) {
                withFrameNanos { frame ->
                    // 慢速光晕以经过的时间推进，页面滑动和键盘仍跟随屏幕自己的刷新率。
                    if (last != 0L) {
                        val dt = (frame - last).coerceIn(0L, 100_000_000L)
                        phase.floatValue = (phase.floatValue + dt / 18_000_000_000f) % 1f
                    }
                    last = frame
                }
                delay(36)
            }
        }
    }
    Box(Modifier.fillMaxSize().graphicsLayer().drawWithCache {
        val hues = listOf(0xFF59ADFF, 0xFF8E8BFF, 0xFFE38CDF, 0xFFFFA29C, 0xFFFFC673, 0xFF69DCC8)
        val fields = hues.map { argb ->
            val color = Color(argb)
            Brush.radialGradient(
                0f to color, .34f to color.copy(alpha = .72f), .72f to color.copy(alpha = .17f),
                1f to color.copy(alpha = 0f), center = Offset.Zero, radius = 1f
            )
        }
        val bounds = Size(2f, 2f)
        val origin = Offset(-1f, -1f)
        // 色团没有高频细节：在小画布混色，再用一次双线性采样铺满屏幕。
        // 无论设备分辨率多高，都不必每帧反复重绘数百万个半透明像素。
        val factor = 96f / size.maxDimension.coerceAtLeast(1f)
        val w = (size.width * factor).toInt().coerceAtLeast(1).toFloat()
        val h = (size.height * factor).toInt().coerceAtLeast(1).toFloat()
        val texture = ImageBitmap(w.toInt(), h.toInt())
        val raster = Canvas(texture)
        val buffer = CanvasDrawScope()
        val extent = Size(w, h)
        val viewport = IntSize(size.width.toInt(), size.height.toInt())
        val depth = minOf(h * .74f, w * 1.42f)
        val strength = if (night) .43f else .79f

        fun DrawScope.wash(x: Float, y: Float, rx: Float, ry: Float, hue: Float, alpha: Float) {
            val i = hue.toInt()
            val f = hue - i
            val mix = f * f * (3 - 2 * f)
            translate(x, y) {
                scale(rx, ry, Offset.Zero) {
                    drawRect(fields[i % fields.size], origin, bounds, alpha * (1 - mix))
                    drawRect(fields[(i + 1) % fields.size], origin, bounds, alpha * mix)
                }
            }
        }
        fun DrawScope.paintSky(p: Float) {
            drawRect(base)
            val t = p * 6.2831855f
            val hue = p * fields.size
            wash(w * (.19f + .21f * sin(t)), depth * (.06f + .12f * cos(t)), w * .86f, depth * .92f,
                hue + 5.35f, strength * .88f)
            wash(w * (.76f + .23f * cos(t)), depth * (.12f - .14f * sin(t)), w * .83f, depth,
                hue + 1.12f, strength * .95f)
            wash(w * (.54f + .31f * cos(t * 2)), -depth * .04f, w * .71f, depth * .74f,
                hue + .08f, strength * .93f)
            wash(w * (.5f - .42f * sin(t)), h * 1.06f, w * .88f, depth * .61f,
                hue + 1.22f, strength * .33f)
        }

        onDrawBehind {
            val p = phase.floatValue
            buffer.draw(this, layoutDirection, raster, extent) { paintSky(p) }
            drawImage(texture, dstSize = viewport, filterQuality = FilterQuality.Low)
        }
    })
}
