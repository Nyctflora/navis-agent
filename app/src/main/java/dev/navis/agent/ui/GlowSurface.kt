package dev.navis.agent.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

private val spectrum = listOf(0xFF8261EB, 0xFF5389FF, 0xFF25C4C6, 0xFFFFC464, 0xFFFE7989, 0xFFB974EF, 0xFF8261EB)
    .map { Color(it) }

/** 流光仅在输入或执行时移动。逐帧读取发生在绘制阶段，不重新测量输入框和页面。 */
@Composable
internal fun Modifier.prism(radius: Dp, active: Boolean, glass: Boolean = false): Modifier {
    val angle = if (active) {
        rememberInfiniteTransition(label = "流光").animateFloat(
            0f, 6.2831855f, infiniteRepeatable(tween(7600, easing = LinearEasing)), label = "色带"
        )
    } else null
    val dark = isSystemInDarkTheme()
    return clip(RoundedCornerShape(radius)).drawWithCache {
        val corner = CornerRadius(radius.toPx())
        val line = (if (active) 1.55f else 1f).dp.toPx()
        val edge = Brush.verticalGradient(listOf(Color.White.copy(if (dark) .46f else .96f), Color.Transparent,
            Color.White.copy(.34f)))
        val band = Brush.sweepGradient(spectrum)
        val halo = Brush.radialGradient(listOf(Color.White.copy(.26f), Color.Transparent),
            Offset(size.width * .2f, 0f), size.width * .52f)
        val borderSize = Size((size.width - line).coerceAtLeast(0f), (size.height - line).coerceAtLeast(0f))
        onDrawWithContent {
            val phase = angle?.value ?: 0.56f
            val dx = cos(phase) * size.width * .48f
            val dy = sin(phase) * size.height * .48f
            val gradient = Brush.linearGradient(spectrum, center - Offset(dx, dy), center + Offset(dx, dy))
            drawRoundRect(gradient, cornerRadius = corner, alpha = when {
                glass -> if (dark) .16f else .12f
                active -> .075f
                else -> .032f
            })
            // 多个柔光色团在相反方向缓慢移动，保持中间的文字区域干净。
            if (active) {
                val strength = if (glass) .21f else .10f
                val spread = size.maxDimension * .53f
                drawRect(Brush.radialGradient(listOf(spectrum[1].copy(strength), Color.Transparent),
                    center + Offset(dx, dy), spread))
                drawRect(Brush.radialGradient(listOf(spectrum[4].copy(strength), Color.Transparent),
                    center + Offset(-dx, -dy), spread))
            }
            if (glass) {
                drawRoundRect(halo, cornerRadius = corner)
                drawRoundRect(edge, cornerRadius = corner, style = Stroke(3.5.dp.toPx()))
                drawRoundRect(edge, Offset(line * 2, line * 2),
                    Size((size.width - line * 4).coerceAtLeast(0f), (size.height - line * 4).coerceAtLeast(0f)),
                    corner, alpha = .35f, style = Stroke(.75.dp.toPx()))
            }
            drawContent()
            drawRoundRect(if (active) gradient else band, Offset(line / 2, line / 2), borderSize, corner,
                alpha = if (active) .84f else .31f, style = Stroke(line))
        }
    }
}

@Composable
internal fun GlowCard(active: Boolean, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(26.dp)).prism(26.dp, active), content = content)
}
