package com.anmol.daymark

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin

/**
 * Scene time in seconds; read it only while drawing so frames skip recomposition.
 * Time stands still while [paused] is true, so the scene resumes without a jump.
 */
@Composable
internal fun rememberBackdropClock(running: Boolean = true, paused: () -> Boolean = { false }): State<Float> = produceState(0f, running) {
    if (!running) return@produceState
    var last = -1L
    while (true) {
        withFrameNanos { now ->
            if (last >= 0 && !paused()) value += ((now - last) / 1_000_000_000f).coerceAtMost(.1f)
            last = now
        }
        // The scenes drift slowly, so ~30 fps looks identical and halves the drawing work.
        delay(26)
    }
}

private const val TAU = (2 * PI).toFloat()

/** A slow wave between -1 and 1 that repeats every [period] seconds. */
private fun wave(t: Float, period: Float, phase: Float = 0f) = sin(t / period * TAU + phase)

/** The Zen scene painted behind the glass panels, toned down so text stays readable on top. */
internal fun DrawScope.drawBackdrop(t: Float) {
    zen(t)
    drawRect(Color(0x2208080F))
}

/**
 * The current tab's two-tone colours glowing in from the top and bottom edges of the screen,
 * fading into a deep dark center valley behind the glass cards.
 */
internal fun DrawScope.drawEdgeGlow(topColor: Color, bottomColor: Color, strength: Float) {
    val w = size.width
    val h = size.height
    drawRect(
        Brush.verticalGradient(
            0f to topColor.copy(alpha = strength * .78f),
            .20f to topColor.copy(alpha = strength * .32f),
            .46f to Color.Transparent,
            .58f to Color.Transparent,
            .82f to bottomColor.copy(alpha = strength * .44f),
            1f to bottomColor.copy(alpha = strength * .90f)
        )
    )
    fun radial(cy: Float, r: Float, color: Color, alpha: Float) {
        val c = Offset(w / 2f, cy)
        val brush = Brush.radialGradient(
            0f to color.copy(alpha = alpha),
            .45f to color.copy(alpha = alpha * .52f),
            .78f to color.copy(alpha = alpha * .15f),
            1f to Color.Transparent,
            center = c,
            radius = r
        )
        drawCircle(brush, r, c)
    }
    radial(-w * .14f, w * .95f, topColor, strength * .62f)
    radial(h + w * .12f, w * .95f, bottomColor, strength * .72f)
}

internal fun DrawScope.drawEdgeGlow(color: Color, strength: Float) = drawEdgeGlow(color, color, strength)

/** How strongly [drawEdgeGlow] shows on each theme. */
internal val EdgeGlowStrength get() = if (Look.light) .38f else .78f

/** A soft pool of light that fades to nothing at its edge. */
private fun DrawScope.glow(cx: Float, cy: Float, r: Float, color: Color) =
    drawCircle(Brush.radialGradient(listOf(color, color.copy(alpha = color.alpha * .45f), Color.Transparent), Offset(cx, cy), r), r, Offset(cx, cy))

/** Deep velvet obsidian with subtle ambient pools drifting very slowly. */
private fun DrawScope.zen(t: Float) {
    val w = size.width
    val h = size.height
    drawRect(Brush.verticalGradient(listOf(Color(0xFF0A0912), Color(0xFF080810), Color(0xFF07070E))))
    fun drift(x: Float, y: Float, r: Float, period: Float, phase: Float, color: Color) = glow(
        w * x + w * .06f * wave(t, period, phase),
        h * y + h * .04f * wave(t, period * 1.4f, phase + 1f),
        w * r * (1f + .05f * wave(t, period * .8f, phase)),
        color
    )
    drift(.20f, .16f, .82f, 70f, 0f, Color(0x1E7B42A6))
    drift(.86f, .52f, .78f, 84f, 2.1f, Color(0x1A2C3B7A))
    drift(.22f, .86f, .88f, 96f, 4.2f, Color(0x201E286E))
}
