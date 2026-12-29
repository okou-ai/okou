package ai.okou.android.entry

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.*
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class OkouDynamicShortcutPublisherTest {
    private val identity = homeSurfaceIdentity

    private fun confirmedThread(id: String, title: String) =
        ChatListUiState(listOf(homeSurfaceChat(id, "12:00:00", title)), confirmedAt = 1_000L)

    @Test
    fun shortcutsRankEligibleChatsByPriorityThenRecencyAndActiveOverridesUnread() {
        val threads =
            listOf(
                homeSurfaceChat("recent-old", "08:00:00"),
                homeSurfaceChat("recent-new", "12:00:00", projectId = "active"),
                homeSurfaceChat("pinned-old", "07:00:00", pinnedAt = "2026-12-16T00:00:00Z"),
                homeSurfaceChat("pinned-new", "11:00:00", pinnedAt = "2026-12-15T00:00:00Z"),
                homeSurfaceChat("working-old", "06:00:00"),
                homeSurfaceChat("working-new", "10:00:00"),
                homeSurfaceChat("unread-old", "05:00:00"),
                homeSurfaceChat("unread-new", "09:00:00"),
                homeSurfaceChat("unread-middle", "08:30:00"),
                homeSurfaceChat("archived", "12:00:00", archived = true),
                homeSurfaceChat("hidden", "12:01:00", hidden = true),
                homeSurfaceChat("muted", "12:02:00", muted = true),
                homeSurfaceChat("in-archive", "12:03:00", projectId = "archive"),
                homeSurfaceChat("unresolved", "12:04:00", projectId = "missing"),
                testConfirmedChat(
                    "bad-time",
                    "bad-time",
                    sortAt = "not-a-timestamp",
                    hidden = false,
                ),
            )
        val projects =
            listOf(homeSurfaceProject("active"), homeSurfaceProject("archive", archived = true))
        // The newest active chat is also marked unread. A plain unread chat has no indicator.
        val indicators =
            mapOf(
                "working-old" to IndicatorsThreadsValue.ACTIVE,
                "working-new" to IndicatorsThreadsValue.ACTIVE,
                "unread-old" to IndicatorsThreadsValue.UNREAD,
                "unread-new" to IndicatorsThreadsValue.UNREAD,
                "muted" to IndicatorsThreadsValue.UNREAD,
            )
        val unread =
            setOf(
                "unread-new",
                "unread-middle",
                "unread-old",
                "working-new",
                "archived",
                "hidden",
                "muted",
                "in-archive",
                "unresolved",
            )
        val expected =
            listOf(
                "unread-new",
                "unread-middle",
                "unread-old",
                "working-new",
                "working-old",
                "pinned-new",
                "pinned-old",
                "recent-new",
                "recent-old",
                "bad-time",
            )
        val selected = selectPriorityChats(threads, projects, indicators, unread, limit = 12)
        assertEquals(expected, selected.map { it.id })
        val full = projectPriorityChats(threads, projects, indicators, unread, limit = 12)
        assertEquals(expected, full.chats.map { it.thread.id })
        assertNull(full.chats.last().sortAtMillis)

        val capped = projectPriorityChats(threads, projects, indicators, unread, limit = 2)
        assertEquals(3, capped.unreadCount)
        assertEquals(2, capped.workingCount)
        assertEquals(setOf("unread-old", "unread-middle", "unread-new"), capped.unreadThreadIds)
        assertEquals(setOf("working-old", "working-new"), capped.workingThreadIds)
        assertEquals(expected.take(2), capped.chats.map { it.thread.id })
        assertEquals(List(2) { PriorityChatState.Unread }, capped.chats.map { it.state })

        val countsOnly = projectPriorityChats(threads, projects, indicators, unread, limit = 0)
        assertEquals(capped.copy(chats = emptyList()), countsOnly)
    }

    @Test
    fun publisherIgnoresUnconfirmedStateCapsAtTwoUsesUntitledFallbackAndDeduplicates() = runTest {
        val store = RecordingDynamicShortcutStore()
        val publisher = publisher(store)
        val threads =
            listOf(
                homeSurfaceChat("t1", "12:00:00", title = "  "),
                homeSurfaceChat("t2", "11:00:00", title = "Second"),
                homeSurfaceChat("t3", "10:00:00", title = "Third"),
            )

        publisher.publish(identity, ChatListUiState(threads = threads))
        assertEachCount(0, store.publishCalls.size, store.clearCount)

        val confirmed =
            ChatListUiState(
                threads = threads,
                confirmedAt = 1_000L,
                indicators = Indicators(emptyMap(), emptyMap()),
            )
        publisher.publish(identity, confirmed)
        publisher.publish(identity, confirmed)
        val expected =
            listOf(
                DynamicChatShortcut("user-a", "org-a", "t1", "New chat"),
                DynamicChatShortcut("user-a", "org-a", "t2", "Second"),
            )
        assertEquals(expected, store.publishCalls.single())
    }

    @Test
    fun publisherRetriesFailedClearAcrossEmptyPublishClearAndWorkspaceMismatch() = runTest {
        val store = RecordingDynamicShortcutStore()
        val publisher = publisher(store)
        val chatA = confirmedThread("t1", "Alpha")
        val expectedA = listOf(DynamicChatShortcut("user-a", "org-a", "t1", "Alpha"))

        publisher.publish(identity, chatA)
        assertEquals(expectedA, store.persisted)

        store.acceptClear = false
        publisher.publish(identity, ChatListUiState(confirmedAt = 2_000L))
        publisher.clear()
        publisher.clearIfMismatch(identity.copy(workspaceId = "org-b"))
        assertEquals(3, store.clearCount)
        assertEquals(expectedA, store.persisted)

        store.acceptClear = true
        publisher.clearIfMismatch(identity.copy(workspaceId = "org-b"))
        assertEquals(4, store.clearCount)
        assertEquals(emptyList<DynamicChatShortcut>(), store.persisted)

        publisher.clear()
        assertEquals(4, store.clearCount)
    }

    @Test
    fun publisherClearRemovesShortcutsOnceAndAllowsRepublishingSameEntries() = runTest {
        val store = RecordingDynamicShortcutStore()
        val publisher = publisher(store)
        val confirmed = confirmedThread("t1", "Alpha")

        publisher.publish(identity, confirmed)
        publisher.clear()
        publisher.clear()
        assertEquals(1, store.clearCount)

        publisher.publish(identity, confirmed)
        assertEquals(2, store.publishCalls.size)
    }

    @Test
    fun publisherClearsShortcutsWhenConfirmedWorkspaceBecomesEmpty() = runTest {
        val store = RecordingDynamicShortcutStore()
        val publisher = publisher(store)
        val nonEmpty = confirmedThread("t1", "Alpha")
        val empty = ChatListUiState(confirmedAt = 2_000L)

        publisher.publish(identity, nonEmpty)
        publisher.publish(identity, empty)
        assertEachCount(1, store.publishCalls.size, store.clearCount)
    }

    private fun publisher(
        store: DynamicShortcutStore,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) = OkouDynamicShortcutPublisher(store = store, ioDispatcher = ioDispatcher) { "New chat" }

    private class RecordingDynamicShortcutStore(
        persisted: List<DynamicChatShortcut> = emptyList(),
        @Volatile var acceptSet: Boolean = true,
        @Volatile var acceptClear: Boolean = true,
        private val beforeSet: () -> Unit = {},
        private val beforeClear: () -> Unit = {},
        private val afterClear: () -> Unit = {},
    ) : DynamicShortcutStore {
        val publishCalls = CopyOnWriteArrayList<List<DynamicChatShortcut>>()
        @Volatile var persisted: List<DynamicChatShortcut> = persisted
        @Volatile var clearCount: Int = 0

        override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>): Boolean {
            beforeSet()
            publishCalls += entries
            if (!acceptSet) return false
            persisted = entries
            return true
        }

        override fun clear(): Boolean {
            beforeClear()
            clearCount++
            val succeeded = acceptClear
            if (succeeded) {
                persisted = emptyList()
            }
            afterClear()
            return succeeded
        }

        override fun clearIfMismatch(userId: String, workspaceId: String): Boolean {
            if (persisted.isEmpty()) return false
            val mismatched = persisted.any { it.userId != userId || it.workspaceId != workspaceId }
            if (!mismatched) return false
            return clear()
        }
    }
}
