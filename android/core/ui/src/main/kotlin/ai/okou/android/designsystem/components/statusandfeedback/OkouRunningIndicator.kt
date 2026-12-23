package ai.okou.android.designsystem.components.statusandfeedback

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos

/**
 * Draws iOS `OkouRunningIndicator`, the Web's `running-indicator.tsx`, centred in this scope at
 * [side]: a dot breathing between 0.64× at 34 % and 0.88× at 52 %, with a 1 dp ring that spreads to
 * 1.56× once per 2.4 s cycle. [phase] is the place in that cycle, 0..1; null (reduced motion) rests
 * the dot at 0.76× and 50 % with no ring. The caller owns the clock, so a list's marks share one.
 */
fun DrawScope.drawOkouRunningIndicator(phase: Float?, color: Color, side: Dp = 14.dp) {
    val unit = side.toPx()
    val dotScale: Float
    val dotAlpha: Float
    val ringScale: Float
    val ringAlpha: Float
    if (phase == null) {
        dotScale = 0.76f
        dotAlpha = 0.5f
        ringScale = 0.8f
        ringAlpha = 0f
    } else {
        // `running-indicator-center`: 0.64 / 34 % at rest, 0.88 / 52 % at 52 % of the cycle.
        val rising = phase < 0.52f
        val eased = easeInOut(if (rising) phase / 0.52f else (phase - 0.52f) / 0.48f)
        val amount = if (rising) eased else 1f - eased
        dotScale = 0.64f + 0.24f * amount
        dotAlpha = 0.34f + 0.18f * amount
        // `running-indicator-ripple`: hidden until 45 %, in by 52 %, then spreads and fades.
        when {
            phase < 0.45f -> {
                ringScale = 0.8f
                ringAlpha = 0f
            }
            phase < 0.52f -> {
                ringScale = 0.8f
                ringAlpha = 0.34f * (phase - 0.45f) / 0.07f
            }
            else -> {
                val progress = (phase - 0.52f) / 0.48f
                val out = 1f - (1f - progress) * (1f - progress)
                ringScale = 0.8f + 0.76f * out
                ringAlpha = 0.34f * (1f - out)
            }
        }
    }
    val dotRadius = (unit - 5.dp.toPx()) / 2f * dotScale
    drawCircle(color, radius = dotRadius, alpha = dotAlpha)
    if (ringAlpha > 0f) {
        // iOS strokes the ring inside its frame (side − 3) and scales the stroke with it.
        val stroke = 1.dp.toPx() * ringScale
        val radius = ((unit - 3.dp.toPx()) / 2f - 1.dp.toPx() / 2f) * ringScale
        drawCircle(color, radius = radius, alpha = ringAlpha, style = Stroke(stroke))
    }
}

/** Close to the Web's cubic-bezier(0.33, 0, 0.66, 1). */
private fun easeInOut(value: Float): Float = 0.5f - cos(PI.toFloat() * value.coerceIn(0f, 1f)) / 2f

/** A glyph size that follows the font scale as iOS's `@ScaledMetric(relativeTo: .body)`. */
@Composable
internal fun scaledWithBody(size: Dp): Dp {
    val density = LocalDensity.current
    return with(density) { size * (BodySize.toDp().value / BodySize.value) }
}

private val BodySize = 17.sp
