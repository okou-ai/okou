package ai.okou.android.widget

import ai.okou.android.auth.Authentication
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.projectUnreadChatIds
import ai.okou.android.entry.PriorityChatProjection
import ai.okou.android.entry.PriorityChatState
import ai.okou.android.entry.projectPriorityChats
import ai.okou.android.push.AndroidPushPayload
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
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

private data class WidgetTimeContext(
    val localDate: LocalDate,
    val zone: ZoneId,
    val is24Hour: Boolean,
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
        version = STATUS_CHATS_SNAPSHOT_VERSION,
        userId = identity.userId,
        sessionId = identity.sessionId,
        workspaceId = identity.workspaceId,
        updatedAtMillis = nowMillis,
        chats = rows,
        unreadThreadIds = projection.unreadThreadIds,
        workingThreadIds = projection.workingThreadIds,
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

    return current.copy(
        updatedAtMillis = nowMillis,
        chats = reordered,
        unreadThreadIds = current.unreadThreadIds + payload.threadId,
        workingThreadIds = current.workingThreadIds - payload.threadId,
    )
}

class StatusChatsWidgetPublisher(
    private val store: WidgetSnapshotStore,
    private val untitledLabel: () -> String,
    private val onChanged: (StatusChatsWidgetSnapshot?) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val authentication: Authentication? = null,
    private val is24HourFormat: () -> Boolean = { false },
) {
    // A failed clear retries null until a newer publication replaces it.
    private class PendingWrite(val lastPublished: StatusChatsWidgetSnapshot?)

    private val access = Mutex()
    private var pendingWrite: PendingWrite? = null
    private var sharedTimeContext: WidgetTimeContext? = null
    private var cleared = false

    private suspend fun lastPublishedLocked(): StatusChatsWidgetSnapshot? {
        val retry = pendingWrite
        if (retry != null) return retry.lastPublished
        return if (store.hasCachedValue) store.peekCached() else store.read()
    }

    private fun timeContext(): WidgetTimeContext {
        val now = Instant.ofEpochMilli(clock()).atZone(ZoneId.systemDefault())
        return WidgetTimeContext(now.toLocalDate(), now.zone, is24HourFormat())
    }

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
            access.withLock {
                currentCoroutineContext().ensureActive()
                // The saved content survives process death. Only the display context is local.
                val saved = lastPublishedLocked()
                if (
                    saved == null || snapshot.copy(updatedAtMillis = saved.updatedAtMillis) != saved
                ) {
                    // Live workspace data can arrive before authentication finishes initializing.
                    val initializing = authentication?.state?.value?.initialized == false
                    writeLocked(snapshot, allowInitializing = initializing)
                    return@withLock
                }

                // Reconcile unsettled storage without advancing the visible content timestamp.
                if (pendingWrite != null) {
                    writeLocked(saved)
                    return@withLock
                }

                // Refresh static RemoteViews labels without changing the content timestamp.
                val time = timeContext()
                if (time == sharedTimeContext) return@withLock
                val current = readAuthorizedLocked() ?: return@withLock
                onChanged(current)
                sharedTimeContext = time
            }
        }
    }

    suspend fun clear(): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                if (cleared) return@withLock true
                clearLocked()
            }
        }

    suspend fun clearIfMismatch(identity: WorkspaceIdentity): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                val current = lastPublishedLocked()
                if (current == null) {
                    if (pendingWrite == null && store.hasCachedValue) return@withLock true
                    return@withLock clearLocked()
                }
                if (
                    current.userId != identity.userId ||
                        current.sessionId != identity.sessionId ||
                        current.workspaceId != identity.workspaceId
                ) {
                    return@withLock clearLocked()
                }
                if (pendingWrite != null) writeLocked(current)
                pendingWrite == null
            }
        }

    suspend fun onRunPushReceived(payload: AndroidPushPayload): Boolean =
        withContext(ioDispatcher) {
            access.withLock {
                currentCoroutineContext().ensureActive()
                val current = readAuthorizedLocked() ?: return@withLock false
                val updated =
                    applyPushReceiptToSnapshot(
                        current = current,
                        payload = payload,
                        untitledLabel = untitledLabel,
                        nowMillis = clock(),
                    ) ?: return@withLock false
                writeLocked(updated)
            }
        }

    suspend fun renderCurrent(
        authReadyTimeoutMillis: Long = WIDGET_AUTH_READY_TIMEOUT_MS,
        render: (StatusChatsWidgetSnapshot?) -> Unit,
    ) {
        withContext(ioDispatcher) {
            awaitAuthentication(authReadyTimeoutMillis)
            access.withLock {
                val snapshot = readAuthorizedLocked()
                // A resize can redraw just one instance in a different time format.
                sharedTimeContext = sharedTimeContext?.takeIf {
                    snapshot != null && it == timeContext()
                }
                render(snapshot)
            }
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
        val retry = pendingWrite
        if (retry != null && retry.lastPublished == null) {
            clearLocked(notify = false)
            return null
        }
        val auth = authentication
        if (auth != null) {
            val beforeRead = auth.state.value
            if (!beforeRead.initialized || beforeRead.failed) return null
        }
        val snapshot = retry?.lastPublished ?: store.read() ?: return null
        return snapshot.takeIf { authorizeLocked(it) }
    }

    private suspend fun authorizeLocked(
        snapshot: StatusChatsWidgetSnapshot,
        allowInitializing: Boolean = false,
    ): Boolean {
        val auth = authentication?.state?.value ?: return true
        if (auth.failed) return false
        if (!auth.initialized) return allowInitializing
        if (auth.authorizesWidgetSnapshot(snapshot)) return true
        // A late confirmation must neither restore cleared rows nor erase a newer workspace.
        val cached = pendingWrite?.lastPublished ?: store.peekCached()
        if (cached != null && !auth.authorizesWidgetSnapshot(cached)) clearLocked()
        return false
    }

    private suspend fun writeLocked(
        snapshot: StatusChatsWidgetSnapshot,
        allowInitializing: Boolean = false,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        if (!authorizeLocked(snapshot, allowInitializing)) return false
        // Retrying the same displayed content only needs a redraw if its labels changed.
        if (pendingWrite?.lastPublished != snapshot) sharedTimeContext = null
        // A cancelled write can change the cache without reaching the launcher.
        if (pendingWrite == null) pendingWrite = PendingWrite(store.peekCached())
        cleared = false
        if (store.write(snapshot)) {
            pendingWrite = null
        } else {
            // The launcher still receives the new content when only persistence fails.
            pendingWrite = PendingWrite(snapshot)
        }
        if (!authorizeLocked(snapshot, allowInitializing)) return false
        val time = timeContext()
        if (time != sharedTimeContext) {
            onChanged(snapshot)
            sharedTimeContext = time
        }
        return true
    }

    private suspend fun clearLocked(notify: Boolean = true): Boolean =
        withContext(NonCancellable) {
            val persisted = store.clear()
            pendingWrite = if (persisted) null else PendingWrite(null)
            sharedTimeContext = null
            cleared = persisted
            if (notify) onChanged(null)
            persisted
        }
}
