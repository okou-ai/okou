package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/** The depth of the soft edge, and the scroll distance over which it appears. */
private val TopScrollEdgeDepth = OkouSpace.lg

/**
 * iOS 26's soft scroll edge, for a page under a bar that shares its [ground] and has no divider:
 * once the content has [scrolled] (in pixels), its first 16 dp dissolve into the ground instead of
 * being cut mid-letter. It follows the finger, so it needs no motion of its own.
 *
 * Goes on the scroll viewport, before `verticalScroll` or on the lazy list.
 */
fun Modifier.topScrollEdge(ground: Color, scrolled: () -> Int): Modifier = drawWithContent {
    drawContent()
    val depth = TopScrollEdgeDepth.toPx()
    val shown = (scrolled() / depth).coerceIn(0f, 1f)
    if (shown > 0f) {
        drawRect(
            Brush.verticalGradient(
                listOf(ground.copy(alpha = ground.alpha * shown), ground.copy(alpha = 0f)),
                endY = depth,
            ),
            size = Size(size.width, depth),
        )
    }
}

/** The same edge for a lazy list, whose offset is known only within its first item. */
fun Modifier.topScrollEdge(ground: Color, list: LazyListState): Modifier =
    topScrollEdge(ground) {
        if (list.firstVisibleItemIndex > 0) Int.MAX_VALUE else list.firstVisibleItemScrollOffset
    }
