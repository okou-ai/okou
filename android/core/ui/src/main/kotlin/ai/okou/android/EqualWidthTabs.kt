package ai.okou.android

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.requiredWidthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset

/** Supplies minTabWidth, scrollState and a modifier for each Tab in a PrimaryScrollableTabRow. */
@Composable
fun EqualWidthTabs(
    labels: List<String>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    content:
        @Composable
        (tabWidth: Dp, scroll: ScrollState, tabModifier: (Int) -> Modifier) -> Unit,
) {
    val widest = measureTabLabels(labels).maxOf { it.width }
    val count = labels.size
    val focus = remember(count) { List(count) { FocusRequester() } }
    val stepRight = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val viewport = constraints.maxWidth
        val widthPx = maxOf(viewport / count, widest).coerceAtMost(viewport)
        val width = with(LocalDensity.current) { widthPx.toDp() }
        // A fresh viewport lets the Material row reveal the current selection after a resize.
        val scroll = remember(viewport, widthPx) { ScrollState(0) }
        content(width, scroll) { index ->
            // Material asks for intrinsic height at infinite width. Constrain that query too so
            // the row reserves enough height for wrapped text.
            Modifier.requiredWidthIn(max = width).focusRequester(focus[index]).onPreviewKeyEvent {
                event ->
                val next =
                    when (event.key) {
                        Key.DirectionLeft -> (index - stepRight + count) % count
                        Key.DirectionRight -> (index + stepRight + count) % count
                        Key.MoveHome -> 0
                        Key.MoveEnd -> count - 1
                        else -> return@onPreviewKeyEvent false
                    }
                if (event.type == KeyEventType.KeyDown) {
                    focus[next].requestFocus()
                    onSelect(next)
                }
                true
            }
        }
    }
}

/** Label sizes in pixels, including the horizontal padding of a Material 3 text tab. */
@Composable
fun measureTabLabels(
    labels: List<String>,
    maxTabWidth: Int = Constraints.Infinity,
): List<IntSize> {
    val style = MaterialTheme.typography.titleSmall
    val measurer = rememberTextMeasurer(cacheSize = labels.size)
    val padding = with(LocalDensity.current) { 2 * 16.dp.roundToPx() }
    val constraints = Constraints(maxWidth = maxTabWidth).offset(horizontal = -padding)
    return labels.map { label ->
        val size = measurer.measure(label, style, constraints = constraints).size
        IntSize(size.width + padding, size.height)
    }
}
