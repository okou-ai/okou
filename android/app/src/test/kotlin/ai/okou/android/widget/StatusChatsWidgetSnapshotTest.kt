package ai.okou.android.widget

import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ProjectListUiState
import ai.okou.android.entry.homeSurfaceChat
import ai.okou.android.entry.homeSurfaceIdentity
import ai.okou.android.entry.homeSurfaceProject
import ai.okou.android.push.AndroidPushPayload
import ai.okou.android.push.AndroidPushRunStatus
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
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

    private val identity = homeSurfaceIdentity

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

    private fun widgetRow(
        threadId: String,
        title: String,
        state: WidgetChatState = WidgetChatState.Idle,
        hasDraft: Boolean = false,
        sortAtMillis: Long = 1_000L,
        untitled: Boolean = false,
    ): WidgetChatRow =
        WidgetChatRow(
            threadId = threadId,
            title = title,
            state = state,
            hasDraft = hasDraft,
            sortAtMillis = sortAtMillis,
            untitled = untitled,
        )

    private fun widgetSnapshot(
        unreadCount: Int = 0,
        workingCount: Int = 0,
        updatedAtMillis: Long = 1_000L,
        chats: List<WidgetChatRow> = emptyList(),
    ): StatusChatsWidgetSnapshot =
        StatusChatsWidgetSnapshot(
            userId = "user-a",
            workspaceId = "org-a",
            unreadCount = unreadCount,
            workingCount = workingCount,
            updatedAtMillis = updatedAtMillis,
            chats = chats,
        )

    @Test
    fun widgetSizeSelectorsMatchStatusChatsAndQuickCaptureBreakpoints() {
        for ((widthDp, heightDp, expected) in
            listOf(
                Triple(0, 0, StatusChatsWidgetSize.SizeList),
                Triple(110, 110, StatusChatsWidgetSize.Size2x2),
                Triple(150, 220, StatusChatsWidgetSize.Size2x2),
                Triple(220, 110, StatusChatsWidgetSize.SizeList),
                Triple(220, 180, StatusChatsWidgetSize.SizeList),
                Triple(360, 240, StatusChatsWidgetSize.SizeList),
            )) {
            assertEquals(expected, selectStatusChatsWidgetSize(widthDp, heightDp))
        }
        for ((widthDp, heightDp, expected) in
            listOf(
                Triple(0, 0, QuickCaptureWidgetSize.Size4x1),
                Triple(110, 40, QuickCaptureWidgetSize.Size2x1),
                Triple(110, 109, QuickCaptureWidgetSize.Size2x1),
                Triple(250, 40, QuickCaptureWidgetSize.Size4x1),
                Triple(250, 109, QuickCaptureWidgetSize.Size4x1),
                Triple(320, 40, QuickCaptureWidgetSize.Size5x1),
                Triple(110, 110, QuickCaptureWidgetSize.Size2x2),
                Triple(220, 110, QuickCaptureWidgetSize.Size4x2),
                Triple(250, 110, QuickCaptureWidgetSize.Size4x2),
            )) {
            assertEquals(expected, selectQuickCaptureWidgetSize(widthDp, heightDp))
        }
    }

    @Test
    fun projectSnapshotOrdersPriorityChatsComputesFullCountsFlagsDraftsAndCapsAtTwelve() {
        val projects =
            listOf(
                homeSurfaceProject("proj-active", archived = false),
                homeSurfaceProject("proj-arch", archived = true),
            )
        val threads = buildList {
            // 13 unread chats (proves counts track all eligible chats while list caps at 12)
            for (i in 1..13) {
                val sec = i.toString().padStart(2, '0')
                add(
                    homeSurfaceChat(
                        "unread-$sec",
                        title = "Unread $sec",
                        sortAt = "2026-12-17T10:00:${sec}Z",
                    ),
                )
            }
            add(homeSurfaceChat("working-1", title = "Working", sortAt = "2026-12-17T11:00:00Z"))
            add(
                homeSurfaceChat(
                    "archived-unread",
                    sortAt = "2026-12-17T12:00:00Z",
                    archived = true,
                ),
            )
            add(homeSurfaceChat("muted-unread", sortAt = "2026-12-17T12:01:00Z", muted = true))
            add(homeSurfaceChat("hidden-unread", sortAt = "2026-12-17T12:02:00Z", hidden = true))
            add(
                homeSurfaceChat(
                    "archived-project-unread",
                    sortAt = "2026-12-17T12:03:00Z",
                    projectId = "proj-arch",
                ),
            )
            add(
                homeSurfaceChat(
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
        val publisher = publisher(store, onChanged = { refreshCount++ }, clock = { clock })
        val threads =
            listOf(homeSurfaceChat("t1", title = "Alpha", sortAt = "2026-12-17T10:00:00Z"))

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
        val publisher = publisher(store, onChanged = { refreshed += it })
        val storedOrgA =
            widgetSnapshot(
                unreadCount = 1,
                chats =
                    listOf(
                        widgetRow(
                            "t-old",
                            "Private org A chat",
                            state = WidgetChatState.Unread,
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
        val publisher = publisher(store, onChanged = { lastSnapshot = it }, clock = { clock })
        val initial =
            widgetSnapshot(
                workingCount = 1,
                updatedAtMillis = 5_000L,
                chats =
                    listOf(
                        widgetRow(
                            "t-running",
                            "Build report",
                            state = WidgetChatState.Working,
                            hasDraft = true,
                            sortAtMillis = 4_000L,
                        ),
                        widgetRow("t-pinned-old", "Pinned spec", sortAtMillis = 1_000L),
                        widgetRow("t-recent-new", "Recent note", sortAtMillis = 3_000L),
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
        val publisher = publisher(store, onChanged = { refreshes++ })

        assertFalse(publisher.onRunPushReceived(payload()))
        assertEquals(0, refreshes)

        store.write(widgetSnapshot())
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
                        homeSurfaceChat(
                            "t-untitled",
                            title = "  ",
                            sortAt = "2026-12-17T10:00:00Z",
                        ),
                        homeSurfaceChat(
                            "t-explicit",
                            title = "New chat",
                            sortAt = "2026-12-17T09:00:00Z",
                        ),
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
            InMemoryWidgetSnapshotStore(
                beforeWrite = {
                    writeStarted.complete(Unit)
                    allowWriteFinish.await()
                },
            )
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        val publisher =
            publisher(store, onChanged = { refreshes += it }, ioDispatcher = Dispatchers.Unconfined)
        val confirmed =
            ChatListUiState(
                threads =
                    listOf(homeSurfaceChat("t1", title = "Alpha", sortAt = "2026-12-17T10:00:00Z")),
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
            InMemoryWidgetSnapshotStore(
                beforeWrite = {
                    if (++writeCalls == 1) {
                        writeStarted.complete(Unit)
                        allowWriteFinish.await()
                    }
                },
            )
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        val publisher =
            publisher(store, onChanged = { refreshes += it }, ioDispatcher = Dispatchers.Unconfined)
        val confirmed =
            ChatListUiState(
                threads =
                    listOf(homeSurfaceChat("t1", title = "Alpha", sortAt = "2026-12-17T10:00:00Z")),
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
            widgetSnapshot(
                unreadCount = 2,
                workingCount = 1,
                updatedAtMillis = 123_456L,
                chats =
                    listOf(
                        widgetRow(
                            "t1",
                            "Alpha",
                            state = WidgetChatState.Unread,
                            hasDraft = true,
                            sortAtMillis = 120_000L,
                        ),
                        widgetRow(
                            "t2",
                            "New chat",
                            state = WidgetChatState.Working,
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

    private fun publisher(
        store: WidgetSnapshotStore,
        onChanged: (StatusChatsWidgetSnapshot?) -> Unit = {},
        clock: () -> Long = System::currentTimeMillis,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) =
        StatusChatsWidgetPublisher(
            store = store,
            untitledLabel = { "New chat" },
            onChanged = onChanged,
            clock = clock,
            ioDispatcher = ioDispatcher,
        )

    private class InMemoryWidgetSnapshotStore(
        private val beforeWrite: suspend (StatusChatsWidgetSnapshot) -> Unit = {},
    ) : WidgetSnapshotStore {
        private var current: StatusChatsWidgetSnapshot? = null
        var writeCount = 0
        var clearCount = 0

        override val hasCachedValue: Boolean = true

        override fun peekCached(): StatusChatsWidgetSnapshot? = current

        override suspend fun read(): StatusChatsWidgetSnapshot? = current

        override suspend fun write(snapshot: StatusChatsWidgetSnapshot) {
            beforeWrite(snapshot)
            current = snapshot
            writeCount++
        }

        override suspend fun clear() {
            current = null
            clearCount++
        }
    }
}
