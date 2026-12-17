package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ChatSnapshotVariant1
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.api.generated.ProjectEventsEventsItem
import ai.okou.android.api.generated.ProjectEventsEventsItemKind
import ai.okou.android.api.generated.ProjectSnapshot
import ai.okou.android.api.generated.ProjectSnapshotVariant1
import ai.okou.android.api.generated.ProjectSnapshotVariant1ProjectsItem
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import android.database.SQLException
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private val ChatListUiState.failedRowAction
    get() = rowActionFailures.lastOrNull()

private val TestJson = Json { ignoreUnknownKeys = true }
private val EmptyIndicators = Indicators(emptyMap(), emptyMap())
private val EmptyChatEvents = ChatEvents(emptyList(), false)
private val EmptyProjectEvents = ProjectEvents(emptyList(), false)

private fun httpError(code: Int, errorCode: String? = null, retryAfterSeconds: Long? = null) =
    ApiFailure.Http(code, errorCode, null, retryAfterSeconds)

private fun lostResponse(message: String = "Response lost") =
    ApiFailure.Network(IOException(message))

private fun connectFailure(message: String? = null) =
    ApiFailure.Network(if (message == null) ConnectException() else ConnectException(message))

private fun seqId(seq: Long) = "${seq.toString().padStart(8, '0')}-0000-4000-8000-000000000000"

private fun checkpointOf(events: ChatEvents) =
    ChatCheckpoint(
        ChatArchive(emptyList()),
        ChatCursor(),
        events.events,
        events.events.last().cursor(),
    )

private fun projectItem(name: String = "Research", id: String = CHAT_PROJECT) =
    ProjectSnapshotVariant1ProjectsItem(id, name, CHAT_DATE, CHAT_DATE)

private fun singleProjectSnapshot(
    name: String = "Research",
    id: String = CHAT_PROJECT,
    eventId: String? = null,
    seqId: Long = 0,
) = ProjectSnapshotVariant1(listOf(projectItem(name, id)), eventId, seqId)

private fun pendingOutgoing(sortEventId: String = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb") =
    PendingText(
        "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        CHAT_PERSONAL,
        null,
        TestJson.decodeFromString<SendRequestVariant1>(
            """{"prompt":"Hello","threadId":"$CHAT_PERSONAL","userMessage":{"version":1,"parts":[{"type":"text","text":"Hello"}]},"hasTextContent":true,"chatThreadSortEventId":"$sortEventId"}""",
        ),
        TextStage.Sending,
    )

private fun laterChatEvent(id: String = "77777777-7777-4777-8777-777777777777") =
    chatEventWire(id = id, seq = 18, thread = CHAT_IN_PROJECT)
        .replace(CHAT_DATE, "2026-11-14T00:00:00.000Z")

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private fun TestScope.advance(ms: Long) {
    advanceTimeBy(ms)
    runCurrent()
}

private val ChatListModel.state
    get() = uiState.value

private fun ChatListUiState.thread(id: String) = threads.single { it.id == id }

private fun ChatListUiState.confirmedThread(id: String) = confirmedThreads.single { it.id == id }

private fun ChatListUiState.threadIds() = threads.map { it.id }

private fun ChatListUiState.group(projectId: String? = null) =
    chatListGroups(this).single { it.projectId == projectId }

private fun ChatListUiState.actionsFor(threadId: String, projectId: String? = null) =
    group(projectId).let { g ->
        val row = g.threads.single { it.id == threadId }
        rowActions(row, g, g.threads.indexOf(row))
    }

private fun ChatListModelTestFixture.interceptedCache(
    dispatcher: CoroutineDispatcher,
    onPrepare: (String) -> Unit,
): ChatCacheStore {
    val native = BundledSQLiteDriver()
    val driver =
        object : SQLiteDriver by native {
            override fun open(fileName: String): SQLiteConnection {
                val connection = native.open(fileName)
                return object : SQLiteConnection by connection {
                    override fun prepare(sql: String): SQLiteStatement {
                        onPrepare(sql)
                        return connection.prepare(sql)
                    }
                }
            }
        }
    return ChatCacheStore(temporary.newFolder(), dispatcher) { file ->
        Room.databaseBuilder(
                ApplicationProvider.getApplicationContext(),
                ChatCacheDatabase::class.java,
                file.path,
            )
            .setDriver(driver)
            .setQueryCoroutineContext(dispatcher)
            .build()
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal abstract class ChatListModelTestFixture {
    @get:Rule val temporary = TemporaryFolder()
    private val caches = mutableListOf<ChatCacheStore>()

    protected fun cache(directory: File, dispatcher: CoroutineDispatcher = Dispatchers.IO) =
        ChatCacheStore(ApplicationProvider.getApplicationContext(), directory, dispatcher).also {
            caches += it
        }

    @After fun closeCaches() = runBlocking { caches.forEach { it.close() } }

    protected fun execute(root: File, sql: String) {
        BundledSQLiteDriver().open(root.resolve("chats.db").path).use { connection ->
            connection.prepare(sql).use { it.step() }
        }
    }

    protected val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
    protected val json = Json { ignoreUnknownKeys = true }

    protected fun historyCheckpoint(id: String) =
        HistoryCheckpoint(
            id,
            listOf(HistoryEvent.decode(historyEventWire(thread = id))),
            HistoryCursor(HISTORY_LAST_EVENT, 37),
        )

    protected fun page(seq: Long = 17) =
        json.decodeFromString<ChatEvents>(
            """{"events":[${chatEventWire(seq = seq)}],"hasMore":false}""",
        )

    protected fun page(events: List<String>) =
        json.decodeFromString<ChatEvents>(
            """{"events":[${events.joinToString(",")}],"hasMore":false}""",
        )

    protected open inner class Service : TestChatService() {
        var listRead: suspend () -> ChatEvents = { page() }
        var statusRead: suspend () -> Indicators = {
            Indicators(mapOf(CHAT_PERSONAL to IndicatorsThreadsValue.UNREAD), emptyMap())
        }

        override suspend fun chatSnapshot() =
            json.decodeFromString<ChatSnapshot>(
                """{"chatThreads":[],"latestEventId":null,"latestSeqId":null}""",
            )

        override suspend fun chatEvents(since: Long?) = listRead()

        override suspend fun indicators() = statusRead()
    }

    protected inner class ArchiveService : Service() {
        private val events =
            mutableListOf(
                17L to chatEventWire(),
                18L to
                    chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 18,
                        thread = CHAT_IN_PROJECT,
                        title = "Second chat",
                    ),
            )
        var beforeArchive: suspend (String) -> Unit = {}
        var beforeUnarchive: suspend () -> Unit = {}
        var afterUnarchive: () -> Unit = {}
        var beforeEvents: suspend () -> Unit = {}

        override suspend fun chatEvents(since: Long?): ChatEvents {
            beforeEvents()
            return page(events.filter { it.first > (since ?: 0) }.map { it.second })
        }

        override suspend fun setArchived(threadId: String, archived: Boolean, eventId: String) {
            if (archived) beforeArchive(threadId) else beforeUnarchive()
            val seq = events.last().first + 1
            events.add(
                seq to
                    chatEventWire(
                        id = eventId,
                        seq = seq,
                        thread = threadId,
                        kind = if (archived) "archived" else "unarchived",
                    ),
            )
            if (!archived) afterUnarchive()
        }
    }

    internal suspend fun <T> ChatCacheStore.withLease(
        block: suspend (ChatCacheStore.Lease) -> T,
    ): T = open(identity) { true }.use { block(it) }

    internal fun unreadIndicators(thread: String = CHAT_PERSONAL, at: String = CHAT_DATE) =
        Indicators(mapOf(thread to IndicatorsThreadsValue.UNREAD), mapOf(thread to at))

    internal fun projectEvent(
        kind: ProjectEventsEventsItemKind = ProjectEventsEventsItemKind.RENAMED,
        name: String? = null,
        id: String = CHAT_EVENT,
        seqId: Long = 1,
        projectId: String = CHAT_PROJECT,
        archived: Boolean? = null,
        lastArchivedAt: String? = null,
        sortOrder: String? = null,
    ) =
        ProjectEventsEventsItem(
            id = id,
            seqId = seqId,
            projectId = projectId,
            kind = kind,
            name = name,
            archived = archived,
            lastArchivedAt = lastArchivedAt,
            createdAt = CHAT_DATE,
            sortOrder = sortOrder,
        )

    internal fun createModel(
        store: ViewModelStore,
        service: ChatListService,
        chatCache: ChatCacheStore,
        dispatcher: CoroutineDispatcher,
        workspace: WorkspaceIdentity = identity,
        authorized: () -> Boolean = { true },
        onFailure: (Exception) -> Unit = {},
        realtime: TestRealtimeService? = null,
        monotonicMillis: () -> Long = MemorySnapshotClock::nowMillis,
        wallMillis: () -> Long = System::currentTimeMillis,
        onNotificationsMayBeRead: ((Long) -> Unit)? = null,
    ): ChatListModel =
        ViewModelProvider(
            store,
            viewModelFactory {
                initializer {
                    ChatListModel(
                        service,
                        chatCache,
                        workspace,
                        authorized,
                        onFailure,
                        dispatcher,
                        realtime,
                        monotonicMillis = monotonicMillis,
                        wallMillis = wallMillis,
                        onNotificationsMayBeRead = onNotificationsMayBeRead,
                    )
                }
            },
        )[ChatListModel::class.java]

    internal suspend fun TestScope.withMainDispatcher(
        vararg stores: ViewModelStore,
        onFinally: suspend () -> Unit = {},
        afterClear: suspend () -> Unit = {},
        block: suspend (TestDispatcher) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            block(dispatcher)
        } finally {
            onFinally()
            stores.forEach { it.clear() }
            afterClear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    protected suspend fun TestScope.withCatchUpModel(
        service: ChatListService,
        realtime: TestRealtimeService? = null,
        authorized: () -> Boolean = { true },
        chatCache: ChatCacheStore? = null,
        wallMillis: () -> Long = System::currentTimeMillis,
        onNotificationsMayBeRead: ((Long) -> Unit)? = null,
        onFailure: (Exception) -> Unit = {},
        exercise: suspend (ChatListModel) -> Unit,
    ) {
        val store = ViewModelStore()
        withMainDispatcher(store) { dispatcher ->
            exercise(
                createModel(
                    store,
                    service,
                    chatCache ?: cache(temporary.newFolder(), dispatcher),
                    dispatcher,
                    authorized = authorized,
                    onFailure = onFailure,
                    realtime = realtime,
                    monotonicMillis = { testScheduler.currentTime },
                    wallMillis = wallMillis,
                    onNotificationsMayBeRead = onNotificationsMayBeRead,
                ),
            )
        }
    }

    internal suspend fun TestScope.withRefreshedModel(
        service: ChatListService,
        settle: Boolean = false,
        realtime: TestRealtimeService? = null,
        authorized: () -> Boolean = { true },
        chatCache: ChatCacheStore? = null,
        wallMillis: () -> Long = System::currentTimeMillis,
        onNotificationsMayBeRead: ((Long) -> Unit)? = null,
        onFailure: (Exception) -> Unit = {},
        exercise: suspend (ChatListModel) -> Unit,
    ) =
        withCatchUpModel(
            service,
            realtime,
            authorized,
            chatCache,
            wallMillis,
            onNotificationsMayBeRead,
            onFailure,
        ) { model ->
            model.refresh()
            if (settle) advanceUntilIdle() else runCurrent()
            exercise(model)
        }

    protected fun unreadModel(
        store: ViewModelStore,
        cache: ChatCacheStore,
        service: Service,
        dispatcher: CoroutineDispatcher,
        wallMillis: () -> Long,
    ) = createModel(store, service, cache, dispatcher, wallMillis = wallMillis)

    protected fun pinnedEvents(
        vararg threads: String,
        pinOrder: (Int) -> String = { "a0" },
    ): List<String> {
        fun id(seq: Long) = "${seq.toString().padStart(8, '0')}-0000-4000-8000-000000000000"
        return threads.flatMapIndexed { index, thread ->
            val created = 17L + 2 * index
            val pinned = created + 1
            listOf(
                chatEventWire(id = id(created), seq = created, thread = thread),
                chatEventWire(
                    id = id(pinned),
                    seq = pinned,
                    thread = thread,
                    kind = "pinned",
                    extra = ""","pinOrder":"${pinOrder(index)}"""",
                ),
            )
        }
    }

    protected suspend fun TestScope.withCachedProjectRename(
        service: HeldProjectRenameService,
        exercise: suspend (ChatListModel, ChatCacheStore) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = temporary.newFolder()
        val diskCache = cache(root, dispatcher)
        diskCache.withLease {
            val project = ConfirmedProject(CHAT_PROJECT, "Before", CHAT_DATE, CHAT_DATE)
            assertTrue(
                it.saveProjects(ProjectCheckpoint(ProjectArchive(listOf(project), null, 0)), 100),
            )
        }
        withRefreshedModel(service, chatCache = cache(root, dispatcher), settle = true) { model ->
            assertEquals(1, service.projectReads)
            assertEquals(ChatListSource.Cache, model.uiState.value.projectsSource)
            assertTrue(model.uiState.value.canRenameProject(CHAT_PROJECT))
            exercise(model, diskCache)
        }
    }

    protected inner class ProjectOrganizationService(
        private val additionalProjectId: String? = null,
    ) : Service() {
        private val events =
            mutableListOf(
                17L to chatEventWire(),
                18L to
                    chatEventWire(
                        id = "00000018-0000-4000-8000-000000000000",
                        seq = 18,
                        thread = CHAT_IN_PROJECT,
                        extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                    ),
                19L to
                    chatEventWire(
                        id = "00000019-0000-4000-8000-000000000000",
                        seq = 19,
                        kind = "pinned",
                        extra = ",\"pinOrder\":\"a0\"",
                    ),
                20L to
                    chatEventWire(
                        id = "00000020-0000-4000-8000-000000000000",
                        seq = 20,
                        thread = CHAT_IN_PROJECT,
                        kind = "pinned",
                        extra = ",\"pinOrder\":\"a2\"",
                    ),
            )
        private val projectEvents = mutableListOf<ProjectEventsEventsItem>()
        var chatReadUnavailable = false
        var projectReadUnavailable = false
        val moveIds = mutableListOf<String>()
        val deleteIds = mutableListOf<String>()
        val archiveIds = mutableListOf<String>()
        var moveResponse: suspend (String, String?, String) -> Unit = { _, _, _ ->
            error("Unexpected move")
        }
        var deleteResponse: suspend (String) -> Unit = { error("Unexpected deletion") }
        var archiveResponse: suspend (Boolean, String) -> Unit = { _, _ ->
            error("Unexpected archive")
        }

        override suspend fun indicators() =
            Indicators(mapOf(CHAT_IN_PROJECT to IndicatorsThreadsValue.ACTIVE), emptyMap())

        override suspend fun chatEvents(since: Long?): ChatEvents {
            if (chatReadUnavailable) throw ApiFailure.Http(503, null, null, null)
            return page(events.filter { it.first > (since ?: 0) }.map { it.second })
        }

        override suspend fun projectSnapshot() =
            ProjectSnapshotVariant1(
                listOfNotNull(
                    ProjectSnapshotVariant1ProjectsItem(
                        CHAT_PROJECT,
                        "Research",
                        CHAT_DATE,
                        CHAT_DATE,
                    ),
                    additionalProjectId?.let {
                        ProjectSnapshotVariant1ProjectsItem(it, "Operations", CHAT_DATE, CHAT_DATE)
                    },
                ),
                null,
                0,
            )

        override suspend fun projectEvents(since: Long): ProjectEvents {
            if (projectReadUnavailable) throw ApiFailure.Http(503, null, null, null)
            return ProjectEvents(projectEvents.filter { it.seqId > since }, false)
        }

        override suspend fun moveThreadToProject(
            threadId: String,
            projectId: String?,
            eventId: String,
        ) {
            moveIds += eventId
            moveResponse(threadId, projectId, eventId)
        }

        override suspend fun deleteProject(projectId: String, eventId: String) {
            assertTrue(projectId == CHAT_PROJECT || projectId == additionalProjectId)
            deleteIds += eventId
            deleteResponse(eventId)
        }

        override suspend fun setProjectArchived(
            projectId: String,
            archived: Boolean,
            eventId: String,
        ) {
            assertTrue(projectId == CHAT_PROJECT || projectId == additionalProjectId)
            archiveIds += eventId
            archiveResponse(archived, eventId)
        }

        override suspend fun renameProject(
            projectId: String,
            name: String,
            eventId: String,
        ): ConfirmedProject = throw ApiFailure.Http(503, null, null, null)

        fun publishMembership(thread: String, project: String?, event: String) {
            val sequence = events.last().first + 1
            val target = project?.let { "\"$it\"" } ?: "null"
            events +=
                sequence to
                    chatEventWire(
                        id = event,
                        seq = sequence,
                        thread = thread,
                        kind = "project_updated",
                        extra = ",\"projectId\":$target",
                    )
        }

        fun publishProjectRename(name: String, event: String) {
            projectEvents +=
                projectEvent(id = event, seqId = projectEvents.size.toLong() + 1, name = name)
        }

        fun publishProjectArchived(archived: Boolean, event: String, name: String = "Research") {
            projectEvents +=
                projectEvent(
                    id = event,
                    seqId = projectEvents.size.toLong() + 1,
                    name = name,
                    archived = archived,
                    lastArchivedAt = if (archived) CHAT_DATE else null,
                )
        }

        fun publishDeletion(event: String, projectId: String = CHAT_PROJECT) {
            projectEvents +=
                projectEvent(
                    kind = ProjectEventsEventsItemKind.DELETED,
                    id = event,
                    seqId = projectEvents.size.toLong() + 1,
                    projectId = projectId,
                )
            if (projectId == CHAT_PROJECT) {
                publishMembership(CHAT_IN_PROJECT, null, "00000021-0000-4000-8000-000000000000")
            }
        }
    }

    protected inner class HeldProjectRenameService(
        initialRead: CompletableDeferred<Unit>? = null,
        private val projectName: String = "Before",
    ) : Service() {
        var response = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        var projectReads = 0
        var nextProjectRead = initialRead
        var projectSnapshots = 0
        var collectionUnavailable = false
        var receipt: ProjectEventsEventsItem? = null
        var responseName: String? = null

        override suspend fun projectSnapshot(): ProjectSnapshotVariant1 {
            projectSnapshots++
            return ProjectSnapshotVariant1(
                listOf(
                    ProjectSnapshotVariant1ProjectsItem(
                        CHAT_PROJECT,
                        projectName,
                        CHAT_DATE,
                        CHAT_DATE,
                    ),
                ),
                latestEventId = null,
                latestSeqId = 0,
            )
        }

        override suspend fun projectEvents(since: Long): ProjectEvents {
            projectReads++
            if (collectionUnavailable) throw ApiFailure.Http(404, null, null, null)
            val result = ProjectEvents(listOfNotNull(receipt?.takeIf { it.seqId > since }), false)
            val read = nextProjectRead
            nextProjectRead = null
            read?.await()
            return result
        }

        override suspend fun renameProject(
            projectId: String,
            name: String,
            eventId: String,
        ): ConfirmedProject {
            sent += eventId
            response.await()
            return ConfirmedProject(projectId, responseName ?: name, CHAT_DATE, CHAT_DATE, "a0")
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListModelTest : ChatListModelTestFixture() {
    @Test
    fun aRemoteDeletionClearsTheOpenChatAndItsPosition() = runTest {
        checkRemovalOnRefresh(localRequest = false)
    }

    @Test
    fun theFeedCanConfirmADeletionBeforeTheRequestReturns() = runTest {
        checkRemovalOnRefresh(localRequest = true)
    }

    private suspend fun TestScope.checkRemovalOnRefresh(localRequest: Boolean) {
        var snapshot: ChatSnapshot? = null
        var deletion: String? = null
        val response = CompletableDeferred<Unit>()
        val service =
            object : Service() {
                override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                    HistoryPage(emptyList(), cursor, false)

                override suspend fun chatSnapshot() = snapshot ?: super.chatSnapshot()

                override suspend fun chatArchive(url: String) = ChatArchive(emptyList())

                override suspend fun chatEvents(since: Long?) =
                    when {
                        since == null -> page()
                        since == 17L && snapshot != null -> throw httpError(410)
                        since < 19 -> page(listOfNotNull(deletion))
                        else -> page(emptyList())
                    }

                override suspend fun deleteThread(threadId: String, eventId: String) {
                    deletion = chatEventWire(id = eventId, seq = 19, kind = "deleted")
                    response.await()
                }
            }
        val root = temporary.newFolder()
        val disk = cache(root, StandardTestDispatcher(testScheduler))
        val position = ConversationAnchor("event", 24f)
        withRefreshedModel(service, chatCache = disk, settle = true) { model ->
            model.cache.saveHistory(historyCheckpoint(CHAT_PERSONAL), 1234)
            model.cache.saveReadingAnchor(CHAT_PERSONAL, position)
            model.cache.saveReadingAnchor(CHAT_IN_PROJECT, position)
            model.history.open(model.state.threads.single())
            assertNotNull(model.history.uiState.first { it.phase == HistoryPhase.Ready }.transcript)
            assertEquals(position, model.history.restoreReadingAnchor(CHAT_PERSONAL))
            try {
                if (localRequest) {
                    assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Delete))
                    runCurrent()
                    assertNotNull(deletion)
                } else {
                    // A snapshot omits hidden chats without revoking access.
                    snapshot =
                        ChatSnapshotVariant1(
                            "https://fixture.test/archive",
                            60,
                            HISTORY_LAST_EVENT,
                            18,
                        )
                    model.refreshList()
                    advanceUntilIdle()
                    assertTrue(model.state.threads.isEmpty())
                    deletion = chatEventWire(id = CHAT_PROJECT, seq = 19, kind = "deleted")
                }
                assertNotNull(model.history.uiState.value.transcript)
                assertEquals(position, model.history.restoreReadingAnchor(CHAT_PERSONAL))
                model.refreshList()
                advanceUntilIdle()
                assertTrue(model.state.threads.isEmpty())
                assertNull(model.history.uiState.value.transcript)
                assertNull(model.history.restoreReadingAnchor(CHAT_PERSONAL))
            } finally {
                response.complete(Unit)
            }
            advanceUntilIdle()
        }
        disk.close()
        cache(root, StandardTestDispatcher(testScheduler)).withLease {
            assertNull(it.loadHistory(CHAT_PERSONAL))
            assertNull(it.loadReadingAnchor(CHAT_PERSONAL))
            assertEquals(position, it.loadReadingAnchor(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun aFailedRenameAllowsANewSaveBeforeTheOriginalEventArrives() = runTest {
        val latest = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        var reads = 0
        var tail = page(emptyList())
        val service =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    reads++
                    return if (since == null) page() else tail
                }

                override suspend fun renameThread(
                    threadId: String,
                    title: String,
                    eventId: String,
                ) {
                    writes += eventId
                    if (writes.size == 1) throw httpError(503)
                    latest.await()
                }
            }
        withRefreshedModel(service) { model ->
            val originalReads = reads
            val first = checkNotNull(model.renameThread(CHAT_PERSONAL, "First title"))
            runCurrent()
            val failed = model.state
            assertEquals("Personal chat", failed.threads.single().title)
            assertEquals(ChatRowAction.Rename, failed.failedRowAction?.action)
            assertTrue(failed.pendingRowActions.isEmpty())
            assertEquals(originalReads, reads)
            assertEquals(listOf(first.eventId), writes)

            val second = checkNotNull(model.renameThread(CHAT_PERSONAL, "Second title"))
            runCurrent()
            assertNotEquals(first.eventId, second.eventId)
            assertEquals(listOf(first.eventId, second.eventId), writes)
            tail =
                page(
                    listOf(
                        chatEventWire(first.eventId, 18, kind = "renamed", title = "First title"),
                    ),
                )
            model.refreshList()
            runCurrent()
            val synced = model.state
            assertEquals("First title", synced.threads.single().title)
            assertNull(synced.confirmedRenameIds[CHAT_PERSONAL])
            assertEquals(ChatRowAction.Rename, synced.pendingRowActions[CHAT_PERSONAL])

            latest.complete(Unit)
            runCurrent()
            val accepted = model.state
            assertEquals("Second title", accepted.threads.single().title)
            assertEquals(second.eventId, accepted.confirmedRenameIds[CHAT_PERSONAL])
            assertNull(accepted.failedRowAction)
        }
    }

    @Test
    fun chatRenameKeepsItsReceiptUntilAnEarlierSnapshotReadFinishes() = runTest {
        val write = CompletableDeferred<Unit>()
        val earlierRead = CompletableDeferred<Unit>()
        val readback = CompletableDeferred<Unit>()
        val initialRows = replayChats(checkpointOf(page()))
        val earlierSnapshot =
            ChatSnapshotVariant1("https://fixture.test/earlier", 60, HISTORY_LAST_EVENT, 18)
        val laterSnapshot = ChatSnapshotVariant1("https://fixture.test/later", 60, seqId(20), 20)
        var snapshotReads = 0
        var earlierTailRead = false
        val service =
            object : Service() {
                override suspend fun chatSnapshot() =
                    when (++snapshotReads) {
                        1 -> super.chatSnapshot()
                        2 -> earlierSnapshot
                        else -> readback.await().let { laterSnapshot }
                    }

                override suspend fun chatArchive(url: String) =
                    ChatArchive(
                        listOf(
                            initialRows
                                .single()
                                .copy(
                                    title =
                                        if (url == earlierSnapshot.url) "Earlier remote title"
                                        else "Later title",
                                ),
                        ),
                    )

                override suspend fun chatEvents(since: Long?) =
                    when {
                        since == null -> page()
                        since == 18L && !earlierTailRead -> {
                            earlierTailRead = true
                            earlierRead.await()
                            page(emptyList())
                        }
                        since == 20L -> page(emptyList())
                        else -> throw httpError(410)
                    }

                override suspend fun renameThread(
                    threadId: String,
                    title: String,
                    eventId: String,
                ) = write.await()
            }
        withRefreshedModel(service, settle = true) { model ->
            assertNotNull(model.renameThread(CHAT_PERSONAL, "Receipt title"))
            model.refreshList()
            runCurrent()
            assertTrue(earlierTailRead)
            write.complete(Unit)
            runCurrent()
            assertEquals("Receipt title", model.state.threads.single().title)
            earlierRead.complete(Unit)
            runCurrent()
            assertEquals("Receipt title", model.state.threads.single().title)
            assertEquals(ChatReadPhase.Loading, model.state.listPhase)
            readback.complete(Unit)
            advanceUntilIdle()
            assertEquals("Later title", model.state.threads.single().title)
        }
    }

    @Test
    fun confirmedChatRenameKeepsANewerWritePendingOnLateRejection() = runTest {
        val firstResponse = CompletableDeferred<Unit>()
        val secondResponse = CompletableDeferred<Unit>()
        var event: String? = null
        val service =
            object : Service() {
                override suspend fun chatEvents(since: Long?) =
                    when {
                        since == null -> page()
                        since < 18 -> page(listOfNotNull(event))
                        else -> page(emptyList())
                    }

                override suspend fun renameThread(
                    threadId: String,
                    title: String,
                    eventId: String,
                ) = if (title == "First title") firstResponse.await() else secondResponse.await()
            }
        withRefreshedModel(service, settle = true) { model ->
            val first = checkNotNull(model.renameThread(CHAT_PERSONAL, "First title"))
            runCurrent()
            event = chatEventWire(first.eventId, 18, kind = "renamed", title = first.name)
            model.refreshList()
            advanceUntilIdle()
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])

            val second = checkNotNull(model.renameThread(CHAT_PERSONAL, "Second title"))
            runCurrent()
            firstResponse.completeExceptionally(httpError(400))
            runCurrent()
            val pending = model.state
            assertEquals(ChatRowAction.Rename, pending.pendingRowActions[CHAT_PERSONAL])
            assertEquals(first.name, pending.threads.single().title)
            assertNull(pending.failedRowAction)

            secondResponse.complete(Unit)
            advanceUntilIdle()
            val confirmed = model.state
            assertEquals(second.eventId, confirmed.confirmedRenameIds[CHAT_PERSONAL])
            assertEquals(second.name, confirmed.threads.single().title)
            assertNull(confirmed.pendingRowActions[CHAT_PERSONAL])
        }
    }

    @Test
    fun sendReceiptKeepsActivityUntilTheSortEventOrAnExplicitReconciliation() = runTest {
        val service =
            Service().apply { listRead = { page(listOf(chatEventWire(), laterChatEvent())) } }
        val pending = pendingOutgoing()
        withRefreshedModel(service, settle = true) { model ->
            val baseline = model.state.threadIds()
            assertEquals(listOf(CHAT_IN_PROJECT, CHAT_PERSONAL), baseline)
            val older = CompletableDeferred<Unit>()
            val afterSend = CompletableDeferred<Unit>()
            var reads = 0
            service.listRead = {
                if (++reads == 1) older.await() else afterSend.await()
                page(emptyList())
            }
            model.showOutgoingActivity(pending)
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            model.refreshList()
            runCurrent()
            model.acknowledgeOutgoingActivity(pending)
            model.refreshAfterSend(pending.threadId)
            older.complete(Unit)
            runCurrent()
            assertEquals(2, reads)
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            afterSend.complete(Unit)
            advanceUntilIdle()
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            model.refresh()
            advanceUntilIdle()
            assertEquals(baseline, model.state.threadIds())

            model.showOutgoingActivity(pending)
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            model.refreshAfterSendFailure(pending, rejected = true)
            assertEquals(baseline, model.state.threadIds())
            advanceUntilIdle()

            model.showOutgoingActivity(pending)
            model.refreshAfterSendFailure(pending, rejected = false)
            advanceUntilIdle()
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            service.listRead = {
                page(
                    listOf(
                        chatEventWire(
                            id = checkNotNull(pending.send.chatThreadSortEventId),
                            seq = 19,
                            kind = "sort_touched",
                        ),
                    ),
                )
            }
            model.refreshList()
            advanceUntilIdle()
            // The matching event is authoritative even when its server position differs.
            assertEquals(baseline, model.state.threadIds())
            model.showOutgoingActivity(pending)
            assertEquals(baseline, model.state.threadIds())
        }
    }

    @Test
    fun sendOrderReconciliationSurvivesBackoffAndFailedReads() = runTest {
        val other = laterChatEvent()
        val pending = pendingOutgoing()
        for (requestDuringBackoff in listOf(false, true)) {
            val service = Service().apply { listRead = { page(listOf(chatEventWire(), other)) } }
            withRefreshedModel(service) { model ->
                val baseline = model.state.threadIds()
                assertEquals(listOf(CHAT_IN_PROJECT, CHAT_PERSONAL), baseline)
                model.showOutgoingActivity(pending)
                model.acknowledgeOutgoingActivity(pending)
                var reads = 0
                service.listRead = {
                    if (++reads == 1) throw httpError(503)
                    page(emptyList())
                }
                if (requestDuringBackoff) model.refreshList() else model.refresh()
                runCurrent()
                assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
                if (requestDuringBackoff) model.refresh()
                advanceTimeBy(2_999)
                assertEquals(1, reads)
                assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
                advance(1)
                assertEquals(2, reads)
                assertEquals(baseline, model.state.threadIds())

                model.showOutgoingActivity(pending)
                model.acknowledgeOutgoingActivity(pending)
                model.refreshList()
                runCurrent()
                assertEquals(CHAT_PERSONAL, model.state.threads.first().id)

                val held = CompletableDeferred<Unit>()
                service.listRead = {
                    held.await()
                    page(emptyList())
                }
                model.refresh()
                runCurrent()
                model.showOutgoingActivity(pending)
                held.complete(Unit)
                runCurrent()
                assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            }
        }
    }

    @Test
    fun archiveReadbackUsesItsRetryAfterForTheNextListAttempt() = runTest {
        val source = ArchiveService()
        withRefreshedModel(source) { model ->
            val startedAt = testScheduler.currentTime
            val reads = mutableListOf<Long>()
            source.beforeEvents = {
                reads.add(testScheduler.currentTime - startedAt)
                when (reads.size) {
                    1 -> throw httpError(503, retryAfterSeconds = 30)
                    2 -> throw httpError(503, retryAfterSeconds = 1)
                    else -> Unit
                }
            }
            model.refreshList()
            runCurrent()
            assertEquals(listOf(0L), reads)

            advanceTimeBy(1_000)
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Archive))
            runCurrent()
            assertEquals(listOf(0L, 1_000L), reads)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)

            advance(999)
            assertEquals(listOf(0L, 1_000L), reads)
            advance(1)
            assertEquals(listOf(0L, 1_000L, 2_000L), reads)
            assertTrue(model.state.confirmedThread(CHAT_PERSONAL).archived)
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)

            advance(28_000)
            assertEquals(listOf(0L, 1_000L, 2_000L), reads)
        }
    }

    @Test
    fun restoredAcceptedChatWaitsForTheListWhenDetailConfirmsItExists() = runTest {
        val detail = CompletableDeferred<ThreadDetail>()
        var detailReads = 0
        val preview = ProvisionalChat(CHAT_IN_PROJECT, CHAT_PROJECT)
        val service =
            object : Service() {
                override suspend fun threadDetail(threadId: String): ThreadDetail {
                    assertEquals(preview.threadId, threadId)
                    if (++detailReads == 1) throw httpError(503)
                    return detail.await()
                }
            }
        withRefreshedModel(service) { model ->
            model.retainAcceptedNewChats(listOf(preview), restored = true)
            runCurrent()
            assertEquals(listOf(preview), model.state.acceptedNewChats)

            service.listRead = { page(emptyList()) }
            model.refreshList()
            runCurrent()
            model.refreshList()
            runCurrent()
            assertEquals(2, detailReads)
            detail.complete(ThreadDetail(null))
            runCurrent()
            assertEquals(listOf(preview), model.state.acceptedNewChats)

            service.listRead = {
                page(
                    listOf(
                        chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, thread = preview.threadId),
                    ),
                )
            }
            model.refreshList()
            runCurrent()
            assertTrue(model.state.threads.any { it.id == preview.threadId })
            assertTrue(model.state.acceptedNewChats.isEmpty())
            assertEquals(2, detailReads)
        }
    }

    @Test
    fun replacementDuringDetailReadRechecksAnUnmatchedAcceptedChat() = runTest {
        val previousDetail = CompletableDeferred<ThreadDetail>()
        val replacementDetail = CompletableDeferred<ThreadDetail>()
        val preview = ProvisionalChat(CHAT_IN_PROJECT, CHAT_PROJECT)
        var replacement: ChatSnapshot? = null
        var detailReads = 0
        val service =
            object : Service() {
                override suspend fun chatSnapshot() = replacement ?: super.chatSnapshot()

                override suspend fun chatArchive(url: String) = ChatArchive(emptyList())

                override suspend fun chatEvents(since: Long?) =
                    when (since) {
                        null -> page()
                        17L -> throw httpError(410)
                        40L -> page(emptyList())
                        else -> error("Unexpected cursor $since")
                    }

                override suspend fun threadDetail(threadId: String): ThreadDetail {
                    assertEquals(preview.threadId, threadId)
                    return if (++detailReads == 1) previousDetail.await()
                    else replacementDetail.await()
                }
            }
        val root = temporary.newFolder()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val disk = cache(root, dispatcher)
        val position = ConversationAnchor(HISTORY_LAST_EVENT, 12f)
        withRefreshedModel(service, chatCache = disk) { model ->
            assertEquals(listOf(CHAT_PERSONAL), model.state.threadIds())
            val id = preview.threadId
            model.cache.saveHistory(historyCheckpoint(id), 1234)
            model.cache.saveReadingAnchor(id, position)
            model.cache.saveReadingAnchor(CHAT_PERSONAL, position)
            model.retainAcceptedNewChats(listOf(preview), restored = true)
            runCurrent()
            assertEquals(1, detailReads)

            replacement =
                ChatSnapshotVariant1("https://fixture.test/archive", 60, HISTORY_LAST_EVENT, 40)
            model.refreshList()
            runCurrent()
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertTrue(model.state.threads.isEmpty())
            assertEquals(listOf(preview), model.state.acceptedNewChats)
            assertEquals(1, detailReads)

            previousDetail.complete(ThreadDetail(null))
            runCurrent()
            assertEquals(listOf(preview), model.state.acceptedNewChats)
            assertEquals(2, detailReads)
            assertNotNull(model.cache.loadHistory(id))
            assertEquals(position, model.history.restoreReadingAnchor(id))

            replacementDetail.completeExceptionally(httpError(404))
            runCurrent()
            assertTrue(model.state.acceptedNewChats.isEmpty())
            assertNull(model.history.restoreReadingAnchor(id))
        }
        disk.close()
        cache(root, dispatcher).withLease {
            assertNull(it.loadHistory(preview.threadId))
            assertNull(it.loadReadingAnchor(preview.threadId))
            assertEquals(position, it.loadReadingAnchor(CHAT_PERSONAL))
        }
    }

    @Test
    fun aNewerDetailCheckSupersedesOnlyAnOlderDetailDenial() = runTest {
        val started = CompletableDeferred<Unit>()
        val response = CompletableDeferred<ThreadDetail>()
        val source =
            object : Service() {
                override suspend fun threadDetail(threadId: String) =
                    if (started.complete(Unit)) response.await() else ThreadDetail(null)
            }
        withCatchUpModel(source) { model ->
            val id = CHAT_IN_PROJECT
            val history = historyCheckpoint(id)
            model.cache.saveHistory(history, 1234)
            val warming = model.cache.warmBaselineFor(id)
            val earlier = async { model.acceptedChatIsMissing(id) }
            started.await()
            assertEquals(false, model.acceptedChatIsMissing(id))
            response.completeExceptionally(httpError(404))
            assertNull(earlier.await())
            assertEquals(history, model.cache.loadHistory(id)?.checkpoint)
            model.history.denyWarmRead(warming)
            assertNull(model.cache.loadHistory(id))
        }
    }

    @Test
    fun acceptedChatMissingCheckReturnsTrueWhileHistoryDeletionIsRunning() = runTest {
        val source =
            object : Service() {
                override suspend fun threadDetail(threadId: String): ThreadDetail =
                    throw httpError(404)
            }
        withCatchUpModel(source) { model ->
            val id = CHAT_IN_PROJECT
            model.cache.saveHistory(historyCheckpoint(id), 1234)
            // forgetDeletedHistory registers the running removal synchronously before yielding IO.
            model.history.forgetDeletedHistory(id)
            val missing =
                async(start = CoroutineStart.UNDISPATCHED) { model.acceptedChatIsMissing(id) }
            assertEquals(true, missing.await())
            advanceUntilIdle()
            assertNull(model.cache.loadHistory(id))
        }
    }

    @Test
    fun acceptedChatMissingCheckReturnsTrueWhenDeletionArrivesInFlight() = runTest {
        val started = CompletableDeferred<Unit>()
        val response = CompletableDeferred<ThreadDetail>()
        val source =
            object : Service() {
                override suspend fun threadDetail(threadId: String): ThreadDetail {
                    started.complete(Unit)
                    return response.await()
                }
            }
        withCatchUpModel(source) { model ->
            val id = CHAT_IN_PROJECT
            model.cache.saveHistory(historyCheckpoint(id), 1234)
            val missing = async { model.acceptedChatIsMissing(id) }
            started.await()
            model.history.forgetDeletedHistory(id)
            response.completeExceptionally(httpError(404))
            assertEquals(true, missing.await())
            advanceUntilIdle()
            assertNull(model.cache.loadHistory(id))
        }
    }

    @Test
    fun detailAccessSupersessionRespectsDeletionBoundaries() = runTest {
        val responses = ArrayDeque<CompletableDeferred<ThreadDetail>>()
        val started = ArrayDeque<CompletableDeferred<Unit>>()
        val historyResponses = ArrayDeque<CompletableDeferred<HistoryPage>>()
        val historyStarted = ArrayDeque<CompletableDeferred<Unit>>()
        fun enqueueDetail() =
            (CompletableDeferred<Unit>() to CompletableDeferred<ThreadDetail>()).also {
                started.addLast(it.first)
                responses.addLast(it.second)
            }
        fun enqueueHistory() =
            (CompletableDeferred<Unit>() to CompletableDeferred<HistoryPage>()).also {
                historyStarted.addLast(it.first)
                historyResponses.addLast(it.second)
            }
        val source =
            object : Service() {
                override suspend fun threadDetail(threadId: String): ThreadDetail {
                    started.removeFirst().complete(Unit)
                    return responses.removeFirst().await()
                }

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    historyStarted.removeFirst().complete(Unit)
                    return historyResponses.removeFirst().await()
                }
            }
        withCatchUpModel(source) { model ->
            val id = CHAT_IN_PROJECT
            val history = historyCheckpoint(id)
            val sync = ConversationHistorySync(source, UnconfinedTestDispatcher(testScheduler))

            // A newer detail 200 started during an active deletion supersedes an older detail 404.
            val (s1, r1) = enqueueDetail()
            val (s2, r2) = enqueueDetail()
            model.history.forgetDeletedHistory(id)
            val olderDuringDelete =
                async(start = CoroutineStart.UNDISPATCHED) { model.acceptedChatIsMissing(id) }
            val newerDuringDelete =
                async(start = CoroutineStart.UNDISPATCHED) { model.acceptedChatIsMissing(id) }
            s1.await()
            s2.await()
            r2.complete(ThreadDetail(null))
            assertEquals(false, newerDuringDelete.await())
            r1.completeExceptionally(httpError(404))
            assertNull(olderDuringDelete.await())
            advanceUntilIdle()

            // A newer background history 200 started during an active deletion also supersedes
            // an older detail 404.
            val (ds, dr) = enqueueDetail()
            val (hs, hr) = enqueueHistory()
            model.history.forgetDeletedHistory(id)
            val detailBeforeHistory =
                async(start = CoroutineStart.UNDISPATCHED) { model.acceptedChatIsMissing(id) }
            val newerHistoryDuringDelete =
                async(start = CoroutineStart.UNDISPATCHED) {
                    model.history.readBackgroundHistory(id, sync, cached = history)
                }
            ds.await()
            hs.await()
            hr.complete(HistoryPage(emptyList(), history.cursor, false))
            assertEquals(history, newerHistoryDuringDelete.await())
            dr.completeExceptionally(httpError(404))
            assertNull(detailBeforeHistory.await())
            advanceUntilIdle()

            // Stale pre-deletion detail and history 200s retired by a later deletion cannot
            // suppress a 404.
            val (stale404S, stale404R) = enqueueDetail()
            val (stale200S, stale200R) = enqueueDetail()
            val (staleHistS, staleHistR) = enqueueHistory()
            val beforeDelete404 = async { model.acceptedChatIsMissing(id) }
            stale404S.await()
            val beforeDelete200 = async { model.acceptedChatIsMissing(id) }
            stale200S.await()
            val beforeDeleteHistory = async {
                model.history.readBackgroundHistory(id, sync, cached = history)
            }
            staleHistS.await()
            model.history.forgetDeletedHistory(id)
            stale200R.complete(ThreadDetail(null))
            assertEquals(false, beforeDelete200.await())
            staleHistR.complete(HistoryPage(emptyList(), history.cursor, false))
            assertEquals(history, beforeDeleteHistory.await())
            stale404R.completeExceptionally(httpError(404))
            assertEquals(true, beforeDelete404.await())
            advanceUntilIdle()

            // Foreground history confirmation still supersedes an older in-flight detail 404.
            val (fgS, fgR) = enqueueDetail()
            val beforeSaveHistory = async { model.acceptedChatIsMissing(id) }
            fgS.await()
            model.cache.saveHistory(history, 1234)
            fgR.completeExceptionally(httpError(404))
            assertNull(beforeSaveHistory.await())
            assertEquals(history, model.cache.loadHistory(id)?.checkpoint)
        }
    }

    @Test
    fun acceptedChatCheckClearsHistoryOnForbiddenButKeepsItOnServiceFailure() = runTest {
        var status = 503
        val source =
            object : Service() {
                override suspend fun threadDetail(threadId: String): ThreadDetail =
                    throw httpError(status)
            }
        withCatchUpModel(source) { model ->
            val id = CHAT_IN_PROJECT
            val history = historyCheckpoint(id)
            model.cache.saveHistory(history, 1234)
            assertNull(model.acceptedChatIsMissing(id))
            assertEquals(history, model.cache.loadHistory(id)?.checkpoint)
            status = 403
            // Forbidden revokes cached content without proving that the chat was deleted.
            assertNull(model.acceptedChatIsMissing(id))
            advanceUntilIdle()
            assertNull(model.cache.loadHistory(id))
        }
    }

    @Test
    fun createAndDeleteInOneCatchUpRetireTheAcceptedPreview() = runTest {
        val service = Service().apply { listRead = { page(listOf(chatEventWire())) } }
        withRefreshedModel(service, settle = true) { model ->
            val preview = ProvisionalChat(CHAT_IN_PROJECT, CHAT_PROJECT)
            model.retainAcceptedNewChats(listOf(preview))
            assertEquals(listOf(preview), model.state.acceptedNewChats)
            service.listRead = {
                page(
                    listOf(
                        chatEventWire(
                            id = "77777777-7777-4777-8777-777777777777",
                            seq = 18,
                            thread = preview.threadId,
                        ),
                        chatEventWire(
                            id = "88888888-8888-4888-8888-888888888888",
                            seq = 19,
                            thread = preview.threadId,
                            kind = "deleted",
                        ),
                    ),
                )
            }
            model.refreshList()
            advanceUntilIdle()
            assertEquals(listOf(CHAT_PERSONAL), model.state.threadIds())
            assertTrue(model.state.acceptedNewChats.isEmpty())

            // A receipt arriving after the canonical deletion cannot restore the preview.
            model.retainAcceptedNewChats(listOf(preview))
            assertTrue(model.state.acceptedNewChats.isEmpty())
        }
    }

    @Test
    fun nonCooperativeRetiredResponseCannotPublishOrOverwriteTheReplacementCache() = runTest {
        val oldStore = ViewModelStore()
        val newStore = ViewModelStore()
        val gate = CompletableDeferred<ChatEvents>()
        withMainDispatcher(oldStore, newStore, onFinally = { gate.complete(page()) }) { dispatcher
            ->
            val cache = cache(temporary.newFolder(), dispatcher)
            val oldService =
                Service().apply { listRead = { withContext(NonCancellable) { gate.await() } } }
            val old = createModel(oldStore, oldService, cache, dispatcher)
            old.refresh()
            runCurrent()
            oldStore.clear()
            val replacement =
                createModel(
                    newStore,
                    Service().apply { listRead = { page(23) } },
                    cache,
                    dispatcher,
                    workspace = identity.copy(sessionId = "new-session"),
                )
            replacement.refresh()
            advanceUntilIdle()
            assertEquals(ChatListSource.Network, replacement.state.source)
            gate.complete(page())
            advanceUntilIdle()
            assertNull(old.state.confirmedAt)
            assertEquals("Personal chat", replacement.state.threads.single().title)
            newStore.clear()
            cache.withLease { assertEquals(23L, checkNotNull(it.load()).checkpoint.cursor.seqId) }
        }
    }

    @Test
    fun cachedConfirmedDataIsExplicitWhileFreshNetworkIsHeldOrOffline() = runTest {
        val cache = cache(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<ChatEvents>()
        cache.withLease { it.save(checkpointOf(page()), 1234) }
        val service =
            Service().apply {
                listRead = { gate.await() }
                statusRead = { throw IOException("offline") }
            }
        withRefreshedModel(service, chatCache = cache) { model ->
            try {
                assertEquals(ChatListSource.Cache, model.state.source)
                assertEquals(1234L, model.state.confirmedAt)
                assertEquals("Personal chat", model.state.threads.single().title)
                assertEquals(
                    "Personal chat",
                    chatListGroups(model.state).last().threads.single().title,
                )
                gate.completeExceptionally(IOException("offline"))
                advanceUntilIdle()
                assertEquals(ChatReadPhase.Failed, model.state.listPhase)
                assertEquals(ChatListSource.Cache, model.state.source)
            } finally {
                gate.complete(page())
            }
        }
    }

    @Test
    fun cachedChatsStayInTheirScopeUntilProjectMetadataAndChatMembershipConverge() = runTest {
        val root = temporary.newFolder()
        val cache = cache(root, StandardTestDispatcher(testScheduler))
        val project = ConfirmedProject(CHAT_PROJECT, "Research", CHAT_DATE, CHAT_DATE)
        val cachedPage =
            page(
                listOf(
                    chatEventWire(),
                    chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 18,
                        thread = CHAT_IN_PROJECT,
                        extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                    ),
                ),
            )
        cache.withLease {
            it.save(checkpointOf(cachedPage), 100)
            it.saveProjects(ProjectCheckpoint(ProjectArchive(listOf(project), null, 0)), 100)
        }
        execute(root, "UPDATE project_snapshot SET payload = 'invalid JSON'")

        val projectResponse = CompletableDeferred<ProjectSnapshot>()
        val chatResponse = CompletableDeferred<ChatEvents>()
        var projectTail = EmptyProjectEvents
        val service =
            object : Service() {
                override suspend fun chatEvents(since: Long?) = chatResponse.await()

                override suspend fun projectSnapshot() = projectResponse.await()

                override suspend fun projectEvents(since: Long) = projectTail
            }
        withRefreshedModel(service, chatCache = cache) { model ->
            val cached = model.state
            assertEquals(ChatListSource.Cache, cached.source)
            assertEquals(ChatReadPhase.Loading, cached.projectsPhase)
            assertNull(cached.projectsSource)
            val (awaitingProject, outside) = chatListGroups(cached)
            assertNull(awaitingProject.project)
            assertEquals(CHAT_PROJECT, awaitingProject.projectId)
            assertEquals(CHAT_IN_PROJECT, awaitingProject.threads.single().id)
            assertEquals(CHAT_PERSONAL, outside.threads.single().id)

            projectResponse.complete(singleProjectSnapshot("Research"))
            runCurrent()
            val ready = model.state
            assertEquals(project, chatListGroups(ready).first().project)
            assertEquals(ChatListSource.Cache, ready.source)

            projectTail =
                ProjectEvents(
                    listOf(
                        projectEvent(
                            kind = ProjectEventsEventsItemKind.DELETED,
                            name = project.name,
                            id = "99999999-9999-4999-8999-999999999999",
                        ),
                    ),
                    false,
                )
            model.refreshMetadata()
            runCurrent()
            val afterDeletion = model.state
            assertEquals(ChatReadPhase.Ready, afterDeletion.projectsPhase)
            assertEquals(ChatListSource.Network, afterDeletion.projectsSource)
            assertEquals(awaitingProject, chatListGroups(afterDeletion).first())
            assertEquals(outside, chatListGroups(afterDeletion).last())

            chatResponse.complete(
                page(
                    listOf(
                        chatEventWire(
                            id = HISTORY_LAST_EVENT,
                            seq = 19,
                            thread = CHAT_IN_PROJECT,
                            kind = "project_updated",
                            extra = ",\"projectId\":null",
                        ),
                    ),
                ),
            )
            runCurrent()
            val detached = chatListGroups(model.state).single()
            assertNull(detached.projectId)
            assertEquals(
                setOf(CHAT_IN_PROJECT, CHAT_PERSONAL),
                detached.threads.map { it.id }.toSet(),
            )
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListUnreadModelTest : ChatListModelTestFixture() {
    @Test
    fun relaunchRestoresUnreadAndAnInFlightRefreshCannotUndoALocalRead() = runTest {
        val root = temporary.newFolder()
        val originalStore = ViewModelStore()
        val relaunchedStore = ViewModelStore()
        val initial =
            Indicators(
                mapOf(
                    CHAT_PERSONAL to IndicatorsThreadsValue.UNREAD,
                    CHAT_IN_PROJECT to IndicatorsThreadsValue.ACTIVE,
                ),
                mapOf(CHAT_PERSONAL to CHAT_DATE),
            )
        val stale = CompletableDeferred<Indicators>()
        val readback = CompletableDeferred<Indicators>()
        var indicatorReads = 0
        var readWrites = 0
        val service =
            object : Service() {
                    override suspend fun markRead(
                        threadId: String,
                        throughEventId: String?,
                    ): ReadState {
                        assertEquals(CHAT_PERSONAL, threadId)
                        readWrites++
                        return ReadState(CHAT_DATE)
                    }
                }
                .apply {
                    statusRead = {
                        when (++indicatorReads) {
                            1 -> initial
                            2 -> stale.await()
                            else -> readback.await()
                        }
                    }
                }
        withMainDispatcher(originalStore, relaunchedStore) { dispatcher ->
            val cache = cache(root, dispatcher)
            val original = unreadModel(originalStore, cache, service, dispatcher) { 1_000_000L }
            original.refresh()
            runCurrent()
            assertEquals(initial, original.state.indicators)
            originalStore.clear()
            runCurrent()
            cache.close()

            val relaunched =
                unreadModel(relaunchedStore, cache(root, dispatcher), service, dispatcher) {
                    1_010_000L
                }
            relaunched.refresh()
            relaunched.selectFilter(ChatListFilter.Unread)
            runCurrent()
            val restored = relaunched.state
            assertEquals(ChatReadPhase.Loading, restored.indicatorsPhase)
            assertNull(restored.indicators)
            assertEquals(setOf(CHAT_PERSONAL), restored.unreadChatIds())
            assertEquals(
                listOf(CHAT_PERSONAL),
                chatListGroups(restored).flatMap { it.threads }.map { it.id },
            )
            assertFalse(restored.canMarkAllRead())

            relaunched.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead)
            runCurrent()
            assertEquals(1, readWrites)
            assertFalse(relaunched.state.isUnread(CHAT_PERSONAL))
            stale.complete(initial)
            runCurrent()
            assertFalse(relaunched.state.isUnread(CHAT_PERSONAL))
            assertEquals(3, indicatorReads)

            val newer = "2099-01-01T00:00:00.000Z"
            readback.complete(initial.copy(unreadAt = mapOf(CHAT_PERSONAL to newer)))
            runCurrent()
            assertEquals(newer, relaunched.state.displayUnreadAt?.get(CHAT_PERSONAL))
            assertTrue(relaunched.state.isUnread(CHAT_PERSONAL))
            assertTrue(relaunched.state.readIntents.isEmpty())
            assertNull(relaunched.state.cachedUnread)
        }
    }

    @Test
    fun anOldUnreadSnapshotAndItsConfirmedEmptyReplacementSurviveRelaunch() = runTest {
        val first = ViewModelStore()
        val next = ViewModelStore()
        val afterConfirmation = ViewModelStore()
        val confirmedAt = 1_000_000L
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        val service = Service().apply { statusRead = { throw IOException("offline") } }
        val wallMillis = { confirmedAt + 86_400_000L + testScheduler.currentTime }
        withMainDispatcher(first, next, afterConfirmation) { dispatcher ->
            val cache = cache(temporary.newFolder(), dispatcher)
            cache.withLease { assertTrue(it.saveUnread(CachedUnread(confirmedAt, unread))) }
            val model = unreadModel(first, cache, service, dispatcher, wallMillis)
            model.refresh()
            runCurrent()
            assertEquals(ChatReadPhase.Failed, model.state.indicatorsPhase)
            assertEquals(unread, model.state.displayUnreadAt)

            first.clear()
            val relaunched = unreadModel(next, cache, service, dispatcher, wallMillis)
            relaunched.refresh()
            runCurrent()
            assertEquals(ChatReadPhase.Failed, relaunched.state.indicatorsPhase)
            assertEquals(unread, relaunched.state.displayUnreadAt)

            service.statusRead = { EmptyIndicators }
            relaunched.refreshIndicators()
            runCurrent()
            assertEquals(ChatReadPhase.Ready, relaunched.state.indicatorsPhase)
            val emptyUnread = emptyMap<String, String>()
            assertEquals(emptyUnread, relaunched.state.displayUnreadAt)

            next.clear()
            val pendingReply = CompletableDeferred<Indicators>()
            service.statusRead = { pendingReply.await() }
            val reopened = unreadModel(afterConfirmation, cache, service, dispatcher, wallMillis)
            reopened.refresh()
            reopened.selectFilter(ChatListFilter.Unread)
            runCurrent()
            val restored = reopened.state
            assertEquals(ChatReadPhase.Loading, restored.indicatorsPhase)
            assertEquals(emptyUnread, restored.displayUnreadAt)
            assertFalse(restored.waitingForUnreadIndicators)
        }
    }

    @Test
    fun wallClockJumpDuringRefreshKeepsTheUnreadSnapshot() = runTest {
        val cache = cache(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        var now = 1_000_000L
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        val indicators = CompletableDeferred<Indicators>()
        val service = Service().apply { statusRead = { indicators.await() } }
        cache.withLease { assertTrue(it.saveUnread(CachedUnread(now, unread))) }
        withRefreshedModel(service, chatCache = cache, wallMillis = { now }) { model ->
            assertEquals(unread, model.state.displayUnreadAt)
            // Advance wall time without advancing the coroutine test clock.
            now += 3_600_000L
            model.refresh()
            runCurrent()
            assertEquals(ChatReadPhase.Loading, model.state.indicatorsPhase)
            assertEquals(unread, model.state.displayUnreadAt)
        }
    }

    @Test
    fun aDefinitiveUnreadUndoSettlesWhileIndicatorsAreStillRefreshing() = runTest {
        val unread = unreadIndicators()
        for (rejected in listOf(false, true)) {
            val receipt = CompletableDeferred<ReadState>()
            val readback = CompletableDeferred<Indicators>()
            val source =
                object : Service() {
                        override suspend fun markRead(threadId: String, throughEventId: String?) =
                            ReadState(CHAT_DATE)

                        override suspend fun markUnread(threadId: String) = receipt.await()
                    }
                    .apply { statusRead = { unread } }
            withRefreshedModel(source, settle = true) { model ->
                model.selectFilter(ChatListFilter.Unread)
                source.statusRead = { EmptyIndicators }
                assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
                advanceUntilIdle()
                val offer = checkNotNull(model.state.rowUndo)
                source.statusRead = { readback.await() }
                model.undoRowAction(offer)
                runCurrent()
                val applying = model.state
                assertEquals(ChatUndoPhase.Applying, applying.rowUndo?.phase)
                assertTrue(applying.isUnread(CHAT_PERSONAL))
                assertFalse(CHAT_PERSONAL in checkNotNull(applying.indicators).unreadAt)

                if (rejected) receipt.completeExceptionally(httpError(403))
                else receipt.complete(ReadState(null))
                runCurrent()
                val settled = model.state
                assertEquals(ChatReadPhase.Loading, settled.indicatorsPhase)
                assertNull(settled.rowUndo)
                assertEquals(rejected, settled.rowActionFailures.singleOrNull()?.fromUndo == true)
                assertFalse(CHAT_PERSONAL in settled.pendingRowActions)
                assertEquals(!rejected, settled.isUnread(CHAT_PERSONAL))

                readback.complete(if (rejected) EmptyIndicators else unread)
                advanceUntilIdle()
                assertEquals(!rejected, model.state.isUnread(CHAT_PERSONAL))
            }
        }
    }

    @Test
    fun anUnreadUndoWithALostResponseSettlesTheOriginalReadProjection() = runTest {
        val earlierReadback = CompletableDeferred<Indicators>()
        val unread = unreadIndicators()
        val source =
            object : Service() {
                    override suspend fun markRead(threadId: String, throughEventId: String?) =
                        ReadState(CHAT_DATE)

                    override suspend fun markUnread(threadId: String): ReadState {
                        statusRead = { unread }
                        throw lostResponse()
                    }
                }
                .apply { statusRead = { unread } }
        withRefreshedModel(source, settle = true) { model ->
            model.selectFilter(ChatListFilter.Unread)
            source.statusRead = { earlierReadback.await() }
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            runCurrent()
            model.undoRowAction(checkNotNull(model.state.rowUndo))
            runCurrent()
            assertEquals(ChatUndoPhase.Applying, model.state.rowUndo?.phase)
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
            earlierReadback.complete(EmptyIndicators)
            advanceUntilIdle()
            assertNull(model.state.rowUndo)
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
        }
    }

    @Test
    fun anUnconfirmedUnreadUndoRollsBackAndAcceptsLaterReadback() = runTest {
        val unread = unreadIndicators()
        var inverseWrites = 0
        val source =
            object : Service() {
                    override suspend fun markRead(threadId: String, throughEventId: String?) =
                        ReadState(CHAT_DATE)

                    override suspend fun markUnread(threadId: String): ReadState {
                        inverseWrites++
                        throw lostResponse()
                    }

                    override suspend fun threadDetail(threadId: String) = ThreadDetail(CHAT_DATE)
                }
                .apply { statusRead = { unread } }
        withRefreshedModel(source, settle = true) { model ->
            model.selectFilter(ChatListFilter.Unread)
            source.statusRead = { EmptyIndicators }
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            advanceUntilIdle()
            model.undoRowAction(checkNotNull(model.state.rowUndo))
            model.clearListRowUndo()
            advanceUntilIdle()

            val pending = model.state
            assertNull(pending.rowUndo)
            assertFalse(CHAT_PERSONAL in pending.pendingRowActions)
            assertTrue(pending.rowActionFailures.single().fromUndo)
            assertEquals(EmptyIndicators, pending.indicators)
            assertFalse(pending.isUnread(CHAT_PERSONAL))

            source.statusRead = { unread }
            model.refreshIndicators()
            advanceUntilIdle()
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
            assertNull(model.state.rowUndo)
            assertEquals(1, inverseWrites)
        }
    }

    private inner class ReopenedChatService(private val applyUndo: Boolean) : Service() {
        private val reply = HistoryEvent.decode(historyEventWire(type = "run.completed"))
        val unread = mutableSetOf(CHAT_PERSONAL)
        var beforeIndicatorResponse: suspend () -> Unit = {}

        override suspend fun indicators() =
            Indicators(
                    unread.associateWith { IndicatorsThreadsValue.UNREAD },
                    unread.associateWith { CHAT_DATE },
                )
                .also { beforeIndicatorResponse() }

        override suspend fun threadDetail(threadId: String) =
            ThreadDetail(if (threadId in unread) null else CHAT_DATE)

        override suspend fun historySnapshot(threadId: String): Nothing =
            throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
            if (cursor.seqId < reply.seqId)
                HistoryPage(listOf(reply), HistoryCursor(reply.id, reply.seqId), false)
            else HistoryPage(emptyList(), cursor, false)

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState {
            unread.remove(threadId)
            return ReadState(CHAT_DATE)
        }

        override suspend fun markUnread(threadId: String): ReadState {
            if (applyUndo) unread.add(threadId)
            throw lostResponse()
        }
    }

    private suspend fun TestScope.openAndDisplayPersonal(
        model: ChatListModel,
        settle: Boolean = true,
    ) = run {
        val history = model.history
        history.open(model.state.thread(CHAT_PERSONAL))
        val visit =
            checkNotNull(history.beginVisit(CHAT_PERSONAL, history.uiState.value.generation))
        advanceUntilIdle()
        visit.confirmDisplayed(checkNotNull(history.uiState.value.confirmation))
        if (settle) advanceUntilIdle() else runCurrent()
        visit
    }

    @Test
    fun reopeningAChatSettlesAnEarlierUnconfirmedUnreadUndo() = runTest {
        withRefreshedModel(ReopenedChatService(applyUndo = false), settle = true) { model ->
            model.selectFilter(ChatListFilter.Unread)
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            advanceUntilIdle()
            assertTrue(model.undoRowAction(checkNotNull(model.state.rowUndo)))
            advanceUntilIdle()
            val awaitingReadback = model.state
            assertFalse(awaitingReadback.isUnread(CHAT_PERSONAL))
            assertNull(awaitingReadback.rowUndo)
            assertTrue(awaitingReadback.rowActionFailures.single().fromUndo)

            assertEquals(HistoryReadState.Confirmed, openAndDisplayPersonal(model).readState.value)
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
            assertNull(model.state.rowUndo)
        }
    }

    @Test
    fun aConfirmedReadSupersedesUnreadUndoRegardlessOfReadbackOrder() = runTest {
        for (readbackFirst in listOf(true, false)) {
            val source = ReopenedChatService(applyUndo = true)
            source.unread.add(CHAT_IN_PROJECT)
            source.listRead = {
                page(
                    listOf(
                        chatEventWire(),
                        chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, thread = CHAT_IN_PROJECT),
                    ),
                )
            }
            withRefreshedModel(source, settle = true) { model ->
                model.selectFilter(ChatListFilter.Unread)
                assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
                advanceUntilIdle()

                val captured = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                source.beforeIndicatorResponse = {
                    captured.complete(Unit)
                    release.await()
                }
                assertTrue(model.undoRowAction(checkNotNull(model.state.rowUndo)))
                captured.await()
                assertEquals(ChatRowAction.MarkUnread, model.state.pendingRowActions[CHAT_PERSONAL])
                assertTrue(model.state.isUnread(CHAT_PERSONAL))

                if (readbackFirst) {
                    release.complete(Unit)
                    advanceUntilIdle()
                    assertTrue(model.state.isUnread(CHAT_PERSONAL))
                    assertNull(model.state.rowUndo)
                }
                assertTrue(model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkRead))
                advanceUntilIdle()
                val otherUndo = checkNotNull(model.state.rowUndo)
                assertEquals(CHAT_IN_PROJECT, otherUndo.threadId)

                assertEquals(
                    HistoryReadState.Confirmed,
                    openAndDisplayPersonal(model).readState.value,
                )
                if (!readbackFirst) {
                    release.complete(Unit)
                    advanceUntilIdle()
                }
                val settled = model.state
                assertTrue(settled.rowActionFailures.isEmpty())
                assertTrue(settled.pendingRowActions.isEmpty())
                assertFalse(settled.isUnread(CHAT_PERSONAL))
                assertFalse(CHAT_PERSONAL in source.unread)
                assertSame(otherUndo, settled.rowUndo)
            }
        }
    }

    @Test
    fun undoWaitsForAnEarlierReadBeforeSubmittingTheInverse() = runTest {
        val displayedRead = CompletableDeferred<Unit>()
        val unread = unreadIndicators()
        val latestReply = HistoryCursor(HISTORY_LAST_EVENT, 37)
        var reads = 0
        var inverseWrites = 0
        val source =
            object : Service() {
                    override suspend fun historySnapshot(threadId: String): Nothing =
                        throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")

                    override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                        if (latestReply.seqId <= cursor.seqId)
                            HistoryPage(emptyList(), cursor, false)
                        else {
                            val event =
                                HistoryEvent.decode(
                                    historyEventWire(
                                        checkNotNull(latestReply.eventId),
                                        latestReply.seqId,
                                        type = "run.completed",
                                    ),
                                )
                            HistoryPage(listOf(event), latestReply, false)
                        }

                    override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                    override suspend fun markRead(
                        threadId: String,
                        throughEventId: String?,
                    ): ReadState {
                        if (++reads == 2) displayedRead.await()
                        return ReadState(CHAT_DATE)
                    }

                    override suspend fun markUnread(threadId: String): ReadState {
                        inverseWrites++
                        return ReadState(null)
                    }
                }
                .apply { statusRead = { unread } }
        withRefreshedModel(source, settle = true) { model ->
            model.selectFilter(ChatListFilter.Unread)
            source.statusRead = { EmptyIndicators }
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            advanceUntilIdle()
            val offer = checkNotNull(model.state.rowUndo)
            val visit = openAndDisplayPersonal(model, settle = false)
            assertEquals(HistoryReadState.Pending, visit.readState.value)

            model.undoRowAction(offer)
            runCurrent()
            assertEquals(ChatUndoPhase.Applying, model.state.rowUndo?.phase)
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
            assertEquals(0, inverseWrites)
            displayedRead.complete(Unit)
            advanceUntilIdle()
            assertEquals(1, inverseWrites)
            assertNull(model.state.rowUndo)
        }
    }

    @Test
    fun bulkReadUsesOneWriteAndRefreshesAfterAnOlderIndicatorRequest() = runTest {
        val original = unreadIndicators()
        val newer = unreadIndicators(at = "2026-11-13T00:01:00.000Z")
        val write = CompletableDeferred<Unit>()
        val olderRead = CompletableDeferred<Indicators>()
        val readback = CompletableDeferred<Indicators>()
        val readbackStarted = CompletableDeferred<Unit>()
        var submissions = 0
        val source =
            object : Service() {
                    override suspend fun markAllRead() {
                        submissions++
                        write.await()
                    }
                }
                .apply { statusRead = { original } }
        withRefreshedModel(source, settle = true) { model ->
            source.statusRead = { olderRead.await() }
            model.refreshIndicators()
            runCurrent()
            model.markAllRead()
            model.markAllRead()
            runCurrent()
            val pending = model.state
            assertEquals(1, submissions)
            assertTrue(pending.markingAllRead)
            assertFalse(pending.canMarkAllRead())
            assertTrue(pending.isUnread(CHAT_PERSONAL))
            assertTrue(pending.pendingRowActions.isEmpty())

            source.statusRead = {
                readbackStarted.complete(Unit)
                readback.await()
            }
            write.complete(Unit)
            runCurrent()
            assertFalse(readbackStarted.isCompleted)
            assertTrue(model.state.isUnread(CHAT_PERSONAL))

            olderRead.complete(original)
            runCurrent()
            assertTrue(readbackStarted.isCompleted)
            readback.complete(newer)
            advanceUntilIdle()

            val settled = model.state
            assertEquals(newer, settled.indicators)
            assertFalse(settled.markingAllRead)
            assertTrue(settled.markAllReadFailures.isEmpty())
            assertEquals(1, submissions)
        }
    }

    @Test
    fun bulkReadDoesNotSettleAnInFlightIndividualReadWrite() = runTest {
        val original = unreadIndicators()
        val outstanding = CompletableDeferred<ReadState>()
        val bulk = CompletableDeferred<Unit>()
        var readbacks = 0
        val source =
            object : Service() {
                    override suspend fun markAllRead() = bulk.await()

                    override suspend fun markRead(threadId: String, throughEventId: String?) =
                        outstanding.await()
                }
                .apply { statusRead = { original } }
        withRefreshedModel(source, settle = true) { model ->
            model.markAllRead()
            runCurrent()
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            runCurrent()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))

            source.statusRead = { EmptyIndicators }
            bulk.complete(Unit)
            advanceUntilIdle()
            val pending = model.state
            assertFalse(pending.markingAllRead)
            assertEquals(EmptyIndicators, pending.indicators)
            assertEquals(ChatRowAction.MarkRead, pending.pendingRowActions[CHAT_PERSONAL])
            assertEquals(ChatRowAction.MarkRead, pending.readIntents[CHAT_PERSONAL]?.action)

            source.statusRead = {
                readbacks++
                EmptyIndicators
            }
            outstanding.complete(ReadState(CHAT_DATE))
            advanceUntilIdle()
            val settled = model.state
            assertEquals(1, readbacks)
            assertTrue(settled.pendingRowActions.isEmpty())
            assertTrue(settled.readIntents.isEmpty())
            assertFalse(settled.isUnread(CHAT_PERSONAL))
        }
    }

    @Test
    fun aBulkReceiptFromARetiredWorkspaceDoesNotPublishNotificationReadback() = runTest {
        val original = unreadIndicators()
        val write = CompletableDeferred<Unit>()
        var authorized = true
        val notificationReads = mutableListOf<Long>()
        val source =
            object : Service() {
                    override suspend fun markAllRead() = write.await()
                }
                .apply { statusRead = { original } }
        withCatchUpModel(
            source,
            authorized = { authorized },
            onNotificationsMayBeRead = { notificationReads += it },
        ) { model ->
            model.refresh()
            advanceUntilIdle()
            model.markAllRead()
            runCurrent()
            assertTrue(model.state.markingAllRead)
            notificationReads.clear()
            authorized = false
            write.complete(Unit)
            advanceUntilIdle()
            assertTrue(notificationReads.isEmpty())
            assertEquals(original, model.state.indicators)
        }
    }

    @Test
    fun aLostBulkReadResponseReportsOneFailureAndUsesTheServerReadback() = runTest {
        val original = unreadIndicators()
        val readback = CompletableDeferred<Indicators>()
        var submissions = 0
        val source =
            object : Service() {
                    override suspend fun markAllRead() {
                        submissions++
                        statusRead = { readback.await() }
                        throw lostResponse("response lost")
                    }
                }
                .apply { statusRead = { original } }
        withRefreshedModel(source, settle = true) { model ->
            model.markAllRead()
            runCurrent()
            val failed = model.state
            assertFalse(failed.markingAllRead)
            assertEquals(1, failed.markAllReadFailures.size)
            assertTrue(failed.isUnread(CHAT_PERSONAL))

            readback.complete(EmptyIndicators)
            advanceUntilIdle()
            assertEquals(1, submissions)
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
            assertFalse(model.state.canMarkAllRead())
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListRowActionsModelTest : ChatListModelTestFixture() {
    private suspend fun TestScope.archiveForUndo(
        model: ChatListModel,
        threadId: String = CHAT_PERSONAL,
    ) = run {
        assertTrue(model.performRowAction(threadId, ChatRowAction.Archive))
        advanceUntilIdle()
        checkNotNull(model.state.rowUndo)
    }

    @Test
    fun archiveRetriesUndeliveredWritesAtThreeSecondIntervalsUsingTheSameEvent() = runTest {
        val events = mutableListOf(chatEventWire())
        val writes = mutableListOf<Pair<Long, String>>()
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?) = page(events)

                override suspend fun setArchived(
                    threadId: String,
                    archived: Boolean,
                    eventId: String,
                ) {
                    writes.add(testScheduler.currentTime to eventId)
                    if (writes.size < 3) throw connectFailure()
                    events.add(chatEventWire(id = eventId, seq = 18, kind = "archived"))
                }
            }
        withRefreshedModel(source) { model ->
            val started = testScheduler.currentTime
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Archive))
            runCurrent()
            assertTrue(model.state.threads.single().archived)
            assertEquals(ChatRowAction.Archive, model.state.pendingRowActions[CHAT_PERSONAL])
            assertNull(model.state.rowUndo)
            advance(2_999)
            assertEquals(1, writes.size)
            advance(1)
            assertEquals(2, writes.size)
            assertFalse(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Unarchive))
            advance(3_000)
            assertEquals(listOf(0L, 3_000L, 6_000L), writes.map { it.first - started })
            assertEquals(1, writes.map { it.second }.distinct().size)
            assertEquals(ChatRowAction.Archive, model.state.rowUndo?.action)
        }
    }

    @Test
    fun crossClientArchiveDuringRetrySettlesWithoutAnotherWriteOrUndo() = runTest {
        val events = mutableListOf(chatEventWire())
        var writes = 0
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?) = page(events)

                override suspend fun setArchived(
                    threadId: String,
                    archived: Boolean,
                    eventId: String,
                ) {
                    writes++
                    throw connectFailure()
                }
            }
        withRefreshedModel(source) { model ->
            model.performRowAction(CHAT_PERSONAL, ChatRowAction.Archive)
            runCurrent()
            events.add(chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, kind = "archived"))
            model.refreshList()
            runCurrent()
            advance(3_000)
            assertEquals(1, writes)
            assertTrue(model.state.threads.single().archived)
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertNull(model.state.rowUndo)
            assertNull(model.state.failedRowAction)
        }
    }

    @Test
    fun aLaterRejectedArchiveDoesNotHideAnEarlierConfirmedUndo() = runTest {
        val firstArchive = CompletableDeferred<Unit>()
        val secondArchive = CompletableDeferred<Unit>()
        val indicators = CompletableDeferred<Indicators>()
        val source = ArchiveService()
        source.beforeArchive = { threadId ->
            if (threadId == CHAT_IN_PROJECT) {
                secondArchive.await()
                throw httpError(400)
            }
            firstArchive.await()
        }
        withRefreshedModel(source, settle = true) { model ->
            source.statusRead = { indicators.await() }
            model.performRowAction(CHAT_PERSONAL, ChatRowAction.Archive)
            model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.Archive)
            runCurrent()
            firstArchive.complete(Unit)
            advanceUntilIdle()
            val undo = model.state.rowUndo
            assertEquals(ChatReadPhase.Loading, model.state.indicatorsPhase)
            assertEquals(CHAT_PERSONAL, undo?.threadId)

            secondArchive.complete(Unit)
            advanceUntilIdle()
            assertSame(undo, model.state.rowUndo)
            assertTrue(model.state.thread(CHAT_PERSONAL).archived)
            assertFalse(model.state.thread(CHAT_IN_PROJECT).archived)

            model.undoRowAction(checkNotNull(undo))
            advanceUntilIdle()
            assertFalse(model.state.thread(CHAT_PERSONAL).archived)
            assertNull(model.state.rowUndo)
            indicators.complete(EmptyIndicators)
            advanceUntilIdle()
        }
    }

    @Test
    fun archiveUndoAttemptsTheWriteAndDistinguishesRejectionFromAnUnknownResult() = runTest {
        for (error in listOf(httpError(403), IOException("Lost response"))) {
            val source = ArchiveService()
            val release = CompletableDeferred<Unit>()
            var inverseWrites = 0
            source.beforeUnarchive = {
                inverseWrites++
                release.await()
                throw error
            }
            withRefreshedModel(source, settle = true) { model ->
                val offer = archiveForUndo(model)
                model.undoRowAction(offer)
                runCurrent()
                val applying = model.state
                val pendingUndo = checkNotNull(applying.rowUndo)
                assertEquals(ChatUndoPhase.Applying, pendingUndo.phase)
                assertEquals(offer.sequence, pendingUndo.sequence)
                assertFalse(applying.thread(CHAT_PERSONAL).archived)
                assertTrue(applying.confirmedThread(CHAT_PERSONAL).archived)
                model.undoRowAction(offer)
                model.undoRowAction(pendingUndo)
                assertEquals(1, inverseWrites)

                val rejected = error is ApiFailure.Http
                val readback = CompletableDeferred<Unit>()
                if (rejected) {
                    source.beforeEvents = {
                        readback.await()
                        throw IOException("Readback unavailable")
                    }
                }
                release.complete(Unit)
                if (rejected) {
                    runCurrent()
                    val state = model.state
                    assertNull(state.rowUndo)
                    assertTrue(state.rowActionFailures.single().fromUndo)
                    assertTrue(state.thread(CHAT_PERSONAL).archived)
                    assertTrue(state.pendingRowActions.isEmpty())
                    readback.complete(Unit)
                }
                advanceUntilIdle()
                val state = model.state
                assertNull(state.rowUndo)
                assertTrue(state.thread(CHAT_PERSONAL).archived)
                assertTrue(state.rowActionFailures.single().fromUndo)
                assertTrue(state.pendingRowActions.isEmpty())
                assertEquals(1, inverseWrites)
            }
        }
    }

    @Test
    fun undoRetriesKnownDeliveryFailuresAndRollsBackWhenTheBudgetEnds() = runTest {
        val source = ArchiveService()
        var inverseWrites = 0
        source.beforeUnarchive = {
            inverseWrites++
            throw connectFailure("Unreachable")
        }
        withRefreshedModel(source, settle = true) { model ->
            val offer = archiveForUndo(model)
            model.undoRowAction(offer)
            runCurrent()
            assertEquals(1, inverseWrites)
            advance(3_000)
            assertEquals(2, inverseWrites)
            assertFalse(model.state.thread(CHAT_PERSONAL).archived)
            advanceUntilIdle()
            val failed = model.state.rowActionFailures.single()
            assertTrue(failed.fromUndo)
            assertNull(model.state.rowUndo)
            assertTrue(model.state.thread(CHAT_PERSONAL).archived)
            assertEquals(3, inverseWrites)

            assertSame(failed, model.state.rowActionFailures.single())
            model.undoRowAction(offer)
            advanceUntilIdle()
            assertEquals(3, inverseWrites)
        }
    }

    @Test
    fun archiveAndUndoUseSuccessfulReceiptsWhenListVerificationFails() = runTest {
        for (responseLost in listOf(false, true)) {
            val source = ArchiveService()
            var inverseWrites = 0
            source.beforeUnarchive = { inverseWrites++ }
            source.afterUnarchive = { if (responseLost) throw lostResponse("Lost response") }
            withRefreshedModel(source, settle = true) { model ->
                source.beforeEvents = { throw IOException("Readback unavailable") }
                assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Archive))
                advanceUntilIdle()

                val offer =
                    checkNotNull(model.state.rowUndo) {
                        "An acknowledged archive can be undone while list verification is unavailable"
                    }
                assertEquals(ChatRowAction.Archive, offer.action)
                model.undoRowAction(offer)
                advanceUntilIdle()
                val settled = model.state
                assertNull(settled.rowUndo)
                assertEquals(
                    responseLost,
                    settled.rowActionFailures.singleOrNull()?.fromUndo == true,
                )
                assertEquals(responseLost, settled.thread(CHAT_PERSONAL).archived)
                assertEquals(1, inverseWrites)

                source.beforeEvents = {}
                model.refreshList()
                advanceUntilIdle()
                assertNull(model.state.rowUndo)
                assertFalse(model.state.thread(CHAT_PERSONAL).archived)
                assertEquals(1, inverseWrites)
            }
        }
    }

    @Test
    fun aRejectedUndoKeepsItsFeedbackAfterANewerArchiveConfirms() = runTest {
        val releaseInverse = CompletableDeferred<Unit>()
        val source = ArchiveService()
        source.beforeUnarchive = {
            releaseInverse.await()
            throw httpError(403)
        }
        withRefreshedModel(source, settle = true) { model ->
            val firstUndo = archiveForUndo(model)
            model.undoRowAction(firstUndo)
            runCurrent()
            assertEquals(ChatUndoPhase.Applying, model.state.rowUndo?.phase)

            val newerUndo = archiveForUndo(model, CHAT_IN_PROJECT)
            assertEquals(CHAT_IN_PROJECT, newerUndo.threadId)

            releaseInverse.complete(Unit)
            advanceUntilIdle()
            val state = model.state
            assertSame(newerUndo, state.rowUndo)
            assertTrue(state.thread(CHAT_PERSONAL).archived)
            val failure = state.rowActionFailures.single()
            assertTrue(failure.fromUndo)
            assertEquals(ChatRowAction.Unarchive, failure.action)
        }
    }

    @Test
    fun anEarlierArchiveConfirmingLateKeepsTheNewerUndo() = runTest {
        val firstArchive = CompletableDeferred<Unit>()
        val source = ArchiveService()
        source.beforeArchive = { if (it == CHAT_PERSONAL) firstArchive.await() }
        withRefreshedModel(source, settle = true) { model ->
            model.performRowAction(CHAT_PERSONAL, ChatRowAction.Archive)
            model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.Archive)
            advanceUntilIdle()
            val undo = model.state.rowUndo
            assertEquals(CHAT_IN_PROJECT, undo?.threadId)

            firstArchive.complete(Unit)
            advanceUntilIdle()
            assertTrue(model.state.threads.all { it.archived })
            assertSame(undo, model.state.rowUndo)

            model.undoRowAction(checkNotNull(undo))
            advanceUntilIdle()
            assertEquals(
                listOf(CHAT_PERSONAL),
                model.state.threads.filter { it.archived }.map { it.id },
            )
        }
    }

    @Test
    fun deleteReconcilesAcknowledgementRejectionLostResponseAndConcurrentDeletion() = runTest {
        for (status in listOf(204, 400, 404, null)) {
            var deletion: String? = null
            var readbackUnavailable = false
            val readbackStarted = CompletableDeferred<Unit>()
            val releaseReadback = CompletableDeferred<Unit>()
            val source =
                object : Service() {
                    override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                    override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                        HistoryPage(emptyList(), cursor, false)

                    override suspend fun chatEvents(since: Long?): ChatEvents {
                        if (deletion != null) {
                            readbackStarted.complete(Unit)
                            releaseReadback.await()
                        }
                        return when {
                            readbackUnavailable -> throw IOException("List readback unavailable")
                            since == null -> page()
                            since < 18 -> page(listOfNotNull(deletion))
                            else -> page(emptyList())
                        }
                    }

                    override suspend fun deleteThread(threadId: String, eventId: String) {
                        if (status != 400) {
                            deletion =
                                chatEventWire(
                                    id =
                                        if (status == 404) "77777777-7777-4777-8777-777777777777"
                                        else eventId,
                                    seq = 18,
                                    thread = threadId,
                                    kind = "deleted",
                                )
                        }
                        when (status) {
                            204 -> readbackUnavailable = true
                            null -> throw IOException("Unavailable response")
                            else -> throw httpError(status)
                        }
                    }
                }
            val cache = cache(temporary.newFolder(), StandardTestDispatcher(testScheduler))
            val position = ConversationAnchor("event", 24f)
            val history = historyCheckpoint(CHAT_PERSONAL)
            cache.withLease {
                it.saveReadingAnchor(CHAT_PERSONAL, position)
                it.saveHistory(history, 1234)
            }
            withRefreshedModel(source, chatCache = cache, settle = true) { model ->
                model.history.open(model.state.threads.single())
                model.history.uiState.first { it.phase == HistoryPhase.Ready }
                assertEquals(position, model.history.restoreReadingAnchor(CHAT_PERSONAL))
                model.performRowAction(CHAT_PERSONAL, ChatRowAction.Delete)
                if (status != 400) {
                    readbackStarted.await()
                    try {
                        assertEquals(
                            if (status == 204) null else position,
                            model.history.restoreReadingAnchor(CHAT_PERSONAL),
                        )
                        assertEquals(status == 204, model.history.uiState.value.transcript == null)
                    } finally {
                        releaseReadback.complete(Unit)
                    }
                }
                advanceUntilIdle()
                val state = model.state
                assertEquals(status == 400, model.history.uiState.value.transcript != null)
                if (status == 204) {
                    assertEquals(ChatReadPhase.Failed, state.listPhase)
                    readbackUnavailable = false
                }
                assertEquals(
                    if (status == 400) position else null,
                    model.history.restoreReadingAnchor(CHAT_PERSONAL),
                )
                assertTrue(state.pendingRowActions.isEmpty())
                assertNull(state.rowUndo)
                if (status == 400) {
                    assertEquals(CHAT_PERSONAL, state.threads.single().id)
                    assertEquals(ChatRowAction.Delete, state.failedRowAction?.action)
                } else {
                    if (status == 204) assertTrue(state.threads.single().hidden == true)
                    else assertTrue(state.threads.isEmpty())
                    assertNull(state.failedRowAction)
                    model.refresh()
                    advanceUntilIdle()
                    assertTrue(model.state.threads.isEmpty())
                }
            }
            cache.withLease {
                assertEquals(
                    if (status == 400) position else null,
                    it.loadReadingAnchor(CHAT_PERSONAL),
                )
                assertEquals(
                    if (status == 400) history else null,
                    it.loadHistory(CHAT_PERSONAL)?.checkpoint,
                )
            }
        }
    }

    @Test
    fun deleteReadbackAfterInboxExitRestoresTheRowWithoutPublishingOldFeedback() = runTest {
        val started = CompletableDeferred<Unit>()
        val rejection = CompletableDeferred<Unit>()
        var listReads = 0
        val service =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    listReads++
                    return if (since == null) page() else page(emptyList())
                }

                override suspend fun deleteThread(threadId: String, eventId: String) {
                    started.complete(Unit)
                    rejection.await()
                    // A 404 alone does not establish that the chat was already deleted.
                    throw httpError(404)
                }
            }
        withRefreshedModel(service, settle = true) { model ->
            val readsBeforeDelete = listReads
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Delete))
            runCurrent()
            assertTrue(started.isCompleted)
            assertEquals(ChatRowAction.Delete, model.state.pendingRowActions[CHAT_PERSONAL])
            model.listPaneVisibilityChanged(false)
            model.listPaneVisibilityChanged(true)

            rejection.complete(Unit)
            advanceUntilIdle()
            val settled = model.state
            assertEquals(CHAT_PERSONAL, settled.threads.single().id)
            assertTrue(listReads > readsBeforeDelete)
            assertTrue(settled.pendingRowActions.isEmpty())
            assertTrue(settled.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun rejectedDeleteRestoresTheRowWhileRefreshIsHeldAndLeavesOtherActionsUsable() = runTest {
        val refresh = CompletableDeferred<Unit>()
        val rejection = CompletableDeferred<Unit>()
        val events =
            mutableListOf(
                chatEventWire(),
                chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, thread = CHAT_IN_PROJECT),
            )
        var reads = 0
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (since != null && ++reads == 1) {
                        refresh.await()
                        throw lostResponse("Unavailable list")
                    }
                    return page(events)
                }

                override suspend fun deleteThread(threadId: String, eventId: String) {
                    rejection.await()
                    throw httpError(400)
                }

                override suspend fun setArchived(
                    threadId: String,
                    archived: Boolean,
                    eventId: String,
                ) {
                    events.add(
                        chatEventWire(id = eventId, seq = 19, thread = threadId, kind = "archived"),
                    )
                }
            }
        withRefreshedModel(source) { model ->
            model.refreshList()
            runCurrent()
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Delete))
            runCurrent()
            assertTrue(model.state.thread(CHAT_PERSONAL).hidden == true)

            rejection.complete(Unit)
            runCurrent()
            val rolledBack = model.state
            assertEquals(ChatReadPhase.Loading, rolledBack.listPhase)
            assertTrue(rolledBack.pendingRowActions.isEmpty())
            assertEquals(ChatRowAction.Delete, rolledBack.failedRowAction?.action)
            assertEquals(
                setOf(CHAT_PERSONAL, CHAT_IN_PROJECT),
                chatListGroups(rolledBack).flatMap { it.threads }.map { it.id }.toSet(),
            )

            refresh.complete(Unit)
            runCurrent()
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertTrue(ChatRowAction.Pin in model.state.actionsFor(CHAT_IN_PROJECT))
            assertTrue(model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.Archive))
            runCurrent()
            assertEquals(CHAT_IN_PROJECT, model.state.rowUndo?.threadId)
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
        }
    }

    @Test
    fun chatRenameKeepsItsReceiptWhileEarlierFeedResponsesArrive() = runTest {
        val write = CompletableDeferred<Unit>()
        val earlierRead = CompletableDeferred<Unit>()
        val read = CompletableDeferred<Unit>()
        var tail = page(emptyList())
        val writes = mutableListOf<String>()
        val service =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents =
                    when {
                        since == null -> page()
                        since < 18 -> {
                            earlierRead.await()
                            page(
                                listOf(
                                    chatEventWire(
                                        id = seqId(18),
                                        seq = 18,
                                        kind = "renamed",
                                        title = "Earlier remote title",
                                    ),
                                ),
                            )
                        }
                        else -> read.await().let { tail }
                    }

                override suspend fun renameThread(
                    threadId: String,
                    title: String,
                    eventId: String,
                ) {
                    writes += eventId
                    write.await()
                }
            }
        withRefreshedModel(service) { model ->
            assertNotNull(model.renameThread(CHAT_PERSONAL, "Receipt title"))
            runCurrent()
            assertEquals("Personal chat", model.state.threads.single().title)
            model.refreshList()
            runCurrent()
            assertEquals(ChatReadPhase.Loading, model.state.listPhase)
            write.complete(Unit)
            runCurrent()
            assertEquals("Receipt title", model.state.threadsByRecency.single().title)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            assertNotNull(model.renameThread(CHAT_PERSONAL, "Second title"))
            runCurrent()
            assertEquals(2, writes.size)
            assertEquals("Second title", model.state.threadsByRecency.single().title)
            earlierRead.complete(Unit)
            runCurrent()
            assertEquals("Second title", model.state.threadsByRecency.single().title)
            assertEquals(ChatReadPhase.Loading, model.state.listPhase)

            tail =
                page(
                    listOf(
                        chatEventWire(
                            id = writes.first(),
                            seq = 19,
                            kind = "renamed",
                            title = "Receipt title",
                        ),
                    ),
                )
            read.complete(Unit)
            advanceUntilIdle()
            assertEquals("Second title", model.state.threads.single().title)

            tail =
                page(
                    listOf(
                        chatEventWire(
                            id = writes.last(),
                            seq = 20,
                            kind = "renamed",
                            title = "Second title",
                        ),
                        chatEventWire(
                            id = HISTORY_LAST_EVENT,
                            seq = 21,
                            kind = "renamed",
                            title = "Remote title",
                        ),
                    ),
                )
            model.refreshList()
            advanceUntilIdle()
            assertEquals("Remote title", model.state.threads.single().title)
        }
    }

    @Test
    fun rejectedRenameKeepsTheTitleWhileReadingTheMissingTarget() = runTest {
        val rejection = CompletableDeferred<Unit>()
        val readback = CompletableDeferred<Unit>()
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (since == null) return page()
                    readback.await()
                    return page(
                        listOf(chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, kind = "deleted")),
                    )
                }

                override suspend fun renameThread(
                    threadId: String,
                    title: String,
                    eventId: String,
                ) {
                    rejection.await()
                    throw httpError(404)
                }
            }
        withRefreshedModel(source) { model ->
            model.renameThread(CHAT_PERSONAL, "Requested title")
            runCurrent()
            assertEquals("Personal chat", model.state.threads.single().title)

            rejection.complete(Unit)
            runCurrent()
            val rolledBack = model.state
            assertEquals(ChatReadPhase.Loading, rolledBack.listPhase)
            assertEquals("Personal chat", rolledBack.threads.single().title)
            assertTrue(rolledBack.pendingRowActions.isEmpty())
            assertEquals(ChatRowAction.Rename, rolledBack.failedRowAction?.action)

            readback.complete(Unit)
            runCurrent()
            assertTrue(model.state.threads.isEmpty())
        }
    }

    @Test
    fun aLostRenameResponseSettlesWhileTheNormalListReadCanRetry() = runTest {
        val events = mutableListOf(chatEventWire())
        var attempts = 0
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (since != null && ++attempts == 1) throw httpError(503)
                    return page(events)
                }

                override suspend fun renameThread(
                    threadId: String,
                    title: String,
                    eventId: String,
                ) {
                    events.add(
                        chatEventWire(id = eventId, seq = 18, kind = "renamed", title = title),
                    )
                    throw lostResponse("Response lost after commit")
                }
            }
        withRefreshedModel(source) { model ->
            model.renameThread(CHAT_PERSONAL, "Local title")
            runCurrent()
            val failed = model.state
            assertEquals("Personal chat", failed.threads.single().title)
            assertEquals(ChatRowAction.Rename, checkNotNull(failed.failedRowAction).action)
            assertEquals(0, attempts)
            model.refreshList()
            runCurrent()
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)

            events.add(
                chatEventWire(
                    id = HISTORY_LAST_EVENT,
                    seq = 19,
                    kind = "renamed",
                    title = "Newer title",
                ),
            )
            advance(3_000)
            val settled = model.state
            assertEquals(ChatReadPhase.Ready, settled.listPhase)
            assertEquals("Newer title", settled.threads.single().title)
            assertNull(settled.failedRowAction)
            assertNull(settled.confirmedRenameIds[CHAT_PERSONAL])
            assertEquals(2, attempts)
        }
    }

    @Test
    fun aLateRowRejectionCannotPublishOrScheduleReadbackForARetiredWorkspace() = runTest {
        val response = CompletableDeferred<Unit>()
        var authorized = true
        var reads = 0
        val source =
            ArchiveService().apply {
                beforeEvents = { reads++ }
                beforeArchive = {
                    withContext(NonCancellable) {
                        response.await()
                        throw httpError(404)
                    }
                }
            }
        withCatchUpModel(source, authorized = { authorized }) { model ->
            try {
                model.refresh()
                runCurrent()
                assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Archive))
                runCurrent()
                val pending = model.state
                val readsBeforeRetirement = reads
                assertTrue(pending.thread(CHAT_PERSONAL).archived)
                assertEquals(ChatRowAction.Archive, pending.pendingRowActions[CHAT_PERSONAL])

                authorized = false
                response.complete(Unit)
                runCurrent()
                assertSame(pending, model.state)
                assertEquals(readsBeforeRetirement, reads)
            } finally {
                response.complete(Unit)
            }
        }
    }

    @Test
    fun deletionResponseCannotPublishAfterWorkspaceReplacement() = runTest {
        val release = CompletableDeferred<Unit>()
        var active = true
        var reads = 0
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    reads++
                    return if (since == null) page() else page(emptyList())
                }

                override suspend fun deleteThread(threadId: String, eventId: String) =
                    release.await()
            }
        withRefreshedModel(source, authorized = { active }, settle = true) { model ->
            model.performRowAction(CHAT_PERSONAL, ChatRowAction.Delete)
            runCurrent()
            val pending = model.state
            assertEquals(ChatRowAction.Delete, pending.pendingRowActions[CHAT_PERSONAL])
            val priorReads = reads
            active = false
            release.complete(Unit)
            advanceUntilIdle()
            assertSame(pending, model.state)
            assertEquals(priorReads, reads)
        }
    }

    @Test
    fun anUnconfirmedArchiveRestoresTheConfirmedRowAndClearsThePendingAction() = runTest {
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?) =
                    if (since == null) page() else page(emptyList())

                override suspend fun setArchived(
                    threadId: String,
                    archived: Boolean,
                    eventId: String,
                ) {
                    if (archived) throw IOException("Unavailable response")
                    throw httpError(400)
                }
            }
        withRefreshedModel(source, settle = true) { model ->
            model.performRowAction(CHAT_PERSONAL, ChatRowAction.Archive)
            advanceUntilIdle()
            assertFalse(model.state.threads.single().archived)

            assertFalse(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Unarchive))
            advanceUntilIdle()
            assertFalse(model.state.threads.single().archived)
            assertEquals(ChatRowAction.Archive, model.state.failedRowAction?.action)
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertNull(model.state.rowUndo)

            model.refresh()
            advanceUntilIdle()
            assertFalse(model.state.threads.single().archived)
            assertFalse(model.state.confirmedThreads.single().archived)
        }
    }

    @Test
    fun uncertainArchiveAndUnarchiveEachRollBackUntilCanonicalEventsArrive() = runTest {
        val events = mutableListOf(chatEventWire())
        val requests = mutableListOf<String>()
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?) = page(events)

                override suspend fun setArchived(
                    threadId: String,
                    archived: Boolean,
                    eventId: String,
                ) {
                    requests.add(eventId)
                    throw lostResponse()
                }
            }
        withRefreshedModel(source) { model ->
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Archive))
            runCurrent()
            assertFalse(model.state.threads.single().archived)
            assertEquals(ChatRowAction.Archive, model.state.failedRowAction?.action)

            events.add(chatEventWire(id = requests.first(), seq = 18, kind = "archived"))
            model.refreshList()
            runCurrent()
            assertTrue(model.state.confirmedThreads.single().archived)
            assertTrue(model.state.threads.single().archived)
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Unarchive))
            runCurrent()
            assertEquals(ChatRowAction.Unarchive, model.state.failedRowAction?.action)
            assertTrue(model.state.threads.single().archived)

            events.add(chatEventWire(id = HISTORY_LAST_EVENT, seq = 19, kind = "unarchived"))
            model.refreshList()
            runCurrent()
            assertFalse(model.state.confirmedThreads.single().archived)
            assertFalse(model.state.threads.single().archived)
            assertNull(model.state.rowUndo)
            assertEquals(2, requests.size)
        }
    }

    @Test
    fun anEarlierReadbackCannotSettleTheNextIntent() = runTest {
        val commitRead = CompletableDeferred<ReadState>()
        val stale = CompletableDeferred<Indicators>()
        val commitUnread = CompletableDeferred<ReadState>()
        val source =
            object : Service() {
                    override suspend fun markRead(threadId: String, throughEventId: String?) =
                        commitRead.await()

                    override suspend fun markUnread(threadId: String) = commitUnread.await()
                }
                .apply { statusRead = { unreadIndicators() } }
        withRefreshedModel(source, settle = true) { model ->
            model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead)
            runCurrent()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
            assertTrue(
                chatListGroups(model.state, ChatListFilter.Unread).all { it.threads.isEmpty() },
            )

            source.statusRead = { stale.await() }
            commitRead.complete(ReadState(CHAT_DATE))
            runCurrent()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))

            model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread)
            runCurrent()
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
            stale.complete(EmptyIndicators)
            runCurrent()
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
            source.statusRead = { EmptyIndicators }
            commitUnread.completeExceptionally(httpError(404))
            advanceUntilIdle()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
            assertEquals(ChatRowAction.MarkUnread, model.state.failedRowAction?.action)
        }
    }

    @Test
    fun mixedOptimisticRowsSurviveAnOlderReadAndSettleWithTheirOwnEvidence() = runTest {
        val events = mutableListOf(chatEventWire(), laterChatEvent(HISTORY_LAST_EVENT))
        var reads = 0
        val olderRead = CompletableDeferred<Unit>()
        val trailingRead = CompletableDeferred<Unit>()
        val preview = ProvisionalChat("cccccccc-cccc-4ccc-8ccc-cccccccccccc", CHAT_PROJECT)
        val outgoing = pendingOutgoing()
        val source =
            Service().apply {
                listRead = {
                    reads++
                    page(events)
                }
            }
        val service =
            object : ChatListService by source {
                override suspend fun renameThread(
                    threadId: String,
                    title: String,
                    eventId: String,
                ) {
                    events.add(
                        chatEventWire(id = eventId, seq = 19, kind = "renamed", title = title),
                    )
                }
            }
        withRefreshedModel(service, settle = true) { model ->
            assertEquals(CHAT_IN_PROJECT, model.state.threadsByRecency.first().id)
            val initialReads = reads
            source.listRead = {
                reads++
                val captured = page(events)
                when (reads - initialReads) {
                    1 -> olderRead.await()
                    2 -> trailingRead.await()
                }
                captured
            }

            model.refreshList()
            runCurrent()
            model.renameThread(CHAT_PERSONAL, "Local edit")
            model.showOutgoingActivity(outgoing)
            model.retainAcceptedNewChats(listOf(preview))
            model.refreshList()
            runCurrent()
            assertEquals(initialReads + 1, reads)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])

            events.add(
                chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 20,
                    thread = preview.threadId,
                    extra = ""","projectId":"$CHAT_PROJECT"""",
                ),
            )
            olderRead.complete(Unit)
            runCurrent()
            assertEquals(initialReads + 2, reads)
            val held = model.state
            assertEquals("Local edit", held.thread(CHAT_PERSONAL).title)
            assertEquals(listOf(preview), held.acceptedNewChats)
            assertEquals(CHAT_PERSONAL, held.threadsByRecency.first().id)

            trailingRead.complete(Unit)
            advanceUntilIdle()
            val confirmed = model.state
            assertTrue(confirmed.pendingRowActions.isEmpty())
            assertNull(confirmed.failedRowAction)
            assertTrue(confirmed.acceptedNewChats.isEmpty())
            assertEquals(CHAT_PROJECT, confirmed.thread(preview.threadId).projectId)
            assertEquals(CHAT_PERSONAL, confirmed.threadsByRecency.first().id)

            events.add(
                chatEventWire(
                    id = "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
                    seq = 21,
                    kind = "renamed",
                    title = "Remote edit",
                ),
            )
            model.refreshList()
            advanceUntilIdle()
            assertEquals("Remote edit", model.state.thread(CHAT_PERSONAL).title)
            model.refreshAfterSendFailure(outgoing, rejected = true)
            assertEquals(CHAT_IN_PROJECT, model.state.threadsByRecency.first().id)
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListProjectCreationModelTest : ChatListModelTestFixture() {
    @Test
    fun temporaryCreateAndMoveFailuresUseTheSameOperationAndLookItUpBeforeRetrying() = runTest {
        val calls = mutableListOf<Pair<String, String>>()
        val service =
            object : TestChatService() {
                override suspend fun createProject(
                    projectId: String,
                    name: String,
                    fromThreadId: String?,
                ): ConfirmedProject {
                    calls += "POST" to projectId
                    assertEquals("Research", name)
                    assertEquals(CHAT_PERSONAL, fromThreadId)
                    if (calls.count { it.first == "POST" } == 1) throw httpError(503)
                    return ConfirmedProject(projectId, name, CHAT_DATE, CHAT_DATE, "a0")
                }

                override suspend fun projectDetail(projectId: String): ConfirmedProject {
                    calls += "GET" to projectId
                    throw httpError(404)
                }
            }
        withCatchUpModel(service) { model ->
            runCurrent()
            model.createProject(" Research ", fromThreadId = CHAT_PERSONAL)
            runCurrent()
            val creation = checkNotNull(model.state.projectList.creation)
            assertEquals(ProjectCreatePhase.Checking, creation.phase)
            assertTrue(model.state.projects.isEmpty())
            model.createProject("Another project")
            runCurrent()
            assertEquals(listOf("POST" to creation.id), calls)
            advanceUntilIdle()
            assertEquals(
                listOf("POST" to creation.id, "GET" to creation.id, "POST" to creation.id),
                calls,
            )
            assertEquals(
                creation.copy(phase = ProjectCreatePhase.Confirmed),
                model.state.projectList.creation,
            )
            assertEquals(creation.id, model.state.projects.single().id)
        }
    }

    @Test
    fun editingAnUnconfirmedCreationStartsAnotherOperation() = runTest {
        val writes = mutableListOf<Pair<String, String>>()
        val lookups = mutableListOf<String>()
        val service =
            object : TestChatService() {
                override suspend fun createProject(
                    projectId: String,
                    name: String,
                    fromThreadId: String?,
                ): ConfirmedProject {
                    writes += projectId to name
                    if (writes.size == 1) throw ApiFailure.IncompatibleResponse()
                    return ConfirmedProject(projectId, name, CHAT_DATE, CHAT_DATE, "a0")
                }

                override suspend fun projectDetail(projectId: String): ConfirmedProject {
                    lookups += projectId
                    throw httpError(404)
                }
            }
        withCatchUpModel(service) { model ->
            model.createProject("First name")
            advanceUntilIdle()
            val first = checkNotNull(model.state.projectList.creation)
            assertEquals(ProjectCreatePhase.Unconfirmed, first.phase)
            model.createProject("New name")
            advanceUntilIdle()
            val created = model.state.projects.single()
            assertNotEquals(first.id, created.id)
            assertEquals(listOf(first.id to "First name", created.id to "New name"), writes)
            assertEquals(listOf(first.id), lookups)
        }
    }

    @Test
    fun matchingProjectEventConfirmsWhileTheHttpReceiptIsStillPending() =
        confirmFromEventWhileRequestIsHeld(lookupPending = false)

    @Test
    fun matchingProjectEventPreventsReplayAfterAnEarlierLookupCompletes() =
        confirmFromEventWhileRequestIsHeld(lookupPending = true)

    private fun confirmFromEventWhileRequestIsHeld(lookupPending: Boolean) = runTest {
        val pendingReceipt = CompletableDeferred<ConfirmedProject>()
        val realtime = TestRealtimeService()
        val calls = mutableListOf<String>()
        var receipt: ProjectEventsEventsItem? = null
        val service =
            object : TestChatService() {
                override suspend fun createProject(
                    projectId: String,
                    name: String,
                    fromThreadId: String?,
                ): ConfirmedProject {
                    calls += "POST"
                    if (lookupPending) throw httpError(503)
                    return pendingReceipt.await()
                }

                override suspend fun projectDetail(projectId: String): ConfirmedProject {
                    calls += "GET"
                    return pendingReceipt.await()
                }

                override suspend fun projectEvents(since: Long) =
                    ProjectEvents(listOfNotNull(receipt).filter { it.seqId > since }, false)
            }
        withCatchUpModel(service, realtime) { model ->
            model.updates.foreground(true)
            advanceUntilIdle()
            model.createProject("Research")
            advanceUntilIdle()
            val attempt = checkNotNull(model.state.projectList.creation)
            val expectedCalls = if (lookupPending) listOf("POST", "GET") else listOf("POST")
            assertEquals(expectedCalls, calls)
            receipt =
                projectEvent(
                    kind = ProjectEventsEventsItemKind.CREATED,
                    name = "Research",
                    id = attempt.id,
                    projectId = attempt.id,
                    sortOrder = "a0",
                )
            realtime.invalidate(ChatChanges(list = true))
            advanceUntilIdle()
            assertEquals(ProjectCreatePhase.Confirmed, model.state.projectList.creation?.phase)
            assertEquals("Research", model.state.projects.single().name)

            model.dismissProjectCreation()
            if (lookupPending) pendingReceipt.completeExceptionally(httpError(404))
            else
                pendingReceipt.complete(
                    ConfirmedProject(attempt.id, "Research", CHAT_DATE, CHAT_DATE, "a0"),
                )
            advanceUntilIdle()
            assertNull(model.state.projectList.creation)
            assertEquals(attempt.id, model.state.projects.single().id)
            assertEquals(expectedCalls, calls)
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListProjectRenameModelTest : ChatListModelTestFixture() {
    @Test
    fun projectRenamePublishesTheReturnedNameBeforeAnEarlierReadFinishes() = runTest {
        val earlierRead = CompletableDeferred<Unit>()
        val readback = CompletableDeferred<Unit>()
        val service = HeldProjectRenameService().apply { responseName = "Current name" }
        withRefreshedModel(service, settle = true) { model ->
            val submission = checkNotNull(model.renameProject(CHAT_PROJECT, "Submitted name"))
            runCurrent()
            val exactEvent = projectEvent(name = submission.name, id = submission.eventId)
            service.receipt = exactEvent
            service.nextProjectRead = earlierRead
            model.refreshMetadata()
            runCurrent()
            service.response.complete(Unit)
            runCurrent()
            assertEquals("Current name", model.state.projects.single().name)
            assertEquals(
                submission.eventId,
                model.state.projectList.confirmedRenameIds[CHAT_PROJECT],
            )

            service.receipt = exactEvent.copy(id = CHAT_EVENT, seqId = 2, name = "Latest name")
            service.nextProjectRead = readback
            earlierRead.complete(Unit)
            runCurrent()
            assertEquals("Current name", model.state.projects.single().name)

            readback.complete(Unit)
            advanceUntilIdle()
            assertEquals("Latest name", model.state.projects.single().name)
        }
    }

    @Test
    fun projectRenameKeepsItsReceiptWhileAnEarlierFeedResponseArrives() = runTest {
        val earlierRead = CompletableDeferred<Unit>()
        val readback = CompletableDeferred<Unit>()
        val service = HeldProjectRenameService(earlierRead)
        val earlierEvent = projectEvent(name = "Earlier remote name")
        // An earlier rename and the write receipt can share the same wire timestamp.
        service.receipt = earlierEvent
        withCachedProjectRename(service) { model, _ ->
            assertNotNull(model.renameProject(CHAT_PROJECT, "After"))
            runCurrent()
            assertEquals("Before", model.state.projects.single().name)
            service.response.complete(Unit)
            runCurrent()
            assertEquals(ChatReadPhase.Loading, model.state.projectsPhase)
            assertEquals("After", model.state.projects.single().name)
            service.nextProjectRead = readback
            service.receipt =
                earlierEvent.copy(id = service.sent.single(), seqId = 2, name = "After")
            earlierRead.complete(Unit)
            runCurrent()
            assertEquals(ChatReadPhase.Loading, model.state.projectsPhase)
            assertEquals("After", model.state.projects.single().name)
            readback.complete(Unit)
            advanceUntilIdle()
            assertEquals("After", model.state.projects.single().name)
        }
    }

    @Test
    fun rejectedCachedProjectRenameKeepsConfirmedNameWhileInitialReadIsHeld() = runTest {
        val initialRead = CompletableDeferred<Unit>()
        val service = HeldProjectRenameService(initialRead)
        withCachedProjectRename(service) { model, _ ->
            val projectReads = service.projectReads
            model.renameProject(CHAT_PROJECT, "Rejected")
            runCurrent()
            assertEquals("Before", model.state.projects.single().name)

            service.response.completeExceptionally(httpError(404))
            advanceUntilIdle()
            val state = model.state
            assertEquals("Before", state.projects.single().name)
            assertNull(state.renamingProjectId)
            assertEquals(
                ProjectRenameRejection(CHAT_PROJECT, service.sent.single()),
                state.projectRenameRejection,
            )
            assertEquals(projectReads, service.projectReads)
            assertEquals(1, service.sent.size)

            initialRead.complete(Unit)
            advanceUntilIdle()
            service.receipt = projectEvent(kind = ProjectEventsEventsItemKind.DELETED)
            model.refreshMetadata()
            advanceUntilIdle()
            assertTrue(model.state.projects.isEmpty())
        }
    }

    @Test
    fun unchangedProjectRefreshKeepsPendingRenameAndHidesAnUnavailableCollection() = runTest {
        val initialRead = CompletableDeferred<Unit>()
        val service = HeldProjectRenameService(initialRead)
        withCachedProjectRename(service) { model, _ ->
            model.renameProject(CHAT_PROJECT, "Pending")
            runCurrent()
            assertEquals("Before", model.state.projects.single().name)

            initialRead.complete(Unit)
            advanceUntilIdle()
            val refreshed = model.state
            assertEquals(ChatReadPhase.Ready, refreshed.projectsPhase)
            assertEquals(ChatListSource.Network, refreshed.projectsSource)
            assertEquals("Before", refreshed.projects.single().name)
            assertEquals(CHAT_PROJECT, refreshed.renamingProjectId)

            service.collectionUnavailable = true
            model.refreshMetadata()
            advanceUntilIdle()
            val unavailable = model.state
            assertEquals(ChatReadPhase.Failed, unavailable.projectsPhase)
            assertNull(unavailable.projectsSource)
            assertTrue(unavailable.projects.isEmpty())
            assertFalse(unavailable.canRenameProject(CHAT_PROJECT))

            service.response.completeExceptionally(lostResponse("Lost response"))
            advanceUntilIdle()
            assertTrue(model.state.projects.isEmpty())
            assertNull(model.state.renamingProjectId)

            service.collectionUnavailable = false
            model.refreshMetadata()
            advanceUntilIdle()
            val recovered = model.state
            assertEquals(ChatReadPhase.Ready, recovered.projectsPhase)
            assertEquals("Before", recovered.projects.single().name)
            assertTrue(recovered.canRenameProject(CHAT_PROJECT))
            assertEquals(0, service.projectSnapshots)
        }
    }

    @Test
    fun cachedProjectRenameEndsBeforeTheInitialReadAndAppliesTheLateEventSilently() = runTest {
        val initialRead = CompletableDeferred<Unit>()
        val service = HeldProjectRenameService(initialRead)
        withCachedProjectRename(service) { model, diskCache ->
            model.renameProject(CHAT_PROJECT, "After")
            runCurrent()
            val eventId = service.sent.single()
            assertEquals("Before", model.state.projects.single().name)
            diskCache.withLease {
                assertEquals(
                    "Before",
                    replayProjects(checkNotNull(it.loadProjects()).checkpoint).single().name,
                )
            }
            service.receipt = projectEvent(name = "After", id = eventId)
            service.response.completeExceptionally(lostResponse("Lost response"))
            runCurrent()
            val failed = model.state
            assertEquals("Before", failed.projects.single().name)
            assertNull(failed.renamingProjectId)
            assertEquals(
                ProjectRenameRejection(CHAT_PROJECT, eventId),
                failed.projectRenameRejection,
            )
            initialRead.complete(Unit)
            advanceUntilIdle()
            // The held read captured its response before the mutation.
            assertEquals("Before", model.state.projects.single().name)
            model.refreshMetadata()
            advanceUntilIdle()

            val state = model.state
            assertEquals(ChatListSource.Network, state.projectsSource)
            assertEquals("After", state.projects.single().name)
            assertNull(state.renamingProjectId)
            assertNull(state.projectRenameRejection)
            assertNull(state.projectList.confirmedRenameIds[CHAT_PROJECT])
            diskCache.withLease {
                val saved = checkNotNull(it.loadProjects())
                assertEquals(eventId, saved.checkpoint.cursor.eventId)
                assertEquals("After", replayProjects(saved.checkpoint).single().name)
            }
        }
    }

    @Test
    fun projectRenameIgnoresARejectionFromARetiredWorkspace() = runTest {
        val service = HeldProjectRenameService()
        var authorized = true
        withRefreshedModel(service, authorized = { authorized }, settle = true) { model ->
            model.renameProject(CHAT_PROJECT, "After")
            runCurrent()
            assertEquals(1, service.sent.size)
            authorized = false
            val replacementStore = ViewModelStore()
            val dispatcher = StandardTestDispatcher(testScheduler)
            try {
                val replacement =
                    createModel(
                        replacementStore,
                        HeldProjectRenameService(projectName = "Other workspace"),
                        cache(temporary.newFolder(), dispatcher),
                        dispatcher,
                        workspace = identity.copy(workspaceId = "org-b"),
                    )
                replacement.refresh()
                advanceUntilIdle()
                val replacementProjects = replacement.state.projectList
                assertEquals("Other workspace", replacementProjects.rows.single().name)

                service.response.completeExceptionally(httpError(404))
                advanceUntilIdle()
                assertNull(model.state.projectRenameRejection)
                assertEquals(replacementProjects, replacement.state.projectList)
            } finally {
                replacementStore.clear()
                runCurrent()
            }
        }
    }

    @Test
    fun observedProjectRenameReceiptTakesPrecedenceOverLateRejection() = runTest {
        val service = HeldProjectRenameService()
        val firstResponse = service.response
        withRefreshedModel(service, settle = true) { model ->
            model.renameProject(CHAT_PROJECT, "After")
            runCurrent()
            val originalId = service.sent.single()
            service.receipt = projectEvent(name = "From another client")
            model.refreshMetadata()
            advanceUntilIdle()
            assertEquals("From another client", model.state.projects.single().name)
            assertEquals(CHAT_PROJECT, model.state.renamingProjectId)

            service.receipt = projectEvent(name = "After", id = originalId, seqId = 2)
            model.refreshMetadata()
            advanceUntilIdle()
            assertNull(model.state.renamingProjectId)

            service.response = CompletableDeferred()
            assertNotNull(model.renameProject(CHAT_PROJECT, "Second name"))
            runCurrent()
            firstResponse.completeExceptionally(httpError(409, "CONFLICT"))
            runCurrent()
            assertEquals(CHAT_PROJECT, model.state.renamingProjectId)
            assertNull(model.state.projectRenameRejection)
            assertEquals("After", model.state.projects.single().name)

            service.response.complete(Unit)
            advanceUntilIdle()
            val state = model.state
            assertEquals("Second name", state.projects.single().name)
            assertNull(state.projectRenameRejection)
            assertNull(state.renamingProjectId)
        }
    }

    @Test
    fun laterProjectRenameReceiptClearsOnlyItsRejection() = runTest {
        val service = HeldProjectRenameService()
        withRefreshedModel(service, settle = true) { model ->
            model.renameProject(CHAT_PROJECT, "After")
            runCurrent()
            val originalId = service.sent.single()
            val unrelated = projectEvent(name = "After")
            val eventRead = CompletableDeferred<Unit>()
            service.receipt = unrelated
            service.nextProjectRead = eventRead
            model.refreshMetadata()
            runCurrent()

            service.response.completeExceptionally(httpError(409, "CONFLICT"))
            runCurrent()
            val rejection = ProjectRenameRejection(CHAT_PROJECT, originalId)
            val rejected = model.state
            assertEquals(ChatReadPhase.Loading, rejected.projectsPhase)
            assertEquals("Before", rejected.projects.single().name)
            assertEquals(rejection, rejected.projectRenameRejection)

            eventRead.complete(Unit)
            advanceUntilIdle()
            val afterUnrelatedReceipt = model.state
            assertEquals("After", afterUnrelatedReceipt.projects.single().name)
            assertEquals(rejection, afterUnrelatedReceipt.projectRenameRejection)
            assertNull(afterUnrelatedReceipt.projectList.confirmedRenameIds[CHAT_PROJECT])

            service.receipt = unrelated.copy(id = originalId, seqId = 2)
            model.refreshMetadata()
            advanceUntilIdle()
            val afterMatchingReceipt = model.state
            assertEquals("After", afterMatchingReceipt.projects.single().name)
            assertNull(afterMatchingReceipt.projectRenameRejection)
            assertNull(afterMatchingReceipt.projectList.confirmedRenameIds[CHAT_PROJECT])
        }
    }

    @Test
    fun projectRenameKeepsTheAttemptedNameAfterAConnectionFailure() = runTest {
        val service = HeldProjectRenameService()
        withRefreshedModel(service, settle = true) { model ->
            model.renameProject(CHAT_PROJECT, "Field notes")
            runCurrent()
            assertEquals("Before", model.state.projects.single().name)
            service.response.completeExceptionally(connectFailure())
            advanceUntilIdle()
            val failed = model.state
            assertEquals("Before", failed.projects.single().name)
            val eventId = service.sent.single()
            assertEquals(
                ProjectRenameRejection(CHAT_PROJECT, eventId),
                failed.projectRenameRejection,
            )

            service.receipt = projectEvent(name = "Field notes")
            service.response = CompletableDeferred(Unit)
            val next = checkNotNull(model.renameProject(CHAT_PROJECT, "Field notes"))
            advanceUntilIdle()
            assertNotEquals(eventId, next.eventId)
            assertEquals(listOf(eventId, next.eventId), service.sent)
            assertEquals("Field notes", model.state.projects.single().name)
        }
    }

    @Test
    fun observedProjectRenameStaysConfirmedWhenTheResponseIsLost() = runTest {
        val response = CompletableDeferred<Unit>()
        var event: ProjectEventsEventsItem? = null
        val service =
            object : Service() {
                override suspend fun projectSnapshot() = singleProjectSnapshot("Before")

                override suspend fun renameProject(
                    projectId: String,
                    name: String,
                    eventId: String,
                ): ConfirmedProject {
                    event = projectEvent(name = name, id = eventId, projectId = projectId)
                    response.await()
                    return ConfirmedProject(projectId, name, CHAT_DATE, CHAT_DATE, "a0")
                }

                override suspend fun projectEvents(since: Long) =
                    ProjectEvents(listOfNotNull(event?.takeIf { it.seqId > since }), false)
            }
        withRefreshedModel(service, settle = true) { model ->
            model.renameProject(CHAT_PROJECT, "After")
            runCurrent()
            assertNotNull(event)
            model.refreshMetadata()
            advanceUntilIdle()
            response.completeExceptionally(lostResponse("Lost Project response"))
            advanceUntilIdle()
            assertEquals("After", model.state.projects.single().name)
            assertNull(model.state.renamingProjectId)
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListProjectMembershipModelTest : ChatListModelTestFixture() {
    private val otherProject = "bcf53013-dfc9-4136-9de3-d3d070d8c488"

    @Test
    fun projectMoveShowsTheDestinationImmediatelyAndSettlesALostResponseFromTheExactEvent() =
        runTest {
            val source = ProjectOrganizationService()
            val response = CompletableDeferred<Unit>()
            source.moveResponse = { thread, project, event ->
                response.await()
                source.publishMembership(thread, project, event)
                throw lostResponse("Response lost after commit")
            }
            withRefreshedModel(source) { model ->
                val before = model.state.thread(CHAT_PERSONAL)
                assertFalse(model.moveThreadToProject(CHAT_PERSONAL, CHAT_IN_PROJECT))
                assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
                runCurrent()
                val pending = model.state
                assertEquals(
                    listOf(CHAT_PERSONAL, CHAT_IN_PROJECT),
                    chatListGroups(pending).first().threads.map { it.id },
                )
                assertEquals(before.copy(projectId = CHAT_PROJECT), pending.thread(CHAT_PERSONAL))
                assertFalse(model.moveThreadToProject(CHAT_PERSONAL, null))
                assertEquals(7, UUID.fromString(source.moveIds.single()).version())
                response.complete(Unit)
                runCurrent()
                val confirmed = model.state
                assertEquals(CHAT_PROJECT, confirmed.thread(CHAT_PERSONAL).projectId)
                assertEquals(before.pinOrder, confirmed.thread(CHAT_PERSONAL).pinOrder)
                assertEquals(CHAT_PROJECT, confirmed.confirmedThread(CHAT_PERSONAL).projectId)
                assertNull(confirmed.pendingRowActions[CHAT_PERSONAL])
                assertNull(confirmed.failedRowAction)
            }
        }

    @Test
    fun rejectedProjectMoveRestoresTheSourceScopeAndPinRank() = runTest {
        val source = ProjectOrganizationService()
        source.moveResponse = { _, _, _ -> throw httpError(409) }
        withRefreshedModel(source) { model ->
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
            runCurrent()
            val state = model.state
            assertEquals(ChatRowAction.MoveProject, state.failedRowAction?.action)
            val chat = state.thread(CHAT_PERSONAL)
            assertNull(chat.projectId)
            assertEquals("a0", chat.pinOrder)
        }
    }

    @Test
    fun unknownProjectDeletionSettlesWithoutReadbackAndLateSyncRegroupsChats() = runTest {
        val source = ProjectOrganizationService()
        val response = CompletableDeferred<Unit>()
        source.deleteResponse = {
            response.await()
            throw lostResponse("Response unavailable")
        }
        withRefreshedModel(source) { model ->
            val original = model.state.threads.associateBy { it.id }
            source.projectReadUnavailable = true
            source.chatReadUnavailable = true
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            val deleting = model.state
            assertEquals(setOf(CHAT_PROJECT), deleting.projectList.pendingDeletes.keys)
            assertTrue(deleting.projects.isEmpty())
            assertNull(deleting.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(
                listOf(CHAT_PERSONAL, CHAT_IN_PROJECT),
                chatListGroups(deleting).single().threads.map { it.id },
            )
            assertEquals(
                original[CHAT_IN_PROJECT]?.pinOrder,
                deleting.thread(CHAT_IN_PROJECT).pinOrder,
            )
            assertEquals(CHAT_PROJECT, deleting.confirmedThread(CHAT_IN_PROJECT).projectId)

            model.deleteProject(CHAT_PROJECT)
            response.complete(Unit)
            runCurrent()
            assertEquals(1, source.deleteIds.size)
            advance(3_000)
            assertEquals(2, source.deleteIds.size)
            advance(3_000)

            val failed = model.state
            val feedback = failed.projectList.deleteFeedback.single()
            val eventId = source.deleteIds.distinct().single()
            assertEquals(3, source.deleteIds.size)
            assertEquals(CHAT_PROJECT, feedback.projectId)
            assertEquals(eventId, feedback.eventId)
            assertEquals(7, UUID.fromString(eventId).version())
            assertEquals(listOf("Research"), failed.projects.map { it.name })
            assertEquals(original, failed.threads.associateBy { it.id })
            assertEquals(ChatReadPhase.Ready, failed.projectsPhase)
            assertEquals(ChatReadPhase.Ready, failed.listPhase)
            assertTrue(failed.projectList.pendingDeletes.isEmpty())
            assertTrue(failed.canDeleteProject(CHAT_PROJECT))

            source.publishDeletion(eventId)
            source.projectReadUnavailable = false
            source.chatReadUnavailable = false
            model.refresh()
            runCurrent()
            val confirmed = model.state
            assertTrue(confirmed.projects.isEmpty())
            assertEquals(3, source.deleteIds.size)
            assertSame(feedback, confirmed.projectList.deleteFeedback.single())
            assertEquals(
                listOf(CHAT_PERSONAL, CHAT_IN_PROJECT),
                chatListGroups(confirmed).single().threads.map { it.id },
            )
            assertEquals(
                original[CHAT_IN_PROJECT]?.pinOrder,
                confirmed.thread(CHAT_IN_PROJECT).pinOrder,
            )
            assertEquals(
                IndicatorsThreadsValue.ACTIVE,
                confirmed.indicators?.threads?.get(CHAT_IN_PROJECT),
            )
        }
    }

    @Test
    fun failedProjectDeletionKeepsFeedbackOnTheSameListAfterBackgrounding() = runTest {
        val source = ProjectOrganizationService()
        val response = CompletableDeferred<Unit>()
        source.deleteResponse = {
            response.await()
            throw httpError(503)
        }
        withRefreshedModel(source) { model ->
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            assertEquals(setOf(CHAT_PROJECT), model.state.projectList.pendingDeletes.keys)
            assertTrue(model.state.projects.isEmpty())

            model.activityForegroundChanged(false)
            response.complete(Unit)
            advance(6_000)
            assertTrue(model.state.projectList.pendingDeletes.isEmpty())
            assertEquals(3, source.deleteIds.size)
            assertEquals(1, source.deleteIds.distinct().size)

            model.activityForegroundChanged(true)
            runCurrent()
            val state = model.state
            assertEquals(CHAT_PROJECT, state.projectList.deleteFeedback.singleOrNull()?.projectId)
            assertEquals(CHAT_PROJECT, state.projects.single().id)
            assertEquals(CHAT_PROJECT, state.thread(CHAT_IN_PROJECT).projectId)
            assertTrue(state.canDeleteProject(CHAT_PROJECT))
        }
    }

    @Test
    fun acknowledgedDeletionRecoversThroughNormalSynchronization() = runTest {
        val source = ProjectOrganizationService()
        source.deleteResponse = source::publishDeletion
        withRefreshedModel(source) { model ->
            source.projectReadUnavailable = true
            source.chatReadUnavailable = true
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            val waiting = model.state
            assertTrue(waiting.projectList.pendingDeletes.isEmpty())
            assertTrue(waiting.projectList.isDeleting(CHAT_PROJECT))
            assertTrue(waiting.projectList.deleteFeedback.isEmpty())
            assertTrue(waiting.projects.isEmpty())
            assertNull(waiting.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(CHAT_PROJECT, waiting.confirmedThread(CHAT_IN_PROJECT).projectId)
            assertEquals(
                listOf(CHAT_PERSONAL, CHAT_IN_PROJECT),
                chatListGroups(waiting).single().threads.map { it.id },
            )
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            assertEquals(1, source.deleteIds.size)

            source.projectReadUnavailable = false
            source.chatReadUnavailable = false
            advance(3_000)
            val synced = model.state
            assertTrue(synced.projects.isEmpty())
            assertNull(synced.thread(CHAT_IN_PROJECT).projectId)
            assertNull(synced.confirmedThread(CHAT_IN_PROJECT).projectId)
            assertFalse(synced.projectList.isDeleting(CHAT_PROJECT))
        }
    }

    @Test
    fun aFailedRenameLetsAnAcknowledgedDeletionFinishSyncing() = runTest {
        val source = ProjectOrganizationService(additionalProjectId = otherProject)
        source.deleteResponse = source::publishDeletion
        withRefreshedModel(source) { model ->
            source.projectReadUnavailable = true
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            assertTrue(model.state.projectList.isDeleting(CHAT_PROJECT))
            assertEquals(listOf(otherProject), model.state.projects.map { it.id })

            val rename = checkNotNull(model.renameProject(otherProject, "Planning"))
            runCurrent()
            assertNull(model.state.renamingProjectId)
            val rejection = ProjectRenameRejection(otherProject, rename.eventId)
            assertEquals(rejection, model.state.projectRenameRejection)
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            assertEquals(1, source.deleteIds.size)

            source.projectReadUnavailable = false
            advance(3_000)
            val synced = model.state
            assertEquals(listOf(otherProject), synced.projects.map { it.id })
            assertFalse(synced.projectList.isDeleting(CHAT_PROJECT))
            assertEquals(1, source.deleteIds.size)
            assertEquals(rejection, synced.projectRenameRejection)

            source.deleteResponse = { event -> source.publishDeletion(event, otherProject) }
            model.deleteProject(otherProject)
            advanceUntilIdle()
            assertTrue(model.state.projects.isEmpty())
            assertNull(model.state.projectRenameRejection)
        }
    }

    @Test
    fun confirmedProjectDeletionKeepsMembershipAfterAnUnconfirmedMoveRollsBack() = runTest {
        val source = ProjectOrganizationService()
        source.moveResponse = { _, _, _ -> throw lostResponse("Move response unavailable") }
        source.deleteResponse = source::publishDeletion
        withRefreshedModel(source) { model ->
            val original = model.state.thread(CHAT_PERSONAL)
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
            runCurrent()
            val moving = model.state
            assertEquals(original, moving.thread(CHAT_PERSONAL))
            assertEquals(ChatRowAction.MoveProject, moving.failedRowAction?.action)
            model.dismissRowActionFailure(checkNotNull(moving.failedRowAction))

            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            val deleted = model.state
            assertTrue(deleted.projects.isEmpty())
            assertEquals(original, deleted.thread(CHAT_PERSONAL))
            assertEquals(
                listOf(CHAT_PERSONAL, CHAT_IN_PROJECT),
                chatListGroups(deleted).single().threads.map { it.id },
            )
            assertNull(deleted.failedRowAction)
        }
    }

    @Test
    fun deletionRegroupsChatsAfterAnUnconfirmedMoveWhenTheChatFeedRecovers() = runTest {
        val destination = otherProject
        val source = ProjectOrganizationService(additionalProjectId = destination)
        source.moveResponse = { _, _, _ -> throw lostResponse("Move response unavailable") }
        source.deleteResponse = source::publishDeletion
        withRefreshedModel(source) { model ->
            assertTrue(model.moveThreadToProject(CHAT_IN_PROJECT, destination))
            runCurrent()
            val uncertainMove = model.state
            assertEquals(CHAT_PROJECT, uncertainMove.thread(CHAT_IN_PROJECT).projectId)
            val failure = checkNotNull(uncertainMove.failedRowAction)
            assertEquals(ChatRowAction.MoveProject, failure.action)

            source.chatReadUnavailable = true
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            val waiting = model.state
            assertEquals(listOf(destination), waiting.projects.map { it.id })
            assertNull(waiting.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(CHAT_PROJECT, waiting.confirmedThread(CHAT_IN_PROJECT).projectId)
            assertTrue(waiting.projectList.isDeleting(CHAT_PROJECT))

            source.chatReadUnavailable = false
            advance(3_000)
            val regrouped = model.state
            val outside = regrouped.group()
            assertEquals(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT), outside.threads.map { it.id })
            assertEquals("a2", outside.threads.single { it.id == CHAT_IN_PROJECT }.pinOrder)
            assertNull(outside.threads.single { it.id == CHAT_IN_PROJECT }.projectId)
            assertNull(regrouped.confirmedThread(CHAT_IN_PROJECT).projectId)
            assertFalse(regrouped.projectList.isDeleting(CHAT_PROJECT))
            assertSame(failure, regrouped.failedRowAction)
            model.dismissRowActionFailure(failure)

            val originalMove = source.moveIds.single()
            source.publishMembership(CHAT_IN_PROJECT, destination, originalMove)
            model.refreshList()
            runCurrent()
            assertEquals(destination, model.state.thread(CHAT_IN_PROJECT).projectId)
            assertNull(model.state.failedRowAction)
            assertEquals(listOf(originalMove), source.moveIds)
        }
    }

    @Test
    fun anUnconfirmedMoveYieldsToMembershipObservedWhileItWasInFlight() = runTest {
        val source = ProjectOrganizationService(additionalProjectId = otherProject)
        val response = CompletableDeferred<Unit>()
        source.moveResponse = { _, _, _ ->
            response.await()
            throw lostResponse("Move response unavailable")
        }
        withRefreshedModel(source) { model ->
            assertTrue(model.moveThreadToProject(CHAT_IN_PROJECT, null))
            runCurrent()
            source.publishMembership(CHAT_IN_PROJECT, otherProject, seqId(21))
            model.refreshList()
            runCurrent()
            assertNull(model.state.thread(CHAT_IN_PROJECT).projectId)

            response.complete(Unit)
            runCurrent()
            val unconfirmed = model.state
            assertEquals(otherProject, unconfirmed.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(ChatRowAction.MoveProject, unconfirmed.failedRowAction?.action)

            source.publishMembership(CHAT_IN_PROJECT, CHAT_PROJECT, seqId(22))
            model.refreshList()
            runCurrent()
            assertEquals(CHAT_PROJECT, model.state.thread(CHAT_IN_PROJECT).projectId)
        }
    }

    @Test
    fun moveToProjectDeletedDuringTheRequestKeepsTheConfirmedMembership() = runTest {
        for (responseLost in listOf(false, true)) {
            val source = ProjectOrganizationService()
            val response = CompletableDeferred<Unit>()
            source.moveResponse = { thread, project, event ->
                if (!responseLost) source.publishMembership(thread, project, event)
                response.await()
                if (responseLost) throw lostResponse("Move response unavailable")
            }
            withRefreshedModel(source) { model ->
                val original = model.state.thread(CHAT_PERSONAL)
                assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
                runCurrent()
                source.publishDeletion(seqId(22))
                if (!responseLost) {
                    source.publishMembership(CHAT_PERSONAL, null, seqId(23))
                    source.chatReadUnavailable = true
                }
                model.refreshMetadata()
                runCurrent()
                assertTrue(model.state.projects.isEmpty())
                assertEquals(
                    ChatRowAction.MoveProject,
                    model.state.pendingRowActions[CHAT_PERSONAL],
                )

                response.complete(Unit)
                runCurrent()
                val settled = model.state
                assertEquals(original, settled.thread(CHAT_PERSONAL))
                assertNull(settled.pendingRowActions[CHAT_PERSONAL])
                assertEquals(
                    if (responseLost) ChatRowAction.MoveProject else null,
                    settled.rowActionFailures.singleOrNull()?.action,
                )
            }
        }
    }

    @Test
    fun aLateMoveResponseKeepsTheChatDetachedFromADeletedDestination() = runTest {
        val source = ProjectOrganizationService()
        val response = CompletableDeferred<Unit>()
        source.moveResponse = { thread, project, event ->
            source.publishMembership(thread, project, event)
            response.await()
        }
        withRefreshedModel(source) { model ->
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
            runCurrent()
            source.publishDeletion(seqId(22))
            source.publishMembership(CHAT_PERSONAL, null, seqId(23))
            model.refresh()
            runCurrent()
            val detached = model.state
            assertTrue(detached.projects.isEmpty())
            assertNull(detached.thread(CHAT_PERSONAL).projectId)
            assertEquals(ChatRowAction.MoveProject, detached.pendingRowActions[CHAT_PERSONAL])

            response.complete(Unit)
            runCurrent()
            val settled = model.state
            assertNull(settled.pendingRowActions[CHAT_PERSONAL])
            assertTrue(settled.projects.isEmpty())
            assertNull(settled.thread(CHAT_PERSONAL).projectId)
            assertNull(settled.failedRowAction)
        }
    }

    @Test
    fun movesFromDifferentPanesConfirmBothMembershipChanges() = runTest {
        val source = ProjectOrganizationService()
        source.moveResponse = source::publishMembership
        withRefreshedModel(source) { model ->
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
            assertTrue(model.moveThreadToProject(CHAT_IN_PROJECT, null, fromConversation = true))
            runCurrent()
            val state = model.state
            assertEquals(CHAT_PROJECT, state.confirmedThread(CHAT_PERSONAL).projectId)
            assertNull(state.confirmedThread(CHAT_IN_PROJECT).projectId)
            assertTrue(state.pendingRowActions.isEmpty())
            assertTrue(state.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun projectCommandsWaitForTheirOwnConnectionFailure() = runTest {
        val source = ProjectOrganizationService()
        source.moveResponse = { _, _, _ -> throw connectFailure() }
        source.deleteResponse = { throw connectFailure() }
        withRefreshedModel(source, settle = true) { model ->
            assertTrue(model.state.canRenameProject(CHAT_PROJECT))
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
            advanceUntilIdle()
            assertEquals(3, source.moveIds.size)
            assertEquals(1, source.moveIds.distinct().size)
            assertNull(model.state.thread(CHAT_PERSONAL).projectId)
            assertTrue(model.state.failedRowAction?.connectionFailed == true)

            model.deleteProject(CHAT_PROJECT)
            advanceUntilIdle()
            val failed = model.state
            assertEquals(3, source.deleteIds.size)
            assertEquals(1, source.deleteIds.distinct().size)
            assertEquals(CHAT_PROJECT, failed.projectList.deleteFeedback.single().projectId)
            assertEquals(CHAT_PROJECT, failed.projects.single().id)
            assertEquals(CHAT_PROJECT, failed.thread(CHAT_IN_PROJECT).projectId)
            assertTrue(failed.canDeleteProject(CHAT_PROJECT))

            source.deleteResponse = { source.publishDeletion(it) }
            model.deleteProject(CHAT_PROJECT)
            advanceUntilIdle()
            assertEquals(4, source.deleteIds.size)
            assertEquals(2, source.deleteIds.distinct().size)
            assertTrue(model.state.projects.isEmpty())
            assertNull(model.state.thread(CHAT_IN_PROJECT).projectId)
            assertTrue(model.state.projectList.deleteFeedback.isEmpty())
        }
    }

    @Test
    fun optimisticProjectDeletionUpdatesFiltersAndPreservesNewerConfirmedStateOnRollback() =
        runTest {
            val source = ProjectOrganizationService()
            source.publishProjectArchived(true, seqId(25))
            val response = CompletableDeferred<Unit>()
            source.deleteResponse = {
                response.await()
                throw httpError(409)
            }
            withRefreshedModel(source) { model ->
                assertEquals(
                    listOf(CHAT_PERSONAL),
                    chatListGroups(model.state, ChatListFilter.Inbox)
                        .flatMap { it.threads }
                        .map { it.id },
                )
                assertEquals(
                    listOf(CHAT_PROJECT),
                    chatListGroups(model.state, ChatListFilter.Archived).mapNotNull {
                        it.project?.id
                    },
                )

                model.deleteProject(CHAT_PROJECT)
                runCurrent()
                val deleting = model.state
                assertTrue(deleting.projects.isEmpty())
                assertEquals(
                    listOf(CHAT_PERSONAL, CHAT_IN_PROJECT),
                    chatListGroups(deleting, ChatListFilter.Inbox).single().threads.map { it.id },
                )
                assertTrue(
                    chatListGroups(deleting, ChatListFilter.Archived).none {
                        it.project != null || it.threads.isNotEmpty()
                    },
                )

                // Newer confirmed updates arriving while deletion is in flight survive rollback.
                source.publishProjectRename("Renamed", seqId(26))
                model.refreshMetadata()
                runCurrent()
                assertTrue(model.state.projects.isEmpty())

                response.complete(Unit)
                runCurrent()
                val rolledBack = model.state
                assertEquals(1, source.deleteIds.size)
                assertEquals(listOf("Renamed"), rolledBack.projects.map { it.name })
                assertEquals(CHAT_PROJECT, rolledBack.thread(CHAT_IN_PROJECT).projectId)
                assertEquals(
                    listOf(CHAT_PROJECT),
                    chatListGroups(rolledBack, ChatListFilter.Archived).mapNotNull {
                        it.project?.id
                    },
                )
                assertEquals(CHAT_PROJECT, rolledBack.projectList.deleteFeedback.single().projectId)
            }
        }

    @Test
    fun projectDeletionRetriesWithRetryAfterAndShortCircuitsOnFeedReceipt() = runTest {
        val source = ProjectOrganizationService(additionalProjectId = otherProject)
        val otherDeletes = mutableListOf<String>()
        val service =
            object : ChatListService by source {
                override suspend fun deleteProject(projectId: String, eventId: String) {
                    if (projectId == otherProject) {
                        otherDeletes += eventId
                        source.publishDeletion(eventId, projectId)
                    } else source.deleteProject(projectId, eventId)
                }
            }
        var attempts = 0
        source.deleteResponse = {
            when (++attempts) {
                1 -> throw httpError(429, retryAfterSeconds = 5)
                2 -> throw httpError(503)
                else -> error("Should short-circuit after feed receipt")
            }
        }
        withRefreshedModel(service) { model ->
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            assertEquals(1, source.deleteIds.size)

            model.deleteProject(CHAT_PROJECT)
            model.deleteProject(otherProject)
            runCurrent()
            assertEquals(1, source.deleteIds.size)
            assertEquals(1, otherDeletes.size)
            assertEquals(setOf(CHAT_PROJECT), model.state.projectList.pendingDeletes.keys)
            assertTrue(model.state.projects.none { it.id == otherProject })

            advance(3_000)
            assertEquals(1, source.deleteIds.size)
            advance(2_000)
            assertEquals(2, source.deleteIds.size)
            assertEquals(1, source.deleteIds.distinct().size)

            // Normal sync observes the deletion receipt during the second retry wait.
            source.publishDeletion(source.deleteIds.first())
            model.refreshMetadata()
            runCurrent()
            advance(3_000)
            val settled = model.state
            assertEquals(2, source.deleteIds.size)
            assertTrue(settled.projects.isEmpty())
            assertNull(settled.thread(CHAT_IN_PROJECT).projectId)
            assertNull(settled.confirmedThread(CHAT_IN_PROJECT).projectId)
            assertTrue(settled.projectList.deleteFeedback.isEmpty())
            assertFalse(settled.projectList.isDeleting(CHAT_PROJECT))
        }
    }

    @Test
    fun concurrent404ProjectDeletionSettlesSilentlyAfterFeedRefresh() = runTest {
        val source = ProjectOrganizationService()
        source.deleteResponse = {
            source.publishDeletion(seqId(27))
            throw httpError(404)
        }
        withRefreshedModel(source) { model ->
            model.deleteProject(CHAT_PROJECT)
            advanceUntilIdle()
            val settled = model.state
            assertEquals(1, source.deleteIds.size)
            assertTrue(settled.projects.isEmpty())
            assertNull(settled.thread(CHAT_IN_PROJECT).projectId)
            assertNull(settled.confirmedThread(CHAT_IN_PROJECT).projectId)
            assertTrue(settled.projectList.deleteFeedback.isEmpty())
            assertFalse(settled.projectList.isDeleting(CHAT_PROJECT))
        }
    }

    @Test
    fun projectDeletionDuringUnconfirmedMoveAvoidsOrphanGroupAndRestoresOnRollback() = runTest {
        val source = ProjectOrganizationService()
        source.moveResponse = { _, _, _ -> }
        val deleteResponse = CompletableDeferred<Unit>()
        source.deleteResponse = {
            deleteResponse.await()
            throw httpError(409)
        }
        withRefreshedModel(source) { model ->
            source.chatReadUnavailable = true
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
            runCurrent()
            assertEquals(CHAT_PROJECT, model.state.thread(CHAT_PERSONAL).projectId)

            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            val deleting = model.state
            assertTrue(deleting.projects.isEmpty())
            assertNull(deleting.thread(CHAT_PERSONAL).projectId)
            assertNull(deleting.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(1, chatListGroups(deleting).size)

            deleteResponse.complete(Unit)
            runCurrent()
            val rolledBack = model.state
            assertEquals(listOf(CHAT_PROJECT), rolledBack.projects.map { it.id })
            assertEquals(CHAT_PROJECT, rolledBack.thread(CHAT_PERSONAL).projectId)
            assertEquals(CHAT_PROJECT, rolledBack.projectList.deleteFeedback.single().projectId)
        }
    }

    @Test
    fun projectDeletionStopsRetryingWhenRetryAfterExceedsOperationFreshness() = runTest {
        val source = ProjectOrganizationService()
        source.deleteResponse = { throw httpError(429, retryAfterSeconds = 8L * 24 * 60 * 60) }
        withRefreshedModel(source) { model ->
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            val failed = model.state
            assertEquals(1, source.deleteIds.size)
            assertEquals(listOf("Research"), failed.projects.map { it.name })
            assertEquals(CHAT_PROJECT, failed.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(CHAT_PROJECT, failed.projectList.deleteFeedback.single().projectId)
            assertTrue(failed.projectList.pendingDeletes.isEmpty())
        }
    }

    @Test
    fun projectArchiveRetriesWithRetryAfterShortCircuitsOnReceiptAndRespectsFreshness() = runTest {
        val source = ProjectOrganizationService()
        var attempts = 0
        source.archiveResponse = { _, _ ->
            when (++attempts) {
                1 -> throw httpError(429, retryAfterSeconds = 5)
                2 -> throw httpError(503)
                else -> error("Should short-circuit after feed receipt")
            }
        }
        withRefreshedModel(source) { model ->
            assertTrue(model.setProjectArchived(CHAT_PROJECT, true))
            runCurrent()
            assertEquals(1, source.archiveIds.size)
            advance(3_000)
            assertEquals(1, source.archiveIds.size)
            advance(2_000)
            assertEquals(2, source.archiveIds.size)
            assertEquals(1, source.archiveIds.distinct().size)

            // Feed observes the archive event during the second retry wait and settles immediately.
            source.publishProjectArchived(true, source.archiveIds.first())
            model.refreshMetadata()
            runCurrent()
            val settledImmediately = model.state
            assertFalse(settledImmediately.projectList.organizing)
            assertNull(settledImmediately.projectList.organizationFailure)
            assertEquals(true, settledImmediately.projects.single().archived)

            advance(3_000)
            val settled = model.state
            assertEquals(2, source.archiveIds.size)
            assertFalse(settled.projectList.organizing)
            assertNull(settled.projectList.organizationFailure)
            assertEquals(true, settled.projects.single().archived)

            // Retry-After exceeding operation freshness stops immediately without replaying.
            source.archiveIds.clear()
            source.archiveResponse = { _, _ ->
                throw httpError(429, retryAfterSeconds = 8L * 24 * 60 * 60)
            }
            assertTrue(model.setProjectArchived(CHAT_PROJECT, false))
            runCurrent()
            assertEquals(1, source.archiveIds.size)
            assertFalse(model.state.projectList.organizing)
            assertEquals(true, model.state.projects.single().archived)
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListProjectMetadataModelTest : ChatListModelTestFixture() {
    private fun researchProjectService() =
        object : Service() {
            override suspend fun projectSnapshot() = singleProjectSnapshot("Research")

            override suspend fun projectEvents(since: Long) = EmptyProjectEvents
        }

    @Test
    fun legacyProjectCacheRendersThenRepairsArchiveMetadataAtTheSameCursor() = runTest {
        val root = temporary.newFolder()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val oldCache = cache(root, dispatcher)
        val project = ConfirmedProject(CHAT_PROJECT, "Research", CHAT_DATE, CHAT_DATE, "a0")
        oldCache.withLease {
            it.saveProjects(
                ProjectCheckpoint(ProjectArchive(listOf(project), CHAT_EVENT, 17)),
                1234,
            )
        }
        oldCache.close()
        execute(root, "ALTER TABLE project_scopes DROP COLUMN hasArchiveMetadata")
        execute(root, "PRAGMA user_version = 6")

        val snapshot = CompletableDeferred<Unit>()
        var snapshotReads = 0
        val service =
            object : Service() {
                override suspend fun projectSnapshot(): ProjectSnapshot {
                    snapshotReads++
                    snapshot.await()
                    return json.decodeFromString<ProjectSnapshot>(
                        """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","sortOrder":"a0","archived":true,"lastArchivedAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                    )
                }
            }
        val upgraded = cache(root, dispatcher)
        withRefreshedModel(service, chatCache = upgraded, settle = true) { model ->
            val cached = model.state
            assertEquals(ChatListSource.Cache, cached.projectsSource)
            assertEquals(listOf(project), cached.projects)
            assertFalse(cached.projectList.canOrganize(CHAT_PROJECT))
            assertEquals(1, snapshotReads)

            snapshot.complete(Unit)
            advanceUntilIdle()
            val updated = model.state
            assertEquals(ChatListSource.Network, updated.projectsSource)
            assertEquals(
                project.copy(archived = true, lastArchivedAt = CHAT_DATE),
                updated.projects.single(),
            )
            assertTrue(updated.projectList.canOrganize(CHAT_PROJECT))

            model.refreshMetadata()
            advanceUntilIdle()
            assertEquals(1, snapshotReads)
        }
        upgraded.withLease {
            val saved = checkNotNull(it.loadProjects())
            assertTrue(saved.hasArchiveMetadata)
            assertEquals(17L, saved.checkpoint.cursor.seqId)
            assertEquals(true, saved.checkpoint.archive.projects.single().archived)
        }
    }

    @Test
    fun unchangedProjectsSkipDiskButRetryAnEarlierFailedCommit() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = temporary.newFolder()
        val cache = cache(root, dispatcher)
        val disk = cache(root, dispatcher)
        var page = EmptyProjectEvents
        val service =
            object : TestChatService() {
                override suspend fun projectSnapshot() = singleProjectSnapshot("Before")

                override suspend fun projectEvents(since: Long) = page
            }
        withRefreshedModel(service, settle = true, chatCache = cache) { model ->
            assertEquals("Before", model.state.projects.single().name)
            page =
                ProjectEvents(
                    listOf(
                        projectEvent(
                            seqId = 17,
                            projectId = CHAT_IN_PROJECT,
                            name = "Missing project",
                        ),
                    ),
                    false,
                )
            model.refreshMetadata()
            advanceUntilIdle()
            assertEquals(ChatReadPhase.Failed, model.state.projectsPhase)
            assertEquals("Before", model.state.projects.single().name)

            page = EmptyProjectEvents
            execute(root, "UPDATE project_scopes SET confirmedAt = 1")
            model.refreshMetadata()
            advanceUntilIdle()
            assertEquals(ChatReadPhase.Ready, model.state.projectsPhase)
            disk.withLease { assertEquals(1L, it.loadProjects()?.confirmedAt) }

            execute(
                root,
                "CREATE TRIGGER fail_project_write BEFORE INSERT ON project_scopes BEGIN SELECT RAISE(ABORT, 'disk failure fixture'); END",
            )
            page = ProjectEvents(listOf(projectEvent(seqId = 17, name = "After")), false)
            model.refreshMetadata()
            advanceUntilIdle()
            assertEquals(ChatReadPhase.Ready, model.state.projectsPhase)
            assertEquals("After", model.state.projects.single().name)
            disk.withLease {
                val saved = checkNotNull(it.loadProjects())
                assertEquals(0L, saved.checkpoint.cursor.seqId)
                assertEquals("Before", checkNotNull(saved.rows).single().name)
            }

            execute(root, "DROP TRIGGER fail_project_write")
            page = EmptyProjectEvents
            model.refreshMetadata()
            advanceUntilIdle()
            assertEquals("After", model.state.projects.single().name)
            disk.withLease {
                val saved = checkNotNull(it.loadProjects())
                assertEquals(17L, saved.checkpoint.cursor.seqId)
                assertEquals("After", checkNotNull(saved.rows).single().name)
            }
        }
    }

    @Test
    fun unchangedSyncRestoresBothListsAfterTheSharedDatabaseIsRecreated() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var corruptNextHistoryRead = false
        val cache =
            interceptedCache(dispatcher) { sql ->
                if (corruptNextHistoryRead && sql.startsWith("SELECT * FROM history_scopes")) {
                    corruptNextHistoryRead = false
                    throw SQLException("Error code: 11, message: malformed database")
                }
            }
        val service = researchProjectService()
        try {
            withRefreshedModel(service, chatCache = cache, settle = true) { model ->
                val chats = checkNotNull(model.cache.load()).checkpoint
                val projects = checkNotNull(model.cache.loadProjects()).checkpoint

                corruptNextHistoryRead = true
                assertNull(model.cache.loadHistory(CHAT_PERSONAL))
                assertNull(model.cache.load())
                assertNull(model.cache.loadProjects())
                assertEquals("Personal chat", model.state.threads.single().title)
                assertEquals("Research", model.state.projects.single().name)

                service.listRead = { EmptyChatEvents }
                model.refresh()
                advanceUntilIdle()
                assertEquals(chats, model.cache.load()?.checkpoint)
                assertEquals(projects, model.cache.loadProjects()?.checkpoint)
            }
        } finally {
            cache.close()
        }
    }

    @Test
    fun corruptWriteRecoveryRecordsTheNewEpochForLaterUnchangedSyncs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var corruptNextChatWrite = false
        var corruptNextProjectWrite = false
        var chatScopeInserts = 0
        var projectScopeInserts = 0
        val cache =
            interceptedCache(dispatcher) { sql ->
                if (sql.contains("INSERT") && sql.contains("chat_scopes")) {
                    if (corruptNextChatWrite) {
                        corruptNextChatWrite = false
                        throw SQLException("Error code: 11, message: malformed database")
                    }
                    chatScopeInserts++
                }
                if (sql.contains("INSERT") && sql.contains("project_scopes")) {
                    if (corruptNextProjectWrite) {
                        corruptNextProjectWrite = false
                        throw SQLException("Error code: 11, message: malformed database")
                    }
                    projectScopeInserts++
                }
            }
        val service = researchProjectService()
        try {
            withCatchUpModel(service, chatCache = cache) { model ->
                corruptNextChatWrite = true
                model.refreshList()
                advanceUntilIdle()
                assertEquals(1, chatScopeInserts)
                val chats = checkNotNull(model.cache.load()).checkpoint

                service.listRead = { EmptyChatEvents }
                chatScopeInserts = 0
                model.refreshList()
                advanceUntilIdle()
                assertEquals(0, chatScopeInserts)

                corruptNextProjectWrite = true
                model.refreshMetadata()
                advanceUntilIdle()
                assertEquals(1, projectScopeInserts)
                val projects = checkNotNull(model.cache.loadProjects()).checkpoint

                projectScopeInserts = 0
                model.refreshMetadata()
                advanceUntilIdle()
                assertEquals(0, projectScopeInserts)

                // Project write corruption recreated the shared DB, so the next unchanged chat
                // sync repopulates chats once and returns to the fast path afterward.
                model.refreshList()
                advanceUntilIdle()
                assertEquals(1, chatScopeInserts)
                assertEquals(chats, model.cache.load()?.checkpoint)
                assertEquals(projects, model.cache.loadProjects()?.checkpoint)

                chatScopeInserts = 0
                model.refreshList()
                advanceUntilIdle()
                assertEquals(0, chatScopeInserts)
            }
        } finally {
            cache.close()
        }
    }

    @Test
    fun projectRefreshReplaysAReplacementAfterTheCachedCursorExpires() = runTest {
        val project = projectItem("Before")
        var snapshot = ProjectSnapshotVariant1(listOf(project), null, 0)
        val service =
            object : Service() {
                override suspend fun projectSnapshot() = snapshot

                override suspend fun projectEvents(since: Long): ProjectEvents {
                    if (since < snapshot.latestSeqId) throw httpError(410)
                    return EmptyProjectEvents
                }
            }
        withRefreshedModel(service, settle = true) { model ->
            assertEquals("Before", model.state.projects.single().name)
            snapshot =
                ProjectSnapshotVariant1(listOf(project.copy(name = "Replacement")), CHAT_EVENT, 17)
            model.refreshMetadata()
            advanceUntilIdle()
            val replaced = model.state
            assertEquals(ChatReadPhase.Ready, replaced.projectsPhase)
            assertEquals("Replacement", replaced.projects.single().name)

            model.refreshMetadata()
            advanceUntilIdle()
            assertEquals(replaced.projectList, model.state.projectList)
        }
    }

    @Test
    fun projectRefreshPublishesTheNewerCheckpointPreservedOnDisk() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = temporary.newFolder()
        val modelCache = cache(root, dispatcher)
        val diskCache = cache(root, dispatcher)
        val project = ConfirmedProject(CHAT_PROJECT, "From disk", CHAT_DATE, CHAT_DATE)
        val service =
            object : TestChatService() {
                override suspend fun projectSnapshot(): ProjectSnapshot {
                    diskCache.withLease {
                        assertTrue(
                            it.saveProjects(
                                ProjectCheckpoint(ProjectArchive(listOf(project), CHAT_EVENT, 17)),
                                100,
                            ),
                        )
                    }
                    return ProjectSnapshotVariant1(emptyList(), null, 0)
                }

                override suspend fun projectEvents(since: Long) = EmptyProjectEvents
            }
        withRefreshedModel(service, settle = true, chatCache = modelCache) { model ->
            assertEquals(listOf(project), model.state.projects)
        }
    }

    @Test
    fun heldProjectSnapshotDoesNotBlockTheListAndFailureRetainsConfirmedContent() = runTest {
        val store = ViewModelStore()
        val snapshot = CompletableDeferred<ProjectSnapshot>()
        withMainDispatcher(store, onFinally = { snapshot.cancel() }) { dispatcher ->
            val cache = cache(temporary.newFolder(), dispatcher)
            val service =
                object : Service() {
                    override suspend fun projectSnapshot() = snapshot.await()
                }
            val model = createModel(store, service, cache, dispatcher)
            model.refresh()
            runCurrent()
            assertEquals(ChatListSource.Network, model.state.source)
            assertEquals("Personal chat", model.state.threads.single().title)
            assertEquals(ChatReadPhase.Ready, model.state.indicatorsPhase)
            snapshot.completeExceptionally(IOException("offline"))
            advanceUntilIdle()
            assertEquals(ChatReadPhase.Failed, model.state.projectsPhase)
            assertEquals("Personal chat", model.state.threads.single().title)
            store.clear()
            cache.withLease {
                assertEquals(
                    "Personal chat",
                    replayChats(checkNotNull(it.load()).checkpoint).single().title,
                )
            }
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListPinModelTest : ChatListModelTestFixture() {
    private fun pinEvent(
        id: String,
        seq: Long,
        thread: String,
        kind: String,
        pinOrder: String? = null,
    ) =
        chatEventWire(
            id = id,
            seq = seq,
            thread = thread,
            kind = kind,
            extra = if (pinOrder == null) "" else ""","pinOrder":"$pinOrder"""",
        )

    private fun backToBackPinEvents(existing: String, first: String, second: String) =
        mutableListOf(
            chatEventWire(id = seqId(17), seq = 17, thread = existing),
            pinEvent(seqId(18), 18, existing, "pinned", "a0"),
            chatEventWire(id = seqId(19), seq = 19, thread = first),
            chatEventWire(id = seqId(20), seq = 20, thread = second),
        )

    private fun twoGroupPinEvents(
        outsideFirst: String,
        outsideSecond: String,
        outsideThird: String,
        projectPinned: String,
        projectUnpinned: String,
    ) =
        (pinnedEvents(outsideFirst, outsideSecond, outsideThird) +
                listOf(
                    chatEventWire(
                        id = seqId(25),
                        seq = 25,
                        thread = projectPinned,
                        extra = ""","projectId":"$CHAT_PROJECT"""",
                    ),
                    pinEvent(seqId(26), 26, projectPinned, "pinned", "a0"),
                    chatEventWire(
                        id = seqId(27),
                        seq = 27,
                        thread = projectUnpinned,
                        extra = ""","projectId":"$CHAT_PROJECT"""",
                    ),
                ))
            .toMutableList()

    @Test
    fun unreadFilterMovesNextToTheVisiblePinAndPreservesOtherRanks() = runTest {
        val first = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val hidden = CHAT_IN_PROJECT
        val last = CHAT_PERSONAL
        val events = pinnedEvents(first, hidden, last).toMutableList()
        val writes = mutableListOf<String>()
        val source =
            object : Service() {
                    override suspend fun chatEvents(since: Long?) = page(events)

                    override suspend fun reorderPinnedThread(
                        threadId: String,
                        pinOrder: String,
                        eventId: String,
                    ) {
                        writes.add(threadId)
                        events.add(pinEvent(eventId, 23, threadId, "sort_touched", pinOrder))
                    }
                }
                .apply {
                    statusRead = {
                        Indicators(
                            mapOf(
                                first to IndicatorsThreadsValue.UNREAD,
                                last to IndicatorsThreadsValue.UNREAD,
                            ),
                            mapOf(first to CHAT_DATE, last to CHAT_DATE),
                        )
                    }
                }
        withRefreshedModel(source, settle = true) { model ->
            model.selectFilter(ChatListFilter.Unread)
            assertEquals(listOf(first, last), model.state.group().threads.map { it.id })
            assertTrue(model.performRowAction(last, ChatRowAction.MovePinUp))
            advanceUntilIdle()
            val state = model.state
            assertEquals(listOf(last), writes)
            assertEquals(listOf(last, first), state.group().threads.map { it.id })
            assertEquals(listOf(last, first, hidden), state.threadIds())
            assertEquals("a0", state.thread(hidden).pinOrder)
        }
    }

    @Test
    fun aPinMoveRetryUsesTheConfirmedOrderAndAcceptsAnAuthoritativeRank() = runTest {
        val first = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val middle = CHAT_IN_PROJECT
        val last = CHAT_PERSONAL
        val events = pinnedEvents(first, middle, last, pinOrder = { "a$it" }).toMutableList()
        val requested = mutableListOf<String>()
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?) = page(events)

                override suspend fun reorderPinnedThread(
                    threadId: String,
                    pinOrder: String,
                    eventId: String,
                ) {
                    assertEquals(first, threadId)
                    requested.add(pinOrder)
                    if (requested.size == 1) throw lostResponse()
                    throw connectFailure("Request not delivered")
                }
            }
        withRefreshedModel(source) { model ->
            assertTrue(model.performRowAction(first, ChatRowAction.MovePinDown))
            runCurrent()
            assertEquals(listOf(first, middle, last), model.state.threadIds())
            assertEquals(ChatRowAction.MovePinDown, model.state.failedRowAction?.action)
            model.dismissRowActionFailure(checkNotNull(model.state.failedRowAction))

            assertTrue(model.performRowAction(first, ChatRowAction.MovePinDown))
            runCurrent()
            events.add(pinEvent(HISTORY_LAST_EVENT, 23, first, "sort_touched", "a1V"))
            model.refreshList()
            runCurrent()
            advance(3_000)

            val confirmed = model.state
            assertEquals(listOf("a1V", "a1V"), requested)
            assertEquals(listOf(middle, first, last), confirmed.threadIds())
            assertNull(confirmed.failedRowAction)
        }
    }

    @Test
    fun rejectedPinReorderKeepsTheSubmittedStepAndDiscardsTheUnsentStep() = runTest {
        val moved = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val next = CHAT_IN_PROJECT
        val rejected = "33333333-3333-4333-8333-333333333333"
        val submitted = CHAT_PERSONAL
        val events = pinnedEvents(moved, next, rejected, submitted).toMutableList()
        val hold = CompletableDeferred<Unit>()
        val readback = CompletableDeferred<Unit>()
        val requested = mutableListOf<String>()
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (since != null) readback.await()
                    return page(events)
                }

                override suspend fun reorderPinnedThread(
                    threadId: String,
                    pinOrder: String,
                    eventId: String,
                ) {
                    requested.add(threadId)
                    if (threadId == rejected) {
                        hold.await()
                        throw httpError(400)
                    }
                    events.add(pinEvent(eventId, 25, threadId, "sort_touched", pinOrder))
                }
            }
        withRefreshedModel(source) { model ->
            assertTrue(model.performRowAction(moved, ChatRowAction.MovePinDown))
            runCurrent()
            assertEquals(listOf(next, moved, rejected, submitted), model.state.threadIds())

            hold.complete(Unit)
            runCurrent()
            val partial = model.state
            assertEquals(ChatReadPhase.Loading, partial.listPhase)
            assertEquals(ChatRowAction.MovePinDown, partial.failedRowAction?.action)
            assertEquals(listOf(submitted, rejected), requested)
            assertEquals(
                mapOf(moved to "a0", next to "a0", rejected to "a0", submitted to "a3"),
                partial.threads.associate { it.id to it.pinOrder },
            )

            events.add(pinEvent(HISTORY_LAST_EVENT, 26, submitted, "sort_touched", "a4"))
            readback.complete(Unit)
            runCurrent()
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertEquals("a4", model.state.thread(submitted).pinOrder)
        }
    }

    @Test
    fun aPartialPinMoveRestoresItsUnknownRankAndAppliesTheLateEvent() = runTest {
        val moved = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val submitted = CHAT_PERSONAL
        val events = pinnedEvents(moved, CHAT_IN_PROJECT, submitted).toMutableList()
        val attempted = mutableListOf<String>()
        var readUnavailable = false
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (since != null && readUnavailable) throw httpError(503)
                    return page(events)
                }

                override suspend fun reorderPinnedThread(
                    threadId: String,
                    pinOrder: String,
                    eventId: String,
                ) {
                    attempted.add(threadId)
                    throw lostResponse()
                }
            }
        withRefreshedModel(source) { model ->
            assertTrue(model.performRowAction(moved, ChatRowAction.MovePinDown))
            runCurrent()
            val partial = model.state
            val failure = checkNotNull(partial.failedRowAction)
            assertEquals(ChatRowAction.MovePinDown, failure.action)
            assertEquals("a0", partial.thread(moved).pinOrder)
            assertEquals("a0", partial.thread(submitted).pinOrder)

            readUnavailable = true
            model.refreshList()
            model.dismissRowActionFailure(failure)
            runCurrent()
            val retrying = model.state
            assertEquals(ChatListReadFailure.Retrying, retrying.listReadFailure)
            assertEquals("a0", retrying.thread(submitted).pinOrder)

            readUnavailable = false
            advance(3_000)
            val recovered = model.state
            assertEquals(ChatReadPhase.Ready, recovered.listPhase)
            assertEquals("a0", recovered.thread(submitted).pinOrder)
            assertEquals("a0", recovered.confirmedThread(submitted).pinOrder)

            events.add(pinEvent(HISTORY_LAST_EVENT, 23, submitted, "sort_touched", "a2"))
            model.refreshList()
            runCurrent()
            assertEquals("a2", model.state.confirmedThread(submitted).pinOrder)
            assertEquals(listOf(submitted), attempted)
        }
    }

    @Test
    fun backToBackPinningInSameGroupUsesOptimisticRanksWhileWriteAndReadbackWait() = runTest {
        val existing = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val first = CHAT_PERSONAL
        val second = CHAT_IN_PROJECT
        val events = backToBackPinEvents(existing, first, second)
        val firstWrite = CompletableDeferred<Unit>()
        val secondWrite = CompletableDeferred<Unit>()
        val readback = CompletableDeferred<Unit>()
        val writes = mutableListOf<Pair<String, String?>>()
        var nextSeq = 21L
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (since != null) readback.await()
                    return page(events)
                }

                override suspend fun setPinned(
                    threadId: String,
                    pinOrder: String?,
                    eventId: String,
                ) {
                    writes += threadId to pinOrder
                    if (threadId == first) firstWrite.await() else secondWrite.await()
                    events += pinEvent(eventId, nextSeq++, threadId, "pinned", pinOrder)
                }
            }
        withRefreshedModel(source) { model ->
            assertTrue(model.performRowAction(first, ChatRowAction.Pin))
            runCurrent()

            val afterFirst = model.state
            assertEquals(ChatRowAction.Pin, afterFirst.pendingRowActions[first])
            assertTrue(ChatRowAction.Pin in afterFirst.actionsFor(second))
            assertTrue(ChatRowAction.Unpin in afterFirst.actionsFor(existing))

            assertTrue(model.performRowAction(second, ChatRowAction.Pin))
            runCurrent()

            assertEquals(listOf(second, first, existing), model.state.threadIds())
            val firstRank = checkNotNull(writes.single { it.first == first }.second)
            val secondRank = checkNotNull(writes.single { it.first == second }.second)
            assertTrue(secondRank < firstRank && firstRank < "a0")

            firstWrite.complete(Unit)
            secondWrite.complete(Unit)
            runCurrent()
            // Even while confirmation readback is held, pin actions stay available on other rows.
            assertTrue(ChatRowAction.MovePinUp in model.state.actionsFor(existing))

            readback.complete(Unit)
            runCurrent()
            val settled = model.state
            assertTrue(settled.pendingRowActions.isEmpty())
            assertEquals(listOf(second, first, existing), settled.confirmedThreads.map { it.id })
        }
    }

    @Test
    fun rejectedFirstBackToBackPinLeavesSecondPinValidlyOrdered() = runTest {
        val existing = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val first = CHAT_PERSONAL
        val second = CHAT_IN_PROJECT
        val events = backToBackPinEvents(existing, first, second)
        val firstWrite = CompletableDeferred<Unit>()
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?) = page(events)

                override suspend fun setPinned(
                    threadId: String,
                    pinOrder: String?,
                    eventId: String,
                ) {
                    if (threadId == first) {
                        firstWrite.await()
                        throw httpError(400)
                    }
                    events += pinEvent(eventId, 21, threadId, "pinned", pinOrder)
                }
            }
        withRefreshedModel(source) { model ->
            assertTrue(model.performRowAction(first, ChatRowAction.Pin))
            runCurrent()
            assertTrue(model.performRowAction(second, ChatRowAction.Pin))
            runCurrent()
            firstWrite.complete(Unit)
            runCurrent()

            val settled = model.state
            assertEquals(ChatRowAction.Pin, settled.failedRowAction?.action)
            assertEquals(listOf(second, existing, first), settled.threadIds())
            assertNull(settled.thread(first).pinnedAt)
            assertNotNull(settled.thread(second).pinnedAt)
            assertTrue(checkNotNull(settled.thread(second).pinOrder) < "a0")
        }
    }

    @Test
    fun pinReorderLocksOwnGroupOnlyDuringSubmitAndNeverBlocksOtherGroupsOrUnpin() = runTest {
        val outsideFirst = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val outsideSecond = "33333333-3333-4333-8333-333333333333"
        val outsideThird = CHAT_PERSONAL
        val projectPinned = CHAT_IN_PROJECT
        val projectUnpinned = "44444444-4444-4444-8444-444444444444"
        val events =
            twoGroupPinEvents(
                outsideFirst,
                outsideSecond,
                outsideThird,
                projectPinned,
                projectUnpinned,
            )
        val reorderWrite = CompletableDeferred<Unit>()
        val unpinWrite = CompletableDeferred<Unit>()
        val readback = CompletableDeferred<Unit>()
        var nextSeq = 28L
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (since != null) readback.await()
                    return page(events)
                }

                override suspend fun projectSnapshot() = singleProjectSnapshot()

                override suspend fun reorderPinnedThread(
                    threadId: String,
                    pinOrder: String,
                    eventId: String,
                ) {
                    reorderWrite.await()
                    events += pinEvent(eventId, nextSeq++, threadId, "sort_touched", pinOrder)
                }

                override suspend fun setPinned(
                    threadId: String,
                    pinOrder: String?,
                    eventId: String,
                ) {
                    if (pinOrder == null) unpinWrite.await()
                    events +=
                        pinEvent(
                            eventId,
                            nextSeq++,
                            threadId,
                            if (pinOrder == null) "unpinned" else "pinned",
                            pinOrder,
                        )
                }
            }
        withRefreshedModel(source) { model ->
            // Start tied-suffix MovePinDown in Outside Projects and hold it during submit.
            assertTrue(model.performRowAction(outsideFirst, ChatRowAction.MovePinDown))
            runCurrent()

            val duringSubmit = model.state
            // Same group locks Pin/Unpin/MovePin* while tied-suffix reorder writes are in flight.
            val sameGroupActions = duringSubmit.actionsFor(outsideThird)
            assertFalse(ChatRowAction.Unpin in sameGroupActions)
            assertFalse(ChatRowAction.MovePinUp in sameGroupActions)
            assertFalse(
                ChatRowAction.Unpin in duringSubmit.rowActions(duringSubmit.thread(outsideThird)),
            )

            // Independent Project group remains completely unlocked (including Conversation Unpin).
            assertTrue(ChatRowAction.Pin in duringSubmit.actionsFor(projectUnpinned, CHAT_PROJECT))
            assertTrue(ChatRowAction.Unpin in duringSubmit.actionsFor(projectPinned, CHAT_PROJECT))
            assertTrue(
                ChatRowAction.Unpin in duringSubmit.rowActions(duringSubmit.thread(projectPinned)),
            )

            // Unpin in Project group never blocks pinning another chat in that same Project group.
            assertTrue(model.performRowAction(projectPinned, ChatRowAction.Unpin))
            runCurrent()
            assertTrue(ChatRowAction.Pin in model.state.actionsFor(projectUnpinned, CHAT_PROJECT))

            // Releasing submit unlocks Outside Projects immediately even while awaitListRead waits.
            reorderWrite.complete(Unit)
            runCurrent()
            val readbackPeerActions = model.state.actionsFor(outsideThird)
            assertTrue(ChatRowAction.Unpin in readbackPeerActions)
            assertTrue(ChatRowAction.MovePinUp in readbackPeerActions)

            unpinWrite.complete(Unit)
            readback.complete(Unit)
            runCurrent()
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertTrue(model.state.activePinOrderLocks.isEmpty())
        }
    }

    @Test
    fun pinActionsRemainAvailableOnNetworkReadFailureWhileCacheWaitsForNetwork() = runTest {
        val root = temporary.newFolder()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val existingCache = cache(root, dispatcher)
        val firstChat =
            ConfirmedChat(
                id = CHAT_PERSONAL,
                projectId = null,
                title = "Personal",
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                sortAt = CHAT_DATE,
                pinnedAt = CHAT_DATE,
                archived = false,
                renamedAt = null,
                pinOrder = "a0",
            )
        val secondChat =
            ConfirmedChat(
                id = CHAT_IN_PROJECT,
                projectId = null,
                title = "Second",
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                sortAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        existingCache.withLease {
            it.save(
                ChatCheckpoint(
                    ChatArchive(listOf(firstChat, secondChat)),
                    ChatCursor(CHAT_EVENT, 17),
                    emptyList(),
                    ChatCursor(CHAT_EVENT, 17),
                ),
                100L,
            )
        }
        existingCache.close()

        val initialRead = CompletableDeferred<Unit>()
        var failFollowUpRead = false
        val events =
            mutableListOf(
                chatEventWire(id = seqId(18), seq = 18, thread = CHAT_PERSONAL),
                pinEvent(seqId(19), 19, CHAT_PERSONAL, "pinned", "a0"),
                chatEventWire(id = seqId(20), seq = 20, thread = CHAT_IN_PROJECT),
            )
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (since == 17L && !initialRead.isCompleted) initialRead.await()
                    if (failFollowUpRead) throw httpError(500)
                    return page(events)
                }
            }
        withRefreshedModel(source, chatCache = cache(root, dispatcher)) { model ->
            val cached = model.state
            assertEquals(ChatListSource.Cache, cached.source)
            assertFalse(ChatRowAction.Pin in cached.actionsFor(CHAT_IN_PROJECT))

            initialRead.complete(Unit)
            runCurrent()
            assertEquals(ChatListSource.Network, model.state.source)

            failFollowUpRead = true
            model.refreshList()
            runCurrent()
            val failed = model.state
            assertEquals(ChatReadPhase.Failed, failed.listPhase)
            assertEquals(ChatListReadFailure.Retrying, failed.listReadFailure)
            assertTrue(ChatRowAction.Pin in failed.actionsFor(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun moveProjectOnlyGatesDeletionOfInvolvedProjectsDuringSubmit() = runTest {
        val otherProject = "55555555-5555-4555-8555-555555555555"
        val source = ProjectOrganizationService(additionalProjectId = otherProject)
        val moveWrite = CompletableDeferred<Unit>()
        val readback = CompletableDeferred<Unit>()
        var blockReadback = false
        val wrapped =
            object : ChatListService by source {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (blockReadback && since != null) readback.await()
                    return source.chatEvents(since)
                }
            }
        source.moveResponse = { thread, project, event ->
            moveWrite.await()
            source.publishMembership(thread, project, event)
        }
        withRefreshedModel(wrapped) { model ->
            assertTrue(model.state.canDeleteProject(CHAT_PROJECT))
            assertTrue(model.state.canDeleteProject(otherProject))

            blockReadback = true
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
            runCurrent()

            val duringSubmit = model.state
            assertFalse(duringSubmit.canDeleteProject(CHAT_PROJECT))
            assertTrue(duringSubmit.canDeleteProject(otherProject))

            moveWrite.complete(Unit)
            runCurrent()

            val duringReadback = model.state
            assertEquals(ChatRowAction.MoveProject, duringReadback.pendingRowActions[CHAT_PERSONAL])
            assertTrue(duringReadback.canDeleteProject(CHAT_PROJECT))
            assertTrue(duringReadback.canDeleteProject(otherProject))

            readback.complete(Unit)
            runCurrent()
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertTrue(model.state.inFlightProjectMoves.isEmpty())
        }
    }

    @Test
    fun uncertainPinMoveKeepsOwnGroupLockUntilReadbackSettlesWhileLeavingOtherGroupsUnlocked() =
        runTest {
            val outsideFirst = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
            val outsideSecond = "33333333-3333-4333-8333-333333333333"
            val outsideThird = CHAT_PERSONAL
            val projectPinned = CHAT_IN_PROJECT
            val projectUnpinned = "44444444-4444-4444-8444-444444444444"
            val events =
                twoGroupPinEvents(
                    outsideFirst,
                    outsideSecond,
                    outsideThird,
                    projectPinned,
                    projectUnpinned,
                )
            val readback = CompletableDeferred<Unit>()
            val source =
                object : Service() {
                    override suspend fun chatEvents(since: Long?): ChatEvents {
                        if (since != null) readback.await()
                        return page(events)
                    }

                    override suspend fun projectSnapshot() = singleProjectSnapshot()

                    override suspend fun reorderPinnedThread(
                        threadId: String,
                        pinOrder: String,
                        eventId: String,
                    ) {
                        throw lostResponse()
                    }
                }
            withRefreshedModel(source) { model ->
                assertTrue(model.performRowAction(outsideFirst, ChatRowAction.MovePinDown))
                runCurrent()

                // While confirm waits for readback on the uncertain write, own group stays locked.
                val waitingReadback = model.state
                assertTrue(outsideFirst in waitingReadback.activePinOrderLocks)
                val lockedActions = waitingReadback.actionsFor(outsideThird)
                assertFalse(ChatRowAction.Unpin in lockedActions)
                assertFalse(ChatRowAction.MovePinUp in lockedActions)
                assertTrue(
                    ChatRowAction.Pin in waitingReadback.actionsFor(projectUnpinned, CHAT_PROJECT),
                )

                readback.complete(Unit)
                runCurrent()
                val settled = model.state
                assertEquals(ChatRowAction.MovePinDown, settled.failedRowAction?.action)
                assertTrue(settled.pendingRowActions.isEmpty())
                assertTrue(settled.activePinOrderLocks.isEmpty())
                val settledActions = settled.actionsFor(outsideThird)
                assertTrue(ChatRowAction.Unpin in settledActions)
                assertTrue(ChatRowAction.MovePinUp in settledActions)
            }
        }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListUnreadReconciliationModelTest : ChatListModelTestFixture() {
    @Test
    fun earlierUnreadReadbackCannotUndoAReadWithoutAPreviousWatermark() = runTest {
        val unreadReadback = CompletableDeferred<Indicators>()
        val readWrite = CompletableDeferred<ReadState>()
        val unread = unreadIndicators()
        val source =
            object : Service() {
                    override suspend fun markUnread(threadId: String) = ReadState(null)

                    override suspend fun markRead(threadId: String, throughEventId: String?) =
                        readWrite.await()
                }
                .apply { statusRead = { EmptyIndicators } }
        withRefreshedModel(source, settle = true) { model ->
            source.statusRead = { unreadReadback.await() }
            model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread)
            runCurrent()
            assertTrue(model.state.isUnread(CHAT_PERSONAL))

            model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead)
            runCurrent()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
            unreadReadback.complete(unread)
            runCurrent()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))

            source.statusRead = { unread }
            readWrite.completeExceptionally(httpError(404))
            advanceUntilIdle()
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
        }
    }

    @Test
    fun rejectedUnreadKeepsAnEarlierReadReceiptWhileIndicatorsArePending() = runTest {
        val readback = CompletableDeferred<Indicators>()
        val source =
            object : Service() {
                    override suspend fun markRead(threadId: String, throughEventId: String?) =
                        ReadState(CHAT_DATE)

                    override suspend fun markUnread(threadId: String): ReadState =
                        throw httpError(404)
                }
                .apply { statusRead = { unreadIndicators() } }
        withRefreshedModel(source, settle = true) { model ->
            source.statusRead = { readback.await() }
            model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead)
            runCurrent()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))

            model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread)
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
            runCurrent()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
            assertEquals(ChatRowAction.MarkUnread, model.state.failedRowAction?.action)

            model.dismissRowActionFailure(checkNotNull(model.state.failedRowAction))
            readback.completeExceptionally(IOException("status unavailable"))
            advanceUntilIdle()
            assertEquals(ChatReadPhase.Failed, model.state.indicatorsPhase)
            assertNull(model.state.failedRowAction)
            assertFalse(model.state.isUnread(CHAT_PERSONAL))

            source.statusRead = { EmptyIndicators }
            model.refreshIndicators()
            advanceUntilIdle()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
        }
    }

    @Test
    fun lostReadResponseRollsBackAndLaterAcceptsAnAuthoritativeWatermark() = runTest {
        val realtime = TestRealtimeService()
        var confirmedAt: String? = null
        var writes = 0
        val source =
            object : Service() {
                    override suspend fun markRead(
                        threadId: String,
                        throughEventId: String?,
                    ): ReadState {
                        writes++
                        throw lostResponse()
                    }

                    override suspend fun threadDetail(threadId: String) = ThreadDetail(confirmedAt)
                }
                .apply { statusRead = { unreadIndicators() } }
        withCatchUpModel(source, realtime) { model ->
            model.refresh()
            model.updates.foreground(true)
            advanceUntilIdle()
            model.selectFilter(ChatListFilter.Unread)
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            advanceUntilIdle()
            val pending = model.state
            assertTrue(pending.isUnread(CHAT_PERSONAL))
            assertTrue(pending.readIntents.isEmpty())
            assertEquals(ChatRowAction.MarkRead, pending.failedRowAction?.action)
            assertNull(pending.rowUndo)
            model.dismissRowActionFailure(checkNotNull(pending.failedRowAction))

            confirmedAt = CHAT_DATE
            realtime.invalidate(ChatChanges(readCursor = true))
            advanceUntilIdle()
            val confirmed = model.state
            assertEquals(1, writes)
            assertFalse(confirmed.isUnread(CHAT_PERSONAL))
            assertTrue(confirmed.readIntents.isEmpty())
            assertNull(confirmed.failedRowAction)
            assertNull(confirmed.rowUndo)
        }
    }

    @Test
    fun indicatorRefreshConfirmsALostUnreadResponseOutsideTheUnreadWindow() = runTest {
        var lastReadAt: String? = CHAT_DATE
        var writes = 0
        val source =
            object : Service() {
                    override suspend fun markUnread(threadId: String): ReadState {
                        writes++
                        throw lostResponse()
                    }

                    override suspend fun threadDetail(threadId: String) = ThreadDetail(lastReadAt)
                }
                .apply { statusRead = { EmptyIndicators } }
        withRefreshedModel(source) { model ->
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread))
            runCurrent()
            val pending = model.state
            assertFalse(pending.isUnread(CHAT_PERSONAL))
            assertEquals(ChatRowAction.MarkUnread, pending.failedRowAction?.action)
            model.dismissRowActionFailure(checkNotNull(pending.failedRowAction))

            lastReadAt = null
            model.refreshIndicators()
            runCurrent()
            val confirmed = model.state
            assertTrue(confirmed.readIntents.isEmpty())
            assertNull(confirmed.failedRowAction)
            assertNull(confirmed.rowUndo)
            assertEquals(1, writes)
        }
    }

    @Test
    fun aDeniedReadCursorCheckClearsTheOpenHistoryAndPosition() = runTest {
        checkCursorDenial(retained = false) { model, service ->
            service.detail = { throw httpError(404) }
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread))
        }
    }

    @Test
    fun aLateReadCursorDenialCannotEraseAReconfirmedHistory() = runTest {
        checkCursorDenial(retained = true) { model, service ->
            val held = service.holdNextDetail {
                assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread))
            }
            model.history.refresh()
            model.history.uiState.first { it.phase == HistoryPhase.Ready }
            held.completeExceptionally(httpError(404))
        }
    }

    @Test
    fun aSuccessfulDetailRetrySupersedesAReadCursorDenialStartedDuringBackoff() = runTest {
        checkCursorDenial(retained = true) { model, service ->
            service.detail = { throw httpError(503) }
            model.history.invalidateDetail(CHAT_PERSONAL)
            runCurrent()
            assertEquals(ChatReadPhase.Loading, model.history.uiState.value.detailPhase)
            val held = service.holdNextDetail {
                assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread))
            }
            model.history.uiState.first { it.detailPhase == ChatReadPhase.Ready }
            held.completeExceptionally(httpError(404))
        }
    }

    @Test
    fun aNewerReadCursorCheckSupersedesAnOlderForegroundDetailDenial() = runTest {
        checkCursorDenial(retained = true) { model, service ->
            val held = service.holdNextDetail { model.history.invalidateDetail(CHAT_PERSONAL) }
            assertEquals(ChatReadPhase.Loading, model.history.uiState.value.detailPhase)
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread))
            runCurrent()
            assertTrue(model.state.readIntents.isEmpty())
            assertEquals(ChatReadPhase.Ready, model.history.uiState.value.detailPhase)
            assertEquals(ThreadDetail(null), model.history.uiState.value.detail)
            held.completeExceptionally(httpError(403))
        }
    }

    @Test
    fun aReadCursorCheckDuringBackoffCannotHideALaterDetailDenial() = runTest {
        checkCursorDenial(retained = false) { model, service ->
            service.detail = { throw httpError(503) }
            model.history.invalidateDetail(CHAT_PERSONAL)
            runCurrent()
            val held = service.holdNextDetail {
                assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread))
            }
            held.complete(ThreadDetail(null))
            runCurrent()
            assertEquals(ChatReadPhase.Loading, model.history.uiState.value.detailPhase)
            service.detail = { throw httpError(403) }
        }
    }

    @Test
    fun anotherChatsDetailSuccessCannotHideTheOpenChatsDenial() = runTest {
        checkCursorDenial(retained = false) { model, service ->
            val held = service.holdNextDetail { model.history.invalidateDetail(CHAT_PERSONAL) }
            assertEquals(false, model.acceptedChatIsMissing(CHAT_IN_PROJECT))
            assertEquals(ChatReadPhase.Loading, model.history.uiState.value.detailPhase)
            held.completeExceptionally(httpError(403))
        }
    }

    private inner class LostReadReceipt : Service() {
        init {
            statusRead = { EmptyIndicators }
        }

        var detail: suspend () -> ThreadDetail = { ThreadDetail(CHAT_DATE) }

        suspend fun holdNextDetail(start: () -> Unit): CompletableDeferred<ThreadDetail> {
            val started = CompletableDeferred<Unit>()
            val held = CompletableDeferred<ThreadDetail>()
            detail = {
                detail = { ThreadDetail(null) }
                started.complete(Unit)
                held.await()
            }
            start()
            started.await()
            return held
        }

        override suspend fun markUnread(threadId: String): ReadState = throw lostResponse()

        override suspend fun threadDetail(threadId: String) = detail()

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
            HistoryPage(emptyList(), cursor, false)
    }

    private suspend fun TestScope.checkCursorDenial(
        retained: Boolean,
        exercise: suspend (ChatListModel, LostReadReceipt) -> Unit,
    ) {
        val source = LostReadReceipt()
        withRefreshedModel(source) { model ->
            val chat = model.state.threads.single()
            val checkpoint = historyCheckpoint(chat.id)
            model.cache.saveHistory(checkpoint, 1234)
            val position = ConversationAnchor(HISTORY_LAST_EVENT, 12f)
            model.cache.saveReadingAnchor(chat.id, position)
            model.history.open(chat)
            model.history.uiState.first {
                it.phase == HistoryPhase.Ready && it.detailPhase == ChatReadPhase.Ready
            }
            assertEquals(position, model.history.restoreReadingAnchor(chat.id))
            exercise(model, source)
            advanceUntilIdle()
            assertEquals(retained, model.history.uiState.value.transcript != null)
            assertEquals(
                if (retained) position else null,
                model.history.restoreReadingAnchor(chat.id),
            )
            assertEquals(
                if (retained) checkpoint else null,
                model.cache.loadHistory(chat.id)?.checkpoint,
            )
            assertEquals(if (retained) position else null, model.cache.loadReadingAnchor(chat.id))
        }
    }

    private suspend fun TestScope.withLostReadThenUnread(
        source: Service,
        firstReadback: CompletableDeferred<Indicators>,
        exercise: suspend (ChatListModel, suspend () -> Indicators) -> Unit,
    ) {
        withRefreshedModel(source) { model ->
            val unreadSnapshot = source.statusRead
            source.statusRead = { firstReadback.await() }
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            runCurrent()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread))
            runCurrent()
            exercise(model, unreadSnapshot)
        }
    }

    @Test
    fun canonical401FromReadCursorConfirmationReachesTheSessionOwner() = runTest {
        val rejected = httpError(401)
        val failures = mutableListOf<Exception>()
        var confirmations = 0
        val source =
            object : Service() {
                    override suspend fun markUnread(threadId: String): ReadState =
                        throw lostResponse()

                    override suspend fun threadDetail(threadId: String): ThreadDetail {
                        confirmations++
                        throw rejected
                    }
                }
                .apply { statusRead = { EmptyIndicators } }
        withRefreshedModel(source, onFailure = { failures.add(it) }) { model ->
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread))
            runCurrent()
            assertEquals(1, confirmations)
            assertTrue(failures.contains(rejected))
        }
    }

    @Test
    fun anOldUnreadSnapshotCannotConfirmTheInverseOfAnUnconfirmedRead() = runTest {
        var lastReadAt: String? = null
        val firstReadback = CompletableDeferred<Indicators>()
        val source =
            object : Service() {
                    override suspend fun markRead(
                        threadId: String,
                        throughEventId: String?,
                    ): ReadState = throw lostResponse("Read response lost")

                    override suspend fun markUnread(threadId: String): ReadState =
                        throw lostResponse("Unread response lost")

                    override suspend fun threadDetail(threadId: String) = ThreadDetail(lastReadAt)
                }
                .apply { statusRead = { unreadIndicators() } }
        withLostReadThenUnread(source, firstReadback) { model, unreadSnapshot ->
            source.statusRead = unreadSnapshot
            firstReadback.complete(unreadSnapshot())
            runCurrent()
            val pending = checkNotNull(model.state.failedRowAction)
            assertEquals(ChatRowAction.MarkUnread, pending.action)
            assertTrue(model.state.isUnread(CHAT_PERSONAL))

            // The first write appears after the indicator snapshot was taken.
            lastReadAt = CHAT_DATE
            model.refreshIndicators()
            runCurrent()
            assertSame(pending, model.state.failedRowAction)
            assertTrue(model.state.isUnread(CHAT_PERSONAL))

            lastReadAt = null
            model.dismissRowActionFailure(pending)
            model.refreshIndicators()
            runCurrent()
            val confirmed = model.state
            assertTrue(confirmed.isUnread(CHAT_PERSONAL))
            assertTrue(confirmed.readIntents.isEmpty())
            assertNull(confirmed.failedRowAction)
            assertNull(confirmed.rowUndo)
        }
    }

    @Test
    fun aConfirmedUnreadWriteWinsOverAnEarlierPendingReadback() = runTest {
        val firstReadback = CompletableDeferred<Indicators>()
        val source =
            object : Service() {
                    override suspend fun markRead(
                        threadId: String,
                        throughEventId: String?,
                    ): ReadState = throw lostResponse()

                    override suspend fun markUnread(threadId: String) = ReadState(null)

                    override suspend fun threadDetail(threadId: String) = ThreadDetail(null)
                }
                .apply { statusRead = { unreadIndicators() } }
        withLostReadThenUnread(source, firstReadback) { model, unreadSnapshot ->
            source.statusRead = unreadSnapshot
            firstReadback.complete(EmptyIndicators)
            runCurrent()
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
            assertTrue(model.state.readIntents.isEmpty())
            assertNull(model.state.failedRowAction)
        }
    }

    @Test
    fun anUnconfirmedReadCannotCancelAnUndeliveredUnreadWrite() = runTest {
        var unreadWrites = 0
        val firstReadback = CompletableDeferred<Indicators>()
        val source =
            object : Service() {
                    override suspend fun markRead(
                        threadId: String,
                        throughEventId: String?,
                    ): ReadState = throw lostResponse()

                    override suspend fun markUnread(threadId: String): ReadState {
                        if (++unreadWrites == 1) throw connectFailure("Request not delivered")
                        return ReadState(null)
                    }

                    override suspend fun threadDetail(threadId: String) = ThreadDetail(null)
                }
                .apply { statusRead = { unreadIndicators() } }
        withLostReadThenUnread(source, firstReadback) { model, unreadSnapshot ->
            assertEquals(1, unreadWrites)
            advance(3_000)
            assertEquals(2, unreadWrites)
            source.statusRead = unreadSnapshot
            firstReadback.complete(unreadSnapshot())
            runCurrent()
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
            assertNull(model.state.failedRowAction)
        }
    }

    @Test
    fun aRetryPreflightCannotEraseANewerUnreadSnapshot() = runTest {
        var confirmedReadAt: String? = null
        var writes = 0
        val source =
            object : Service() {
                    override suspend fun markRead(
                        threadId: String,
                        throughEventId: String?,
                    ): ReadState {
                        writes++
                        throw connectFailure("Request not delivered")
                    }

                    override suspend fun threadDetail(threadId: String): ThreadDetail {
                        val snapshot = ThreadDetail(confirmedReadAt)
                        // Another client marks unread before the trailing indicators request.
                        confirmedReadAt = null
                        return snapshot
                    }
                }
                .apply {
                    statusRead = {
                        if (confirmedReadAt == null) unreadIndicators() else EmptyIndicators
                    }
                }
        withRefreshedModel(source) { model ->
            model.selectFilter(ChatListFilter.Unread)
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            runCurrent()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))

            confirmedReadAt = CHAT_DATE
            advance(3_000)

            val settled = model.state
            assertEquals(1, writes)
            assertTrue(settled.isUnread(CHAT_PERSONAL))
            assertTrue(settled.readIntents.isEmpty())
            assertNull(settled.rowUndo)
        }
    }

    @Test
    fun ambiguousUnreadWriteRollsBackOfflineAndReconcilesAfterReconnect() = runTest {
        val response = CompletableDeferred<ReadState>()
        val source =
            object : Service() {
                    override suspend fun markUnread(threadId: String) = response.await()
                }
                .apply { statusRead = { EmptyIndicators } }
        withRefreshedModel(source, settle = true) { model ->
            model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread)
            runCurrent()
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
            source.statusRead = { throw IOException("offline") }
            response.completeExceptionally(IOException("response lost"))
            advanceUntilIdle()
            assertEquals(ChatReadPhase.Failed, model.state.indicatorsPhase)
            assertEquals(ChatRowAction.MarkUnread, model.state.failedRowAction?.action)
            assertFalse(model.state.isUnread(CHAT_PERSONAL))

            source.statusRead = { unreadIndicators() }
            model.refreshIndicators()
            advanceUntilIdle()
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
            assertTrue(model.state.readIntents.isEmpty())
        }
    }

    @Test
    fun realtimeReadStartedBeforeWriteResponseCanConfirmWithoutAnotherListRead() = runTest {
        val realtime = TestRealtimeService()
        val events = mutableListOf(chatEventWire())
        val writeResponse = CompletableDeferred<Unit>()
        val readResponse = CompletableDeferred<Unit>()
        val statusResponse = CompletableDeferred<Indicators>()
        var reads = 0
        val source =
            Service().apply {
                listRead = {
                    reads++
                    page(events)
                }
            }
        val service =
            object : ChatListService by source {
                override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) {
                    events.add(
                        chatEventWire(
                            id = eventId,
                            seq = 18,
                            thread = threadId,
                            kind = "sort_touched",
                            extra = ",\"muted\":$muted",
                        ),
                    )
                    writeResponse.await()
                }
            }
        withCatchUpModel(service, realtime) { model ->
            model.refresh()
            model.updates.foreground(true)
            advanceUntilIdle()
            val initialReads = reads

            source.statusRead = { statusResponse.await() }
            model.refreshIndicators()
            model.performRowAction(CHAT_PERSONAL, ChatRowAction.Mute)
            runCurrent()

            source.listRead = {
                reads++
                val captured = page(events)
                readResponse.await()
                captured
            }
            realtime.invalidate(ChatChanges(list = true))
            runCurrent()
            assertEquals(initialReads + 1, reads)
            writeResponse.complete(Unit)
            runCurrent()
            readResponse.complete(Unit)
            runCurrent()
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertEquals(ChatReadPhase.Loading, model.state.indicatorsPhase)

            statusResponse.complete(EmptyIndicators)
            advanceUntilIdle()
            assertEquals(initialReads + 1, reads)
            val state = model.state
            assertEquals(true, state.threads.single().muted)
            assertTrue(state.pendingRowActions.isEmpty())
            assertNull(state.failedRowAction)
        }
    }

    @Test
    fun aRejectedUnmuteKeepsItsReadReceiptWhileIndicatorsAreHeld() = runTest {
        val refresh = CompletableDeferred<Indicators>()
        val unread = Indicators(emptyMap(), mapOf(CHAT_PERSONAL to CHAT_DATE))
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?) =
                    page(
                        listOf(
                            chatEventWire(),
                            chatEventWire(
                                id = HISTORY_LAST_EVENT,
                                seq = 18,
                                kind = "sort_touched",
                                extra = ""","muted":true""",
                            ),
                        ),
                    )

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    ReadState(CHAT_DATE)

                override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) {
                    throw httpError(400)
                }
            }
        source.statusRead = { unread }
        withRefreshedModel(source) { model ->
            assertTrue(model.state.isUnread(CHAT_PERSONAL))

            source.statusRead = { refresh.await() }
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Unmute))
            runCurrent()
            val state = model.state
            assertTrue(state.threads.single().muted == true)
            assertFalse(state.isUnread(CHAT_PERSONAL))
            assertTrue(state.pendingRowActions.isEmpty())
            assertEquals(ChatReadPhase.Loading, state.indicatorsPhase)
            assertEquals(ChatRowAction.Unmute, state.failedRowAction?.action)

            refresh.complete(unread.copy(unreadAt = emptyMap()))
            runCurrent()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
        }
    }

    @Test
    fun unmuteConfirmsListIndependentlyOfIndicatorReadbackFailure() = runTest {
        val oldStatus = CompletableDeferred<Indicators>()
        val tail =
            mutableListOf(
                chatEventWire(),
                chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 18,
                    kind = "sort_touched",
                    extra = ",\"muted\":true",
                ),
            )
        val source =
            Service().apply {
                listRead = { page(tail) }
                statusRead = { EmptyIndicators }
            }
        val service =
            object : ChatListService by source {
                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    ReadState(CHAT_DATE)

                override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) {
                    tail.add(
                        chatEventWire(
                            id = eventId,
                            seq = 17L + tail.size,
                            thread = threadId,
                            kind = "sort_touched",
                            extra = ",\"muted\":$muted",
                        ),
                    )
                }
            }
        withRefreshedModel(service, settle = true) { model ->
            source.statusRead = { oldStatus.await() }
            model.refreshIndicators()
            runCurrent()
            source.statusRead = { throw IOException("offline") }

            model.performRowAction(CHAT_PERSONAL, ChatRowAction.Unmute)
            runCurrent()
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            assertEquals(false, model.state.threads.single().muted)
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Mute))
            runCurrent()
            assertEquals(true, model.state.threads.single().muted)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            source.listRead = { throw IOException("offline") }

            oldStatus.complete(
                Indicators(
                    mapOf(
                        CHAT_PERSONAL to IndicatorsThreadsValue.UNREAD,
                        CHAT_IN_PROJECT to IndicatorsThreadsValue.ACTIVE,
                    ),
                    mapOf(CHAT_PERSONAL to CHAT_DATE),
                ),
            )
            advanceUntilIdle()

            val state = model.state
            assertEquals(true, state.threads.single().muted)
            assertTrue(state.pendingRowActions.isEmpty())
            assertEquals(ChatReadPhase.Ready, state.listPhase)
            assertEquals(ChatReadPhase.Failed, state.indicatorsPhase)
            assertNull(state.failedRowAction)
            val indicators = checkNotNull(state.indicators)
            assertEquals(
                mapOf(CHAT_IN_PROJECT to IndicatorsThreadsValue.ACTIVE),
                indicators.threads,
            )
            assertTrue(indicators.unreadAt.isEmpty())
        }
    }

    @Test
    fun failedIndicatorWriteReadbackContinuesTheExistingBackoff() = runTest {
        val unread = Indicators(emptyMap(), mapOf(CHAT_PERSONAL to CHAT_DATE))
        val attempts = mutableListOf<Long>()
        val service =
            object : Service() {
                    override suspend fun markRead(threadId: String, throughEventId: String?) =
                        ReadState(CHAT_DATE)
                }
                .apply { statusRead = { unread } }
        withCatchUpModel(service, wallMillis = { 1_000L }) { model ->
            model.refresh()
            model.selectFilter(ChatListFilter.Unread)
            runCurrent()
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
            val startedAt = testScheduler.currentTime
            service.statusRead = {
                attempts.add(testScheduler.currentTime - startedAt)
                when (attempts.size) {
                    1,
                    2,
                    4 -> throw httpError(503)
                    3 -> throw httpError(429, retryAfterSeconds = 5)
                    else -> EmptyIndicators
                }
            }

            model.refreshIndicators()
            runCurrent()
            advanceTimeBy(4_000)
            assertEquals(listOf(0L, 3_000L), attempts)
            assertFalse(model.state.indicatorsRefreshProgressVisible)
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            runCurrent()

            assertEquals(listOf(0L, 3_000L, 4_000L), attempts)
            assertTrue(model.state.indicatorsRefreshProgressVisible)
            assertFalse(model.state.listRefreshProgressVisible)
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
            assertFalse(CHAT_PERSONAL in model.state.pendingRowActions)
            model.selectFilter(ChatListFilter.Archived)
            model.selectFilter(ChatListFilter.Unread)
            advance(4_999)
            assertEquals(3, attempts.size)
            advance(1)
            assertEquals(listOf(0L, 3_000L, 4_000L, 9_000L), attempts)

            advance(5_999)
            assertEquals(4, attempts.size)
            assertTrue(model.state.indicatorsRefreshProgressVisible)
            advance(1)
            assertEquals(listOf(0L, 3_000L, 4_000L, 9_000L, 15_000L), attempts)
            assertEquals(emptyMap<String, String>(), model.state.displayUnreadAt)
            assertFalse(model.state.indicatorsRefreshProgressVisible)
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListIndicatorReadBatchModelTest : ChatListModelTestFixture() {
    private val thirdChat = "88888888-8888-4888-8888-888888888888"
    private val threadIds = listOf(CHAT_PERSONAL, CHAT_IN_PROJECT, thirdChat)
    private val unread = Indicators(emptyMap(), threadIds.associateWith { CHAT_DATE })

    private inner class HeldIndicatorsService : Service() {
        val reads = mutableListOf<CompletableDeferred<Indicators>>()
        val writes = mutableListOf<String>()
        val cursorReads = mutableListOf<String>()
        var loseWriteResponses = false
        var indicatorRequests = 0
        var finishedIndicatorRequests = 0

        init {
            listRead = {
                page(
                    threadIds.mapIndexed { index, threadId ->
                        chatEventWire(
                            id = "${index + 1}0000000-0000-4000-8000-000000000000",
                            seq = 17L + index,
                            thread = threadId,
                        )
                    },
                )
            }
        }

        override suspend fun indicators(): Indicators {
            indicatorRequests++
            if (indicatorRequests == 1) return unread
            val response = CompletableDeferred<Indicators>()
            reads.add(response)
            return try {
                response.await()
            } finally {
                finishedIndicatorRequests++
            }
        }

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState {
            writes.add(threadId)
            if (loseWriteResponses) throw lostResponse("Write response lost")
            return ReadState(CHAT_DATE)
        }

        override suspend fun threadDetail(threadId: String): ThreadDetail {
            cursorReads.add(threadId)
            return ThreadDetail(CHAT_DATE)
        }
    }

    private fun TestScope.startSharedReadVerification(
        model: ChatListModel,
        service: HeldIndicatorsService,
    ) {
        model.refreshIndicators()
        runCurrent()
        assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
        assertTrue(model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkRead))
        runCurrent()
        service.reads[0].complete(unread)
        runCurrent()
        assertEquals(2, service.reads.size)
    }

    @Test
    fun writesWaitingBehindAnOlderIndicatorReadShareOneVerification() = runTest {
        val service = HeldIndicatorsService()
        withRefreshedModel(service) { model ->
            model.refreshIndicators()
            runCurrent()
            assertEquals(1, service.reads.size)

            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            assertTrue(model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkRead))
            runCurrent()
            assertEquals(setOf(CHAT_PERSONAL, CHAT_IN_PROJECT), service.writes.toSet())
            assertEquals(1, service.reads.size)
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
            assertFalse(model.state.isUnread(CHAT_IN_PROJECT))

            service.reads[0].complete(unread)
            runCurrent()
            assertEquals(2, service.reads.size)
            service.reads[1].complete(EmptyIndicators)
            runCurrent()

            assertEquals(3, service.indicatorRequests)
            assertTrue(model.state.readIntents.isEmpty())
            assertEquals(ChatReadPhase.Ready, model.state.indicatorsPhase)
            assertNull(model.state.failedRowAction)
        }
    }

    @Test
    fun aWriteFinishedDuringVerificationRequiresTheNextRequest() = runTest {
        val service = HeldIndicatorsService().apply { loseWriteResponses = true }
        withRefreshedModel(service) { model ->
            startSharedReadVerification(model, service)

            assertTrue(model.performRowAction(thirdChat, ChatRowAction.MarkRead))
            runCurrent()
            assertEquals(threadIds.toSet(), service.writes.toSet())
            service.reads[1].complete(unread)
            runCurrent()

            assertEquals(3, service.reads.size)
            assertEquals(setOf(CHAT_PERSONAL, CHAT_IN_PROJECT), service.cursorReads.toSet())
            assertEquals(setOf(thirdChat), model.state.readIntents.keys)
            assertFalse(model.state.isUnread(thirdChat))

            service.reads[2].complete(Indicators(emptyMap(), mapOf(thirdChat to CHAT_DATE)))
            runCurrent()
            assertEquals(4, service.indicatorRequests)
            assertEquals(threadIds.toSet(), service.cursorReads.toSet())
            assertTrue(model.state.readIntents.isEmpty())
            assertFalse(model.state.isUnread(thirdChat))
            assertNull(model.state.failedRowAction)
        }
    }

    @Test
    fun sharedVerificationChecksEveryUncertainWritesReadCursor() = runTest {
        val service = HeldIndicatorsService().apply { loseWriteResponses = true }
        withRefreshedModel(service) { model ->
            startSharedReadVerification(model, service)
            service.reads[1].complete(unread)
            runCurrent()

            assertEquals(3, service.indicatorRequests)
            assertEquals(setOf(CHAT_PERSONAL, CHAT_IN_PROJECT), service.cursorReads.toSet())
            assertEquals(2, service.cursorReads.size)
            val state = model.state
            assertTrue(state.readIntents.isEmpty())
            assertFalse(state.isUnread(CHAT_PERSONAL))
            assertFalse(state.isUnread(CHAT_IN_PROJECT))
            assertTrue(state.isUnread(thirdChat))
            assertNull(state.failedRowAction)
        }
    }

    @Test
    fun sharedFailureEndsWriteConfirmationWhileBackgroundRecoveryContinues() = runTest {
        val service = HeldIndicatorsService().apply { loseWriteResponses = true }
        withRefreshedModel(service) { model ->
            startSharedReadVerification(model, service)
            service.reads[1].completeExceptionally(httpError(503))
            runCurrent()

            val failed = model.state
            assertTrue(failed.readIntents.isEmpty())
            assertTrue(failed.isUnread(CHAT_PERSONAL))
            assertTrue(failed.isUnread(CHAT_IN_PROJECT))
            assertEquals(ChatRowAction.MarkRead, failed.failedRowAction?.action)
            assertEquals(3, service.indicatorRequests)

            advance(3_000)
            assertEquals(3, service.reads.size)
            service.reads[2].complete(EmptyIndicators)
            runCurrent()
            assertEquals(ChatReadPhase.Ready, model.state.indicatorsPhase)
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
            assertFalse(model.state.isUnread(CHAT_IN_PROJECT))
            assertEquals(4, service.indicatorRequests)
        }
    }

    @Test
    fun retiringTheOwnerCancelsActiveAndQueuedWriteVerification() = runTest {
        val store = ViewModelStore()
        val service = HeldIndicatorsService()
        withMainDispatcher(store) { dispatcher ->
            val model =
                unreadModel(store, cache(temporary.newFolder(), dispatcher), service, dispatcher) {
                    1_000L
                }
            model.refresh()
            runCurrent()
            startSharedReadVerification(model, service)
            assertTrue(model.performRowAction(thirdChat, ChatRowAction.MarkRead))
            runCurrent()
            assertEquals(threadIds.toSet(), service.writes.toSet())

            store.clear()
            runCurrent()
            val retired = model.state
            assertEquals(2, service.finishedIndicatorRequests)
            service.reads[1].complete(EmptyIndicators)
            runCurrent()
            assertEquals(3, service.indicatorRequests)
            assertEquals(retired, model.state)
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListRefreshModelTest : ChatListModelTestFixture() {
    @Test
    fun savedLocalDraftsFillTheListUntilTheIndexBecomesAuthoritative() {
        val drafts =
            mapOf(
                "thread:$CHAT_PERSONAL" to EditableComposerDraft("Cached draft"),
                "thread:$CHAT_IN_PROJECT" to EditableComposerDraft("\u00a0", dirty = true),
                "thread:edited" to EditableComposerDraft("New edits", dirty = true),
                "new:" to EditableComposerDraft("New chat draft", dirty = true),
            )
        assertEquals(setOf(CHAT_PERSONAL, "edited"), draftThreadIdsForList(null, drafts))
        assertEquals(
            setOf("remote-draft", "edited"),
            draftThreadIdsForList(setOf(CHAT_IN_PROJECT, "remote-draft"), drafts),
        )
        assertEquals(setOf("edited"), draftThreadIdsForList(emptySet(), drafts))
    }

    @Test
    fun draftIndexDoesNotGateRowsAndKeepsSavesMadeDuringTheRead() = runTest {
        val reply = CompletableDeferred<List<String>>()
        var requests = 0
        val service =
            object : Service() {
                override suspend fun draftThreadIds(): List<String> {
                    if (++requests == 1) return reply.await()
                    throw lostResponse("No response")
                }
            }
        withCatchUpModel(service) { model ->
            val earlierDetailRead = model.draftIndexRequestVersion
            model.refresh()
            runCurrent()
            assertTrue(model.state.threads.isNotEmpty())
            assertNull(model.state.draftThreadIds)
            model.refresh()
            runCurrent()
            assertEquals(1, requests)

            model.confirmDraftPresence(CHAT_PERSONAL, true)
            model.confirmDraftPresence(CHAT_IN_PROJECT, false)
            model.confirmDraftPresence("opened-thread", true, model.draftIndexRequestVersion)
            reply.complete(listOf(CHAT_IN_PROJECT, "unrelated-thread"))
            runCurrent()
            model.confirmDraftPresence("unrelated-thread", false, earlierDetailRead)
            assertEquals(
                setOf(CHAT_PERSONAL, "opened-thread", "unrelated-thread"),
                model.state.draftThreadIds,
            )

            model.refresh()
            runCurrent()
            assertEquals(2, requests)
            assertEquals(
                setOf(CHAT_PERSONAL, "opened-thread", "unrelated-thread"),
                model.state.draftThreadIds,
            )
        }
    }

    @Test
    fun listRetriesUseTheDesignScheduleAndResetAfterSuccess() = runTest {
        var now = 1_000L
        val service = Service()
        withRefreshedModel(service, wallMillis = { now }) { model ->
            val cachedRows = model.state.threads
            assertTrue(cachedRows.isNotEmpty())

            val firstAttempt = CompletableDeferred<ChatEvents>()
            val recovery = CompletableDeferred<ChatEvents>()
            val unavailable = httpError(503)
            val attempts = mutableListOf<Long>()
            val retryTimes =
                listOf(3_000L, 6_000L, 12_000L, 24_000L, 48_000L, 96_000L, 144_000L, 192_000L)
            val startedAt = testScheduler.currentTime
            service.listRead = {
                attempts.add(testScheduler.currentTime - startedAt)
                when (attempts.size) {
                    1 -> firstAttempt.await()
                    in 2..retryTimes.size -> throw unavailable
                    else -> recovery.await()
                }
            }
            now += 600_000L
            model.refreshList()
            runCurrent()
            assertEquals(listOf(0L), attempts)
            assertFalse(model.state.listRefreshProgressVisible)
            now++
            assertFalse(model.state.listRefreshProgressVisible)
            firstAttempt.completeExceptionally(unavailable)
            runCurrent()
            for ((index, time) in retryTimes.withIndex()) {
                val state = model.state
                assertEquals(ChatListReadFailure.Retrying, state.listReadFailure)
                assertEquals(index >= 2, state.listRefreshProgressVisible)
                assertEquals(cachedRows, state.threads)

                advance(startedAt + time - testScheduler.currentTime - 1)
                assertEquals(index + 1, attempts.size)
                advance(1)
                assertEquals(index + 2, attempts.size)
            }
            assertEquals(listOf(0L) + retryTimes, attempts)
            assertEquals(ChatReadPhase.Loading, model.state.listPhase)
            assertTrue(model.state.listRetryProgressVisible)

            recovery.complete(page())
            runCurrent()
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertNull(model.state.listReadFailure)
            assertFalse(model.state.listRetryProgressVisible)

            var subsequentAttempts = 0
            service.listRead = {
                if (++subsequentAttempts == 1) throw httpError(503)
                page()
            }
            model.refreshList()
            runCurrent()
            assertFalse(model.state.listRetryProgressVisible)
            advance(3_000)
            assertEquals(2, subsequentAttempts)
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
        }
    }

    @Test
    fun serverDelaysOverrideOnlyTheCurrentListAndIndicatorRetrySlots() = runTest {
        var fail = false
        val startedAt = testScheduler.currentTime
        val listAttempts = mutableListOf<Long>()
        val indicatorAttempts = mutableListOf<Long>()
        val service =
            Service().apply {
                listRead = {
                    if (fail) {
                        listAttempts.add(testScheduler.currentTime - startedAt)
                        when (listAttempts.size) {
                            1 -> throw httpError(503, retryAfterSeconds = 1)
                            2 -> throw httpError(429, retryAfterSeconds = 0)
                            3 -> throw httpError(503)
                        }
                    }
                    page()
                }
                statusRead = {
                    if (fail) {
                        indicatorAttempts.add(testScheduler.currentTime - startedAt)
                        when (indicatorAttempts.size) {
                            1 -> throw httpError(503, retryAfterSeconds = 2)
                            2 -> throw httpError(429, retryAfterSeconds = 0)
                            3 -> throw httpError(503, retryAfterSeconds = -1)
                        }
                    }
                    EmptyIndicators
                }
            }
        withRefreshedModel(service) { model ->
            fail = true
            model.refresh()
            runCurrent()
            assertEquals(listOf(0L), listAttempts)
            assertEquals(listOf(0L), indicatorAttempts)

            advance(999)
            assertEquals(listOf(0L), listAttempts)
            advance(1)
            assertEquals(listOf(0L, 1_000L, 1_000L), listAttempts)
            assertEquals(listOf(0L), indicatorAttempts)
            assertTrue(model.state.listRefreshProgressVisible)
            assertFalse(model.state.indicatorsRefreshProgressVisible)

            advance(1_000)
            assertEquals(listOf(0L, 2_000L, 2_000L), indicatorAttempts)
            assertTrue(model.state.indicatorsRefreshProgressVisible)
            advance(1_999)
            assertEquals(3, listAttempts.size)
            assertEquals(3, indicatorAttempts.size)
            advance(1)
            assertEquals(listOf(0L, 1_000L, 1_000L, 4_000L), listAttempts)
            assertFalse(model.state.listRefreshProgressVisible)
            assertTrue(model.state.indicatorsRefreshProgressVisible)
            advance(1_000)
            assertEquals(listOf(0L, 2_000L, 2_000L, 5_000L), indicatorAttempts)
            assertFalse(model.state.indicatorsRefreshProgressVisible)
        }
    }

    @Test
    fun aStaleConfirmedEmptyListKeepsProgressAfterTheFirstFailure() = runTest {
        var now = 1_000L
        val firstAttempt = CompletableDeferred<ChatEvents>()
        val recovery = CompletableDeferred<ChatEvents>()
        val service = Service().apply { listRead = { page(emptyList()) } }
        withRefreshedModel(service, wallMillis = { now }) { model ->
            val confirmed = model.state
            assertEquals(now, confirmed.confirmedAt)
            assertTrue(confirmed.threads.isEmpty())
            now += 600_001L

            service.listRead = { firstAttempt.await() }
            model.refreshList()
            runCurrent()
            assertEquals(ChatReadPhase.Loading, model.state.listPhase)
            assertTrue(model.state.listRefreshProgressVisible)

            service.listRead = { recovery.await() }
            firstAttempt.completeExceptionally(httpError(503))
            runCurrent()
            assertEquals(ChatReadPhase.Failed, model.state.listPhase)
            assertTrue(model.state.listRetryProgressVisible)
            assertTrue(model.state.threads.isEmpty())

            advance(3_000)
            assertEquals(ChatReadPhase.Loading, model.state.listPhase)
            assertTrue(model.state.listRetryProgressVisible)

            recovery.complete(page(emptyList()))
            runCurrent()
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertEquals(now, model.state.confirmedAt)
            assertFalse(model.state.listRefreshProgressVisible)
        }
    }

    @Test
    fun aColdListKeepsRetryingWithoutShowingRefreshProgress() = runTest {
        var attempts = 0
        val service =
            Service().apply {
                listRead = {
                    when (++attempts) {
                        1 -> throw httpError(503, retryAfterSeconds = 0)
                        2 -> throw httpError(503, retryAfterSeconds = 1)
                        3 -> throw httpError(503)
                    }
                    page()
                }
            }
        withRefreshedModel(service) { model ->
            assertEquals(2, attempts)
            advance(999)
            assertEquals(2, attempts)
            advance(1)
            assertEquals(3, attempts)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertNull(model.state.confirmedAt)
            assertFalse(model.state.listRetryProgressVisible)

            advance(6_000)
            assertEquals(4, attempts)
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertTrue(model.state.threads.isNotEmpty())
        }
    }

    @Test
    fun endingTheListScopeDiscardsBothServerRetryDeadlines() = runTest {
        var attempts = 0
        var indicatorAttempts = 0
        val service =
            object : Service() {
                override suspend fun chatSnapshot() =
                    ChatSnapshotVariant1("https://example.test/archive", 60, null, null)

                override suspend fun chatArchive(url: String): ChatArchive {
                    if (++attempts == 1)
                        throw SignedTransferHttpException(429, retryAfterSeconds = 20)
                    return ChatArchive(emptyList())
                }

                override suspend fun indicators(): Indicators {
                    if (++indicatorAttempts == 1) throw httpError(503, retryAfterSeconds = 18)
                    return super.indicators()
                }
            }
        withRefreshedModel(service) { model ->
            assertEquals(1, attempts)
            assertEquals(1, indicatorAttempts)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertEquals(ChatReadPhase.Loading, model.state.indicatorsPhase)

            advanceTimeBy(1_000)
            model.selectFilter(ChatListFilter.Archived)
            model.selectFilter(ChatListFilter.Unread)
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(1, indicatorAttempts)
            model.listVisibilityChanged(false)
            assertNull(model.state.listReadFailure)
            assertEquals(ChatReadPhase.Idle, model.state.indicatorsPhase)

            advanceTimeBy(4_000)
            model.listVisibilityChanged(true)
            runCurrent()
            assertEquals(2, attempts)
            assertEquals(2, indicatorAttempts)
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertEquals(ChatReadPhase.Ready, model.state.indicatorsPhase)
            advance(20_000)
            assertEquals(2, attempts)
            assertEquals(2, indicatorAttempts)
        }
    }

    @Test
    fun projectAndIndicatorReadsRecoverIndependentlyAndKeepConfirmedContent() = runTest {
        val projectAttempts = mutableListOf<Long>()
        val indicatorAttempts = mutableListOf<Long>()
        val realtime = TestRealtimeService()
        var failing = false
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        val service =
            object : Service() {
                override suspend fun projectEvents(since: Long): ProjectEvents {
                    if (failing) {
                        projectAttempts.add(testScheduler.currentTime)
                        if (projectAttempts.size == 1) throw httpError(429, retryAfterSeconds = 5)
                    }
                    return super.projectEvents(since)
                }

                override suspend fun indicators(): Indicators {
                    if (!failing) return Indicators(emptyMap(), unread)
                    indicatorAttempts.add(testScheduler.currentTime)
                    if (indicatorAttempts.size <= 3) throw lostResponse("No response")
                    return EmptyIndicators
                }
            }
        withCatchUpModel(service, realtime) { model ->
            model.refresh()
            model.updates.foreground(true)
            runCurrent()
            val confirmed = model.state
            assertNotNull(confirmed.projectsSource)
            assertEquals(unread, confirmed.displayUnreadAt)
            assertFalse(confirmed.threads.isEmpty())

            failing = true
            val start = testScheduler.currentTime
            model.refresh()
            runCurrent()
            realtime.invalidate(ChatChanges(list = true, indicators = true))
            runCurrent()
            advance(2_999)
            assertEquals(listOf(start), projectAttempts)
            assertEquals(listOf(start), indicatorAttempts)
            assertEquals(ChatReadPhase.Loading, model.state.projectsPhase)
            assertEquals(ChatReadPhase.Loading, model.state.indicatorsPhase)
            assertEquals(confirmed.projects, model.state.projects)
            assertEquals(confirmed.threads, model.state.threads)
            assertEquals(unread, model.state.displayUnreadAt)

            advance(1)
            assertEquals(listOf(start, start + 3_000), indicatorAttempts)
            assertEquals(listOf(start), projectAttempts)
            advance(2_000)
            assertEquals(listOf(start, start + 5_000), projectAttempts)
            assertEquals(ChatReadPhase.Ready, model.state.projectsPhase)
            assertEquals(ChatReadPhase.Loading, model.state.indicatorsPhase)
            advance(1_000)
            assertEquals(ChatReadPhase.Loading, model.state.indicatorsPhase)
            assertTrue(model.state.indicatorsRetryProgressVisible)
            assertEquals(unread, model.state.displayUnreadAt)
            advance(9_000)
            assertEquals(
                listOf(start, start + 3_000, start + 6_000, start + 12_000),
                indicatorAttempts,
            )
            assertEquals(ChatReadPhase.Ready, model.state.indicatorsPhase)
            assertEquals(emptyMap<String, String>(), model.state.displayUnreadAt)
            assertEquals(listOf(start, start + 5_000), projectAttempts)
        }
    }

    @Test
    fun switchingFiltersKeepsIndicatorBackoffUntilTheFourthAttemptSucceeds() = runTest {
        var now = 1_000L
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        val refreshedUnread = Indicators(emptyMap(), unread)
        val firstAttempt = CompletableDeferred<Indicators>()
        val unavailable = httpError(503)
        val attempts = mutableListOf<Long>()
        var failing = false
        val service =
            Service().apply {
                statusRead = {
                    if (failing) {
                        attempts.add(testScheduler.currentTime)
                        if (attempts.size == 1) firstAttempt.await()
                        if (attempts.size <= 3) throw unavailable
                    }
                    refreshedUnread
                }
            }
        withRefreshedModel(service, wallMillis = { now }) { model ->
            assertEquals(unread, model.state.displayUnreadAt)
            val start = testScheduler.currentTime
            failing = true
            now += 600_000L
            model.refreshIndicators()
            runCurrent()
            assertFalse(model.state.indicatorsRefreshProgressVisible)
            now++
            assertFalse(model.state.indicatorsRefreshProgressVisible)
            firstAttempt.completeExceptionally(httpError(503, retryAfterSeconds = 1L))
            runCurrent()
            assertFalse(model.state.indicatorsRefreshProgressVisible)
            advanceTimeBy(500)
            model.selectFilter(ChatListFilter.Archived)
            advanceTimeBy(1_500)
            model.selectFilter(ChatListFilter.Unread)
            advance(1_999)
            assertEquals(listOf(start, start + 1_000), attempts)
            assertFalse(model.state.indicatorsRefreshProgressVisible)
            advance(1)
            assertTrue(model.state.indicatorsRefreshProgressVisible)
            assertEquals(unread, model.state.displayUnreadAt)
            assertEquals(ChatReadPhase.Loading, model.state.indicatorsPhase)
            model.selectFilter(ChatListFilter.Muted)
            advance(2_999)
            assertEquals(3, attempts.size)
            assertTrue(model.state.indicatorsRetryProgressVisible)
            advance(1)
            assertEquals(listOf(start, start + 1_000, start + 4_000, start + 7_000), attempts)
            assertEquals(ChatReadPhase.Ready, model.state.indicatorsPhase)
            assertFalse(model.state.indicatorsRefreshProgressVisible)
        }
    }

    @Test
    fun reopeningTheListRestartsBackoffAndKeepsConfirmedUnread() = runTest {
        var listAttempts = 0
        var indicatorAttempts = 0
        var failing = false
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        val service =
            Service().apply {
                listRead = {
                    if (failing) {
                        listAttempts++
                        throw httpError(503)
                    }
                    page()
                }
                statusRead = {
                    if (failing) {
                        indicatorAttempts++
                        throw httpError(503)
                    }
                    Indicators(emptyMap(), unread)
                }
            }
        withRefreshedModel(service) { model ->
            failing = true
            model.refresh()
            runCurrent()
            advance(6_000)
            assertEquals(3, listAttempts)
            assertEquals(3, indicatorAttempts)
            assertEquals(ChatReadPhase.Loading, model.state.indicatorsPhase)
            assertTrue(model.state.listRetryProgressVisible)
            assertTrue(model.state.indicatorsRetryProgressVisible)
            model.listVisibilityChanged(false)
            advance(60_000)
            assertEquals(3, listAttempts)
            assertEquals(3, indicatorAttempts)
            assertEquals(ChatReadPhase.Ready, model.state.indicatorsPhase)
            assertFalse(model.state.listRetryProgressVisible)
            assertFalse(model.state.indicatorsRetryProgressVisible)
            assertEquals(unread, model.state.displayUnreadAt)

            model.listVisibilityChanged(true)
            runCurrent()
            assertEquals(4, listAttempts)
            assertEquals(4, indicatorAttempts)
            assertFalse(model.state.listRetryProgressVisible)
            assertFalse(model.state.indicatorsRetryProgressVisible)
            assertEquals(unread, model.state.displayUnreadAt)
            failing = false
            advance(3_000)
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertEquals(ChatReadPhase.Ready, model.state.indicatorsPhase)
        }
    }

    @Test
    fun rowWriteVerificationDoesNotWaitForBackgroundIndicatorRetry() = runTest {
        var now = 1_000L
        val verification = CompletableDeferred<Indicators>()
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        var attempts = 0
        val service =
            object : Service() {
                override suspend fun indicators(): Indicators =
                    when (++attempts) {
                        1 -> Indicators(emptyMap(), unread)
                        2 -> throw httpError(503)
                        else -> verification.await()
                    }

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    ReadState(CHAT_DATE)
            }
        withRefreshedModel(service, wallMillis = { now }) { model ->
            assertTrue(model.state.isUnread(CHAT_PERSONAL))
            now += 600_001L
            model.refreshIndicators()
            runCurrent()
            assertEquals(2, attempts)
            assertEquals(ChatReadPhase.Loading, model.state.indicatorsPhase)
            assertTrue(model.state.indicatorsRefreshProgressVisible)
            assertFalse(model.state.listRefreshProgressVisible)

            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            runCurrent()
            assertEquals(3, attempts)
            assertTrue(model.state.indicatorsRefreshProgressVisible)
            verification.complete(EmptyIndicators)
            runCurrent()
            assertFalse(model.state.isUnread(CHAT_PERSONAL))
            assertNull(model.state.failedRowAction)
            assertEquals(ChatReadPhase.Ready, model.state.indicatorsPhase)
            assertFalse(model.state.indicatorsRefreshProgressVisible)
            advance(6_000)
            assertEquals(3, attempts)
        }
    }

    @Test
    fun aConfirmedWorkspaceAccessFailureStopsListRetries() = runTest {
        val service = Service()
        withRefreshedModel(service) { model ->
            var attempts = 0
            service.listRead = { throw httpError(if (++attempts <= 3) 503 else 403) }
            model.refreshList()
            runCurrent()
            advance(6_000)
            assertTrue(model.state.listRetryProgressVisible)
            advance(6_000)
            assertEquals(ChatListReadFailure.NeedsRetry, model.state.listReadFailure)
            assertFalse(model.state.listRetryProgressVisible)
            advance(60_000)
            assertEquals(4, attempts)
        }
    }

    @Test
    fun listRetriesContinueAcrossFilterChanges() = runTest {
        val first = CompletableDeferred<ChatEvents>()
        val service = Service()
        withRefreshedModel(service) { model ->
            val unavailable = httpError(503)
            service.listRead = { first.await() }
            model.refreshList()
            runCurrent()
            assertEquals(ChatReadPhase.Loading, model.state.listPhase)
            model.selectFilter(ChatListFilter.Unread)
            model.selectFilter(ChatListFilter.Inbox)

            var attempts = 1
            service.listRead = {
                attempts++
                throw unavailable
            }
            first.completeExceptionally(unavailable)
            runCurrent()
            advance(5_999)
            assertFalse(model.state.listRetryProgressVisible)

            advance(1)
            assertEquals(3, attempts)
            assertTrue(model.state.listRetryProgressVisible)
            model.selectFilter(ChatListFilter.Archived)
            assertTrue(model.state.listRetryProgressVisible)

            service.listRead = {
                attempts++
                page()
            }
            advance(6_000)
            assertEquals(4, attempts)
            assertEquals(ChatListFilter.Archived, model.state.filter)
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertFalse(model.state.listRetryProgressVisible)
        }
    }

    @Test
    fun reconnectRetainsTrailingListDemandAndDoesNotBlockProjectsOrIndicators() = runTest {
        val realtime = TestRealtimeService()
        val events = mutableListOf(chatEventWire())
        val olderRead = CompletableDeferred<Unit>()
        var listReads = 0
        var projectReads = 0
        var indicatorReads = 0
        val source =
            Service().apply {
                listRead = {
                    listReads++
                    page(events)
                }
                statusRead = {
                    indicatorReads++
                    EmptyIndicators
                }
            }
        val service =
            object : ChatListService by source {
                override suspend fun projectEvents(since: Long): ProjectEvents {
                    projectReads++
                    return EmptyProjectEvents
                }
            }
        withCatchUpModel(service, realtime) { model ->
            model.refresh()
            model.updates.foreground(true)
            advanceUntilIdle()
            val initialList = listReads
            val initialProjects = projectReads
            val initialIndicators = indicatorReads
            source.listRead = {
                listReads++
                val captured = page(events)
                if (listReads == initialList + 1) olderRead.await()
                captured
            }
            model.refreshList()
            runCurrent()

            events.add(
                chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 18,
                    kind = "renamed",
                    title = "Seen after reconnect",
                ),
            )
            realtime.invalidate()
            model.refresh()
            runCurrent()
            assertEquals(initialList + 1, listReads)
            assertTrue(projectReads > initialProjects)
            assertTrue(indicatorReads > initialIndicators)

            olderRead.complete(Unit)
            advanceUntilIdle()
            assertEquals(initialList + 2, listReads)
            assertEquals("Seen after reconnect", model.state.threads.single().title)
        }
    }

    @Test
    fun heldListDoesNotBlockMetadataStatusRefreshAndItsFailureCanRetry() = runTest {
        val gate = CompletableDeferred<ChatEvents>()
        val service = Service().apply { listRead = { gate.await() } }
        withRefreshedModel(service) { model ->
            try {
                assertEquals(ChatReadPhase.Loading, model.state.listPhase)
                assertEquals(
                    IndicatorsThreadsValue.UNREAD,
                    model.state.indicators?.threads?.get(CHAT_PERSONAL),
                )
                service.statusRead = {
                    Indicators(mapOf(CHAT_PERSONAL to IndicatorsThreadsValue.ACTIVE), emptyMap())
                }
                model.refreshIndicators()
                runCurrent()
                assertEquals(
                    IndicatorsThreadsValue.ACTIVE,
                    model.state.indicators?.threads?.get(CHAT_PERSONAL),
                )
                service.statusRead = { throw IOException("offline") }
                model.refreshIndicators()
                runCurrent()
                assertEquals(ChatReadPhase.Failed, model.state.indicatorsPhase)
                assertEquals(
                    IndicatorsThreadsValue.ACTIVE,
                    model.state.indicators?.threads?.get(CHAT_PERSONAL),
                )
                gate.completeExceptionally(IOException("offline"))
                advanceUntilIdle()
                assertEquals(ChatReadPhase.Failed, model.state.listPhase)
                assertNull(model.state.confirmedAt)
                service.listRead = { page() }
                model.refreshList()
                advanceUntilIdle()
                assertEquals("Personal chat", model.state.threads.single().title)
                assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            } finally {
                gate.complete(page())
            }
        }
    }

    @Test
    fun unchangedRefreshRenewsTimeAndRetriesUnsavedRows() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = temporary.newFolder()
        val cache = cache(root, dispatcher)
        val disk = cache(root, dispatcher)
        var confirmedAt = 10_000L
        val service = Service()
        withRefreshedModel(
            service,
            settle = true,
            chatCache = cache,
            wallMillis = { confirmedAt },
        ) { model ->
            val initial = model.state
            assertEquals(ChatReadPhase.Ready, initial.listPhase)
            execute(
                root,
                "CREATE TRIGGER fail_chat_write BEFORE INSERT ON chat_scopes BEGIN SELECT RAISE(ABORT, 'disk failure fixture'); END",
            )
            confirmedAt += 1_000L
            model.refresh()
            advanceUntilIdle()
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertEquals(confirmedAt, model.state.confirmedAt)
            assertSame(initial.threads, model.state.threads)
            assertSame(initial.threadsByRecency, model.state.threadsByRecency)
            disk.withLease { assertEquals(confirmedAt, it.load()?.confirmedAt) }
            service.listRead = {
                page(
                    listOf(
                        chatEventWire(
                            id = "77777777-7777-4777-8777-777777777777",
                            seq = 23,
                            kind = "renamed",
                            title = "Updated",
                        ),
                    ),
                )
            }
            model.refreshList()
            advanceUntilIdle()
            val unsaved = model.state
            assertEquals(ChatReadPhase.Ready, unsaved.listPhase)
            assertEquals("Updated", unsaved.threads.single().title)
            disk.withLease {
                val saved = checkNotNull(it.load())
                assertEquals("Personal chat", replayChats(saved.checkpoint).single().title)
            }
            execute(root, "DROP TRIGGER fail_chat_write")
            service.listRead = { EmptyChatEvents }
            confirmedAt += 1_000L
            model.refreshList()
            advanceUntilIdle()
            assertSame(unsaved.threads, model.state.threads)
            assertEquals(confirmedAt, model.state.confirmedAt)
            disk.withLease {
                val saved = checkNotNull(it.load())
                assertEquals(23L, saved.checkpoint.cursor.seqId)
                assertEquals("Updated", replayChats(saved.checkpoint).single().title)
            }
        }
    }

    @Test
    fun cacheRejectionUsesNewerStoredCheckpointBeforePublishing() = runTest {
        val cache = cache(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val checkpoint =
            checkpointOf(page(listOf(chatEventWire(seq = 23, title = "Newer on disk"))))
        cache.withLease { it.save(checkpoint, 1234) }
        withCatchUpModel(Service(), chatCache = cache) { model ->
            model.refreshList()
            advanceUntilIdle()

            val state = model.state
            assertEquals(ChatReadPhase.Ready, state.listPhase)
            assertEquals(listOf("Newer on disk"), state.threads.map { it.title })
            assertEquals(1234L, state.confirmedAt)
        }
    }

    @Test
    fun backgroundRebaseYieldsToNewerReadsAndPreservesPendingMutationConfirmation() = runTest {
        val store = ViewModelStore()
        val superseded = CompletableDeferred<ChatSnapshot>()
        val current = CompletableDeferred<ChatSnapshot>()
        val renameEventId = CompletableDeferred<String>()
        val renameResponse = CompletableDeferred<Unit>()
        fun renamed(seq: Long, title: String, id: String = seqId(seq)) =
            chatEventWire(id = id, seq = seq, kind = "renamed", title = title)
        val checkpoint =
            checkpointOf(
                page(listOf(chatEventWire(seq = 1)) + (2L..101L).map { renamed(it, "Cached") }),
            )
        val row = replayChats(checkpoint).single()
        val oldSnapshot = ChatSnapshotVariant1("https://fixture.test/old", 60, seqId(103), 103)
        val newSnapshot = ChatSnapshotVariant1("https://fixture.test/new", 60, seqId(105), 105)
        var snapshotReads = 0
        val service =
            object : TestChatService() {
                override suspend fun chatSnapshot() =
                    if (++snapshotReads == 1) withContext(NonCancellable) { superseded.await() }
                    else current.await()

                override suspend fun chatArchive(url: String) =
                    ChatArchive(
                        listOf(
                            row.copy(
                                title =
                                    if (url == oldSnapshot.url) "Superseded" else "Other device",
                            ),
                        ),
                    )

                override suspend fun renameThread(
                    threadId: String,
                    title: String,
                    eventId: String,
                ) {
                    renameEventId.complete(eventId)
                    renameResponse.await()
                }

                override suspend fun chatEvents(since: Long?) =
                    when (since) {
                        101L -> page(listOf(renamed(102, "First increment")))
                        102L -> page(listOf(renamed(103, "Newest")))
                        103L ->
                            if (renameEventId.isCompleted)
                                page(
                                    listOf(
                                        renamed(104, "Local rename", renameEventId.await()),
                                        renamed(105, "Other device"),
                                    ),
                                )
                            else page(emptyList())
                        105L -> page(emptyList())
                        else -> error("Unexpected cursor $since")
                    }
            }
        withMainDispatcher(
            store,
            onFinally = {
                superseded.complete(oldSnapshot)
                current.complete(newSnapshot)
                renameResponse.complete(Unit)
            },
        ) { dispatcher ->
            val cache = cache(temporary.newFolder(), dispatcher)
            cache.withLease { it.save(checkpoint, 1234) }
            val model = createModel(store, service, cache, dispatcher)
            model.refresh()
            runCurrent()
            assertEquals(1, snapshotReads)
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertEquals("First increment", model.state.threads.single().title)

            model.refreshList()
            runCurrent()
            assertEquals(2, snapshotReads)
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertEquals("Newest", model.state.threads.single().title)
            superseded.complete(oldSnapshot)
            runCurrent()
            assertEquals("Newest", model.state.threads.single().title)

            model.renameThread(CHAT_PERSONAL, "Local rename")
            runCurrent()
            assertTrue(renameEventId.isCompleted)
            current.complete(newSnapshot)
            runCurrent()
            assertEquals("Newest", model.state.threads.single().title)

            renameResponse.complete(Unit)
            advanceUntilIdle()
            assertNull(model.state.failedRowAction)
            assertEquals("Other device", model.state.threads.single().title)
            store.clear()
            runCurrent()
            cache.withLease {
                val saved = checkNotNull(it.load()).checkpoint
                assertEquals(ChatCursor(seqId(105), 105), saved.snapshotCursor)
                assertTrue(saved.events.isEmpty())
                assertEquals("Other device", replayChats(saved).single().title)
            }
        }
    }

    @Test
    fun networkListBecomesVisibleOnlyAfterTheDiskWriteCommits() = runTest {
        val store = ViewModelStore()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val holdWrite = AtomicBoolean(false)
        var owner: Job? = null
        withMainDispatcher(
            store,
            onFinally = { release.countDown() },
            afterClear = { owner?.join() },
        ) { dispatcher ->
            val cache = cache(temporary.newFolder())
            val service = Service().apply { listRead = { page().also { holdWrite.set(true) } } }
            val authorized = {
                if (
                    Thread.currentThread().name.startsWith("DefaultDispatcher") &&
                        holdWrite.compareAndSet(true, false)
                ) {
                    entered.complete(Unit)
                    release.await()
                }
                true
            }
            val model = createModel(store, service, cache, dispatcher, authorized = authorized)
            owner = model.viewModelScope.coroutineContext[Job]
            model.refreshList()
            entered.await()
            assertEquals(ChatReadPhase.Loading, model.state.listPhase)
            assertNull(model.state.source)
            assertTrue(model.state.threads.isEmpty())
            release.countDown()
            val published = model.uiState.first { it.listPhase == ChatReadPhase.Ready }
            assertEquals(ChatListSource.Network, published.source)
            assertEquals("Personal chat", published.threads.single().title)
            store.clear()
            owner?.join()
            cache.withLease {
                assertEquals(published.confirmedAt, it.load()?.confirmedAt)
                assertEquals(published.threads, replayChats(checkNotNull(it.load()).checkpoint))
            }
        }
    }

    @Test
    fun firstCacheWriteFailureLeavesTheConfirmedNetworkListUsable() = runTest {
        val cache = cache(temporary.newFile(), StandardTestDispatcher(testScheduler))
        withRefreshedModel(
            Service(),
            settle = true,
            chatCache = cache,
            onFailure = { fail("Cache failure must not retire the workspace") },
        ) { model ->
            assertEquals(ChatReadPhase.Ready, model.state.listPhase)
            assertEquals("Personal chat", model.state.threads.single().title)
            assertEquals(ChatListSource.Network, model.state.source)
        }
    }
}
