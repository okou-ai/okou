package ai.okou.android.entry

import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.assertEachCount
import ai.okou.android.testConfirmedChat
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class OkouDynamicShortcutPublisherTest {
    private val identity = homeSurfaceIdentity

    private fun confirmedThread(id: String, title: String) =
        homeSurfaceProjection(listOf(homeSurfaceChat(id, "12:00:00", title)))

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
    fun equallyRecentChatsUseAscendingIdsAtTheCutoff() {
        val threads = listOf("c", "b", "a").map { homeSurfaceChat(it, "12:00:00") }
        val projection =
            projectPriorityChats(threads, emptyList(), emptyMap(), emptySet(), limit = 2)

        assertEquals(listOf("a", "b"), projection.chats.map { it.thread.id })
    }

    @Test
    fun publisherCapsAtTwoUsesUntitledFallbackAndDeduplicates() = runTest {
        val store = RecordingDynamicShortcutStore()
        val publisher = publisher(store)
        val threads =
            listOf(
                homeSurfaceChat("t1", "12:00:00", title = "  "),
                homeSurfaceChat("t2", "11:00:00", title = "Second"),
                homeSurfaceChat("t3", "10:00:00", title = "Third"),
            )

        val confirmed = homeSurfaceProjection(threads)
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
    fun publisherRetriesRejectedShortcutsOnTheNextEquivalentConfirmation() = runTest {
        val store = RecordingDynamicShortcutStore()
        val publisher = publisher(store)
        val confirmed = confirmedThread("t1", "Alpha")

        store.acceptSet = false
        publisher.publish(identity, confirmed)
        assertTrue(store.persisted.isEmpty())

        store.acceptSet = true
        publisher.publish(identity, confirmed)
        assertEquals("Alpha", store.persisted.single().title)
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
        publisher.publish(identity, homeSurfaceProjection(emptyList()))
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
        val empty = homeSurfaceProjection(emptyList())

        publisher.publish(identity, nonEmpty)
        publisher.publish(identity, empty)
        assertEachCount(1, store.publishCalls.size, store.clearCount)
    }

    private fun TestScope.publisher(store: DynamicShortcutStore) =
        OkouDynamicShortcutPublisher(store, StandardTestDispatcher(testScheduler)) { "New chat" }

    private class RecordingDynamicShortcutStore : DynamicShortcutStore {
        val publishCalls = mutableListOf<List<DynamicChatShortcut>>()
        var persisted = emptyList<DynamicChatShortcut>()
        var acceptSet = true
        var acceptClear = true
        var clearCount = 0

        override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>): Boolean {
            publishCalls += entries
            if (!acceptSet) return false
            persisted = entries
            return true
        }

        override fun clear(): Boolean {
            clearCount++
            if (!acceptClear) return false
            persisted = emptyList()
            return true
        }

        override fun clearIfMismatch(userId: String, workspaceId: String): Boolean {
            val mismatched = persisted.any { it.userId != userId || it.workspaceId != workspaceId }
            return mismatched && clear()
        }
    }
}
