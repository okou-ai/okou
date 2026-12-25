package ai.okou.android.widget

import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.projectUnreadChatIds
import ai.okou.android.entry.PriorityChatProjection
import ai.okou.android.entry.PriorityChatState
import ai.okou.android.entry.projectPriorityChats
import ai.okou.android.push.AndroidPushPayload
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
    projection: PriorityChatProjection,
    draftThreadIds: Set<String>,
    untitledLabel: () -> String,
    nowMillis: Long,
): StatusChatsWidgetSnapshot {
    val rows =
        projection.chats.take(MAX_WIDGET_CHATS).map { entry ->
            val trimmedTitle = entry.thread.title?.trim()?.takeIf { it.isNotEmpty() }
            WidgetChatRow(
                threadId = entry.thread.id,
                title = trimmedTitle ?: untitledLabel(),
                state =
                    when (entry.state) {
                        PriorityChatState.Unread -> WidgetChatState.Unread
                        PriorityChatState.Working -> WidgetChatState.Working
                        PriorityChatState.Idle -> WidgetChatState.Idle
                    },
                hasDraft = entry.thread.id in draftThreadIds,
                sortAtMillis = entry.sortAtMillis ?: 0L,
                untitled = trimmedTitle == null,
            )
        }
    return StatusChatsWidgetSnapshot(
        userId = identity.userId,
        workspaceId = identity.workspaceId,
        unreadCount = projection.unreadCount,
        workingCount = projection.workingCount,
        updatedAtMillis = nowMillis,
        chats = rows,
    )
}

internal fun projectStatusChatsWidgetSnapshot(
    identity: WorkspaceIdentity,
    state: ChatListUiState,
    draftThreadIds: Set<String>,
    untitledLabel: () -> String,
    nowMillis: Long,
): StatusChatsWidgetSnapshot {
    val projection =
        projectPriorityChats(
            threads = state.threads,
            projects = state.projects,
            indicators = state.indicators?.threads.orEmpty(),
            unreadChatIds = state.projectUnreadChatIds(),
            limit = MAX_WIDGET_CHATS,
        )
    return projectStatusChatsWidgetSnapshot(
        identity = identity,
        projection = projection,
        draftThreadIds = draftThreadIds,
        untitledLabel = untitledLabel,
        nowMillis = nowMillis,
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
    val payloadTitle = payload.title.trim().takeIf { it.isNotEmpty() }
    val existingTitle = existing?.takeUnless { it.untitled }?.title
    val updatedRow =
        WidgetChatRow(
            threadId = payload.threadId,
            title = existingTitle ?: payloadTitle ?: untitledLabel(),
            state = WidgetChatState.Unread,
            hasDraft = existing?.hasDraft ?: false,
            sortAtMillis = maxOf(nowMillis, existing?.sortAtMillis ?: 0L),
            untitled = existingTitle == null && payloadTitle == null,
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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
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
        val projection =
            withContext(ioDispatcher) {
                projectPriorityChats(
                    threads = state.threads,
                    projects = state.projects,
                    indicators = state.indicators?.threads.orEmpty(),
                    unreadChatIds = state.projectUnreadChatIds(),
                    limit = MAX_WIDGET_CHATS,
                )
            }
        publish(identity, projection, draftThreadIds)
    }

    internal suspend fun publish(
        identity: WorkspaceIdentity,
        projection: PriorityChatProjection,
        draftThreadIds: Set<String> = emptySet(),
    ) {
        withContext(ioDispatcher) {
            val snapshot =
                projectStatusChatsWidgetSnapshot(
                    identity = identity,
                    projection = projection,
                    draftThreadIds = draftThreadIds,
                    untitledLabel = untitledLabel,
                    nowMillis = clock(),
                )
            val key = snapshot.contentKey()
            access.withLock {
                currentCoroutineContext().ensureActive()
                if (!cleared && lastPublishedKey == key) return@withLock
                store.write(snapshot)
                lastPublishedKey = key
                cleared = false
                onChanged(snapshot)
            }
        }
    }

    suspend fun clear() {
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                if (cleared && lastPublishedKey == null) return@withLock
                store.clear()
                lastPublishedKey = null
                cleared = true
                onChanged(null)
            }
        }
    }

    suspend fun clearIfMismatch(identity: WorkspaceIdentity) {
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                val current = store.read() ?: return@withLock
                if (
                    current.userId == identity.userId && current.workspaceId == identity.workspaceId
                ) {
                    return@withLock
                }
                store.clear()
                lastPublishedKey = null
                cleared = true
                onChanged(null)
            }
        }
    }

    suspend fun onRunPushReceived(payload: AndroidPushPayload): Boolean =
        withContext(ioDispatcher) {
            access.withLock {
                val current = store.read() ?: return@withLock false
                val updated =
                    applyPushReceiptToSnapshot(
                        current = current,
                        payload = payload,
                        untitledLabel = untitledLabel,
                        nowMillis = clock(),
                    ) ?: return@withLock false
                store.write(updated)
                lastPublishedKey = updated.contentKey()
                cleared = false
                onChanged(updated)
                true
            }
        }

    suspend fun renderCurrent(render: (StatusChatsWidgetSnapshot?) -> Unit) {
        withContext(ioDispatcher) { access.withLock { render(store.read()) } }
    }
}
