package ai.okou.android.chat

import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.ui.Modifier

internal object ConversationTextContextMenuKeys {
    data object Quote

    data object Fork
}

internal fun HistoryMessage.canQuoteSelection(): Boolean =
    role == HistoryRole.Assistant &&
        isOutputReply() &&
        !streaming &&
        !queued &&
        !rejected &&
        blocks.none { it.kind == HistoryBlockKind.Error }

internal fun Modifier.conversationSelectionContextMenu(
    selectionState: SelectionState,
    quoteLabel: String? = null,
    forkLabel: String? = null,
    eventId: String? = null,
    source: ComposerFeedbackSource? = null,
    onQuote: ((ComposerFeedbackSelection) -> Boolean)? = null,
    onFork: ((ComposerFeedbackSelection) -> Boolean)? = null,
): Modifier = appendTextContextMenuComponents {
    val selection =
        normalizeSelectionQuote(
            selectedTexts = selectionState.selectedTexts,
            selectableTexts = selectionState.getSelectableTexts(),
            eventId = eventId,
            source = source,
        ) ?: return@appendTextContextMenuComponents
    if (quoteLabel != null && onQuote != null) {
        item(key = ConversationTextContextMenuKeys.Quote, label = quoteLabel) {
            if (onQuote(selection)) {
                selectionState.clear()
            }
            close()
        }
    }
    if (forkLabel != null && onFork != null) {
        item(key = ConversationTextContextMenuKeys.Fork, label = forkLabel) {
            if (onFork(selection)) {
                selectionState.clear()
            }
            close()
        }
    }
}
