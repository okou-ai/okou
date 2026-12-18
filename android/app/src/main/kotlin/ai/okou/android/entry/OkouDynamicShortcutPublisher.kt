package ai.okou.android.entry

import ai.okou.android.R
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

/**
 * Selects eligible chats for home-screen surfaces using the shared cross-surface contract: active
 * confirmed workspace flattened across non-archived Projects, excluding archived, hidden, muted,
 * and archived-Project chats, ordered unread -> working -> pinned -> recent (`sortAt` descending
 * within each group).
 */
internal fun selectPriorityChats(
    threads: List<ConfirmedChat>,
    projects: List<ConfirmedProject>,
    indicators: Map<String, IndicatorsThreadsValue>,
    unreadChatIds: Set<String>,
    limit: Int,
): List<ConfirmedChat> {
    if (limit <= 0 || threads.isEmpty()) return emptyList()
    val archivedProjectIds =
        projects.asSequence().filter { it.archived == true }.mapTo(hashSetOf()) { it.id }
    val eligible =
        threads
            .filter { thread ->
                !thread.archived &&
                    thread.hidden != true &&
                    thread.muted != true &&
                    (thread.projectId == null || thread.projectId !in archivedProjectIds)
            }
            .sortedWith(
                compareByDescending<ConfirmedChat> { thread ->
                        try {
                            parseApiTimestampMillis(thread.sortAt)
                        } catch (_: IllegalArgumentException) {
                            Long.MIN_VALUE
                        }
                    }
                    .thenBy { it.id },
            )
    if (eligible.isEmpty()) return emptyList()
    val unread = ArrayList<ConfirmedChat>(limit)
    val working = ArrayList<ConfirmedChat>(limit)
    val pinned = ArrayList<ConfirmedChat>(limit)
    val recent = ArrayList<ConfirmedChat>(limit)
    for (thread in eligible) {
        val isActive = indicators[thread.id] == IndicatorsThreadsValue.ACTIVE
        when {
            !isActive && thread.id in unreadChatIds -> unread.add(thread)
            isActive -> working.add(thread)
            thread.pinnedAt != null -> pinned.add(thread)
            else -> recent.add(thread)
        }
    }
    return buildList(limit) {
        for (bucket in listOf(unread, working, pinned, recent)) {
            for (thread in bucket) {
                if (size >= limit) return@buildList
                add(thread)
            }
        }
    }
}

class OkouDynamicShortcutPublisher(
    private val store: DynamicShortcutStore,
    private val untitledLabel: () -> String,
) {
    private val lock = Any()
    private var lastPublished: List<DynamicChatShortcut>? = null

    fun publish(identity: WorkspaceIdentity, state: ChatListUiState) {
        if (state.confirmedAt == null) return
        val selected =
            selectPriorityChats(
                threads = state.threads,
                projects = state.projects,
                indicators = state.indicators?.threads.orEmpty(),
                unreadChatIds = state.projectUnreadChatIds(),
                limit = MAX_DYNAMIC_SHORTCUTS,
            )
        val entries = selected.map { thread ->
            DynamicChatShortcut(
                userId = identity.userId,
                workspaceId = identity.workspaceId,
                threadId = thread.id,
                title = thread.title?.trim()?.takeIf { it.isNotEmpty() } ?: untitledLabel(),
            )
        }
        synchronized(lock) {
            if (lastPublished == entries) return
            lastPublished = entries
            if (entries.isEmpty()) {
                store.clear()
            } else {
                store.setDynamicShortcuts(entries)
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            if (lastPublished == emptyList<DynamicChatShortcut>()) return
            lastPublished = emptyList()
            store.clear()
        }
    }

    fun clearIfMismatch(identity: WorkspaceIdentity) {
        synchronized(lock) {
            val published = lastPublished
            if (published != null) {
                if (
                    published.isEmpty() ||
                        published.all {
                            it.userId == identity.userId && it.workspaceId == identity.workspaceId
                        }
                ) {
                    return
                }
                lastPublished = emptyList()
                store.clear()
                return
            }
            if (store.clearIfMismatch(identity.userId, identity.workspaceId)) {
                lastPublished = emptyList()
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
