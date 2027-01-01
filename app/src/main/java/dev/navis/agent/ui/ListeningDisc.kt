package dev.navis.agent.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke

/** Use the same disc for the idle handle and the recording meter. No idle animation loop. */
@Composable
internal fun ListeningDisc(
    modifier: Modifier, tucked: Boolean = false, onRight: Boolean = true, level: Float = 0f, recording: Boolean = false
) {
    val amplitude by animateFloatAsState(level.coerceIn(0f, 1f), tween(90), label = "level")
    val fill = colors.primaryContainer
    val ink = colors.onPrimaryContainer
    val rim = colors.primary.copy(.24f)
    Canvas(modifier) {
        val radius = size.height * .49f
        val origin = Offset(
            if (!tucked) center.x else if (onRight) radius else size.width - radius,
            center.y
        )
        val r = if (recording) radius * (.76f + amplitude * .09f) else radius
        if (recording) {
            drawCircle(fill.copy(.4f), radius * (.9f + amplitude * .1f), origin)
        }
        drawCircle(fill, r, origin)
        drawCircle(rim, r * .98f, origin, style = Stroke(r * .04f))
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
            drawLine(ink, Offset(cx, center.y - dy), Offset(cx, center.y + dy), unit * .113f, StrokeCap.Round)
        }
    }
}
