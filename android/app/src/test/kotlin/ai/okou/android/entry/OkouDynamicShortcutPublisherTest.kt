package ai.okou.android.entry

import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ProjectListUiState
import ai.okou.android.releaseLatches
import ai.okou.android.testConfirmedChat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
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

internal val homeSurfaceIdentity =
    WorkspaceIdentity(
        apiOrigin = "https://api.okou.test",
        userId = "user-a",
        sessionId = "session-a",
        workspaceId = "org-a",
    )

internal fun homeSurfaceChat(
    id: String,
    time: String,
    title: String? = id,
    pinnedAt: String? = null,
    projectId: String? = null,
    archived: Boolean = false,
    muted: Boolean = false,
    hidden: Boolean? = false,
) =
    testConfirmedChat(
        id,
        title,
        projectId,
        sortAt = "2026-12-17T${time}Z",
        pinnedAt = pinnedAt,
        archived = archived,
        muted = muted,
        hidden = hidden,
    )

internal fun homeSurfaceProject(id: String, archived: Boolean = false): ConfirmedProject =
    ConfirmedProject(
        id = id,
        name = "Project $id",
        createdAt = "2026-12-01T00:00:00Z",
        updatedAt = "2026-12-01T00:00:00Z",
        archived = archived,
    )

class OkouDynamicShortcutPublisherTest {
    private val identity = homeSurfaceIdentity

    private fun confirmedThread(id: String, title: String) =
        ChatListUiState(
            threads = listOf(homeSurfaceChat(id, "12:00:00", title)),
            confirmedAt = 1_000L,
        )

    @Test
    fun selectPriorityChatsOrdersUnreadWorkingPinnedRecentNewestFirstWithinGroups() {
        val threads =
            listOf(
                homeSurfaceChat("recent-old", "08:00:00"),
                homeSurfaceChat("recent-new", "12:00:00"),
                homeSurfaceChat("pinned-old", "07:00:00", pinnedAt = "2026-12-16T00:00:00Z"),
                homeSurfaceChat("pinned-new", "11:00:00", pinnedAt = "2026-12-15T00:00:00Z"),
                homeSurfaceChat("working-old", "06:00:00"),
                homeSurfaceChat("working-new", "10:00:00"),
                homeSurfaceChat("unread-old", "05:00:00"),
                homeSurfaceChat("unread-new", "09:00:00"),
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
                homeSurfaceProject("proj-active"),
                homeSurfaceProject("proj-archived", archived = true),
            )
        val threads =
            listOf(
                homeSurfaceChat("archived", "12:00:00", archived = true),
                homeSurfaceChat("hidden", "12:01:00", hidden = true),
                homeSurfaceChat("muted", "12:02:00", muted = true),
                homeSurfaceChat("in-archived-project", "12:03:00", projectId = "proj-archived"),
                homeSurfaceChat("in-active-project", "11:00:00", projectId = "proj-active"),
                homeSurfaceChat("top-level", "10:00:00"),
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
                homeSurfaceChat("running-and-unread", "12:00:00"),
                homeSurfaceChat("plain-unread", "08:00:00"),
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
                homeSurfaceChat("unread-1", "08:00:00"),
                homeSurfaceChat("unread-2", "09:00:00"),
                homeSurfaceChat("unread-3", "10:00:00"),
                homeSurfaceChat("working-1", "11:00:00"),
                testConfirmedChat(
                    "bad-timestamp",
                    "bad-timestamp",
                    sortAt = "not-a-timestamp",
                    hidden = false,
                ),
                homeSurfaceChat("muted-unread", "12:00:00", muted = true),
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
        val publisher = publisher(store)
        val threads =
            listOf(
                homeSurfaceChat("t1", "12:00:00", title = "  "),
                homeSurfaceChat("t2", "11:00:00", title = "Second"),
                homeSurfaceChat("t3", "10:00:00", title = "Third"),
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
        val empty = ChatListUiState(threads = emptyList(), confirmedAt = 2_000L)

        publisher.publish(identity, nonEmpty)
        publisher.publish(identity, empty)
        assertEquals(1, store.publishCalls.size)
        assertEquals(1, store.clearCount)
    }

    @Test
    fun publisherClearIfMismatchPreservesMatchingScopeAndClearsStaleWorkspaceOrUser() = runTest {
        val store =
            RecordingDynamicShortcutStore(
                persisted = listOf(DynamicChatShortcut("user-a", "org-a", "t1", "Alpha")),
            )
        val publisher = publisher(store)

        // Cold start matching persisted scope keeps launcher shortcuts intact.
        publisher.clearIfMismatch(identity)
        assertEquals(0, store.clearCount)
        assertEquals(1, store.persisted.size)

        // Cold start into another workspace clears stale persisted shortcuts immediately.
        publisher.clearIfMismatch(identity.copy(workspaceId = "org-b"))
        assertEquals(1, store.clearCount)
        assertEquals(emptyList<DynamicChatShortcut>(), store.persisted)

        // Warm publisher clears when identity changes to another user.
        val confirmed = confirmedThread("t2", "Beta")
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
                RecordingDynamicShortcutStore(
                    beforeSet = {
                        publishEntered.countDown()
                        assertTrue(allowPublishFinish.await(5, TimeUnit.SECONDS))
                    },
                    afterClear = { cleared.countDown() },
                )
            val publisher = publisher(store)
            val confirmed = confirmedThread("t1", "Alpha")

            releaseLatches(allowPublishFinish) {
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
            }
        }

    @Test
    fun homeScreenSyncClearAndAwaitWaitsForInFlightClear() = runBlocking {
        val clearEntered = CountDownLatch(1)
        val allowClearFinish = CountDownLatch(1)
        val store =
            RecordingDynamicShortcutStore(
                persisted = listOf(DynamicChatShortcut("user-a", "org-a", "t1", "Alpha")),
                beforeClear = {
                    clearEntered.countDown()
                    assertTrue(allowClearFinish.await(5, TimeUnit.SECONDS))
                },
            )
        val publisher = publisher(store)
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
        val store =
            RecordingDynamicShortcutStore(
                persisted = listOf(DynamicChatShortcut("user-a", "org-a", "t1", "Alpha")),
            )
        val dispatcher = StandardTestDispatcher(testScheduler)
        val publisher = publisher(store, ioDispatcher = dispatcher)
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

            val confirmed = confirmedThread("t2", "Beta")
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

    private fun publisher(
        store: DynamicShortcutStore,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) = OkouDynamicShortcutPublisher(store = store, ioDispatcher = ioDispatcher) { "New chat" }

    private class RecordingDynamicShortcutStore(
        persisted: List<DynamicChatShortcut> = emptyList(),
        private val beforeSet: () -> Unit = {},
        private val beforeClear: () -> Unit = {},
        private val afterClear: () -> Unit = {},
    ) : DynamicShortcutStore {
        val publishCalls = CopyOnWriteArrayList<List<DynamicChatShortcut>>()
        @Volatile var persisted: List<DynamicChatShortcut> = persisted
        @Volatile var clearCount: Int = 0

        override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>) {
            beforeSet()
            publishCalls += entries
            persisted = entries
        }

        override fun clear() {
            beforeClear()
            persisted = emptyList()
            clearCount++
            afterClear()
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
