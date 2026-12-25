package ai.okou.android.widget

import ai.okou.android.auth.Authentication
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
import kotlinx.coroutines.withTimeoutOrNull

internal const val MAX_WIDGET_CHATS = 12

private data class SnapshotContentKey(
    val userId: String,
    val sessionId: String,
    val workspaceId: String,
    val unreadCount: Int,
    val workingCount: Int,
    val chats: List<WidgetChatRow>,
)

private fun StatusChatsWidgetSnapshot.contentKey(): SnapshotContentKey =
    SnapshotContentKey(
        userId = userId,
        sessionId = sessionId,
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
        sessionId = identity.sessionId,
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
    private val authentication: Authentication? = null,
) {
    private val access = Mutex()
    private var lastPublishedKey: SnapshotContentKey? = null
    private var cleared = false
    private var pendingClear = false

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
                if (!cleared && !pendingClear && lastPublishedKey == key) return@withLock
                val persisted = store.write(snapshot)
                lastPublishedKey = if (persisted) key else null
                if (persisted) pendingClear = false
                cleared = false
                onChanged(snapshot)
            }
        }
    }

    suspend fun clear(): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                if (cleared && !pendingClear && lastPublishedKey == null) return@withLock true
                clearLocked()
            }
        }

    suspend fun clearIfMismatch(identity: WorkspaceIdentity): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                if (pendingClear) return@withLock clearLocked()
                val current = store.read()
                if (current == null) {
                    return@withLock if (store.hasCachedValue) true else clearLocked()
                }
                if (
                    current.userId == identity.userId &&
                        current.sessionId == identity.sessionId &&
                        current.workspaceId == identity.workspaceId
                ) {
                    return@withLock true
                }
                clearLocked()
            }
        }

    suspend fun onRunPushReceived(payload: AndroidPushPayload): Boolean =
        withContext(ioDispatcher) {
            access.withLock {
                val current = readAuthorizedLocked() ?: return@withLock false
                val updated =
                    applyPushReceiptToSnapshot(
                        current = current,
                        payload = payload,
                        untitledLabel = untitledLabel,
                        nowMillis = clock(),
                    ) ?: return@withLock false
                val persisted = store.write(updated)
                lastPublishedKey = if (persisted) updated.contentKey() else null
                if (persisted) pendingClear = false
                cleared = false
                onChanged(updated)
                true
            }
        }

    suspend fun renderCurrent(
        authReadyTimeoutMillis: Long = WIDGET_AUTH_READY_TIMEOUT_MS,
        render: (StatusChatsWidgetSnapshot?) -> Unit,
    ) {
        withContext(ioDispatcher) {
            awaitAuthentication(authReadyTimeoutMillis)
            access.withLock { render(readAuthorizedLocked()) }
        }
    }

    suspend fun readCurrent(
        authReadyTimeoutMillis: Long = WIDGET_AUTH_READY_TIMEOUT_MS,
    ): StatusChatsWidgetSnapshot? =
        withContext(ioDispatcher) {
            awaitAuthentication(authReadyTimeoutMillis)
            access.withLock { readAuthorizedLocked() }
        }

    private suspend fun awaitAuthentication(timeoutMillis: Long) {
        val auth = authentication ?: return
        val current = auth.state.value
        if (!current.initialized && !current.failed) {
            withTimeoutOrNull(timeoutMillis) { auth.awaitInitialized() }
        }
    }

    private suspend fun readAuthorizedLocked(): StatusChatsWidgetSnapshot? {
        if (pendingClear && store.hasCachedValue && store.peekCached() == null) {
            clearLocked(notify = false)
            return null
        }
        val auth = authentication
        if (auth != null) {
            val beforeRead = auth.state.value
            if (!beforeRead.initialized || beforeRead.failed) return null
        }
        val snapshot = store.read() ?: return null
        if (auth == null) return snapshot
        val latestAuth = auth.state.value
        if (!latestAuth.initialized || latestAuth.failed) return null
        if (latestAuth.authorizesWidgetSnapshot(snapshot)) return snapshot
        clearLocked()
        return null
    }

    private suspend fun clearLocked(notify: Boolean = true): Boolean =
        withContext(NonCancellable) {
            val persisted = store.clear()
            lastPublishedKey = null
            cleared = persisted
            pendingClear = !persisted
            if (notify) onChanged(null)
            persisted
        }
}
