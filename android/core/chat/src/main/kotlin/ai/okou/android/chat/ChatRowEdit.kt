package ai.okou.android.chat

enum class ChatRowAction(
    val updatesChat: Boolean = true,
    val updatesIndicators: Boolean = true,
    val requiresPinGroup: Boolean = false,
) {
    MarkRead(updatesChat = false),
    MarkUnread(updatesChat = false),
    Mute,
    Unmute,
    Archive,
    Unarchive,
    Delete,
    Rename(updatesIndicators = false),
    MoveProject(updatesIndicators = false),
    Pin(updatesIndicators = false, requiresPinGroup = true),
    Unpin(updatesIndicators = false),
    MovePinUp(updatesIndicators = false, requiresPinGroup = true),
    MovePinDown(updatesIndicators = false, requiresPinGroup = true),
}

val ChatRowAction.recoversInBackground: Boolean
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
            ChatRowAction.Rename -> false
        }

internal enum class ChatRowField {
    Pin,
    Title,
    Archive,
    Mute,
    Membership,
    Deletion,
}

data class ChatRowEdit(
    val threadId: String,
    val eventId: String,
    val action: ChatRowAction,
    val value: String? = null,
) {
    internal val field: ChatRowField
        get() =
            when (action) {
                ChatRowAction.Rename -> ChatRowField.Title
                ChatRowAction.MoveProject -> ChatRowField.Membership
                ChatRowAction.Delete -> ChatRowField.Deletion
                ChatRowAction.Archive,
                ChatRowAction.Unarchive -> ChatRowField.Archive
                ChatRowAction.Mute,
                ChatRowAction.Unmute -> ChatRowField.Mute
                ChatRowAction.Pin,
                ChatRowAction.Unpin,
                ChatRowAction.MovePinUp,
                ChatRowAction.MovePinDown -> ChatRowField.Pin
                ChatRowAction.MarkRead,
                ChatRowAction.MarkUnread -> error("Read state is separate")
            }

    internal fun apply(row: ConfirmedChat): ConfirmedChat =
        when (action) {
            ChatRowAction.Rename -> row.copy(title = value, renamedAt = row.updatedAt)
            ChatRowAction.MoveProject -> row.copy(projectId = value)
            ChatRowAction.Delete -> row.copy(hidden = true)
            ChatRowAction.Archive,
            ChatRowAction.Unarchive -> row.copy(archived = action == ChatRowAction.Archive)
            ChatRowAction.Mute,
            ChatRowAction.Unmute -> row.copy(muted = action == ChatRowAction.Mute)
            ChatRowAction.Pin -> row.copy(pinnedAt = row.pinnedAt ?: row.sortAt, pinOrder = value)
            ChatRowAction.Unpin -> row.copy(pinnedAt = null, pinOrder = null)
            ChatRowAction.MovePinUp,
            ChatRowAction.MovePinDown ->
                if (row.pinnedAt == null) row else row.copy(pinOrder = value)
            ChatRowAction.MarkRead,
            ChatRowAction.MarkUnread -> error("Read state is separate")
        }

    internal fun matchesRecoveryTarget(row: ConfirmedChat): Boolean =
        row.hidden != true &&
            when (action) {
                ChatRowAction.Archive -> row.archived
                ChatRowAction.Unarchive -> !row.archived
                ChatRowAction.Mute -> row.muted == true
                ChatRowAction.Unmute -> row.muted != true
                ChatRowAction.Pin -> row.pinnedAt != null
                ChatRowAction.Unpin -> row.pinnedAt == null
                ChatRowAction.MovePinUp,
                ChatRowAction.MovePinDown -> row.pinnedAt != null && row.pinOrder == value
                ChatRowAction.MoveProject -> row.projectId == value
                else -> false
            }
}

internal fun ReplayedChats.withLocalChanges(
    edits: Collection<ChatRowEdit>,
    recentThreads: List<String>,
    pinOrder: ProjectedPinOrder? = null,
): ReplayedChats {
    if (edits.isEmpty() && recentThreads.isEmpty()) return this
    val byThread = edits.groupBy { it.threadId }
    var recency = byRecency.map { row ->
        byThread[row.id].orEmpty().fold(row) { current, edit -> edit.apply(current) }
    }
    if (recentThreads.isNotEmpty()) {
        val touched = recentThreads.toCollection(linkedSetOf())
        val rows = findChatsByIds(recency, touched)
        recency = touched.mapNotNull(rows::get) + recency.filterNot { it.id in touched }
    }
    if (recentThreads.isNotEmpty() || edits.any { it.field == ChatRowField.Pin })
        return ReplayedChats(pinOrder?.applyTo(recency) ?: orderChatPins(recency), recency)
    val editedRows = recency.filter { it.id in byThread }.associateBy { it.id }
    return ReplayedChats(threads.map { editedRows[it.id] ?: it }, recency)
}

/** Reused only while the confirmed baseline and visible Pin edits are unchanged. */
internal class ProjectedPinOrder(ordered: List<ConfirmedChat>) {
    private val pins = ordered.takeWhile { it.pinnedAt != null }
    private val positions =
        buildMap(pins.size) {
            pins.forEachIndexed { index, row -> put(row.id, index) }
        }

    fun applyTo(recency: List<ConfirmedChat>): List<ConfirmedChat> {
        if (pins.isEmpty()) return recency
        return ArrayList<ConfirmedChat>(recency.size).apply {
            addAll(pins)
            for (row in recency) {
                // The cache key guarantees the same pinned IDs. Replace every prefix slot so
                // current metadata is used even when pin order stays the same.
                if (row.pinnedAt != null) this[positions.getValue(row.id)] = row else add(row)
            }
        }
    }
}
