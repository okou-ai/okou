package ai.okou.android.chat

import ai.okou.android.ChatPaneBottomInset
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingCapsule
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.chatlist.R
import ai.okou.android.rememberPageBottomInset
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.flow.first

internal val ChatListRowShape = RoundedCornerShape(8.dp)

internal fun Density.chatInlineFeedbackHeight() = maxOf(216.dp, 16.sp.toDp() * 9)

private enum class ListLayer {
    Controls,
    Feedback,
    Rows,
}

@Composable
internal fun ChatListViewport(
    modifier: Modifier,
    listState: LazyListState,
    contentInset: Dp,
    contentChangeKey: Any?,
    newChatEnabled: Boolean,
    newChat: () -> Unit,
    openProjectCreation: (() -> Unit)?,
    feedback: @Composable () -> Unit,
    barLeading: (@Composable () -> Unit)? = null,
    barTrailing: (@Composable () -> Unit)? = null,
    content:
        @Composable
        (viewportHeight: Dp, bottomSpace: Dp, inlineControls: (@Composable () -> Unit)?) -> Unit,
) {
    val bottomInset = rememberPageBottomInset()
    SubcomposeLayout(modifier.then(bottomInset.modifier)) { bounds ->
        // The rows run under the gesture bar; what stands over them keeps above it.
        val inset = bottomInset.height.roundToPx()
        val height = (bounds.maxHeight - inset).coerceAtLeast(0)
        val short = height < chatInlineFeedbackHeight().roundToPx()
        val edge = ChatPaneBottomInset.roundToPx()
        val gap = 8.dp.roundToPx()
        val loose = bounds.copy(minWidth = 0, minHeight = 0)
        val columnBounds = loose.copy(maxWidth = minOf(loose.maxWidth, 720.dp.roundToPx()))
        val floating =
            if (short) null
            else
                subcompose(ListLayer.Controls) {
                        ChatListBottomBar(
                            Modifier.zIndex(1f).fillMaxWidth().padding(horizontal = contentInset),
                            newChatEnabled,
                            newChat,
                            openProjectCreation,
                            barLeading,
                            barTrailing,
                        )
                    }
                    .single()
                    .measure(columnBounds)
        val actionTop = height - edge - (floating?.height ?: 0)
        val feedbackBottom = (if (short) height - gap else actionTop - gap).coerceAtLeast(0)
        val feedbackLayer =
            subcompose(ListLayer.Feedback) { Box(Modifier.zIndex(2f)) { feedback() } }
                .single()
                .measure(loose.copy(maxHeight = feedbackBottom))
        val feedbackTop = feedbackBottom - feedbackLayer.height
        // Reserve scroll space for the persistent action. Feedback covers the rows independently.
        val reserve = (inset + (floating?.let { edge + it.height } ?: 0) + gap).toDp()
        val inline: (@Composable () -> Unit)? =
            if (short) {
                {
                    ChatListBottomBar(
                        Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        newChatEnabled,
                        newChat,
                        openProjectCreation,
                        barLeading,
                        barTrailing,
                    )
                }
            } else null
        val rows =
            subcompose(ListLayer.Rows) {
                    KeepLazyListEndInView(listState, reserve, height, short, contentChangeKey)
                    // One row rests open at a time; scrolling the list closes it.
                    ProvideSwipeRowGroup(listState) {
                        content(height.toDp(), reserve, inline)
                    }
                }
                .single()
                .measure(columnBounds)
        layout(bounds.maxWidth, bounds.maxHeight) {
            val rowsLeft = (bounds.maxWidth - rows.width) / 2
            rows.placeRelative(rowsLeft, 0)
            floating?.placeRelative((bounds.maxWidth - floating.width) / 2, actionTop)
            feedbackLayer.placeRelative((bounds.maxWidth - feedbackLayer.width) / 2, feedbackTop)
        }
    }
}

@Composable
internal fun KeepLazyListEndInView(
    listState: LazyListState,
    vararg layoutChanges: Any?,
    lastItemIndex: Int? = null,
) {
    // Lazy item keys retain older reading positions. Capture the end before the new layout.
    val followEnd =
        remember(listState, lastItemIndex, *layoutChanges) {
            listState.canScrollBackward && !listState.canScrollForward
        }
    LaunchedEffect(listState, lastItemIndex, *layoutChanges) {
        if (!followEnd) return@LaunchedEffect
        if (lastItemIndex != null) {
            snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > lastItemIndex }
        }
        val index = lastItemIndex ?: (listState.layoutInfo.totalItemsCount - 1)
        if (!listState.isScrollInProgress && index >= 0) listState.requestScrollToItem(index)
    }
}

/**
 * The inbox's thumb-reach bar, as on iOS: the account (Settings) on the leading edge, the "New
 * message" capsule filling the middle, and search on the trailing edge.
 */
@Composable
fun ChatListBottomBar(
    modifier: Modifier,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    leading: (@Composable () -> Unit)?,
    trailing: (@Composable () -> Unit)?,
) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.invoke()
        OkouFloatingCapsule(
            icon = UiR.drawable.okou_ic_edit_square,
            label = stringResource(R.string.chat_new_message),
            onClick = onClick,
            enabled = enabled,
            onLongClick = onLongClick,
            onLongClickLabel = stringResource(R.string.chat_project_create),
            modifier = Modifier.weight(1f).testTag("chat_list_new_chat"),
        )
        trailing?.invoke()
    }
}
