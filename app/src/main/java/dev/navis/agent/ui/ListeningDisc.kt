package dev.navis.agent.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke

/** Use the same disc for the idle handle and the recording meter. No idle animation loop. */
@Composable
internal fun ListeningDisc(
    modifier: Modifier, tucked: Boolean = false, onRight: Boolean = true, level: Float = 0f, recording: Boolean = false
) {
    val amplitude by animateFloatAsState(level.coerceIn(0f, 1f), tween(90), label = "level")
    Canvas(modifier) {
        val radius = size.height * .49f
        val origin = Offset(
            if (!tucked) center.x else if (onRight) radius else size.width - radius,
            center.y
        )
        val r = if (recording) radius * (.76f + amplitude * .09f) else radius
        if (recording) {
            drawCircle(Color(0x296859DC), radius * (.91f + amplitude * .09f))
            drawCircle(Color(0x355D8CFF), radius * (.83f + amplitude * .12f))
        }
        drawCircle(Brush.linearGradient(listOf(Color(0xFF55B8F4), Color(0xFF4B5AE0),
            Color(0xFF8852D4), Color(0xFFFF92AF)), origin - Offset(r, r), origin + Offset(r, r)), r, origin)
        drawCircle(Brush.radialGradient(listOf(Color.White.copy(.32f), Color.Transparent),
            origin - Offset(.28f * r, .8f * r), r), r, origin)
        drawCircle(Color.White.copy(.7f), .97f * r, origin, style = Stroke(r * .04f))
        drawCircle(Color.White.copy(.19f), .78f * r, origin, style = Stroke(r * .024f))
        val unit = if (tucked) r * .66f else r
        val x = if (tucked) center.x + r * (if (onRight) .10f else -.10f) else center.x
        for (i in -2..2) {
            val h = when (i) {
                -2, 2 -> .095f
                -1 -> .28f
                0 -> .43f
                else -> .22f
            }
            val dy = unit * if (recording) (.06f + h * (.35f + amplitude * 1.18f)) else h
            val cx = x + i * .208f * unit
            drawLine(Color.White, Offset(cx, center.y - dy), Offset(cx, center.y + dy), unit * .113f, StrokeCap.Round)
        }
    }
}
