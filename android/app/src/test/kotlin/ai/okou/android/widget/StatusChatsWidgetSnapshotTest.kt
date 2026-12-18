package ai.okou.android.widget

import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ProjectListUiState
import ai.okou.android.push.AndroidPushPayload
import ai.okou.android.push.AndroidPushRunStatus
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StatusChatsWidgetSnapshotTest {
    @get:Rule val temp = TemporaryFolder()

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

    private fun payload(
        userId: String = "user-a",
        workspaceId: String = "org-a",
        threadId: String = "t-pushed",
        status: AndroidPushRunStatus = AndroidPushRunStatus.Completed,
        title: String = "Finished report",
    ): AndroidPushPayload =
        AndroidPushPayload(
            version = 1,
            userId = userId,
            workspaceId = workspaceId,
            threadId = threadId,
            runId = "run-1",
            status = status,
            notificationId = "run-1:${status.wireValue}",
            title = title,
            body = "Done",
        )

    @Test
    fun projectSnapshotOrdersPriorityChatsComputesFullCountsFlagsDraftsAndCapsAtTwelve() {
        val projects =
            listOf(project("proj-active", archived = false), project("proj-arch", archived = true))
        val threads = buildList {
            // 13 unread chats (proves counts track all eligible chats while list caps at 12)
            for (i in 1..13) {
                val sec = i.toString().padStart(2, '0')
                add(chat("unread-$sec", title = "Unread $sec", sortAt = "2026-12-17T10:00:${sec}Z"))
            }
            add(chat("working-1", title = "Working", sortAt = "2026-12-17T11:00:00Z"))
            add(chat("archived-unread", sortAt = "2026-12-17T12:00:00Z", archived = true))
            add(chat("muted-unread", sortAt = "2026-12-17T12:01:00Z", muted = true))
            add(chat("hidden-unread", sortAt = "2026-12-17T12:02:00Z", hidden = true))
            add(
                chat(
                    "archived-project-unread",
                    sortAt = "2026-12-17T12:03:00Z",
                    projectId = "proj-arch",
                ),
            )
            add(
                chat(
                    "active-project-recent",
                    title = "  ",
                    sortAt = "2026-12-17T09:00:00Z",
                    projectId = "proj-active",
                ),
            )
        }
        val indicatorsMap = buildMap {
            for (i in 1..13) {
                put("unread-${i.toString().padStart(2, '0')}", IndicatorsThreadsValue.UNREAD)
            }
            put("working-1", IndicatorsThreadsValue.ACTIVE)
            put("archived-unread", IndicatorsThreadsValue.UNREAD)
            put("muted-unread", IndicatorsThreadsValue.UNREAD)
            put("hidden-unread", IndicatorsThreadsValue.UNREAD)
            put("archived-project-unread", IndicatorsThreadsValue.UNREAD)
        }
        val unreadAtMap =
            indicatorsMap
                .filterValues { it == IndicatorsThreadsValue.UNREAD }
                .mapValues { "2026-12-17T12:00:00Z" }
        val state =
            ChatListUiState(
                threads = threads,
                confirmedAt = 1_000L,
                projectList = ProjectListUiState(rows = projects),
                indicators = Indicators(threads = indicatorsMap, unreadAt = unreadAtMap),
            )

        val snapshot =
            projectStatusChatsWidgetSnapshot(
                identity = identity,
                state = state,
                draftThreadIds = setOf("unread-13"),
                untitledLabel = { "New chat" },
                nowMillis = 5_000L,
            )

        assertEquals(13, snapshot.unreadCount)
        assertEquals(1, snapshot.workingCount)
        assertEquals(12, snapshot.chats.size)
        assertEquals("unread-13", snapshot.chats.first().threadId)
        assertTrue(snapshot.chats.first().hasDraft)
        assertEquals(WidgetChatState.Unread, snapshot.chats.first().state)
        assertFalse(snapshot.chats[1].hasDraft)
    }

    @Test
    fun publisherDeduplicatesUnchangedContentIgnoresUnconfirmedAndClearsOnce() = runTest {
        val store = InMemoryWidgetSnapshotStore()
        var refreshCount = 0
        var clock = 1_000L
        val publisher =
            StatusChatsWidgetPublisher(
                store = store,
                untitledLabel = { "New chat" },
                onChanged = { refreshCount++ },
                clock = { clock },
            )
        val threads = listOf(chat("t1", title = "Alpha", sortAt = "2026-12-17T10:00:00Z"))

        publisher.publish(identity, ChatListUiState(threads = threads, confirmedAt = null))
        assertEquals(0, store.writeCount)
        assertEquals(0, refreshCount)

        val confirmed = ChatListUiState(threads = threads, confirmedAt = 1_000L)
        publisher.publish(identity, confirmed)
        clock = 2_000L
        publisher.publish(identity, confirmed)
        assertEquals(1, store.writeCount)
        assertEquals(1, refreshCount)

        publisher.clear()
        publisher.clear()
        assertEquals(1, store.clearCount)
        assertEquals(2, refreshCount)
        assertNull(store.read())

        publisher.publish(identity, confirmed)
        assertEquals(2, store.writeCount)
        assertEquals(3, refreshCount)
    }

    @Test
    fun clearIfMismatchPreservesMatchingWorkspaceAndClearsStaleWorkspaceOrUser() = runTest {
        val store = InMemoryWidgetSnapshotStore()
        val refreshed = mutableListOf<StatusChatsWidgetSnapshot?>()
        val publisher =
            StatusChatsWidgetPublisher(
                store = store,
                untitledLabel = { "New chat" },
                onChanged = { refreshed += it },
            )
        val storedOrgA =
            StatusChatsWidgetSnapshot(
                userId = "user-a",
                workspaceId = "org-a",
                unreadCount = 1,
                workingCount = 0,
                updatedAtMillis = 1_000L,
                chats =
                    listOf(
                        WidgetChatRow(
                            threadId = "t-old",
                            title = "Private org A chat",
                            state = WidgetChatState.Unread,
                            hasDraft = false,
                            sortAtMillis = 900L,
                        ),
                    ),
            )
        store.write(storedOrgA)

        // Matching user + workspace stays intact with no clear or refresh flicker.
        publisher.clearIfMismatch(identity)
        assertEquals(0, store.clearCount)
        assertEquals(0, refreshed.size)
        assertEquals(storedOrgA, store.read())

        // Different workspace clears immediately and refreshes widget with null.
        val orgB = identity.copy(workspaceId = "org-b")
        publisher.clearIfMismatch(orgB)
        assertEquals(1, store.clearCount)
        assertEquals(listOf<StatusChatsWidgetSnapshot?>(null), refreshed)
        assertNull(store.read())

        // Different user also clears immediately.
        store.write(storedOrgA)
        val userB = identity.copy(userId = "user-b")
        publisher.clearIfMismatch(userB)
        assertEquals(2, store.clearCount)
        assertEquals(listOf<StatusChatsWidgetSnapshot?>(null, null), refreshed)
        assertNull(store.read())
    }

    @Test
    fun pushReceiptPromotesWorkingChatInsertsNewChatAndAdjustsCounts() = runTest {
        val store = InMemoryWidgetSnapshotStore()
        var lastSnapshot: StatusChatsWidgetSnapshot? = null
        var clock = 10_000L
        val publisher =
            StatusChatsWidgetPublisher(
                store = store,
                untitledLabel = { "New chat" },
                onChanged = { lastSnapshot = it },
                clock = { clock },
            )
        val initial =
            StatusChatsWidgetSnapshot(
                userId = "user-a",
                workspaceId = "org-a",
                unreadCount = 0,
                workingCount = 1,
                updatedAtMillis = 5_000L,
                chats =
                    listOf(
                        WidgetChatRow(
                            threadId = "t-running",
                            title = "Build report",
                            state = WidgetChatState.Working,
                            hasDraft = true,
                            sortAtMillis = 4_000L,
                        ),
                        WidgetChatRow(
                            threadId = "t-pinned-old",
                            title = "Pinned spec",
                            state = WidgetChatState.Idle,
                            hasDraft = false,
                            sortAtMillis = 1_000L,
                        ),
                        WidgetChatRow(
                            threadId = "t-recent-new",
                            title = "Recent note",
                            state = WidgetChatState.Idle,
                            hasDraft = false,
                            sortAtMillis = 3_000L,
                        ),
                    ),
            )
        store.write(initial)

        // Existing working chat finishes via FCM completed push -> promoted to Unread, draft kept.
        assertTrue(
            publisher.onRunPushReceived(
                payload(
                    threadId = "t-running",
                    status = AndroidPushRunStatus.Completed,
                    title = "Ignored fallback title",
                ),
            ),
        )
        val afterComplete = checkNotNull(lastSnapshot)
        assertEquals(1, afterComplete.unreadCount)
        assertEquals(0, afterComplete.workingCount)
        assertEquals(
            listOf("t-running", "t-pinned-old", "t-recent-new"),
            afterComplete.chats.map { it.threadId },
        )
        assertEquals("Build report", afterComplete.chats.first().title)
        assertEquals(WidgetChatState.Unread, afterComplete.chats.first().state)
        assertTrue(afterComplete.chats.first().hasDraft)

        // Unseen thread fails in background -> inserted at top as Unread while keeping pinned
        // order.
        clock = 20_000L
        assertTrue(
            publisher.onRunPushReceived(
                payload(
                    threadId = "t-failed",
                    status = AndroidPushRunStatus.Failed,
                    title = "Nightly check",
                ),
            ),
        )
        val afterFailed = checkNotNull(lastSnapshot)
        assertEquals(2, afterFailed.unreadCount)
        assertEquals(0, afterFailed.workingCount)
        assertEquals(
            listOf("t-failed", "t-running", "t-pinned-old", "t-recent-new"),
            afterFailed.chats.map { it.threadId },
        )
        assertEquals("Nightly check", afterFailed.chats.first().title)
    }

    @Test
    fun pushReceiptIgnoresSignedOutOrMismatchedUserOrWorkspace() = runTest {
        val store = InMemoryWidgetSnapshotStore()
        var refreshes = 0
        val publisher =
            StatusChatsWidgetPublisher(
                store = store,
                untitledLabel = { "New chat" },
                onChanged = { refreshes++ },
            )

        assertFalse(publisher.onRunPushReceived(payload()))
        assertEquals(0, refreshes)

        store.write(
            StatusChatsWidgetSnapshot(
                userId = "user-a",
                workspaceId = "org-a",
                unreadCount = 0,
                workingCount = 0,
                updatedAtMillis = 1_000L,
                chats = emptyList(),
            ),
        )
        assertFalse(publisher.onRunPushReceived(payload(userId = "user-b", workspaceId = "org-a")))
        assertFalse(publisher.onRunPushReceived(payload(userId = "user-a", workspaceId = "org-b")))
        assertEquals(0, refreshes)
    }

    @Test
    fun pushReceiptUpgradesUntitledChatTitleAcrossLocaleChangeWhilePreservingExplicitTitles() {
        val state =
            ChatListUiState(
                threads =
                    listOf(
                        chat("t-untitled", title = "  ", sortAt = "2026-12-17T10:00:00Z"),
                        chat("t-explicit", title = "New chat", sortAt = "2026-12-17T09:00:00Z"),
                    ),
                confirmedAt = 1_000L,
                indicators =
                    Indicators(
                        threads = mapOf("t-untitled" to IndicatorsThreadsValue.ACTIVE),
                        unreadAt = emptyMap(),
                    ),
            )
        val snapshot =
            projectStatusChatsWidgetSnapshot(
                identity = identity,
                state = state,
                draftThreadIds = emptySet(),
                untitledLabel = { "New chat" },
                nowMillis = 5_000L,
            )
        val untitledRow = snapshot.chats.first { it.threadId == "t-untitled" }
        val explicitRow = snapshot.chats.first { it.threadId == "t-explicit" }
        assertEquals("New chat", untitledRow.title)
        assertTrue(untitledRow.untitled)
        assertEquals("New chat", explicitRow.title)
        assertFalse(explicitRow.untitled)

        // Blank push title refreshes the localized untitled label and keeps untitled = true.
        val afterBlankPush =
            checkNotNull(
                applyPushReceiptToSnapshot(
                    current = snapshot,
                    payload = payload(threadId = "t-untitled", title = "   "),
                    untitledLabel = { "新对话" },
                    nowMillis = 6_000L,
                ),
            )
        val refreshedUntitled = afterBlankPush.chats.first { it.threadId == "t-untitled" }
        assertEquals("新对话", refreshedUntitled.title)
        assertTrue(refreshedUntitled.untitled)

        // Real generated title upgrades the untitled row even though the locale changed.
        val afterGeneratedTitle =
            checkNotNull(
                applyPushReceiptToSnapshot(
                    current = afterBlankPush,
                    payload = payload(threadId = "t-untitled", title = "Q4 Launch Plan"),
                    untitledLabel = { "新对话" },
                    nowMillis = 7_000L,
                ),
            )
        val upgraded = afterGeneratedTitle.chats.first { it.threadId == "t-untitled" }
        assertEquals("Q4 Launch Plan", upgraded.title)
        assertFalse(upgraded.untitled)

        // An explicitly titled chat named "New chat" keeps its explicit title.
        val afterExplicitPush =
            checkNotNull(
                applyPushReceiptToSnapshot(
                    current = afterGeneratedTitle,
                    payload = payload(threadId = "t-explicit", title = "Ignored push title"),
                    untitledLabel = { "新对话" },
                    nowMillis = 8_000L,
                ),
            )
        val preserved = afterExplicitPush.chats.first { it.threadId == "t-explicit" }
        assertEquals("New chat", preserved.title)
        assertFalse(preserved.untitled)
    }

    @Test
    fun publisherClearCompletesUnderNonCancellableEvenWhenCallerCancelsWaitingForLock() = runTest {
        val writeStarted = CompletableDeferred<Unit>()
        val allowWriteFinish = CompletableDeferred<Unit>()
        val store =
            object : WidgetSnapshotStore {
                var current: StatusChatsWidgetSnapshot? = null
                var clearCount = 0

                override val hasCachedValue: Boolean = true

                override fun peekCached(): StatusChatsWidgetSnapshot? = current

                override suspend fun read(): StatusChatsWidgetSnapshot? = current

                override suspend fun write(snapshot: StatusChatsWidgetSnapshot) {
                    writeStarted.complete(Unit)
                    allowWriteFinish.await()
                    current = snapshot
                }

                override suspend fun clear() {
                    current = null
                    clearCount++
                }
            }
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        val publisher =
            StatusChatsWidgetPublisher(
                store = store,
                untitledLabel = { "New chat" },
                onChanged = { refreshes += it },
                ioDispatcher = Dispatchers.Unconfined,
            )
        val confirmed =
            ChatListUiState(
                threads = listOf(chat("t1", title = "Alpha", sortAt = "2026-12-17T10:00:00Z")),
                confirmedAt = 1_000L,
            )

        val publishJob =
            launch(start = CoroutineStart.UNDISPATCHED) { publisher.publish(identity, confirmed) }
        writeStarted.await()

        val clearJob = launch(start = CoroutineStart.UNDISPATCHED) { publisher.clear() }
        clearJob.cancel()

        allowWriteFinish.complete(Unit)
        publishJob.join()
        clearJob.join()

        assertEquals(1, store.clearCount)
        assertNull(store.read())
        assertNull(refreshes.last())
    }

    @Test
    fun publishCancellationDuringStoreWriteDoesNotPoisonDedupCache() = runTest {
        val writeStarted = CompletableDeferred<Unit>()
        val allowWriteFinish = CompletableDeferred<Unit>()
        var writeCalls = 0
        val store =
            object : WidgetSnapshotStore {
                var current: StatusChatsWidgetSnapshot? = null

                override val hasCachedValue: Boolean = true

                override fun peekCached(): StatusChatsWidgetSnapshot? = current

                override suspend fun read(): StatusChatsWidgetSnapshot? = current

                override suspend fun write(snapshot: StatusChatsWidgetSnapshot) {
                    if (++writeCalls == 1) {
                        writeStarted.complete(Unit)
                        allowWriteFinish.await()
                    }
                    current = snapshot
                }

                override suspend fun clear() {
                    current = null
                }
            }
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        val publisher =
            StatusChatsWidgetPublisher(
                store = store,
                untitledLabel = { "New chat" },
                onChanged = { refreshes += it },
                ioDispatcher = Dispatchers.Unconfined,
            )
        val confirmed =
            ChatListUiState(
                threads = listOf(chat("t1", title = "Alpha", sortAt = "2026-12-17T10:00:00Z")),
                confirmedAt = 1_000L,
            )

        val firstPublish =
            launch(start = CoroutineStart.UNDISPATCHED) { publisher.publish(identity, confirmed) }
        writeStarted.await()
        firstPublish.cancel()
        firstPublish.join()

        assertNull(store.read())
        assertTrue(refreshes.isEmpty())

        publisher.publish(identity, confirmed)

        assertEquals(2, writeCalls)
        assertEquals(listOf("t1"), store.read()?.chats?.map { it.threadId })
        assertEquals(1, refreshes.size)
    }

    @Test
    fun dataStorePersistsRoundTripRecoversCorruptFileAndClears() = runTest {
        val file = temp.newFolder().resolve("status-chats-widget.preferences_pb")
        val expected =
            StatusChatsWidgetSnapshot(
                userId = "user-a",
                workspaceId = "org-a",
                unreadCount = 2,
                workingCount = 1,
                updatedAtMillis = 123_456L,
                chats =
                    listOf(
                        WidgetChatRow(
                            threadId = "t1",
                            title = "Alpha",
                            state = WidgetChatState.Unread,
                            hasDraft = true,
                            sortAtMillis = 120_000L,
                        ),
                        WidgetChatRow(
                            threadId = "t2",
                            title = "New chat",
                            state = WidgetChatState.Working,
                            hasDraft = false,
                            sortAtMillis = 121_000L,
                            untitled = true,
                        ),
                    ),
            )
        withStore(file) { writer ->
            writer.write(expected)
            assertEquals(expected, writer.read())
        }

        withStore(file) { reader ->
            assertFalse(reader.hasCachedValue)
            val restored = reader.read()
            assertNotNull(restored)
            assertEquals(expected, restored)
            assertTrue(reader.hasCachedValue)

            reader.clear()
            assertNull(reader.read())
        }

        withStore(file) { afterClear -> assertNull(afterClear.read()) }

        val corruptFile = temp.newFolder().resolve("corrupt.preferences_pb")
        corruptFile.writeBytes(byteArrayOf(0x00, 0x01, 0x7f, 0x55))
        withStore(corruptFile) { recovered -> assertNull(recovered.read()) }
    }

    private suspend fun TestScope.withStore(
        file: File,
        block: suspend (DataStoreWidgetSnapshotStore) -> Unit,
    ) {
        val job = SupervisorJob(backgroundScope.coroutineContext[Job])
        val scope = CoroutineScope(backgroundScope.coroutineContext + job)
        try {
            block(DataStoreWidgetSnapshotStore.create(scope) { file })
        } finally {
            withContext(NonCancellable) { job.cancelAndJoin() }
        }
    }

    private class InMemoryWidgetSnapshotStore : WidgetSnapshotStore {
        private var current: StatusChatsWidgetSnapshot? = null
        var writeCount = 0
        var clearCount = 0

        override val hasCachedValue: Boolean = true

        override fun peekCached(): StatusChatsWidgetSnapshot? = current

        override suspend fun read(): StatusChatsWidgetSnapshot? = current

        override suspend fun write(snapshot: StatusChatsWidgetSnapshot) {
            current = snapshot
            writeCount++
        }

        override suspend fun clear() {
            current = null
            clearCount++
        }
    }
}
