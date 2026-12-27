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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val MAX_DYNAMIC_SHORTCUTS = 2

data class DynamicChatShortcut(
    val userId: String,
    val workspaceId: String,
    val threadId: String,
    val title: String,
)

interface DynamicShortcutStore {
    fun setDynamicShortcuts(entries: List<DynamicChatShortcut>): Boolean

    fun clear(): Boolean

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

private fun priorityTier(thread: ConfirmedChat, state: PriorityChatState): Int =
    when (state) {
        PriorityChatState.Unread -> 0
        PriorityChatState.Working -> 1
        PriorityChatState.Idle -> if (thread.pinnedAt != null) 2 else 3
    }

private val PriorityChat.tier: Int
    get() = priorityTier(thread, state)

private const val INVALID_SORT_TIME = Long.MIN_VALUE

private fun PriorityChat.ranksAfter(candidateTier: Int, time: Long, id: String): Boolean {
    if (tier != candidateTier) return tier > candidateTier
    val currentTime = sortAtMillis ?: INVALID_SORT_TIME
    if (currentTime != time) return currentTime < time
    return thread.id > id
}

internal data class PriorityChatProjection(
    val unreadThreadIds: Set<String>,
    val workingThreadIds: Set<String>,
    val chats: List<PriorityChat>,
) {
    val unreadCount: Int
        get() = unreadThreadIds.size

    val workingCount: Int
        get() = workingThreadIds.size
}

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
        return PriorityChatProjection(
            unreadThreadIds = emptySet(),
            workingThreadIds = emptySet(),
            chats = emptyList(),
        )
    }
    val archivedProjectIds =
        projects.asSequence().filter { it.archived == true }.mapTo(hashSetOf()) { it.id }
    val unreadThreadIds = linkedSetOf<String>()
    val workingThreadIds = linkedSetOf<String>()
    val selected = ArrayList<PriorityChat>(limit.coerceIn(0, threads.size))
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
                    unreadThreadIds.add(thread.id)
                    PriorityChatState.Unread
                }
                isActive -> {
                    workingThreadIds.add(thread.id)
                    PriorityChatState.Working
                }
                else -> PriorityChatState.Idle
            }
        // Only ranking is capped. The widget needs status IDs even for offscreen chats.
        if (limit <= 0) continue
        val tier = priorityTier(thread, state)
        val full = selected.size == limit
        if (full && tier > selected.last().tier) continue
        val time =
            try {
                parseApiTimestampMillis(thread.sortAt)
            } catch (_: ApiFailure.IncompatibleResponse) {
                INVALID_SORT_TIME
            }
        // The display limit is 2 or 12. Start at the cutoff so most rows need one comparison.
        var index = selected.size
        while (index > 0 && selected[index - 1].ranksAfter(tier, time, thread.id)) {
            index--
        }
        if (index == limit) continue
        if (full) selected.removeAt(selected.lastIndex)
        selected.add(
            index,
            PriorityChat(thread, state, time.takeUnless { it == INVALID_SORT_TIME }),
        )
    }
    return PriorityChatProjection(
        unreadThreadIds = unreadThreadIds,
        workingThreadIds = workingThreadIds,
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
                val applied =
                    if (entries.isEmpty()) {
                        store.clear()
                    } else {
                        store.setDynamicShortcuts(entries)
                    }
                if (applied) {
                    lastPublished = entries
                }
            }
        }
    }

    suspend fun clear() {
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                if (lastPublished == emptyList<DynamicChatShortcut>()) return@withLock
                if (store.clear()) {
                    lastPublished = emptyList()
                }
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
                    if (store.clear()) {
                        lastPublished = emptyList()
                    }
                    return@withLock
                }
                if (store.clearIfMismatch(identity.userId, identity.workspaceId)) {
                    lastPublished = emptyList()
                }
            }
        }
    }
}

class AndroidDynamicShortcutStore(
    private val context: Context,
    private val applyShortcuts: (List<ShortcutInfoCompat>) -> Boolean = {
        ShortcutManagerCompat.setDynamicShortcuts(context, it)
    },
    private val removeAllShortcuts: () -> Unit = {
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
    },
    private val readShortcuts: () -> List<ShortcutInfoCompat> = {
        ShortcutManagerCompat.getDynamicShortcuts(context)
    },
) : DynamicShortcutStore {
    override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>): Boolean {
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
        return try {
            applyShortcuts(shortcuts)
        } catch (_: RuntimeException) {
            // Best-effort launcher IPC must never disrupt foreground workspace work.
            false
        }
    }

    override fun clear(): Boolean =
        try {
            removeAllShortcuts()
            true
        } catch (_: RuntimeException) {
            // Best-effort launcher IPC must never disrupt sign-out or workspace teardown.
            false
        }

    override fun clearIfMismatch(userId: String, workspaceId: String): Boolean {
        val existing =
            try {
                readShortcuts()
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
        return clear()
    }
}
