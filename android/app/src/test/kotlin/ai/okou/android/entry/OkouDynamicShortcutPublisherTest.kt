package ai.okou.android.entry

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.*
import ai.okou.android.widget.MAX_WIDGET_CHATS
import ai.okou.android.widget.StatusChatsWidgetSnapshot
import ai.okou.android.widget.projectStatusChatsWidgetSnapshot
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
    fun oneIndicatorChangeRefillsTiedShortcutsAndWidgetAndKeepsOffscreenCounts() = runTest {
        val ids = ('a'..'n').map { it.toString() }
        val threads = ids.reversed().map { homeSurfaceChat(it, "10:00:00", projectId = "active") }
        val projects = listOf(homeSurfaceProject("active"))
        val unread = ids.toSet()
        val store = RecordingDynamicShortcutStore()
        val shortcuts = publisher(store, StandardTestDispatcher(testScheduler))

        suspend fun publish(
            indicators: Map<String, IndicatorsThreadsValue>,
        ): StatusChatsWidgetSnapshot {
            val projection =
                projectPriorityChats(
                    threads,
                    projects,
                    indicators,
                    unread,
                    limit = MAX_WIDGET_CHATS,
                )
            shortcuts.publish(identity, projection)
            return projectStatusChatsWidgetSnapshot(
                identity,
                projection,
                emptySet(),
                { "New chat" },
                1_000L,
            )
        }

        val before = publish(emptyMap())
        assertEquals(listOf("a", "b"), store.persisted.map { it.threadId })
        assertEquals(ids.take(12), before.chats.map { it.threadId })
        assertEquals(14, before.unreadCount)
        assertEquals(0, before.workingCount)

        val after = publish(mapOf("a" to IndicatorsThreadsValue.ACTIVE))
        assertEquals(listOf("b", "c"), store.persisted.map { it.threadId })
        assertEquals(ids.drop(1).take(12), after.chats.map { it.threadId })
        assertEquals(unread - "a", after.unreadThreadIds)
        assertEquals(setOf("a"), after.workingThreadIds)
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
    fun publisherRetriesRejectedUpdateOnSameEntriesThenDeduplicatesAndPreservesScoping() = runTest {
        val store = RecordingDynamicShortcutStore()
        val publisher = publisher(store)
        val chatA = confirmedThread("t1", "Alpha")
        val chatB = confirmedThread("t2", "Beta")
        val expectedA = listOf(DynamicChatShortcut("user-a", "org-a", "t1", "Alpha"))
        val expectedB = listOf(DynamicChatShortcut("user-a", "org-a", "t2", "Beta"))

        publisher.publish(identity, chatA)
        assertEquals(1, store.publishCalls.size)
        assertEquals(expectedA, store.persisted)

        store.acceptSet = false
        publisher.publish(identity, chatB)
        assertEquals(2, store.publishCalls.size)
        assertEquals(expectedA, store.persisted)

        // Matching workspace still matches the last successful entries and does not clear.
        publisher.clearIfMismatch(identity)
        assertEquals(0, store.clearCount)
        assertEquals(expectedA, store.persisted)

        store.acceptSet = true
        publisher.publish(identity, chatB)
        assertEquals(3, store.publishCalls.size)
        assertEquals(expectedB, store.persisted)

        // Subsequent identical publish after success is deduplicated.
        publisher.publish(identity, chatB)
        assertEquals(3, store.publishCalls.size)
        assertEquals(expectedB, store.persisted)

        publisher.clearIfMismatch(identity.copy(workspaceId = "org-b"))
        assertEquals(1, store.clearCount)
        assertEquals(emptyList<DynamicChatShortcut>(), store.persisted)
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

    @Test
    fun publisherClearIfMismatchPreservesMatchingScopeAndClearsStaleWorkspaceOrUser() = runTest {
        val dynamicChatShortcuts = listOf(DynamicChatShortcut("user-a", "org-a", "t1", "Alpha"))
        val store = RecordingDynamicShortcutStore(persisted = dynamicChatShortcuts)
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
        publisher.publish(identity, confirmedThread("t2", "Beta"))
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
            HomeScreenSync(syncScope, dynamicShortcuts = { publisher }, widgetSnapshot = { null })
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

            allowClearFinish.signalAndAwait { awaitJob.join() }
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
        val dynamicChatShortcuts = listOf(DynamicChatShortcut("user-a", "org-a", "t1", "Alpha"))
        val store = RecordingDynamicShortcutStore(persisted = dynamicChatShortcuts)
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
            settleAfter { sync.update(owner1, HomeScreenSource.Hold) }
            assertEquals(1, store.clearCount)
            assertTrue(store.persisted.isEmpty())

            val confirmed = confirmedThread("t2", "Beta")
            publisher.publish(identity, confirmed)
            assertEquals(1, store.persisted.size)

            sync.update(owner1, HomeScreenSource.Clear)
            settleAfter { sync.update(owner1, HomeScreenSource.Active(identity)) }
            assertEquals(2, store.clearCount)
            assertTrue(store.persisted.isEmpty())

            // Re-publish org-a, hand ownership to owner2 on org-b, and detach stale owner1 before
            // dispatch: owner2's Active(org-b) must survive and clear mismatched org-a shortcuts.
            publisher.publish(identity, confirmed)
            settleAfter { sync.update(owner1, HomeScreenSource.Active(identity)) }
            assertEquals(1, store.persisted.size)

            sync.update(owner2, HomeScreenSource.Active(identity.copy(workspaceId = "org-b")))
            settleAfter { sync.detach(owner1) }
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
