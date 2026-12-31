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
import kotlinx.coroutines.CancellationException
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
    private sealed interface Persistence {
        data object Synced : Persistence

        data object PendingClear : Persistence

        class PendingSave(val snapshot: StatusChatsWidgetSnapshot) : Persistence
    }

    private sealed interface Display {
        data object Cleared : Display

        data object PendingClear : Display

        data class TimeContext(val localDate: LocalDate, val zone: ZoneId, val is24Hour: Boolean) :
            Display
    }

    private val access = Mutex()
    private var persistence: Persistence = Persistence.Synced

    // Unknown after process recreation, interrupted publication or a partial redraw with different
    // labels.
    private var sharedDisplay: Display? = null

    private val clearPending: Boolean
        get() = persistence == Persistence.PendingClear || sharedDisplay == Display.PendingClear

    private suspend fun lastPublishedLocked(): StatusChatsWidgetSnapshot? =
        when (val state = persistence) {
            Persistence.Synced -> store.read()
            Persistence.PendingClear -> null
            is Persistence.PendingSave -> state.snapshot
        }

    private fun displayFor(snapshot: StatusChatsWidgetSnapshot?): Display {
        if (snapshot == null) return Display.Cleared
        val now = Instant.ofEpochMilli(clock()).atZone(ZoneId.systemDefault())
        return Display.TimeContext(now.toLocalDate(), now.zone, is24HourFormat())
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
                publishLocked(lastPublishedLocked(), snapshot, fromWorkspace = true)
            }
        }
    }

    suspend fun clear(): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                if (sharedDisplay == Display.Cleared && persistence == Persistence.Synced) {
                    return@withLock true
                }
                clearLocked()
            }
        }

    suspend fun clearIfMismatch(identity: WorkspaceIdentity): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                val current = lastPublishedLocked()
                if (current == null) {
                    if (!clearPending && store.hasCachedValue) return@withLock true
                    return@withLock clearLocked()
                }
                if (
                    current.userId != identity.userId ||
                        current.sessionId != identity.sessionId ||
                        current.workspaceId != identity.workspaceId
                ) {
                    return@withLock clearLocked()
                }
                if (persistence is Persistence.PendingSave) publishLocked(current, current)
                persistence == Persistence.Synced && sharedDisplay != Display.PendingClear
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
                publishLocked(current, updated)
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
                val previous = sharedDisplay
                if (previous !is Display.TimeContext) return@withLock render(snapshot)
                // A new widget or a reloaded list can fail even with unchanged clock settings.
                // Only a successful, matching render preserves the last full update.
                sharedDisplay = null
                val display = displayFor(snapshot)
                render(snapshot)
                if (display == previous) sharedDisplay = previous
            }
        }
    }

    private suspend fun awaitAuthentication(timeoutMillis: Long) {
        val auth = authentication ?: return
        val current = auth.state.value
        if (!current.initialized && !current.failed) {
            withTimeoutOrNull(timeoutMillis) { auth.awaitInitialized() }
        }
    }

    private suspend fun readAuthorizedLocked(): StatusChatsWidgetSnapshot? {
        if (persistence == Persistence.PendingClear) {
            clearLocked()
            return null
        }
        val auth = authentication
        if (auth != null) {
            val beforeRead = auth.state.value
            if (!beforeRead.initialized || beforeRead.failed) return null
        }
        val snapshot = lastPublishedLocked() ?: return null
        return snapshot.takeIf { authorizeLocked(it) }
    }

    private suspend fun authorizeLocked(
        snapshot: StatusChatsWidgetSnapshot,
        current: StatusChatsWidgetSnapshot? = snapshot,
        allowInitializing: Boolean = false,
    ): Boolean {
        val auth = authentication?.state?.value ?: return true
        if (auth.failed) return false
        if (!auth.initialized) return allowInitializing
        if (auth.authorizesWidgetSnapshot(snapshot)) return true
        // A late confirmation must neither restore cleared rows nor erase a newer workspace.
        if (current != null && !auth.authorizesWidgetSnapshot(current)) clearLocked()
        return false
    }

    private suspend fun publishLocked(
        current: StatusChatsWidgetSnapshot?,
        candidate: StatusChatsWidgetSnapshot,
        fromWorkspace: Boolean = false,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val changed =
            current == null || candidate.copy(updatedAtMillis = current.updatedAtMillis) != current
        val snapshot = if (changed) candidate else current
        // Only new data from the live workspace can arrive before authentication initializes.
        val initializing =
            fromWorkspace && changed && authentication?.state?.value?.initialized == false
        if (changed || persistence != Persistence.Synced) {
            if (!authorizeLocked(snapshot, current, initializing)) return false
            if (changed) sharedDisplay = null
            persistLocked(current, snapshot)
        }
        if (!authorizeLocked(snapshot, allowInitializing = initializing)) return false
        refreshLocked(snapshot)
        return true
    }

    private suspend fun persistLocked(
        current: StatusChatsWidgetSnapshot?,
        snapshot: StatusChatsWidgetSnapshot,
    ) {
        // Cancellation may change the cache before publication. Keep the previous target until
        // write returns. An I/O failure still lets the launcher receive the new content.
        persistence =
            if (current == null) Persistence.PendingClear else Persistence.PendingSave(current)
        persistence =
            if (store.write(snapshot)) Persistence.Synced else Persistence.PendingSave(snapshot)
    }

    private fun refreshLocked(snapshot: StatusChatsWidgetSnapshot?) {
        val display = displayFor(snapshot)
        if (display == sharedDisplay) return
        // A failed update may have reached some widgets. Neither time context is reliable.
        sharedDisplay = if (snapshot == null) Display.PendingClear else null
        try {
            onChanged(snapshot)
            sharedDisplay = display
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            // Retry on the next confirmation or clear without disrupting the workspace.
        }
    }

    private suspend fun clearLocked(): Boolean =
        withContext(NonCancellable) {
            // The disk wipe and the launcher update can fail independently.
            if (!clearPending) {
                persistence = Persistence.PendingClear
                sharedDisplay = Display.PendingClear
            }
            if (persistence == Persistence.PendingClear && store.clear()) {
                persistence = Persistence.Synced
            }
            refreshLocked(null)
            !clearPending
        }
}
