package ai.okou.android.entry

import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.parseApiTimestampMillis
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.projectUnreadChatIds
import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Process-owned FIFO queue for home-screen shortcut and widget maintenance so clears enqueued
 * before a ViewModel is cleared finish in order ahead of any recreated session's sync.
 */
class HomeScreenMaintenance(private val scope: CoroutineScope) {
    private val lock = Any()
    private var tail: Job? = null

    fun enqueue(action: suspend () -> Unit): Job {
        val next =
            synchronized(lock) {
                val previous = tail
                val job =
                    scope.launch(start = CoroutineStart.LAZY) {
                        previous?.join()
                        action()
                    }
                tail = job
                job.invokeOnCompletion { synchronized(lock) { if (tail === job) tail = null } }
                job
            }
        next.start()
        return next
    }

    fun currentJob(): Job? = synchronized(lock) { tail }
}

internal const val MAX_DYNAMIC_SHORTCUTS = 2

data class DynamicChatShortcut(
    val userId: String,
    val workspaceId: String,
    val threadId: String,
    val title: String,
)

interface DynamicShortcutStore {
    fun setDynamicShortcuts(entries: List<DynamicChatShortcut>)

    fun clear()

    fun clearIfMismatch(userId: String, workspaceId: String): Boolean
}

internal enum class PriorityChatState {
    Unread,
    Working,
    Idle,
}

internal data class PriorityChat(
    val thread: ConfirmedChat,
    val state: PriorityChatState,
    val sortAtMillis: Long?,
)

internal data class PriorityChatProjection(
    val unreadCount: Int,
    val workingCount: Int,
    val chats: List<PriorityChat>,
)

/**
 * Projects eligible chats and status counts for home-screen surfaces in a single pass using the
 * shared cross-surface contract: active confirmed workspace flattened across non-archived Projects,
 * excluding archived, hidden, muted, and archived-Project chats, ordered unread -> working ->
 * pinned -> recent (`sortAt` descending within each group).
 */
internal fun projectPriorityChats(
    threads: List<ConfirmedChat>,
    projects: List<ConfirmedProject>,
    indicators: Map<String, IndicatorsThreadsValue>,
    unreadChatIds: Set<String>,
    limit: Int,
): PriorityChatProjection {
    if (threads.isEmpty()) {
        return PriorityChatProjection(unreadCount = 0, workingCount = 0, chats = emptyList())
    }
    val archivedProjectIds =
        projects.asSequence().filter { it.archived == true }.mapTo(hashSetOf()) { it.id }
    var unreadCount = 0
    var workingCount = 0
    val eligible = ArrayList<PriorityChat>(if (limit > 0) threads.size else 0)
    for (thread in threads) {
        val isEligible =
            !thread.archived &&
                thread.hidden != true &&
                thread.muted != true &&
                (thread.projectId == null || thread.projectId !in archivedProjectIds)
        if (!isEligible) continue
        val isActive = indicators[thread.id] == IndicatorsThreadsValue.ACTIVE
        val state =
            when {
                !isActive && thread.id in unreadChatIds -> {
                    unreadCount++
                    PriorityChatState.Unread
                }
                isActive -> {
                    workingCount++
                    PriorityChatState.Working
                }
                else -> PriorityChatState.Idle
            }
        if (limit > 0) {
            val sortAtMillis =
                try {
                    parseApiTimestampMillis(thread.sortAt)
                } catch (_: ApiFailure.IncompatibleResponse) {
                    null
                }
            eligible.add(PriorityChat(thread = thread, state = state, sortAtMillis = sortAtMillis))
        }
    }
    if (limit <= 0 || eligible.isEmpty()) {
        return PriorityChatProjection(
            unreadCount = unreadCount,
            workingCount = workingCount,
            chats = emptyList(),
        )
    }
    eligible.sortWith(
        compareByDescending<PriorityChat> { it.sortAtMillis ?: Long.MIN_VALUE }
            .thenBy { it.thread.id },
    )
    val unread = ArrayList<PriorityChat>(limit)
    val working = ArrayList<PriorityChat>(limit)
    val pinned = ArrayList<PriorityChat>(limit)
    val recent = ArrayList<PriorityChat>(limit)
    for (entry in eligible) {
        when {
            entry.state == PriorityChatState.Unread -> unread.add(entry)
            entry.state == PriorityChatState.Working -> working.add(entry)
            entry.thread.pinnedAt != null -> pinned.add(entry)
            else -> recent.add(entry)
        }
    }
    val selected =
        buildList(limit) {
            for (bucket in listOf(unread, working, pinned, recent)) {
                for (entry in bucket) {
                    if (size >= limit) return@buildList
                    add(entry)
                }
            }
        }
    return PriorityChatProjection(
        unreadCount = unreadCount,
        workingCount = workingCount,
        chats = selected,
    )
}

internal fun selectPriorityChats(
    threads: List<ConfirmedChat>,
    projects: List<ConfirmedProject>,
    indicators: Map<String, IndicatorsThreadsValue>,
    unreadChatIds: Set<String>,
    limit: Int,
): List<ConfirmedChat> =
    projectPriorityChats(
            threads = threads,
            projects = projects,
            indicators = indicators,
            unreadChatIds = unreadChatIds,
            limit = limit,
        )
        .chats
        .map { it.thread }

class OkouDynamicShortcutPublisher(
    private val store: DynamicShortcutStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val untitledLabel: () -> String,
) {
    private val access = Mutex()
    private var lastPublished: List<DynamicChatShortcut>? = null

    suspend fun publish(identity: WorkspaceIdentity, state: ChatListUiState) {
        if (state.confirmedAt == null) return
        val projection =
            withContext(ioDispatcher) {
                projectPriorityChats(
                    threads = state.threads,
                    projects = state.projects,
                    indicators = state.indicators?.threads.orEmpty(),
                    unreadChatIds = state.projectUnreadChatIds(),
                    limit = MAX_DYNAMIC_SHORTCUTS,
                )
            }
        publish(identity, projection)
    }

    internal suspend fun publish(
        identity: WorkspaceIdentity,
        projection: PriorityChatProjection,
    ) {
        withContext(ioDispatcher) {
            val entries =
                projection.chats.take(MAX_DYNAMIC_SHORTCUTS).map { entry ->
                    DynamicChatShortcut(
                        userId = identity.userId,
                        workspaceId = identity.workspaceId,
                        threadId = entry.thread.id,
                        title =
                            entry.thread.title?.trim()?.takeIf { it.isNotEmpty() }
                                ?: untitledLabel(),
                    )
                }
            access.withLock {
                currentCoroutineContext().ensureActive()
                if (lastPublished == entries) return@withLock
                if (entries.isEmpty()) {
                    store.clear()
                } else {
                    store.setDynamicShortcuts(entries)
                }
                lastPublished = entries
            }
        }
    }

    suspend fun clear() {
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                if (lastPublished == emptyList<DynamicChatShortcut>()) return@withLock
                store.clear()
                lastPublished = emptyList()
            }
        }
    }

    suspend fun clearIfMismatch(identity: WorkspaceIdentity) {
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                val published = lastPublished
                if (published != null) {
                    if (
                        published.isEmpty() ||
                            published.all {
                                it.userId == identity.userId &&
                                    it.workspaceId == identity.workspaceId
                            }
                    ) {
                        return@withLock
                    }
                    store.clear()
                    lastPublished = emptyList()
                    return@withLock
                }
                if (store.clearIfMismatch(identity.userId, identity.workspaceId)) {
                    lastPublished = emptyList()
                }
            }
        }
    }
}

class AndroidDynamicShortcutStore(private val context: Context) : DynamicShortcutStore {
    override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>) {
        val shortcuts = entries.mapIndexed { index, entry ->
            ShortcutInfoCompat.Builder(context, "chat_${entry.threadId}")
                .setShortLabel(entry.title)
                .setLongLabel(entry.title)
                .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_chat))
                .setIntent(
                    buildAppEntryIntent(
                        context,
                        AppEntryAction.OpenChat(
                            userId = entry.userId,
                            workspaceId = entry.workspaceId,
                            threadId = entry.threadId,
                        ),
                    ),
                )
                .setRank(index)
                .build()
        }
        try {
            ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
        } catch (_: RuntimeException) {
            // Best-effort launcher IPC must never disrupt foreground workspace work.
        }
    }

    override fun clear() {
        try {
            ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        } catch (_: RuntimeException) {
            // Best-effort launcher IPC must never disrupt sign-out or workspace teardown.
        }
    }

    override fun clearIfMismatch(userId: String, workspaceId: String): Boolean {
        val existing =
            try {
                ShortcutManagerCompat.getDynamicShortcuts(context)
            } catch (_: RuntimeException) {
                return false
            }
        if (existing.isEmpty()) return false
        val mismatched = existing.any { shortcut ->
            val action =
                extractAppEntryRequest(shortcut.intents.lastOrNull())?.action
                    as? AppEntryAction.OpenChat
            action == null || action.userId != userId || action.workspaceId != workspaceId
        }
        if (!mismatched) return false
        clear()
        return true
    }
}
