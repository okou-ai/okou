package ai.okou.android.designsystem.components.navigationandsearch

import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Sheet chrome: Material's `ModalBottomSheet` (drag, scrim, Back, predictive Back) themed as the
 * iOS sheet. The sheet is iOS's grouped background (so grouped rows read on it) at the theme's 28
 * dp sheet corners; the drag handle keeps Material's semantics and 48 dp touch area, drawn as the
 * iOS grabber (36 dp wide in `gray-400`); the title takes the iOS inline title's role (Headline,
 * `titleMedium`).
 */
object OkouSheetDefaults {
    val DragHandleWidth: Dp = 36.dp
    val DragHandleHeight: Dp = 4.dp

    /** The grabber's distance from the sheet's top edge and from the title row under it. */
    val DragHandleGap: Dp = 8.dp

    /**
     * How far a title sits inside its sheet's 16 dp content edge: on the row text's edge, so the
     * title, section headers, notes and the rows in the white cards all start on one line.
     */
    val TitleInset: Dp = OkouListDefaults.RowEdge

    val dragHandleColor: Color
        @Composable get() = LocalOkouColors.current.tokens.gray400

    val titleStyle: TextStyle
        @Composable get() = MaterialTheme.typography.titleMedium

    @OptIn(ExperimentalMaterial3Api::class)
    val shape: Shape
        @Composable get() = BottomSheetDefaults.ExpandedShape

    /** iOS `OkouColor.groupedBackground`, the ground grouped rows and cards sit on. */
    val containerColor: Color
        @Composable get() = LocalOkouColors.current.groupedBackground
}

/**
 * Material's drag handle as the iOS grabber. Material reserves 22 dp above and below the bar, which
 * leaves a hole between the grabber and the title; the layout keeps
 * [OkouSheetDefaults.DragHandleGap] instead. The handle keeps Material's semantics, and Compose
 * still extends the sheet's own click on it to the minimum touch target.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OkouSheetDragHandle(modifier: Modifier = Modifier) {
    BottomSheetDefaults.DragHandle(
        modifier =
            modifier.layout { measurable, constraints ->
                val handle = measurable.measure(constraints.copy(minHeight = 0))
                val reserved =
                    OkouSheetDefaults.DragHandleGap * 2 + OkouSheetDefaults.DragHandleHeight
                val height = reserved.roundToPx().coerceAtMost(handle.height)
                layout(handle.width, height) { handle.place(0, (height - handle.height) / 2) }
            },
        width = OkouSheetDefaults.DragHandleWidth,
        height = OkouSheetDefaults.DragHandleHeight,
        color = OkouSheetDefaults.dragHandleColor,
    )
}

/** A sheet's title as text: the iOS inline title role, a heading for TalkBack. */
@Composable
fun OkouSheetTitle(
    title: String,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
) {
    Text(
        title,
        modifier.semantics { heading() },
        style = OkouSheetDefaults.titleStyle,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}
