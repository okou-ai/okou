package ai.okou.android.widget

import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.parseApiTimestampMillis
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.projectUnreadChatIds
import ai.okou.android.entry.selectPriorityChats
import ai.okou.android.push.AndroidPushPayload
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val MAX_WIDGET_CHATS = 12

private data class SnapshotContentKey(
    val userId: String,
    val workspaceId: String,
    val unreadCount: Int,
    val workingCount: Int,
    val chats: List<WidgetChatRow>,
)

private fun StatusChatsWidgetSnapshot.contentKey(): SnapshotContentKey =
    SnapshotContentKey(
        userId = userId,
        workspaceId = workspaceId,
        unreadCount = unreadCount,
        workingCount = workingCount,
        chats = chats,
    )

internal fun projectStatusChatsWidgetSnapshot(
    identity: WorkspaceIdentity,
    state: ChatListUiState,
    draftThreadIds: Set<String>,
    untitledLabel: () -> String,
    nowMillis: Long,
): StatusChatsWidgetSnapshot {
    val archivedProjectIds =
        state.projects.asSequence().filter { it.archived == true }.mapTo(hashSetOf()) { it.id }
    val indicators = state.indicators?.threads.orEmpty()
    val unreadChatIds = state.projectUnreadChatIds()

    var unreadCount = 0
    var workingCount = 0
    for (thread in state.threads) {
        val eligible =
            !thread.archived &&
                thread.hidden != true &&
                thread.muted != true &&
                (thread.projectId == null || thread.projectId !in archivedProjectIds)
        if (!eligible) continue
        val isActive = indicators[thread.id] == IndicatorsThreadsValue.ACTIVE
        when {
            !isActive && thread.id in unreadChatIds -> unreadCount++
            isActive -> workingCount++
        }
    }

    val selected =
        selectPriorityChats(
            threads = state.threads,
            projects = state.projects,
            indicators = indicators,
            unreadChatIds = unreadChatIds,
            limit = MAX_WIDGET_CHATS,
        )
    val rows = selected.map { thread ->
        val isActive = indicators[thread.id] == IndicatorsThreadsValue.ACTIVE
        val chatState =
            when {
                !isActive && thread.id in unreadChatIds -> WidgetChatState.Unread
                isActive -> WidgetChatState.Working
                else -> WidgetChatState.Idle
            }
        val sortAtMillis =
            try {
                parseApiTimestampMillis(thread.sortAt)
            } catch (_: IllegalArgumentException) {
                0L
            }
        WidgetChatRow(
            threadId = thread.id,
            title = thread.title?.trim()?.takeIf { it.isNotEmpty() } ?: untitledLabel(),
            state = chatState,
            hasDraft = thread.id in draftThreadIds,
            sortAtMillis = sortAtMillis,
        )
    }

    return StatusChatsWidgetSnapshot(
        userId = identity.userId,
        workspaceId = identity.workspaceId,
        unreadCount = unreadCount,
        workingCount = workingCount,
        updatedAtMillis = nowMillis,
        chats = rows,
    )
}

internal fun applyPushReceiptToSnapshot(
    current: StatusChatsWidgetSnapshot,
    payload: AndroidPushPayload,
    untitledLabel: () -> String,
    nowMillis: Long,
): StatusChatsWidgetSnapshot? {
    if (current.userId != payload.userId || current.workspaceId != payload.workspaceId) return null
    val existing = current.chats.firstOrNull { it.threadId == payload.threadId }
    val updatedRow =
        WidgetChatRow(
            threadId = payload.threadId,
            title =
                existing?.title
                    ?: payload.title.trim().takeIf { it.isNotEmpty() }
                    ?: untitledLabel(),
            state = WidgetChatState.Unread,
            hasDraft = existing?.hasDraft ?: false,
            sortAtMillis = maxOf(nowMillis, existing?.sortAtMillis ?: 0L),
        )
    val remaining = current.chats.filterNot { it.threadId == payload.threadId }
    // Stable sort keeps existing unread/working/pinned-before-recent order while placing
    // the newly completed/failed thread at the top of the unread group.
    val reordered =
        (listOf(updatedRow) + remaining)
            .sortedBy {
                when (it.state) {
                    WidgetChatState.Unread -> 0
                    WidgetChatState.Working -> 1
                    WidgetChatState.Idle -> 2
                }
            }
            .take(MAX_WIDGET_CHATS)

    val nextUnread =
        if (existing?.state == WidgetChatState.Unread) current.unreadCount
        else current.unreadCount + 1
    val nextWorking =
        if (existing?.state == WidgetChatState.Working) (current.workingCount - 1).coerceAtLeast(0)
        else current.workingCount

    return current.copy(
        unreadCount = nextUnread,
        workingCount = nextWorking,
        updatedAtMillis = nowMillis,
        chats = reordered,
    )
}

class StatusChatsWidgetPublisher(
    private val store: WidgetSnapshotStore,
    private val untitledLabel: () -> String,
    private val onChanged: (StatusChatsWidgetSnapshot?) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val access = Mutex()
    private var lastPublishedKey: SnapshotContentKey? = null
    private var cleared = false

    suspend fun publish(
        identity: WorkspaceIdentity,
        state: ChatListUiState,
        draftThreadIds: Set<String> = emptySet(),
    ) {
        if (state.confirmedAt == null) return
        val snapshot =
            projectStatusChatsWidgetSnapshot(
                identity = identity,
                state = state,
                draftThreadIds = draftThreadIds,
                untitledLabel = untitledLabel,
                nowMillis = clock(),
            )
        val key = snapshot.contentKey()
        access.withLock {
            if (!cleared && lastPublishedKey == key) return
            lastPublishedKey = key
            cleared = false
            store.write(snapshot)
            onChanged(snapshot)
        }
    }

    suspend fun clear() {
        access.withLock {
            if (cleared && lastPublishedKey == null) return
            lastPublishedKey = null
            cleared = true
            store.clear()
            onChanged(null)
        }
    }

    suspend fun clearIfMismatch(identity: WorkspaceIdentity) {
        access.withLock {
            val current = store.read() ?: return
            if (current.userId == identity.userId && current.workspaceId == identity.workspaceId) {
                return
            }
            lastPublishedKey = null
            cleared = true
            store.clear()
            onChanged(null)
        }
    }

    suspend fun onRunPushReceived(payload: AndroidPushPayload): Boolean = access.withLock {
        val current = store.read() ?: return@withLock false
        val updated =
            applyPushReceiptToSnapshot(
                current = current,
                payload = payload,
                untitledLabel = untitledLabel,
                nowMillis = clock(),
            ) ?: return@withLock false
        lastPublishedKey = updated.contentKey()
        cleared = false
        store.write(updated)
        onChanged(updated)
        true
    }
}
