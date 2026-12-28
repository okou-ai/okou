package ai.okou.android.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Publishes the workspace list and both panes' Undo offers in the same state transition. */
internal class ChatListStatePublisher(initialFilter: ChatListFilter) {
    private val state = MutableStateFlow(ChatListUiState(filter = initialFilter))
    val flow = state.asStateFlow()

    var value: ChatListUiState
        get() = state.value
        set(next) = publish(next)

    fun publish(next: ChatListUiState, confirmedUnread: Set<String> = emptySet()) {
        state.update { previous ->
            fun retain(undo: ChatRowUndo?): ChatRowUndo? {
                if (undo == null || undo.isApplying) return undo
                // A cursor can confirm the inverse even if the bounded unread list omits
                // this chat or a newer intent already controls its display.
                if (undo.action == ChatRowAction.MarkRead && undo.threadId in confirmedUnread)
                    return null
                if (next.isUndoBlocked(undo)) return undo
                return undo.takeIf { next.undoApplies(it, previous) }
            }

            val list = retain(next.rowUndo)
            val conversation = retain(next.conversationUndo)
            if (list === next.rowUndo && conversation === next.conversationUndo) next
            else next.copy(rowUndo = list, conversationUndo = conversation)
        }
    }
}

internal fun ChatListUiState.activeUndo(fromConversation: Boolean): ChatRowUndo? =
    if (fromConversation) conversationUndo else rowUndo

internal fun ChatListUiState.withUndo(
    fromConversation: Boolean,
    undo: ChatRowUndo?,
): ChatListUiState = if (fromConversation) copy(conversationUndo = undo) else copy(rowUndo = undo)

internal fun ChatListUiState.releasePendingRowAction(threadId: String) =
    copy(pendingRowActions = pendingRowActions - threadId)

// A later Mark Read can own the display while the earlier Mark Unread is still unverified.
internal fun ChatListUiState.isUndoBlocked(undo: ChatRowUndo) =
    undo.threadId in pendingRowActions ||
        (undo.action == ChatRowAction.MarkRead &&
            readIntents[undo.threadId]?.verifyingUnread == true)

internal fun ChatListUiState.undoApplies(
    undo: ChatRowUndo,
    previous: ChatListUiState? = null,
): Boolean {
    if (undo.action == ChatRowAction.MarkRead && isUnread(undo.threadId)) return false
    // An enabled offer already matched these rows. A blocked one needs a fresh check on release.
    if (
        previous != null &&
            previous.threads === threads &&
            previous.activeUndo(undo.fromConversation) === undo &&
            !previous.isUndoBlocked(undo)
    )
        return true
    val thread = threads.firstOrNull { it.id == undo.threadId && it.hidden != true } ?: return false
    return when (undo.action) {
        ChatRowAction.Archive -> thread.archived
        ChatRowAction.Unarchive -> !thread.archived
        ChatRowAction.MarkRead -> thread.muted != true
        else -> error("Chat action cannot be undone")
    }
}
