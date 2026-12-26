package ai.okou.android.chat

import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouRadius
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp

// Make room for an extra line before narrowing the paragraph enough to wrap it.
private const val GrowUntil = 0.38f

/** The keyboard moves both endpoints. Folding changes only the card's top. */
internal fun sendStart(
    text: Rect,
    offset: Offset,
    inset: Float,
    composerBottom: Float?,
    card: Rect?,
): Rect {
    val dy = if (composerBottom != null && card != null) card.bottom - composerBottom else offset.y
    return text.translate(offset.x, dy).inflate(inset)
}

internal fun sendWidthFraction(fraction: Float, grows: Boolean): Float =
    if (grows) ((fraction - GrowUntil) / (1f - GrowUntil)).coerceAtLeast(0f) else fraction

private fun sendHeightFraction(fraction: Float, grows: Boolean): Float =
    if (grows) (fraction / GrowUntil).coerceAtMost(1f) else fraction

/** Lift first, then move across. Even a long draft can only grow into space it has vacated. */
internal fun sendFrame(start: Rect, end: Rect, fraction: Float, grows: Boolean): Rect {
    val width = lerp(start.width, end.width, sendWidthFraction(fraction, grows))
    val height = lerp(start.height, end.height, sendHeightFraction(fraction, grows))
    val top = lerp(start.top, end.top, fraction)
    val trailing = fraction * fraction
    val left =
        minOf(
            lerp(start.left, end.left, trailing),
            maxOf(start.right, end.right) - width,
        )
    // A tall draft can fill all the space above the toolbar. Lift its lower edge too so the
    // composer can separate while the paragraph is still growing.
    val bottom = lerp(maxOf(start.bottom, end.bottom), end.bottom, trailing)
    return Rect(left, top, left + width, minOf(top + height, bottom))
}

/** Reveal earlier lines as the viewport grows or the draft rewraps into a wider bubble. */
internal fun sendScroll(
    scrollY: Int,
    start: Rect,
    frame: Rect,
    end: Rect?,
    fraction: Float,
): Float =
    when {
        scrollY == 0 -> 0f
        end == null -> scrollY.toFloat()
        end.height <= start.height -> scrollY * (1f - fraction)
        else -> scrollY * (end.height - frame.height) / (end.height - start.height)
    }

private fun smooth(value: Float): Float {
    val t = value.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * The transcript can be dragged back behind the controls while a message is still moving. Clip the
 * fill and the glyphs together without changing the paragraph's scroll position.
 */
internal fun Density.aboveSendToolbar(frame: Rect, card: Rect?, fraction: Float): Rect {
    if (card == null) return frame
    val toolbar = OkouControl.minimumTarget.toPx()
    val inset = (OkouRadius.sheet.toPx() - toolbar / 2f) * (1f - fraction)
    val bottom = card.bottom - toolbar - inset
    return if (frame.bottom > bottom) frame.copy(bottom = bottom) else frame
}

/** The upper part of the open card leaves with the text. A compact editor has no spare row. */
internal fun DrawScope.drawSendBubble(
    fill: Color,
    frame: Rect,
    start: Rect,
    card: Rect?,
    fraction: Float,
    path: Path,
) {
    val chatRadius = OkouRadius.chat.toPx()
    if (card == null) {
        drawRoundRect(
            fill,
            frame.topLeft,
            frame.size,
            CornerRadius(chatRadius),
            alpha = (fraction * 2f).coerceAtMost(1f),
        )
        return
    }

    val remaining = 1f - smooth(fraction / 0.55f)
    val cardRadius = OkouRadius.sheet.toPx()
    val radius = lerp(chatRadius, cardRadius, remaining)
    val plate =
        Rect(
            frame.left - (start.left - card.left).coerceAtLeast(0f) * remaining,
            frame.top - 3.dp.toPx() * remaining,
            frame.right + (card.right - start.right).coerceAtLeast(0f) * remaining,
            frame.bottom,
        )
    drawRoundRect(fill, plate.topLeft, plate.size, CornerRadius(radius))

    // Only the straight portions of the two edges can meet. Release before landing even if
    // the reader moves the transcript back toward the composer.
    val gap = card.top - plate.bottom
    val limit = 32.dp.toPx()
    if (gap <= 0f || gap >= limit || fraction >= 0.95f) return
    val left = maxOf(plate.left + radius, card.left + cardRadius)
    val right = minOf(plate.right - radius, card.right - cardRadius)
    if (right <= left) return
    val center = (left + right) / 2f
    val half = minOf((right - left) / 2f, 46.dp.toPx())
    val t = gap / limit
    val root = half * (1f - smooth(t))
    val pinch = 0.72f
    val waist = root * 0.76f * (1f - smooth(t / pinch))
    val shoulder = lerp(root, waist, 0.65f)
    val reach = gap * 0.5f * (1f - smooth((t - pinch) / (1f - pinch)))

    // The two halves meet, pinch to a point, then retract into their respective surfaces.
    fun edge(y: Float, direction: Float) {
        val tip = y + direction * reach
        val curve = lerp(y, tip, 0.34f)
        val base = y - direction
        path.moveTo(center - root, base)
        path.cubicTo(center - shoulder, base, center - waist, curve, center - waist, tip)
        path.lineTo(center + waist, tip)
        path.cubicTo(center + waist, curve, center + shoulder, base, center + root, base)
        path.close()
    }
    path.rewind()
    edge(plate.bottom, 1f)
    edge(card.top, -1f)
    drawPath(path, fill)
}
