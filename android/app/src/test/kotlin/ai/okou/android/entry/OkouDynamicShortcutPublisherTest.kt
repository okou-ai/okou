package ai.okou.android.entry

import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ProjectListUiState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OkouDynamicShortcutPublisherTest {
    private val identity =
        WorkspaceIdentity(
            apiOrigin = "https://api.okou.test",
            userId = "user-a",
            sessionId = "session-a",
            workspaceId = "org-a",
        )

    private fun chat(
        id: String,
        title: String? = id,
        sortAt: String,
        pinnedAt: String? = null,
        projectId: String? = null,
        archived: Boolean = false,
        muted: Boolean = false,
        hidden: Boolean? = false,
    ): ConfirmedChat =
        ConfirmedChat(
            id = id,
            projectId = projectId,
            title = title,
            createdAt = sortAt,
            updatedAt = sortAt,
            sortAt = sortAt,
            pinnedAt = pinnedAt,
            archived = archived,
            muted = muted,
            hidden = hidden,
            renamedAt = null,
            pinOrder = null,
        )

    private fun project(id: String, archived: Boolean = false): ConfirmedProject =
        ConfirmedProject(
            id = id,
            name = "Project $id",
            createdAt = "2026-12-01T00:00:00Z",
            updatedAt = "2026-12-01T00:00:00Z",
            archived = archived,
        )

    @Test
    fun selectPriorityChatsOrdersUnreadWorkingPinnedRecentNewestFirstWithinGroups() {
        val threads =
            listOf(
                chat("recent-old", sortAt = "2026-12-17T08:00:00Z"),
                chat("recent-new", sortAt = "2026-12-17T12:00:00Z"),
                chat(
                    "pinned-old",
                    sortAt = "2026-12-17T07:00:00Z",
                    pinnedAt = "2026-12-16T00:00:00Z",
                ),
                chat(
                    "pinned-new",
                    sortAt = "2026-12-17T11:00:00Z",
                    pinnedAt = "2026-12-15T00:00:00Z",
                ),
                chat("working-old", sortAt = "2026-12-17T06:00:00Z"),
                chat("working-new", sortAt = "2026-12-17T10:00:00Z"),
                chat("unread-old", sortAt = "2026-12-17T05:00:00Z"),
                chat("unread-new", sortAt = "2026-12-17T09:00:00Z"),
            )
        val indicators =
            mapOf(
                "working-old" to IndicatorsThreadsValue.ACTIVE,
                "working-new" to IndicatorsThreadsValue.ACTIVE,
                "unread-old" to IndicatorsThreadsValue.UNREAD,
                "unread-new" to IndicatorsThreadsValue.UNREAD,
            )
        val selected =
            selectPriorityChats(
                threads = threads,
                projects = emptyList(),
                indicators = indicators,
                unreadChatIds = setOf("unread-old", "unread-new"),
                limit = 12,
            )
        assertEquals(
            listOf(
                "unread-new",
                "unread-old",
                "working-new",
                "working-old",
                "pinned-new",
                "pinned-old",
                "recent-new",
                "recent-old",
            ),
            selected.map { it.id },
        )
    }

    @Test
    fun selectPriorityChatsExcludesArchivedHiddenMutedAndArchivedProjectChats() {
        val projects =
            listOf(
                project("proj-active", archived = false),
                project("proj-archived", archived = true),
            )
        val threads =
            listOf(
                chat("archived", sortAt = "2026-12-17T12:00:00Z", archived = true),
                chat("hidden", sortAt = "2026-12-17T12:01:00Z", hidden = true),
                chat("muted", sortAt = "2026-12-17T12:02:00Z", muted = true),
                chat(
                    "in-archived-project",
                    sortAt = "2026-12-17T12:03:00Z",
                    projectId = "proj-archived",
                ),
                chat(
                    "in-active-project",
                    sortAt = "2026-12-17T11:00:00Z",
                    projectId = "proj-active",
                ),
                chat("top-level", sortAt = "2026-12-17T10:00:00Z"),
            )
        val selected =
            selectPriorityChats(
                threads = threads,
                projects = projects,
                indicators = emptyMap(),
                unreadChatIds = setOf("archived", "hidden", "muted", "in-archived-project"),
                limit = 12,
            )
        assertEquals(listOf("in-active-project", "top-level"), selected.map { it.id })
    }

    @Test
    fun selectPriorityChatsClassifiesActiveThreadsAsWorkingEvenWhenInUnreadSet() {
        val threads =
            listOf(
                chat("running-and-unread", sortAt = "2026-12-17T12:00:00Z"),
                chat("plain-unread", sortAt = "2026-12-17T08:00:00Z"),
            )
        val selected =
            selectPriorityChats(
                threads = threads,
                projects = emptyList(),
                indicators = mapOf("running-and-unread" to IndicatorsThreadsValue.ACTIVE),
                unreadChatIds = setOf("running-and-unread", "plain-unread"),
                limit = 12,
            )
        assertEquals(listOf("plain-unread", "running-and-unread"), selected.map { it.id })
    }

    @Test
    fun projectPriorityChatsComputesFullCountsOrderingAndSortTimestampsInSinglePass() {
        val threads =
            listOf(
                chat("unread-1", sortAt = "2026-12-17T08:00:00Z"),
                chat("unread-2", sortAt = "2026-12-17T09:00:00Z"),
                chat("unread-3", sortAt = "2026-12-17T10:00:00Z"),
                chat("working-1", sortAt = "2026-12-17T11:00:00Z"),
                chat("bad-timestamp", sortAt = "not-a-timestamp"),
                chat("muted-unread", sortAt = "2026-12-17T12:00:00Z", muted = true),
            )
        val indicators =
            mapOf(
                "unread-1" to IndicatorsThreadsValue.UNREAD,
                "unread-2" to IndicatorsThreadsValue.UNREAD,
                "unread-3" to IndicatorsThreadsValue.UNREAD,
                "working-1" to IndicatorsThreadsValue.ACTIVE,
                "muted-unread" to IndicatorsThreadsValue.UNREAD,
            )
        val projection =
            projectPriorityChats(
                threads = threads,
                projects = emptyList(),
                indicators = indicators,
                unreadChatIds = setOf("unread-1", "unread-2", "unread-3", "muted-unread"),
                limit = 2,
            )
        assertEquals(3, projection.unreadCount)
        assertEquals(1, projection.workingCount)
        assertEquals(listOf("unread-3", "unread-2"), projection.chats.map { it.thread.id })
        assertEquals(
            listOf(PriorityChatState.Unread, PriorityChatState.Unread),
            projection.chats.map { it.state },
        )

        val full =
            projectPriorityChats(
                threads = threads,
                projects = emptyList(),
                indicators = indicators,
                unreadChatIds = setOf("unread-1", "unread-2", "unread-3", "muted-unread"),
                limit = 10,
            )
        assertNull(full.chats.first { it.thread.id == "bad-timestamp" }.sortAtMillis)
    }

    @Test
    fun publisherIgnoresUnconfirmedStateCapsAtTwoUsesUntitledFallbackAndDeduplicates() = runTest {
        val store = RecordingDynamicShortcutStore()
        val publisher = OkouDynamicShortcutPublisher(store) { "New chat" }
        val threads =
            listOf(
                chat("t1", title = "  ", sortAt = "2026-12-17T12:00:00Z"),
                chat("t2", title = "Second", sortAt = "2026-12-17T11:00:00Z"),
                chat("t3", title = "Third", sortAt = "2026-12-17T10:00:00Z"),
            )

        publisher.publish(identity, ChatListUiState(threads = threads, confirmedAt = null))
        assertEquals(0, store.publishCalls.size)
        assertEquals(0, store.clearCount)

        val confirmed =
            ChatListUiState(
                threads = threads,
                confirmedAt = 1_000L,
                projectList = ProjectListUiState(),
                indicators = Indicators(emptyMap(), emptyMap()),
            )
        publisher.publish(identity, confirmed)
        publisher.publish(identity, confirmed)
        assertEquals(1, store.publishCalls.size)
        assertEquals(
            listOf(
                DynamicChatShortcut("user-a", "org-a", "t1", "New chat"),
                DynamicChatShortcut("user-a", "org-a", "t2", "Second"),
            ),
            store.publishCalls.single(),
        )
    }

    @Test
    fun publisherClearRemovesShortcutsOnceAndAllowsRepublishingSameEntries() = runTest {
        val store = RecordingDynamicShortcutStore()
        val publisher = OkouDynamicShortcutPublisher(store) { "New chat" }
        val confirmed =
            ChatListUiState(
                threads = listOf(chat("t1", title = "Alpha", sortAt = "2026-12-17T12:00:00Z")),
                confirmedAt = 1_000L,
            )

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
        val publisher = OkouDynamicShortcutPublisher(store) { "New chat" }
        val nonEmpty =
            ChatListUiState(
                threads = listOf(chat("t1", title = "Alpha", sortAt = "2026-12-17T12:00:00Z")),
                confirmedAt = 1_000L,
            )
        val empty = ChatListUiState(threads = emptyList(), confirmedAt = 2_000L)

        publisher.publish(identity, nonEmpty)
        publisher.publish(identity, empty)
        assertEquals(1, store.publishCalls.size)
        assertEquals(1, store.clearCount)
    }

    @Test
    fun publisherClearIfMismatchPreservesMatchingScopeAndClearsStaleWorkspaceOrUser() = runTest {
        val store = RecordingDynamicShortcutStore()
        store.persisted = listOf(DynamicChatShortcut("user-a", "org-a", "t1", "Alpha"))
        val publisher = OkouDynamicShortcutPublisher(store) { "New chat" }

        // Cold start matching persisted scope keeps launcher shortcuts intact.
        publisher.clearIfMismatch(identity)
        assertEquals(0, store.clearCount)
        assertEquals(1, store.persisted.size)

        // Cold start into another workspace clears stale persisted shortcuts immediately.
        publisher.clearIfMismatch(identity.copy(workspaceId = "org-b"))
        assertEquals(1, store.clearCount)
        assertEquals(emptyList<DynamicChatShortcut>(), store.persisted)

        // Warm publisher clears when identity changes to another user.
        val confirmed =
            ChatListUiState(
                threads = listOf(chat("t2", title = "Beta", sortAt = "2026-12-17T12:00:00Z")),
                confirmedAt = 1_000L,
            )
        publisher.publish(identity, confirmed)
        publisher.clearIfMismatch(identity)
        assertEquals(1, store.clearCount)
        publisher.clearIfMismatch(identity.copy(userId = "user-b"))
        assertEquals(2, store.clearCount)
        assertEquals(emptyList<DynamicChatShortcut>(), store.persisted)
    }

    @Test
    fun publisherClearCompletesUnderNonCancellableEvenWhenCallerCancelsWaitingForLock() =
        runBlocking {
            val publishEntered = CountDownLatch(1)
            val allowPublishFinish = CountDownLatch(1)
            val cleared = CountDownLatch(1)
            val store =
                object : DynamicShortcutStore {
                    @Volatile var persisted: List<DynamicChatShortcut> = emptyList()
                    @Volatile var clearCount: Int = 0

                    override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>) {
                        publishEntered.countDown()
                        assertTrue(allowPublishFinish.await(5, TimeUnit.SECONDS))
                        persisted = entries
                    }

                    override fun clear() {
                        persisted = emptyList()
                        clearCount++
                        cleared.countDown()
                    }

                    override fun clearIfMismatch(userId: String, workspaceId: String): Boolean =
                        false
                }
            val publisher =
                OkouDynamicShortcutPublisher(store = store, ioDispatcher = Dispatchers.IO) {
                    "New chat"
                }
            val confirmed =
                ChatListUiState(
                    threads = listOf(chat("t1", title = "Alpha", sortAt = "2026-12-17T12:00:00Z")),
                    confirmedAt = 1_000L,
                )

            try {
                val publishJob = launch(Dispatchers.IO) { publisher.publish(identity, confirmed) }
                assertTrue(publishEntered.await(5, TimeUnit.SECONDS))

                val clearJob = launch(start = CoroutineStart.UNDISPATCHED) { publisher.clear() }
                clearJob.cancel()

                allowPublishFinish.countDown()
                publishJob.join()
                clearJob.join()
                assertTrue(cleared.await(5, TimeUnit.SECONDS))
                assertEquals(1, store.clearCount)
                assertEquals(emptyList<DynamicChatShortcut>(), store.persisted)
            } finally {
                allowPublishFinish.countDown()
            }
        }

    @Test
    fun homeScreenSyncClearAndAwaitWaitsForInFlightClear() = runBlocking {
        val clearEntered = CountDownLatch(1)
        val allowClearFinish = CountDownLatch(1)
        val initial = listOf(DynamicChatShortcut("user-a", "org-a", "t1", "Alpha"))
        val store =
            object : DynamicShortcutStore {
                @Volatile var persisted: List<DynamicChatShortcut> = initial
                @Volatile var clearCount: Int = 0

                override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>) {
                    persisted = entries
                }

                override fun clear() {
                    clearEntered.countDown()
                    assertTrue(allowClearFinish.await(5, TimeUnit.SECONDS))
                    persisted = emptyList()
                    clearCount++
                }

                override fun clearIfMismatch(userId: String, workspaceId: String): Boolean {
                    if (persisted.isEmpty()) return false
                    if (persisted.all { it.userId == userId && it.workspaceId == workspaceId }) {
                        return false
                    }
                    clear()
                    return true
                }
            }
        val publisher =
            OkouDynamicShortcutPublisher(store = store, ioDispatcher = Dispatchers.IO) {
                "New chat"
            }
        val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sync =
            HomeScreenSync(
                scope = syncScope,
                dynamicShortcuts = { publisher },
                widgetSnapshot = { null },
            )
        val owner1 = Any()
        val clearDone = CompletableDeferred<Unit>()
        try {
            sync.update(owner1, HomeScreenSource.Clear)
            assertTrue(clearEntered.await(5, TimeUnit.SECONDS))

            val awaitJob =
                launch(Dispatchers.IO) {
                    sync.clearAndAwait(owner1)
                    clearDone.complete(Unit)
                }
            // Detaching owner1 preserves the in-flight Clear until completion.
            sync.detach(owner1)
            assertFalse(clearDone.isCompleted)

            allowClearFinish.countDown()
            awaitJob.join()
            assertTrue(clearDone.isCompleted)
            assertEquals(1, store.clearCount)
            assertTrue(store.persisted.isEmpty())
        } finally {
            allowClearFinish.countDown()
            sync.close()
            syncScope.cancel()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun homeScreenSyncPreservesConflatedClearsAndIgnoresStaleOwnerDetach() = runTest {
        val store = RecordingDynamicShortcutStore()
        store.persisted = listOf(DynamicChatShortcut("user-a", "org-a", "t1", "Alpha"))
        val dispatcher = StandardTestDispatcher(testScheduler)
        val publisher =
            OkouDynamicShortcutPublisher(store = store, ioDispatcher = dispatcher) { "New chat" }
        val syncScope = CoroutineScope(SupervisorJob() + dispatcher)
        val sync =
            HomeScreenSync(
                scope = syncScope,
                dynamicShortcuts = { publisher },
                widgetSnapshot = { null },
                projectionDispatcher = dispatcher,
            )
        val owner1 = Any()
        val owner2 = Any()
        try {
            sync.update(owner1, HomeScreenSource.Clear)
            sync.update(owner1, HomeScreenSource.Hold)
            advanceUntilIdle()
            assertEquals(1, store.clearCount)
            assertTrue(store.persisted.isEmpty())

            val confirmed =
                ChatListUiState(
                    threads = listOf(chat("t2", title = "Beta", sortAt = "2026-12-17T12:00:00Z")),
                    confirmedAt = 1_000L,
                )
            publisher.publish(identity, confirmed)
            assertEquals(1, store.persisted.size)

            sync.update(owner1, HomeScreenSource.Clear)
            sync.update(owner1, HomeScreenSource.Active(identity))
            advanceUntilIdle()
            assertEquals(2, store.clearCount)
            assertTrue(store.persisted.isEmpty())

            // Re-publish org-a, hand ownership to owner2 on org-b, and detach stale owner1 before
            // dispatch: owner2's Active(org-b) must survive and clear mismatched org-a shortcuts.
            publisher.publish(identity, confirmed)
            sync.update(owner1, HomeScreenSource.Active(identity))
            advanceUntilIdle()
            assertEquals(1, store.persisted.size)

            sync.update(owner2, HomeScreenSource.Active(identity.copy(workspaceId = "org-b")))
            sync.detach(owner1)
            advanceUntilIdle()
            assertEquals(3, store.clearCount)
            assertTrue(store.persisted.isEmpty())
        } finally {
            sync.close()
            syncScope.cancel()
        }
    }

    private class RecordingDynamicShortcutStore : DynamicShortcutStore {
        val publishCalls = mutableListOf<List<DynamicChatShortcut>>()
        var persisted: List<DynamicChatShortcut> = emptyList()
        var clearCount = 0

        override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>) {
            publishCalls += entries
            persisted = entries
        }

        override fun clear() {
            persisted = emptyList()
            clearCount++
        }

        override fun clearIfMismatch(userId: String, workspaceId: String): Boolean {
            if (persisted.isEmpty()) return false
            val mismatched = persisted.any { it.userId != userId || it.workspaceId != workspaceId }
            if (!mismatched) return false
            clear()
            return true
        }
    }
}
