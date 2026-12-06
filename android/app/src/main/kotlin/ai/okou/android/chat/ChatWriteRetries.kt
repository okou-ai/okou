package ai.okou.android.chat

import ai.okou.android.api.UnexecutedWriteRetryBudget

internal val ChatRowAction.recoversInBackground: Boolean
    get() =
        when (this) {
            ChatRowAction.Archive,
            ChatRowAction.Unarchive,
            ChatRowAction.Pin,
            ChatRowAction.Unpin,
            ChatRowAction.MovePinUp,
            ChatRowAction.MovePinDown,
            ChatRowAction.Mute,
            ChatRowAction.Unmute,
            ChatRowAction.MarkRead,
            ChatRowAction.MarkUnread,
            ChatRowAction.MoveProject,
            ChatRowAction.Delete -> true
            else -> false
        }

/** A pin reorder shares its retry budget across the individual rank writes. */
internal typealias ChatWriteRetries = UnexecutedWriteRetryBudget
