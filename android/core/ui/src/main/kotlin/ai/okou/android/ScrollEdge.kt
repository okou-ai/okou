package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.offset
import kotlin.math.abs

/** The depth of the soft edge, and the scroll distance over which it appears. */
private val ScrollEdgeDepth = OkouSpace.lg

/**
 * How far a list runs on behind a floating bar ([underFloatingBars]). Its content padding takes as
 * much, so at rest its ends stay clear of the bar.
 */
val ScrollUnderBar = OkouSpace.xxxl

/**
 * Half of a smooth step from the ground to nothing; drawn twice it eases at both ends, where a
 * straight ramp reads as a band with two edges. A single gradient of the whole curve needs more
 * than three stops, and those take down the emulator's software renderer that CI tests on.
 */
private val SoftFade = listOf(0f to 1f, 0.7f to 0.07f, 1f to 0f)

/**
 * iOS 26's soft scroll edge, for a page under a bar that shares its [ground] and has no divider:
 * once the content has [scrolled] (in pixels), its first 16 dp dissolve into the ground instead of
 * being cut mid-letter. It follows the finger, so it needs no motion of its own.
 *
 * Goes on the scroll viewport, before `verticalScroll` or on the lazy list.
 */
fun Modifier.topScrollEdge(ground: Color, scrolled: () -> Int): Modifier = drawWithContent {
    drawContent()
    drawScrollEdge(ground, scrolled(), edge = 0f, inward = 1f)
}

/**
 * The same edge at the foot of a viewport that ends above the window's, as a sheet's body does over
 * its margin and the gesture bar: the last 16 dp dissolve while content [remaining] below them.
 */
fun Modifier.bottomScrollEdge(ground: Color, remaining: () -> Int): Modifier = drawWithContent {
    drawContent()
    drawScrollEdge(ground, remaining(), edge = size.height, inward = -1f)
}

private fun DrawScope.drawScrollEdge(ground: Color, hidden: Int, edge: Float, inward: Float) {
    val depth = ScrollEdgeDepth.toPx()
    val shown = (hidden / depth).coerceIn(0f, 1f)
    if (shown == 0f) return
    val inner = edge + depth * inward
    drawRect(
        Brush.verticalGradient(
            listOf(ground.copy(alpha = ground.alpha * shown), ground.copy(alpha = 0f)),
            startY = edge,
            endY = inner,
        ),
        topLeft = Offset(0f, minOf(edge, inner)),
        size = Size(size.width, depth),
    )
}

/**
 * iOS's bars over a page: a list passes behind the floating controls instead of ending at their
 * edge, and dissolves into the [ground], read as it draws, on the way. It is laid out
 * [ScrollUnderBar] past its place at each end that has a bar.
 *
 * A bar of 64 dp or more stands over the top, with a title [title] high in its middle; the rows are
 * gone where that text ends. A composer or another opaque control stands under the foot. [above]
 * and [below] are the pixels of content past each bar: at rest nothing clear of a bar is veiled.
 */
fun Modifier.underFloatingBars(
    ground: () -> Color,
    title: Dp? = null,
    above: () -> Int = { Int.MAX_VALUE },
    below: (() -> Int)? = null,
): Modifier {
    if (title == null && below == null) return this
    val under = ScrollUnderBar
    return layout { measurable, constraints ->
        val top = if (title == null) 0 else under.roundToPx()
        val extra = top + if (below == null) 0 else under.roundToPx()
        val placeable = measurable.measure(constraints.offset(vertical = extra))
        layout(placeable.width, placeable.height - extra) { placeable.place(0, -top) }
    }
        .drawWithContent {
            drawContent()
            if (title != null) {
                val clear = minOf(title / 2, OkouSpace.xxl).toPx()
                val reach = under.toPx() + above().coerceIn(0, ScrollEdgeDepth.roundToPx())
                drawSoftFade(ground(), 0f, reach, solid = clear)
            }
            if (below != null) {
                val shown = (below() / ScrollEdgeDepth.toPx()).coerceIn(0f, 1f)
                val reach = (under + ScrollEdgeDepth).toPx()
                drawSoftFade(ground(), size.height, size.height - reach, shown = shown)
            }
        }
}

/** One rectangle, so that its [solid] start meets the fade without a seam. */
private fun DrawScope.drawSoftFade(
    ground: Color,
    from: Float,
    to: Float,
    solid: Float = 0f,
    shown: Float = 1f,
) {
    if (shown == 0f) return
    val stops = SoftFade.map { (at, alpha) -> at to ground.copy(alpha = alpha * shown) }
    val fade = Brush.verticalGradient(*stops.toTypedArray(), startY = from + solid, endY = to)
    repeat(2) {
        drawRect(
            fade,
            topLeft = Offset(0f, minOf(from, to)),
            size = Size(size.width, abs(to - from)),
        )
    }
}

/** The same edge for a lazy list, whose offset is known only within its first item. */
fun Modifier.topScrollEdge(ground: Color, list: LazyListState): Modifier =
    topScrollEdge(ground) {
        if (list.firstVisibleItemIndex > 0) Int.MAX_VALUE else list.firstVisibleItemScrollOffset
    }
