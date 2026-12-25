package ai.okou.android.widget

import ai.okou.android.LatchGate
import ai.okou.android.SuspendGate
import ai.okou.android.api.generated.*
import ai.okou.android.chat.*
import ai.okou.android.entry.*
import ai.okou.android.push.AndroidPushPayload
import ai.okou.android.push.AndroidPushRunStatus as RunStatus
import ai.okou.android.widget.WidgetChatState as ChatState
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class StatusChatsWidgetSnapshotTest {
    private val store = InMemoryWidgetSnapshotStore()

    @get:Rule val temp = TemporaryFolder()

    private val identity = homeSurfaceIdentity

    private fun payload(
        userId: String = "user-a",
        workspaceId: String = "org-a",
        threadId: String = "t-pushed",
        status: RunStatus = RunStatus.Completed,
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
        sortAtMillis: Long,
        state: ChatState = ChatState.Idle,
        hasDraft: Boolean = false,
        untitled: Boolean = false,
    ) = WidgetChatRow(threadId, title, state, hasDraft, sortAtMillis, untitled)

    private fun project(state: ChatListUiState, drafts: Set<String> = emptySet()) =
        projectStatusChatsWidgetSnapshot(identity, state, drafts, { "New chat" }, 5_000L)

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

    private fun confirmedThread() =
        ChatListUiState(
            threads = listOf(homeSurfaceChat("t1", "10:00:00", title = "Alpha")),
            confirmedAt = 1_000L,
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
            )) assertEquals(expected, selectStatusChatsWidgetSize(widthDp, heightDp))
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
            )) assertEquals(expected, selectQuickCaptureWidgetSize(widthDp, heightDp))
    }

    @Test
    fun projectSnapshotOrdersPriorityChatsComputesFullCountsFlagsDraftsAndCapsAtTwelve() {
        val projects =
            listOf(
                homeSurfaceProject("proj-active"),
                homeSurfaceProject("proj-arch", archived = true),
            )
        val threads = buildList {
            // 13 unread chats (proves counts track all eligible chats while list caps at 12)
            for (i in 1..13) {
                val sec = i.toString().padStart(2, '0')
                add(homeSurfaceChat("unread-$sec", "10:00:${sec}", title = "Unread $sec"))
            }
            add(homeSurfaceChat("working-1", "11:00:00", title = "Working"))
            add(homeSurfaceChat("archived-unread", "12:00:00", archived = true))
            add(homeSurfaceChat("muted-unread", "12:01:00", muted = true))
            add(homeSurfaceChat("hidden-unread", "12:02:00", hidden = true))
            add(homeSurfaceChat("archived-project-unread", "12:03:00", projectId = "proj-arch"))
            add(
                homeSurfaceChat(
                    "active-project-recent",
                    "09:00:00",
                    title = "  ",
                    projectId = "proj-active",
                ),
            )
        }
        val indicatorsMap = buildMap {
            for (i in 1..13) put(
                "unread-${i.toString().padStart(2, '0')}",
                IndicatorsThreadsValue.UNREAD,
            )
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

        val snapshot = project(state, setOf("unread-13"))

        assertEquals(13, snapshot.unreadCount)
        assertEquals(1, snapshot.workingCount)
        assertEquals(12, snapshot.chats.size)
        assertEquals("unread-13", snapshot.chats.first().threadId)
        assertTrue(snapshot.chats.first().hasDraft)
        assertEquals(ChatState.Unread, snapshot.chats.first().state)
        assertFalse(snapshot.chats[1].hasDraft)
    }

    @Test
    fun publisherDeduplicatesUnchangedContentIgnoresUnconfirmedAndClearsOnce() = runTest {
        var refreshCount = 0
        var clock = 1_000L
        val publisher = publisher(store, onChanged = { refreshCount++ }, clock = { clock })
        val threads = listOf(homeSurfaceChat("t1", "10:00:00", title = "Alpha"))

        publisher.publish(identity, ChatListUiState(threads = threads))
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
        val refreshed = mutableListOf<StatusChatsWidgetSnapshot?>()
        val publisher = publisher(store, onChanged = { refreshed += it })
        val chats = listOf(widgetRow("t-old", "Private org A chat", 900L, ChatState.Unread))
        val storedOrgA = widgetSnapshot(unreadCount = 1, chats = chats)
        store.write(storedOrgA)

        // Matching user + workspace stays intact with no clear or refresh flicker.
        publisher.clearIfMismatch(identity)
        assertEquals(0, store.clearCount)
        assertEquals(0, refreshed.size)
        assertEquals(storedOrgA, store.read())

        // Different workspace clears immediately and refreshes widget with null.
        publisher.clearIfMismatch(identity.copy(workspaceId = "org-b"))
        assertEquals(1, store.clearCount)
        assertEquals(listOf<StatusChatsWidgetSnapshot?>(null), refreshed)
        assertNull(store.read())

        // Different user also clears immediately.
        store.write(storedOrgA)
        publisher.clearIfMismatch(identity.copy(userId = "user-b"))
        assertEquals(2, store.clearCount)
        assertEquals(listOf<StatusChatsWidgetSnapshot?>(null, null), refreshed)
        assertNull(store.read())
    }

    @Test
    fun pushReceiptPromotesWorkingChatInsertsNewChatAndAdjustsCounts() = runTest {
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
                            4_000L,
                            ChatState.Working,
                            hasDraft = true,
                        ),
                        widgetRow("t-pinned-old", "Pinned spec", sortAtMillis = 1_000L),
                        widgetRow("t-recent-new", "Recent note", sortAtMillis = 3_000L),
                    ),
            )
        store.write(initial)

        // Existing working chat finishes via FCM completed push -> promoted to Unread, draft kept.
        assertTrue(
            publisher.onRunPushReceived(
                payload(threadId = "t-running", title = "Ignored fallback title"),
            ),
        )
        val afterComplete = checkNotNull(lastSnapshot)
        assertEquals(1, afterComplete.unreadCount)
        assertEquals(0, afterComplete.workingCount)
        val expectedList = listOf("t-running", "t-pinned-old", "t-recent-new")
        assertEquals(expectedList, afterComplete.chats.map { it.threadId })
        assertEquals("Build report", afterComplete.chats.first().title)
        assertEquals(ChatState.Unread, afterComplete.chats.first().state)
        assertTrue(afterComplete.chats.first().hasDraft)

        // Unseen thread fails in background -> inserted at top as Unread while keeping pinned
        // order.
        clock = 20_000L
        assertTrue(
            publisher.onRunPushReceived(
                payload(threadId = "t-failed", status = RunStatus.Failed, title = "Nightly check"),
            ),
        )
        val afterFailed = checkNotNull(lastSnapshot)
        assertEquals(2, afterFailed.unreadCount)
        assertEquals(0, afterFailed.workingCount)
        val expected = listOf("t-failed", "t-running", "t-pinned-old", "t-recent-new")
        assertEquals(expected, afterFailed.chats.map { it.threadId })
        assertEquals("Nightly check", afterFailed.chats.first().title)
    }

    @Test
    fun pushReceiptIgnoresSignedOutOrMismatchedUserOrWorkspace() = runTest {
        var refreshes = 0
        val publisher = publisher(store, onChanged = { refreshes++ })

        assertFalse(publisher.onRunPushReceived(payload()))
        assertEquals(0, refreshes)

        store.write(widgetSnapshot())
        assertFalse(publisher.onRunPushReceived(payload(userId = "user-b")))
        assertFalse(publisher.onRunPushReceived(payload(workspaceId = "org-b")))
        assertEquals(0, refreshes)
    }

    @Test
    fun pushReceiptUpgradesUntitledChatTitleAcrossLocaleChangeWhilePreservingExplicitTitles() {
        val state =
            ChatListUiState(
                threads =
                    listOf(
                        homeSurfaceChat("t-untitled", "10:00:00", title = "  "),
                        homeSurfaceChat("t-explicit", "09:00:00", title = "New chat"),
                    ),
                confirmedAt = 1_000L,
                indicators =
                    Indicators(mapOf("t-untitled" to IndicatorsThreadsValue.ACTIVE), emptyMap()),
            )
        val snapshot = project(state)
        val untitledRow = snapshot.chats.first { it.threadId == "t-untitled" }
        val explicitRow = snapshot.chats.first { it.threadId == "t-explicit" }
        assertEquals("New chat", untitledRow.title)
        assertTrue(untitledRow.untitled)
        assertEquals("New chat", explicitRow.title)
        assertFalse(explicitRow.untitled)

        fun StatusChatsWidgetSnapshot.receive(threadId: String, title: String, time: Long) =
            checkNotNull(
                applyPushReceiptToSnapshot(
                    this,
                    payload(threadId = threadId, title = title),
                    { "新对话" },
                    time,
                ),
            )

        // Blank push title refreshes the localized untitled label and keeps untitled = true.
        val afterBlankPush = snapshot.receive("t-untitled", "   ", 6_000L)
        val refreshedUntitled = afterBlankPush.chats.first { it.threadId == "t-untitled" }
        assertEquals("新对话", refreshedUntitled.title)
        assertTrue(refreshedUntitled.untitled)

        // Real generated title upgrades the untitled row even though the locale changed.
        val afterGeneratedTitle = afterBlankPush.receive("t-untitled", "Q4 Launch Plan", 7_000L)
        val upgraded = afterGeneratedTitle.chats.first { it.threadId == "t-untitled" }
        assertEquals("Q4 Launch Plan", upgraded.title)
        assertFalse(upgraded.untitled)

        // An explicitly titled chat named "New chat" keeps its explicit title.
        val afterExplicitPush =
            afterGeneratedTitle.receive("t-explicit", "Ignored push title", 8_000L)
        val preserved = afterExplicitPush.chats.first { it.threadId == "t-explicit" }
        assertEquals("New chat", preserved.title)
        assertFalse(preserved.untitled)
    }

    @Test
    fun publisherClearCompletesUnderNonCancellableEvenWhenCallerCancelsWaitingForLock() = runTest {
        val writeGate = SuspendGate()
        val store = InMemoryWidgetSnapshotStore { writeGate.hold() }
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        val publisher =
            publisher(store, onChanged = { refreshes += it }, ioDispatcher = Dispatchers.Unconfined)
        val confirmed = confirmedThread()

        val publishJob =
            launch(start = CoroutineStart.UNDISPATCHED) { publisher.publish(identity, confirmed) }
        writeGate.started.await()

        val clearJob = launch(start = CoroutineStart.UNDISPATCHED) { publisher.clear() }
        clearJob.cancel()

        writeGate.release.complete(Unit)
        publishJob.join()
        clearJob.join()

        assertEquals(1, store.clearCount)
        assertNull(store.read())
        assertNull(refreshes.last())
    }

    @Test
    fun publishCancellationDuringStoreWriteDoesNotPoisonDedupCache() = runTest {
        val writeGate = SuspendGate()
        var writeCalls = 0
        val store = InMemoryWidgetSnapshotStore {
            if (++writeCalls == 1) writeGate.hold()
        }
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        val publisher =
            publisher(store, onChanged = { refreshes += it }, ioDispatcher = Dispatchers.Unconfined)
        val confirmed = confirmedThread()

        val firstPublish =
            launch(start = CoroutineStart.UNDISPATCHED) { publisher.publish(identity, confirmed) }
        writeGate.started.await()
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
                        widgetRow("t1", "Alpha", 120_000L, ChatState.Unread, hasDraft = true),
                        widgetRow("t2", "New chat", 121_000L, ChatState.Working, untitled = true),
                    ),
            )
        withStore(file) { writer ->
            writer.write(expected)
            assertEquals(expected, writer.read())
        }

        withStore(file) { reader ->
            assertFalse(reader.hasCachedValue)
            assertEquals(expected, reader.read())
            assertTrue(reader.hasCachedValue)

            reader.clear()
            assertNull(reader.read())
        }

        withStore(file) { afterClear -> assertNull(afterClear.read()) }

        val corruptFile = temp.newFolder().resolve("corrupt.preferences_pb")
        corruptFile.writeBytes(byteArrayOf(0x00, 0x01, 0x7f, 0x55))
        withStore(corruptFile) { recovered -> assertNull(recovered.read()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun renderCurrentSerializesPastReadWithClearAndReleasesLockOnFailure() = runTest {
        val privateA =
            widgetSnapshot(
                unreadCount = 1,
                chats = listOf(widgetRow("t-a", "private-A", 1_000L, ChatState.Unread)),
            )
        store.write(privateA)
        val rendered = Collections.synchronizedList(mutableListOf<StatusChatsWidgetSnapshot?>())
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val renderGate = LatchGate()
        val publisher =
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { renderDispatcher ->
                val activeDispatcher = AtomicReference<CoroutineDispatcher>(renderDispatcher)
                val dispatcher =
                    object : CoroutineDispatcher() {
                        override fun dispatch(context: CoroutineContext, block: Runnable) {
                            activeDispatcher.get().dispatch(context, block)
                        }
                    }
                val subject =
                    publisher(store, onChanged = { rendered += it }, ioDispatcher = dispatcher)
                val renderJob =
                    launch(renderDispatcher) {
                        subject.renderCurrent { snapshot ->
                            renderGate.hold(5)
                            rendered += snapshot
                        }
                    }
                val jobs = mutableListOf(renderJob)
                try {
                    assertTrue(renderGate.started.await(5, TimeUnit.SECONDS))
                    activeDispatcher.set(testDispatcher)
                    val clearJob = launch(testDispatcher) { subject.clear() }
                    jobs += clearJob
                    runCurrent()
                    assertTrue(clearJob.isActive)
                    assertEquals(0, store.clearCount)
                    assertTrue(rendered.isEmpty())
                } finally {
                    renderGate.release.countDown()
                    withContext(NonCancellable) { renderJob.join() }
                    runCurrent()
                    withContext(NonCancellable) { jobs.joinAll() }
                }
                subject
            }

        assertEquals(listOf(privateA, null), rendered.toList())
        assertNull(store.read())

        val result = runCatching {
            publisher.renderCurrent { throw IllegalStateException("ipc failed") }
        }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        publisher.publish(identity, confirmedThread())
        assertEquals(listOf("t1"), store.read()?.chats?.map { it.threadId })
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
    ) = StatusChatsWidgetPublisher(store, { "New chat" }, onChanged, clock, ioDispatcher)
}

internal class InMemoryWidgetSnapshotStore(
    private val beforeWrite: suspend (StatusChatsWidgetSnapshot) -> Unit = {},
) : WidgetSnapshotStore {
    @Volatile private var current: StatusChatsWidgetSnapshot? = null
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
