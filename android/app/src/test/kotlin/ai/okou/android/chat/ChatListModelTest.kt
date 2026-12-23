@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ContentReadFreshnessMillis
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ChatSnapshotVariant1
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.api.generated.ProjectEventsEventsItem
import ai.okou.android.api.generated.ProjectEventsEventsItemKind as ProjectEventKind
import ai.okou.android.api.generated.ProjectSnapshot
import ai.okou.android.api.generated.ProjectSnapshotVariant1
import ai.okou.android.api.generated.ProjectSnapshotVariant1ProjectsItem
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatListFilter as Filter
import ai.okou.android.chat.ChatReadPhase as Phase
import ai.okou.android.chat.ChatRowAction as Action
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import ai.okou.android.push.AndroidNotificationReconciler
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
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

private const val AltEventId = "77777777-7777-4777-8777-777777777777"
private val bothChats = listOf(CHAT_PERSONAL, CHAT_IN_PROJECT)
private val TestJson = Json { ignoreUnknownKeys = true }
private val EmptyIndicators = Indicators(emptyMap(), emptyMap())
private val EmptyChatEvents = ChatEvents(emptyList(), false)
private val EmptyProjectEvents = ProjectEvents(emptyList(), false)
private val EmptyChatSnapshot =
    TestJson.decodeFromString<ChatSnapshot>(
        """{"chatThreads":[],"latestEventId":null,"latestSeqId":null}""",
    )

private fun unreadOnly() = Indicators(emptyMap(), mapOf(CHAT_PERSONAL to CHAT_DATE))

private fun activeIndicators(thread: String = CHAT_PERSONAL) =
    Indicators(mapOf(thread to IndicatorValue.ACTIVE), emptyMap())

private fun confirmedProject(
    name: String = "Research",
    id: String = CHAT_PROJECT,
    sortOrder: String? = null,
) = ConfirmedProject(id, name, CHAT_DATE, CHAT_DATE, sortOrder)

private fun confirmedChat(
    id: String = CHAT_PERSONAL,
    title: String = "Personal",
    pinnedAt: String? = null,
    pinOrder: String? = null,
) =
    ConfirmedChat(
        id = id,
        projectId = null,
        title = title,
        createdAt = CHAT_DATE,
        updatedAt = CHAT_DATE,
        sortAt = CHAT_DATE,
        pinnedAt = pinnedAt,
        archived = false,
        renamedAt = null,
        pinOrder = pinOrder,
    )

private fun chatSnapshot(
    url: String = "https://fixture.test/archive",
    eventId: String? = HISTORY_LAST_EVENT,
    seqId: Long? = 18,
) = ChatSnapshotVariant1(url, 60, eventId, seqId)

private fun httpError(code: Int, errorCode: String? = null, retryAfterSeconds: Long? = null) =
    ApiFailure.Http(code, errorCode, null, retryAfterSeconds)

private fun lostResponse(message: String = "Response lost") =
    ApiFailure.Network(IOException(message))

private fun connectFailure(message: String? = null) =
    ApiFailure.Network(if (message == null) ConnectException() else ConnectException(message))

private fun seqId(seq: Long) = "${seq.toString().padStart(8, '0')}-0000-4000-8000-000000000000"

private fun renamedEvent(
    seq: Long,
    title: String,
    id: String = seqId(seq),
    thread: String = CHAT_PERSONAL,
) = chatEventWire(id = id, seq = seq, thread = thread, kind = "renamed", title = title)

private fun mutedEvent(
    seq: Long,
    muted: Boolean,
    id: String = seqId(seq),
    thread: String = CHAT_PERSONAL,
) =
    chatEventWire(
        id = id,
        seq = seq,
        thread = thread,
        kind = "sort_touched",
        extra = ",\"muted\":$muted",
    )

private fun deletedEvent(
    seq: Long,
    id: String = seqId(seq),
    thread: String = CHAT_PERSONAL,
) = chatEventWire(id = id, seq = seq, thread = thread, kind = "deleted")

private fun projectMemberEvent(
    seq: Long,
    thread: String = CHAT_IN_PROJECT,
    projectId: String? = CHAT_PROJECT,
    id: String = seqId(seq),
    kind: String = "created",
) =
    chatEventWire(
        id = id,
        seq = seq,
        thread = thread,
        kind = kind,
        extra = ",\"projectId\":${projectId?.let { "\"$it\"" } ?: "null"}",
    )

private fun checkpointOf(events: ChatEvents) =
    ChatCheckpoint(
        ChatArchive(emptyList()),
        ChatCursor(),
        events.events,
        events.events.last().cursor(),
    )

private fun projectItem(name: String = "Research", id: String = CHAT_PROJECT) =
    ProjectSnapshotVariant1ProjectsItem(id, name, CHAT_DATE, CHAT_DATE)

private fun projectEvents(vararg items: ProjectEventsEventsItem) =
    ProjectEvents(items.toList(), false)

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

private fun laterChatEvent(id: String = AltEventId) =
    chatEventWire(id = id, seq = 18, thread = CHAT_IN_PROJECT)
        .replace(CHAT_DATE, "2026-11-14T00:00:00.000Z")

private fun TestScope.step(settle: Boolean) = if (settle) advanceUntilIdle() else runCurrent()

private fun TestScope.advance(ms: Long) {
    advanceTimeBy(ms)
    runCurrent()
}

private fun TestScope.assertAtBoundary(ms: Long, before: Int, after: Int, count: () -> Int) {
    advance(ms - 1)
    assertEquals(before, count())
    advance(1)
    assertEquals(after, count())
}

private fun gate() = CompletableDeferred<Unit>()

private fun <T> deferred() = CompletableDeferred<T>()

private class RequestQueue<T> {
    private val started = ArrayDeque<CompletableDeferred<Unit>>()
    private val responses = ArrayDeque<CompletableDeferred<T>>()

    fun enqueue(): Pair<CompletableDeferred<Unit>, CompletableDeferred<T>> =
        (gate() to deferred<T>()).also {
            started.addLast(it.first)
            responses.addLast(it.second)
        }

    suspend fun next(): T {
        started.removeFirst().complete(Unit)
        return responses.removeFirst().await()
    }
}

private fun TestScope.release(gate: CompletableDeferred<Unit>, settle: Boolean = false) =
    gate.complete(Unit).also { step(settle) }

private fun <T> TestScope.complete(
    deferred: CompletableDeferred<T>,
    value: T,
    settle: Boolean = false,
) = deferred.complete(value).also { step(settle) }

private fun TestScope.reject(
    deferred: CompletableDeferred<*>,
    error: Throwable,
    settle: Boolean = false,
) = deferred.completeExceptionally(error).also { step(settle) }

private fun TestScope.refreshAll(model: ChatListModel, settle: Boolean = false) =
    model.refresh().also { step(settle) }

private fun TestScope.deleteProject(
    model: ChatListModel,
    projectId: String = CHAT_PROJECT,
    settle: Boolean = false,
) = model.deleteProject(projectId).also { step(settle) }

private fun TestScope.renameThread(model: ChatListModel, title: String) =
    model.renameThread(CHAT_PERSONAL, title).also { runCurrent() }

private fun TestScope.renameProject(
    model: ChatListModel,
    name: String,
    projectId: String = CHAT_PROJECT,
    settle: Boolean = false,
) = model.renameProject(projectId, name).also { step(settle) }

private fun TestScope.moveThread(model: ChatListModel, threadId: String, projectId: String?) =
    assertTrue(model.moveThreadToProject(threadId, projectId)).also { runCurrent() }

private fun TestScope.undoRow(
    model: ChatListModel,
    undo: ChatRowUndo = checkNotNull(model.state.rowUndo),
    settle: Boolean = false,
) = assertTrue(model.undoRowAction(undo)).also { step(settle) }

private val ChatListModel.state
    get() = uiState.value

private val ChatListModel.singleThread
    get() = state.threads.single()

private val ChatListModel.singleConfirmed
    get() = state.confirmedThreads.single()

private val ChatListModel.singleProject
    get() = state.projects.single()

private fun ChatListModel.isUnread(threadId: String = CHAT_PERSONAL) = state.isUnread(threadId)

private suspend fun ChatListModel.restoreAnchor() = history.restoreReadingAnchor(CHAT_PERSONAL)

private fun ChatListModel.assertPhases(
    list: Phase? = null,
    indicators: Phase? = null,
    projects: Phase? = null,
) {
    if (list != null) assertEquals(list, state.listPhase)
    if (indicators != null) assertEquals(indicators, state.indicatorsPhase)
    if (projects != null) assertEquals(projects, state.projectsPhase)
}

private fun ChatListUiState.thread(id: String) = threads.single { it.id == id }

private fun ChatListUiState.confirmedThread(id: String) = confirmedThreads.single { it.id == id }

private fun ChatListUiState.threadIds() = threads.map { it.id }

private val ChatListUiState.projectIds
    get() = projects.map { it.id }

private fun ChatListUiState.indicatorOf(threadId: String = CHAT_PERSONAL) =
    indicators?.threads?.get(threadId)

private fun ChatListUiState.group(projectId: String? = null) =
    chatListGroups(this).single { it.projectId == projectId }

private fun ChatListUiState.groupThreadIds(filter: Filter = this.filter) =
    chatListGroups(this, filter).flatMap { it.threads }.map { it.id }

private fun ChatListUiState.singleGroupIds(filter: Filter? = null) =
    (if (filter == null) chatListGroups(this) else chatListGroups(this, filter))
        .single()
        .threads
        .map { it.id }

private fun ChatListUiState.archivedProjectIds() =
    chatListGroups(this, Filter.Archived).mapNotNull { it.project?.id }

private fun ChatListUiState.assertRowIdle(
    checkUndo: Boolean = false,
    checkFailed: Boolean = true,
    checkReadIntents: Boolean = false,
) {
    assertTrue(pendingRowActions.isEmpty())
    if (checkFailed) assertNull(failedRowAction)
    if (checkUndo) assertNull(rowUndo)
    if (checkReadIntents) assertTrue(readIntents.isEmpty())
}

private fun ChatListUiState.assertProjectRenameRejected(eventId: String) =
    assertEquals(ProjectRenameRejection(CHAT_PROJECT, eventId), projectRenameRejection)

private suspend fun ChatCacheStore.Lease.savedChatTitle() =
    replayChats(checkNotNull(load()).checkpoint).single().title

private suspend fun ChatCacheStore.Lease.savedProjectName() =
    replayProjects(checkNotNull(loadProjects()).checkpoint).single().name

private fun ChatListUiState.actionsFor(threadId: String, projectId: String? = null) =
    group(projectId).let { g ->
        val row = g.threads.single { it.id == threadId }
        rowActions(row, g, g.threads.indexOf(row))
    }

private suspend fun TestScope.withInterceptedCache(
    fixture: ChatListModelTestFixture,
    onPrepare: (String) -> Unit,
    block: suspend (ChatCacheStore) -> Unit,
) {
    val cache = fixture.interceptedCache(StandardTestDispatcher(testScheduler), onPrepare)
    try {
        block(cache)
    } finally {
        withContext(NonCancellable) { cache.close() }
    }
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
    protected val json = TestJson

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

    protected fun page(first: String, vararg rest: String) = page(listOf(first) + rest)

    protected open inner class Service : TestChatService() {
        var listRead: suspend () -> ChatEvents = { page() }
        var statusRead: suspend () -> Indicators = {
            Indicators(mapOf(CHAT_PERSONAL to IndicatorValue.UNREAD), emptyMap())
        }
        var eventsRead: (suspend (Long?) -> ChatEvents)? = null
        var detailRead: (suspend (String) -> ThreadDetail)? = null
        var chatSnapshotRead: (suspend () -> ChatSnapshot)? = null
        var chatArchiveRead: (suspend (String) -> ChatArchive)? = null
        var historySnapshotRead: (suspend (String) -> HistorySnapshot)? = null
        var historyRowsRead: (suspend (String, HistoryCursor) -> HistoryPage)? = null
        var readWrite: (suspend (String, String?) -> ReadState)? = null
        var unreadWrite: (suspend (String) -> ReadState)? = null
        var markAllReadWrite: (suspend () -> Unit)? = null
        var renameWrite: (suspend (String, String, String) -> Unit)? = null
        var deleteWrite: (suspend (String, String) -> Unit)? = null
        var archiveWrite: (suspend (String, Boolean, String) -> Unit)? = null
        var muteWrite: (suspend (String, Boolean, String) -> Unit)? = null
        var pinWrite: (suspend (String, String?, String) -> Unit)? = null
        var pinReorderWrite: (suspend (String, String, String) -> Unit)? = null
        var projectSnapshotRead: (suspend () -> ProjectSnapshot)? = null
        var projectEventsRead: (suspend (Long) -> ProjectEvents)? = null
        var createProjectWrite: (suspend (String, String, String?) -> ConfirmedProject)? = null
        var projectDetailRead: (suspend (String) -> ConfirmedProject)? = null
        var deleteProjectWrite: (suspend (String, String) -> Unit)? = null
        var draftThreadIdsRead: (suspend () -> List<String>)? = null

        override suspend fun chatSnapshot() = chatSnapshotRead?.invoke() ?: EmptyChatSnapshot

        override suspend fun chatArchive(url: String) =
            chatArchiveRead?.invoke(url) ?: super.chatArchive(url)

        override suspend fun chatEvents(since: Long?) = eventsRead?.invoke(since) ?: listRead()

        override suspend fun indicators() = statusRead()

        override suspend fun threadDetail(threadId: String) =
            detailRead?.invoke(threadId) ?: super.threadDetail(threadId)

        override suspend fun historySnapshot(threadId: String) =
            historySnapshotRead?.invoke(threadId) ?: super.historySnapshot(threadId)

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
            historyRowsRead?.invoke(threadId, cursor) ?: super.historyRows(threadId, cursor)

        override suspend fun markRead(threadId: String, throughEventId: String?) =
            readWrite?.invoke(threadId, throughEventId) ?: super.markRead(threadId, throughEventId)

        override suspend fun markUnread(threadId: String) =
            unreadWrite?.invoke(threadId) ?: super.markUnread(threadId)

        override suspend fun markAllRead() = markAllReadWrite?.invoke() ?: super.markAllRead()

        override suspend fun renameThread(threadId: String, title: String, eventId: String) =
            renameWrite?.invoke(threadId, title, eventId)
                ?: super.renameThread(threadId, title, eventId)

        override suspend fun deleteThread(threadId: String, eventId: String) =
            deleteWrite?.invoke(threadId, eventId) ?: super.deleteThread(threadId, eventId)

        override suspend fun setArchived(threadId: String, archived: Boolean, eventId: String) =
            archiveWrite?.invoke(threadId, archived, eventId)
                ?: super.setArchived(threadId, archived, eventId)

        override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) =
            muteWrite?.invoke(threadId, muted, eventId) ?: super.setMuted(threadId, muted, eventId)

        override suspend fun setPinned(threadId: String, pinOrder: String?, eventId: String) =
            pinWrite?.invoke(threadId, pinOrder, eventId)
                ?: super.setPinned(threadId, pinOrder, eventId)

        override suspend fun reorderPinnedThread(
            threadId: String,
            pinOrder: String,
            eventId: String,
        ) =
            pinReorderWrite?.invoke(threadId, pinOrder, eventId)
                ?: super.reorderPinnedThread(threadId, pinOrder, eventId)

        override suspend fun projectSnapshot() =
            projectSnapshotRead?.invoke() ?: super.projectSnapshot()

        override suspend fun projectEvents(since: Long) =
            projectEventsRead?.invoke(since) ?: super.projectEvents(since)

        override suspend fun createProject(
            projectId: String,
            name: String,
            fromThreadId: String?,
        ) =
            createProjectWrite?.invoke(projectId, name, fromThreadId)
                ?: super.createProject(projectId, name, fromThreadId)

        override suspend fun projectDetail(projectId: String) =
            projectDetailRead?.invoke(projectId) ?: super.projectDetail(projectId)

        override suspend fun deleteProject(projectId: String, eventId: String) =
            deleteProjectWrite?.invoke(projectId, eventId)
                ?: super.deleteProject(projectId, eventId)

        override suspend fun draftThreadIds() =
            draftThreadIdsRead?.invoke() ?: super.draftThreadIds()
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
        Indicators(mapOf(thread to IndicatorValue.UNREAD), mapOf(thread to at))

    internal fun projectEvent(
        kind: ProjectEventKind = ProjectEventKind.RENAMED,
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
            try {
                block(dispatcher)
            } finally {
                try {
                    withContext(NonCancellable) { onFinally() }
                } finally {
                    try {
                        stores.forEach { it.clear() }
                    } finally {
                        try {
                            withContext(NonCancellable) { afterClear() }
                        } finally {
                            runCurrent()
                        }
                    }
                }
            }
        } finally {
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

    protected fun <S : ChatListService> refreshedModelTest(
        service: S,
        settle: Boolean = false,
        realtime: TestRealtimeService? = null,
        authorized: () -> Boolean = { true },
        wallMillis: () -> Long = System::currentTimeMillis,
        onNotificationsMayBeRead: ((Long) -> Unit)? = null,
        onFailure: (Exception) -> Unit = {},
        exercise: suspend TestScope.(S, ChatListModel) -> Unit,
    ) = runTest {
        withRefreshedModel(
            service,
            settle = settle,
            realtime = realtime,
            authorized = authorized,
            wallMillis = wallMillis,
            onNotificationsMayBeRead = onNotificationsMayBeRead,
            onFailure = onFailure,
        ) { model ->
            exercise(service, model)
        }
    }

    protected fun refreshedModelTest(
        settle: Boolean = false,
        realtime: TestRealtimeService? = null,
        authorized: () -> Boolean = { true },
        wallMillis: () -> Long = System::currentTimeMillis,
        onNotificationsMayBeRead: ((Long) -> Unit)? = null,
        onFailure: (Exception) -> Unit = {},
        setup: Service.() -> Unit = {},
        exercise: suspend TestScope.(Service, ChatListModel) -> Unit,
    ) =
        refreshedModelTest(
            Service().apply(setup),
            settle = settle,
            realtime = realtime,
            authorized = authorized,
            wallMillis = wallMillis,
            onNotificationsMayBeRead = onNotificationsMayBeRead,
            onFailure = onFailure,
            exercise = exercise,
        )

    protected fun catchUpModelTest(
        wallMillis: () -> Long = System::currentTimeMillis,
        setup: Service.() -> Unit = {},
        exercise: suspend TestScope.(Service, ChatListModel) -> Unit,
    ) = runTest {
        val service = Service().apply(setup)
        withCatchUpModel(service, wallMillis = wallMillis) { model -> exercise(service, model) }
    }

    protected fun foregroundModelTest(
        settle: Boolean = true,
        setup: Service.() -> Unit = {},
        exercise: suspend TestScope.(Service, TestRealtimeService, ChatListModel) -> Unit,
    ) = runTest {
        val realtime = TestRealtimeService()
        val service = Service().apply(setup)
        withCatchUpModel(service, realtime) { model ->
            model.refresh()
            model.updates.foreground(true)
            if (settle) advanceUntilIdle() else runCurrent()
            exercise(service, realtime, model)
        }
    }

    protected fun TestScope.testCache(root: File = temporary.newFolder()) =
        cache(root, StandardTestDispatcher(testScheduler))

    protected suspend fun ChatCacheStore.saveProjectCheckpoint(
        project: ConfirmedProject,
        confirmedAt: Long = 100,
        eventId: String? = null,
        seqId: Long = 0,
    ) {
        withLease {
            assertTrue(
                it.saveProjects(
                    ProjectCheckpoint(ProjectArchive(listOf(project), eventId, seqId)),
                    confirmedAt,
                ),
            )
        }
    }

    protected fun TestScope.runRowAction(
        model: ChatListModel,
        action: Action,
        threadId: String = CHAT_PERSONAL,
        settle: Boolean = false,
    ) {
        assertTrue(model.performRowAction(threadId, action))
        step(settle)
    }

    protected fun TestScope.refreshList(model: ChatListModel, settle: Boolean = false) {
        model.refreshList()
        step(settle)
    }

    protected fun TestScope.refreshMetadata(model: ChatListModel, settle: Boolean = false) {
        model.refreshMetadata()
        step(settle)
    }

    protected fun TestScope.refreshIndicators(model: ChatListModel, settle: Boolean = false) {
        model.refreshIndicators()
        step(settle)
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
    ): List<String> = threads.flatMapIndexed { index, thread ->
        val created = 17L + 2 * index
        val pinned = created + 1
        listOf(
            chatEventWire(id = seqId(created), seq = created, thread = thread),
            chatEventWire(
                id = seqId(pinned),
                seq = pinned,
                thread = thread,
                kind = "pinned",
                extra = ""","pinOrder":"${pinOrder(index)}"""",
            ),
        )
    }

    protected suspend fun TestScope.withCachedProjectRename(
        service: HeldProjectRenameService,
        exercise: suspend (ChatListModel, ChatCacheStore) -> Unit,
    ) {
        val root = temporary.newFolder()
        val diskCache = testCache(root)
        diskCache.saveProjectCheckpoint(
            ConfirmedProject(CHAT_PROJECT, "Before", CHAT_DATE, CHAT_DATE),
        )
        withRefreshedModel(service, chatCache = testCache(root), settle = true) { model ->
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
                18L to projectMemberEvent(18),
                19L to
                    chatEventWire(
                        id = seqId(19),
                        seq = 19,
                        kind = "pinned",
                        extra = ",\"pinOrder\":\"a0\"",
                    ),
                20L to
                    chatEventWire(
                        id = seqId(20),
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

        override suspend fun indicators() = activeIndicators(CHAT_IN_PROJECT)

        override suspend fun chatEvents(since: Long?): ChatEvents {
            if (chatReadUnavailable) throw httpError(503)
            return page(events.filter { it.first > (since ?: 0) }.map { it.second })
        }

        override suspend fun projectSnapshot() =
            ProjectSnapshotVariant1(
                listOfNotNull(
                    projectItem(),
                    additionalProjectId?.let { projectItem("Operations", it) },
                ),
                null,
                0,
            )

        override suspend fun projectEvents(since: Long): ProjectEvents {
            if (projectReadUnavailable) throw httpError(503)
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
        ): ConfirmedProject = throw httpError(503)

        fun publishMembership(thread: String, project: String?, event: String) {
            val sequence = events.last().first + 1
            events +=
                sequence to
                    projectMemberEvent(sequence, thread, project, event, kind = "project_updated")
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
                    kind = ProjectEventKind.DELETED,
                    id = event,
                    seqId = projectEvents.size.toLong() + 1,
                    projectId = projectId,
                )
            if (projectId == CHAT_PROJECT) {
                publishMembership(CHAT_IN_PROJECT, null, seqId(21))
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
            return singleProjectSnapshot(projectName)
        }

        override suspend fun projectEvents(since: Long): ProjectEvents {
            projectReads++
            if (collectionUnavailable) throw httpError(404)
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListModelTest : ChatListModelTestFixture() {
    @Test
    fun remoteAndLocalDeletionsClearTheOpenChatAndItsPosition() = runTest {
        for (localRequest in listOf(false, true)) {
            var snapshot: ChatSnapshot? = null
            var deletion: String? = null
            val response = gate()
            val service =
                Service().apply {
                    detailRead = { ThreadDetail(null) }
                    historyRowsRead = { _, cursor -> HistoryPage(emptyList(), cursor, false) }
                    chatSnapshotRead = { snapshot ?: EmptyChatSnapshot }
                    chatArchiveRead = { ChatArchive(emptyList()) }
                    eventsRead = { since ->
                        when {
                            since == null -> page()
                            since == 17L && snapshot != null -> throw httpError(410)
                            since < 19 -> page(listOfNotNull(deletion))
                            else -> EmptyChatEvents
                        }
                    }
                    deleteWrite = { _, eventId ->
                        deletion = deletedEvent(19, eventId)
                        response.await()
                    }
                }
            val root = temporary.newFolder()
            val disk = testCache(root)
            val position = ConversationAnchor("event", 24f)
            try {
                withRefreshedModel(service, chatCache = disk, settle = true) { model ->
                    model.cache.saveHistory(historyCheckpoint(CHAT_PERSONAL), 1234)
                    model.cache.saveReadingAnchor(CHAT_PERSONAL, position)
                    model.cache.saveReadingAnchor(CHAT_IN_PROJECT, position)
                    model.history.open(model.singleThread)
                    assertNotNull(
                        model.history.uiState.first { it.phase == HistoryPhase.Ready }.transcript,
                    )
                    assertEquals(position, model.history.restoreReadingAnchor(CHAT_PERSONAL))
                    try {
                        if (localRequest) {
                            runRowAction(model, Action.Delete)
                            assertNotNull(deletion)
                        } else {
                            // A snapshot omits hidden chats without revoking access.
                            snapshot = chatSnapshot()
                            refreshList(model, settle = true)
                            assertTrue(model.state.threads.isEmpty())
                            deletion = deletedEvent(19, CHAT_PROJECT)
                        }
                        assertNotNull(model.history.uiState.value.transcript)
                        assertEquals(position, model.history.restoreReadingAnchor(CHAT_PERSONAL))
                        refreshList(model, settle = true)
                        assertTrue(model.state.threads.isEmpty())
                        assertNull(model.history.uiState.value.transcript)
                        assertNull(model.history.restoreReadingAnchor(CHAT_PERSONAL))
                    } finally {
                        response.complete(Unit)
                    }
                    advanceUntilIdle()
                }
            } finally {
                withContext(NonCancellable) { disk.close() }
            }
            testCache(root).withLease {
                assertNull(it.loadHistory(CHAT_PERSONAL))
                assertNull(it.loadReadingAnchor(CHAT_PERSONAL))
                assertEquals(position, it.loadReadingAnchor(CHAT_IN_PROJECT))
            }
        }
    }

    @Test
    fun aFailedRenameAllowsANewSaveBeforeTheOriginalEventArrives() {
        val latest = gate()
        val writes = mutableListOf<String>()
        var reads = 0
        var tail = EmptyChatEvents
        refreshedModelTest(
            setup = {
                eventsRead = { since ->
                    reads++
                    if (since == null) page() else tail
                }
                renameWrite = { _, _, eventId ->
                    writes += eventId
                    if (writes.size == 1) throw httpError(503)
                    latest.await()
                }
            },
        ) { _, model ->
            val originalReads = reads
            val first = checkNotNull(renameThread(model, "First title"))
            val failed = model.state
            assertEquals("Personal chat", failed.threads.single().title)
            assertEquals(Action.Rename, failed.failedRowAction?.action)
            assertTrue(failed.pendingRowActions.isEmpty())
            assertEquals(originalReads, reads)
            assertEquals(listOf(first.eventId), writes)

            val second = checkNotNull(renameThread(model, "Second title"))
            assertNotEquals(first.eventId, second.eventId)
            assertEquals(listOf(first.eventId, second.eventId), writes)
            tail = page(renamedEvent(18, "First title", first.eventId))
            refreshList(model)
            val synced = model.state
            assertEquals("First title", synced.threads.single().title)
            assertNull(synced.confirmedRenameIds[CHAT_PERSONAL])
            assertEquals(Action.Rename, synced.pendingRowActions[CHAT_PERSONAL])

            release(latest)
            val accepted = model.state
            assertEquals("Second title", accepted.threads.single().title)
            assertEquals(second.eventId, accepted.confirmedRenameIds[CHAT_PERSONAL])
            assertNull(accepted.failedRowAction)
        }
    }

    @Test
    fun chatRenameKeepsItsReceiptUntilAnEarlierSnapshotReadFinishes() {
        val write = gate()
        val earlierRead = gate()
        val readback = gate()
        val initialRows = replayChats(checkpointOf(page()))
        val earlierSnapshot = chatSnapshot("https://fixture.test/earlier", HISTORY_LAST_EVENT, 18)
        val laterSnapshot = chatSnapshot("https://fixture.test/later", seqId(20), 20)
        var snapshotReads = 0
        var earlierTailRead = false
        refreshedModelTest(
            settle = true,
            setup = {
                chatSnapshotRead = {
                    when (++snapshotReads) {
                        1 -> EmptyChatSnapshot
                        2 -> earlierSnapshot
                        else -> readback.await().let { laterSnapshot }
                    }
                }
                chatArchiveRead = { url ->
                    val title =
                        if (url == earlierSnapshot.url) "Earlier remote title" else "Later title"
                    ChatArchive(listOf(initialRows.single().copy(title = title)))
                }
                eventsRead = { since ->
                    when {
                        since == null -> page()
                        since == 18L && !earlierTailRead -> {
                            earlierTailRead = true
                            earlierRead.await()
                            EmptyChatEvents
                        }
                        since == 20L -> EmptyChatEvents
                        else -> throw httpError(410)
                    }
                }
                renameWrite = { _, _, _ -> write.await() }
            },
        ) { _, model ->
            assertNotNull(model.renameThread(CHAT_PERSONAL, "Receipt title"))
            refreshList(model)
            assertTrue(earlierTailRead)
            release(write)
            assertEquals("Receipt title", model.singleThread.title)
            release(earlierRead)
            assertEquals("Receipt title", model.singleThread.title)
            assertEquals(Phase.Loading, model.state.listPhase)
            release(readback, settle = true)
            assertEquals("Later title", model.singleThread.title)
        }
    }

    @Test
    fun confirmedChatRenameKeepsANewerWritePendingOnLateRejection() {
        val firstResponse = gate()
        val secondResponse = gate()
        var event: String? = null
        refreshedModelTest(
            settle = true,
            setup = {
                eventsRead = { since ->
                    when {
                        since == null -> page()
                        since < 18 -> page(listOfNotNull(event))
                        else -> EmptyChatEvents
                    }
                }
                renameWrite = { _, title, _ ->
                    if (title == "First title") firstResponse.await() else secondResponse.await()
                }
            },
        ) { _, model ->
            val first = checkNotNull(renameThread(model, "First title"))
            event = renamedEvent(18, first.name, first.eventId)
            refreshList(model, settle = true)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])

            val second = checkNotNull(renameThread(model, "Second title"))
            reject(firstResponse, httpError(400))
            val pending = model.state
            assertEquals(Action.Rename, pending.pendingRowActions[CHAT_PERSONAL])
            assertEquals(first.name, pending.threads.single().title)
            assertNull(pending.failedRowAction)

            release(secondResponse, settle = true)
            val confirmed = model.state
            assertEquals(second.eventId, confirmed.confirmedRenameIds[CHAT_PERSONAL])
            assertEquals(second.name, confirmed.threads.single().title)
            assertNull(confirmed.pendingRowActions[CHAT_PERSONAL])
        }
    }

    @Test
    fun sendReceiptKeepsActivityUntilTheSortEventOrAnExplicitReconciliation() {
        val pending = pendingOutgoing()
        refreshedModelTest(
            settle = true,
            setup = { listRead = { page(chatEventWire(), laterChatEvent()) } },
        ) { service, model ->
            val baseline = model.state.threadIds()
            assertEquals(listOf(CHAT_IN_PROJECT, CHAT_PERSONAL), baseline)
            val older = gate()
            val afterSend = gate()
            var reads = 0
            service.listRead = {
                if (++reads == 1) older.await() else afterSend.await()
                EmptyChatEvents
            }
            model.showOutgoingActivity(pending)
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            refreshList(model)
            model.acknowledgeOutgoingActivity(pending)
            model.refreshAfterSend(pending.threadId)
            release(older)
            assertEquals(2, reads)
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            release(afterSend, settle = true)
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            refreshAll(model, settle = true)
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
                    chatEventWire(
                        id = checkNotNull(pending.send.chatThreadSortEventId),
                        seq = 19,
                        kind = "sort_touched",
                    ),
                )
            }
            refreshList(model, settle = true)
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
            val service = Service().apply { listRead = { page(chatEventWire(), other) } }
            withRefreshedModel(service) { model ->
                val baseline = model.state.threadIds()
                assertEquals(listOf(CHAT_IN_PROJECT, CHAT_PERSONAL), baseline)
                model.showOutgoingActivity(pending)
                model.acknowledgeOutgoingActivity(pending)
                var reads = 0
                service.listRead = {
                    if (++reads == 1) throw httpError(503)
                    EmptyChatEvents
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
                refreshList(model)
                assertEquals(CHAT_PERSONAL, model.state.threads.first().id)

                val held = gate()
                service.listRead = {
                    held.await()
                    EmptyChatEvents
                }
                refreshAll(model)
                model.showOutgoingActivity(pending)
                release(held)
                assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            }
        }
    }

    @Test
    fun archiveReadbackUsesItsRetryAfterForTheNextListAttempt() =
        refreshedModelTest(ArchiveService()) { source, model ->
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
            refreshList(model)
            assertEquals(listOf(0L), reads)

            advanceTimeBy(1_000)
            runRowAction(model, Action.Archive)
            assertEquals(listOf(0L, 1_000L), reads)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)

            assertAtBoundary(1_000, 2, 3) { reads.size }
            assertEquals(listOf(0L, 1_000L, 2_000L), reads)
            assertTrue(model.state.confirmedThread(CHAT_PERSONAL).archived)
            assertEquals(Phase.Ready, model.state.listPhase)

            advance(28_000)
            assertEquals(listOf(0L, 1_000L, 2_000L), reads)
        }

    @Test
    fun restoredAcceptedChatWaitsForTheListWhenDetailConfirmsItExists() {
        val detail = deferred<ThreadDetail>()
        var detailReads = 0
        val preview = ProvisionalChat(CHAT_IN_PROJECT, CHAT_PROJECT)
        refreshedModelTest(
            setup = {
                detailRead = { threadId ->
                    assertEquals(preview.threadId, threadId)
                    if (++detailReads == 1) throw httpError(503)
                    detail.await()
                }
            },
        ) { service, model ->
            model.retainAcceptedNewChats(listOf(preview), restored = true)
            runCurrent()
            assertEquals(listOf(preview), model.state.acceptedNewChats)

            service.listRead = { EmptyChatEvents }
            refreshList(model)
            refreshList(model)
            assertEquals(2, detailReads)
            complete(detail, ThreadDetail(null))
            assertEquals(listOf(preview), model.state.acceptedNewChats)

            service.listRead = {
                page(chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, thread = preview.threadId))
            }
            refreshList(model)
            assertTrue(model.state.threads.any { it.id == preview.threadId })
            assertTrue(model.state.acceptedNewChats.isEmpty())
            assertEquals(2, detailReads)
        }
    }

    @Test
    fun replacementDuringDetailReadRechecksAnUnmatchedAcceptedChat() = runTest {
        val previousDetail = deferred<ThreadDetail>()
        val replacementDetail = deferred<ThreadDetail>()
        val preview = ProvisionalChat(CHAT_IN_PROJECT, CHAT_PROJECT)
        var replacement: ChatSnapshot? = null
        var detailReads = 0
        val service =
            Service().apply {
                chatSnapshotRead = { replacement ?: EmptyChatSnapshot }
                chatArchiveRead = { ChatArchive(emptyList()) }
                eventsRead = { since ->
                    when (since) {
                        null -> page()
                        17L -> throw httpError(410)
                        40L -> EmptyChatEvents
                        else -> error("Unexpected cursor $since")
                    }
                }
                detailRead = { threadId ->
                    assertEquals(preview.threadId, threadId)
                    if (++detailReads == 1) previousDetail.await() else replacementDetail.await()
                }
            }
        val root = temporary.newFolder()
        val disk = testCache(root)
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

            replacement = chatSnapshot(seqId = 40)
            refreshList(model)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertTrue(model.state.threads.isEmpty())
            assertEquals(listOf(preview), model.state.acceptedNewChats)
            assertEquals(1, detailReads)

            complete(previousDetail, ThreadDetail(null))
            assertEquals(listOf(preview), model.state.acceptedNewChats)
            assertEquals(2, detailReads)
            assertNotNull(model.cache.loadHistory(id))
            assertEquals(position, model.history.restoreReadingAnchor(id))

            reject(replacementDetail, httpError(404))
            assertTrue(model.state.acceptedNewChats.isEmpty())
            assertNull(model.history.restoreReadingAnchor(id))
        }
        disk.close()
        testCache(root).withLease {
            assertNull(it.loadHistory(preview.threadId))
            assertNull(it.loadReadingAnchor(preview.threadId))
            assertEquals(position, it.loadReadingAnchor(CHAT_PERSONAL))
        }
    }

    @Test
    fun aNewerDetailCheckSupersedesOnlyAnOlderDetailDenial() {
        val started = gate()
        val response = deferred<ThreadDetail>()
        catchUpModelTest(
            setup = {
                detailRead = {
                    if (started.complete(Unit)) response.await() else ThreadDetail(null)
                }
            },
        ) { _, model ->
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
    fun acceptedChatMissingCheckHandlesDeletion403AndServiceFailure() {
        var status = 503
        catchUpModelTest(setup = { detailRead = { throw httpError(status) } }) { _, model ->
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

            status = 404
            model.cache.saveHistory(history, 1234)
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
    fun detailAccessSupersessionRespectsDeletionBoundaries() {
        val details = RequestQueue<ThreadDetail>()
        val histories = RequestQueue<HistoryPage>()
        catchUpModelTest(
            setup = {
                detailRead = { details.next() }
                historyRowsRead = { _, _ -> histories.next() }
            },
        ) { source, model ->
            val id = CHAT_IN_PROJECT
            val history = historyCheckpoint(id)
            val sync = ConversationHistorySync(source, UnconfinedTestDispatcher(testScheduler))
            fun asyncMissing(undispatched: Boolean = true) =
                async(
                    start =
                        if (undispatched) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT,
                ) {
                    model.acceptedChatIsMissing(id)
                }

            // A newer detail 200 started during an active deletion supersedes an older detail 404.
            val (s1, r1) = details.enqueue()
            val (s2, r2) = details.enqueue()
            model.history.forgetDeletedHistory(id)
            val olderDuringDelete = asyncMissing()
            val newerDuringDelete = asyncMissing()
            s1.await()
            s2.await()
            r2.complete(ThreadDetail(null))
            assertEquals(false, newerDuringDelete.await())
            r1.completeExceptionally(httpError(404))
            assertNull(olderDuringDelete.await())
            advanceUntilIdle()

            // A newer background history 200 started during an active deletion also supersedes
            // an older detail 404.
            val (ds, dr) = details.enqueue()
            val (hs, hr) = histories.enqueue()
            model.history.forgetDeletedHistory(id)
            val detailBeforeHistory = asyncMissing()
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
            val (stale404S, stale404R) = details.enqueue()
            val (stale200S, stale200R) = details.enqueue()
            val (staleHistS, staleHistR) = histories.enqueue()
            val beforeDelete404 = asyncMissing(undispatched = false)
            stale404S.await()
            val beforeDelete200 = asyncMissing(undispatched = false)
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
            val (fgS, fgR) = details.enqueue()
            val beforeSaveHistory = asyncMissing(undispatched = false)
            fgS.await()
            model.cache.saveHistory(history, 1234)
            fgR.completeExceptionally(httpError(404))
            assertNull(beforeSaveHistory.await())
            assertEquals(history, model.cache.loadHistory(id)?.checkpoint)
        }
    }

    @Test
    fun createAndDeleteInOneCatchUpRetireTheAcceptedPreview() =
        refreshedModelTest(settle = true, setup = { listRead = { page(chatEventWire()) } }) {
            service,
            model ->
            val preview = ProvisionalChat(CHAT_IN_PROJECT, CHAT_PROJECT)
            model.retainAcceptedNewChats(listOf(preview))
            assertEquals(listOf(preview), model.state.acceptedNewChats)
            service.listRead = {
                page(
                    chatEventWire(id = AltEventId, seq = 18, thread = preview.threadId),
                    deletedEvent(19, "88888888-8888-4888-8888-888888888888", preview.threadId),
                )
            }
            refreshList(model, settle = true)
            assertEquals(listOf(CHAT_PERSONAL), model.state.threadIds())
            assertTrue(model.state.acceptedNewChats.isEmpty())

            // A receipt arriving after the canonical deletion cannot restore the preview.
            model.retainAcceptedNewChats(listOf(preview))
            assertTrue(model.state.acceptedNewChats.isEmpty())
        }

    @Test
    fun nonCooperativeRetiredResponseCannotPublishOrOverwriteTheReplacementCache() = runTest {
        val oldStore = ViewModelStore()
        val newStore = ViewModelStore()
        val response = deferred<ChatEvents>()
        withMainDispatcher(oldStore, newStore, onFinally = { response.complete(page()) }) {
            dispatcher ->
            val cache = cache(temporary.newFolder(), dispatcher)
            val oldService =
                Service().apply { listRead = { withContext(NonCancellable) { response.await() } } }
            val old = createModel(oldStore, oldService, cache, dispatcher)
            refreshAll(old)
            oldStore.clear()
            val replacement =
                createModel(
                    newStore,
                    Service().apply { listRead = { page(23) } },
                    cache,
                    dispatcher,
                    workspace = identity.copy(sessionId = "new-session"),
                )
            refreshAll(replacement, settle = true)
            assertEquals(ChatListSource.Network, replacement.state.source)
            complete(response, page(), settle = true)
            assertNull(old.state.confirmedAt)
            assertEquals("Personal chat", replacement.singleThread.title)
            newStore.clear()
            cache.withLease { assertEquals(23L, checkNotNull(it.load()).checkpoint.cursor.seqId) }
        }
    }

    @Test
    fun cachedConfirmedDataIsExplicitWhileFreshNetworkIsHeldOrOffline() = runTest {
        val cache = testCache()
        val response = deferred<ChatEvents>()
        cache.withLease { it.save(checkpointOf(page()), 1234) }
        val service =
            Service().apply {
                listRead = { response.await() }
                statusRead = { throw IOException("offline") }
            }
        withRefreshedModel(service, chatCache = cache) { model ->
            try {
                assertEquals(ChatListSource.Cache, model.state.source)
                assertEquals(1234L, model.state.confirmedAt)
                assertEquals("Personal chat", model.singleThread.title)
                assertEquals(
                    "Personal chat",
                    chatListGroups(model.state).last().threads.single().title,
                )
                reject(response, IOException("offline"), settle = true)
                assertEquals(Phase.Failed, model.state.listPhase)
                assertEquals(ChatListSource.Cache, model.state.source)
            } finally {
                response.complete(page())
            }
        }
    }

    @Test
    fun cachedChatsStayInTheirScopeUntilProjectMetadataAndChatMembershipConverge() = runTest {
        val root = temporary.newFolder()
        val cache = testCache(root)
        val project = confirmedProject()
        val cachedPage = page(chatEventWire(), projectMemberEvent(18, id = AltEventId))
        cache.withLease { it.save(checkpointOf(cachedPage), 100) }
        cache.saveProjectCheckpoint(project)
        execute(root, "UPDATE project_snapshot SET payload = 'invalid JSON'")

        val projectResponse = deferred<ProjectSnapshot>()
        val chatResponse = deferred<ChatEvents>()
        var projectTail = EmptyProjectEvents
        val service =
            Service().apply {
                eventsRead = { chatResponse.await() }
                projectSnapshotRead = { projectResponse.await() }
                projectEventsRead = { projectTail }
            }
        withRefreshedModel(service, chatCache = cache) { model ->
            val cached = model.state
            assertEquals(ChatListSource.Cache, cached.source)
            assertEquals(Phase.Loading, cached.projectsPhase)
            assertNull(cached.projectsSource)
            val (awaitingProject, outside) = chatListGroups(cached)
            assertNull(awaitingProject.project)
            assertEquals(CHAT_PROJECT, awaitingProject.projectId)
            assertEquals(CHAT_IN_PROJECT, awaitingProject.threads.single().id)
            assertEquals(CHAT_PERSONAL, outside.threads.single().id)

            complete(projectResponse, singleProjectSnapshot("Research"))
            val ready = model.state
            assertEquals(project, chatListGroups(ready).first().project)
            assertEquals(ChatListSource.Cache, ready.source)

            projectTail =
                projectEvents(
                    projectEvent(
                        kind = ProjectEventKind.DELETED,
                        name = project.name,
                        id = "99999999-9999-4999-8999-999999999999",
                    ),
                )
            refreshMetadata(model)
            val afterDeletion = model.state
            assertEquals(Phase.Ready, afterDeletion.projectsPhase)
            assertEquals(ChatListSource.Network, afterDeletion.projectsSource)
            assertEquals(awaitingProject, chatListGroups(afterDeletion).first())
            assertEquals(outside, chatListGroups(afterDeletion).last())

            complete(
                chatResponse,
                page(
                    projectMemberEvent(
                        19,
                        projectId = null,
                        id = HISTORY_LAST_EVENT,
                        kind = "project_updated",
                    ),
                ),
            )
            val detached = chatListGroups(model.state).single()
            assertNull(detached.projectId)
            assertEquals(bothChats.toSet(), detached.threads.map { it.id }.toSet())
        }
    }

    @Test
    fun chatListModelIsCacheStaleUsesInjectedWallClockAndRejectsBackwardClockJumps() {
        val confirmedAt = 1_000_000L
        var now = confirmedAt
        catchUpModelTest(wallMillis = { now }) { _, model ->
            assertFalse(model.isCacheStale(confirmedAt))
            now = confirmedAt + ContentReadFreshnessMillis
            assertFalse(model.isCacheStale(confirmedAt))
            now = confirmedAt + ContentReadFreshnessMillis + 1L
            assertTrue(model.isCacheStale(confirmedAt))
            now = confirmedAt - 1L
            assertTrue(model.isCacheStale(confirmedAt))
        }
    }

    @Test
    fun draftIndex404DoesNotInvokeWorkspaceFailureCallback() = runTest {
        val failures = mutableListOf<Exception>()
        var failStatus = 404
        val service =
            object : Service() {
                override suspend fun draftThreadIds(): List<String> {
                    throw ApiFailure.Http(failStatus, null, null, null)
                }
            }
        withCatchUpModel(service, onFailure = { failures += it }) { model ->
            model.refresh()
            runCurrent()
            assertTrue(failures.isEmpty())

            failStatus = 401
            model.refresh()
            runCurrent()
            assertEquals(1, failures.size)
            assertEquals(401, (failures.single() as ApiFailure.Http).status)
        }
    }
}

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
                    CHAT_PERSONAL to IndicatorValue.UNREAD,
                    CHAT_IN_PROJECT to IndicatorValue.ACTIVE,
                ),
                mapOf(CHAT_PERSONAL to CHAT_DATE),
            )
        val stale = deferred<Indicators>()
        val readback = deferred<Indicators>()
        var indicatorReads = 0
        var readWrites = 0
        val service =
            Service().apply {
                readWrite = { threadId, _ ->
                    assertEquals(CHAT_PERSONAL, threadId)
                    readWrites++
                    ReadState(CHAT_DATE)
                }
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
            refreshAll(original)
            assertEquals(initial, original.state.indicators)
            originalStore.clear()
            runCurrent()
            cache.close()

            val relaunched =
                unreadModel(relaunchedStore, cache(root, dispatcher), service, dispatcher) {
                    1_010_000L
                }
            relaunched.refresh()
            relaunched.selectFilter(Filter.Unread)
            runCurrent()
            val restored = relaunched.state
            assertEquals(Phase.Loading, restored.indicatorsPhase)
            assertNull(restored.indicators)
            assertEquals(setOf(CHAT_PERSONAL), restored.unreadChatIds())
            assertEquals(listOf(CHAT_PERSONAL), restored.groupThreadIds())
            assertFalse(restored.canMarkAllRead())

            runRowAction(relaunched, Action.MarkRead)
            assertEquals(1, readWrites)
            assertFalse(relaunched.isUnread())
            complete(stale, initial)
            assertFalse(relaunched.isUnread())
            assertEquals(3, indicatorReads)

            val newer = "2099-01-01T00:00:00.000Z"
            complete(readback, initial.copy(unreadAt = mapOf(CHAT_PERSONAL to newer)))
            assertEquals(newer, relaunched.state.displayUnreadAt?.get(CHAT_PERSONAL))
            assertTrue(relaunched.isUnread())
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
            refreshAll(model)
            assertEquals(Phase.Failed, model.state.indicatorsPhase)
            assertEquals(unread, model.state.displayUnreadAt)

            first.clear()
            val relaunched = unreadModel(next, cache, service, dispatcher, wallMillis)
            refreshAll(relaunched)
            assertEquals(Phase.Failed, relaunched.state.indicatorsPhase)
            assertEquals(unread, relaunched.state.displayUnreadAt)

            service.statusRead = { EmptyIndicators }
            refreshIndicators(relaunched)
            assertEquals(Phase.Ready, relaunched.state.indicatorsPhase)
            val emptyUnread = emptyMap<String, String>()
            assertEquals(emptyUnread, relaunched.state.displayUnreadAt)

            next.clear()
            val pendingReply = deferred<Indicators>()
            service.statusRead = { pendingReply.await() }
            val reopened = unreadModel(afterConfirmation, cache, service, dispatcher, wallMillis)
            reopened.refresh()
            reopened.selectFilter(Filter.Unread)
            runCurrent()
            val restored = reopened.state
            assertEquals(Phase.Loading, restored.indicatorsPhase)
            assertEquals(emptyUnread, restored.displayUnreadAt)
            assertFalse(restored.waitingForUnreadIndicators)
        }
    }

    @Test
    fun wallClockJumpDuringRefreshKeepsTheUnreadSnapshot() = runTest {
        val cache = testCache()
        var now = 1_000_000L
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        val indicators = deferred<Indicators>()
        val service = Service().apply { statusRead = { indicators.await() } }
        cache.withLease { assertTrue(it.saveUnread(CachedUnread(now, unread))) }
        withRefreshedModel(service, chatCache = cache, wallMillis = { now }) { model ->
            assertEquals(unread, model.state.displayUnreadAt)
            // Advance wall time without advancing the coroutine test clock.
            now += 3_600_000L
            refreshAll(model)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            assertEquals(unread, model.state.displayUnreadAt)
        }
    }

    @Test
    fun aDefinitiveUnreadUndoSettlesWhileIndicatorsAreStillRefreshing() = runTest {
        val unread = unreadIndicators()
        for (rejected in listOf(false, true)) {
            val receipt = deferred<ReadState>()
            val readback = deferred<Indicators>()
            val source =
                Service().apply {
                    statusRead = { unread }
                    readWrite = { _, _ -> ReadState(CHAT_DATE) }
                    unreadWrite = { receipt.await() }
                }
            withRefreshedModel(source, settle = true) { model ->
                model.selectFilter(Filter.Unread)
                source.statusRead = { EmptyIndicators }
                runRowAction(model, Action.MarkRead, settle = true)
                val offer = checkNotNull(model.state.rowUndo)
                source.statusRead = { readback.await() }
                undoRow(model, offer)
                val applying = model.state
                assertEquals(ChatUndoPhase.Applying, applying.rowUndo?.phase)
                assertTrue(applying.isUnread(CHAT_PERSONAL))
                assertFalse(CHAT_PERSONAL in checkNotNull(applying.indicators).unreadAt)

                if (rejected) reject(receipt, httpError(403))
                else complete(receipt, ReadState(null))
                val settled = model.state
                assertEquals(Phase.Loading, settled.indicatorsPhase)
                assertNull(settled.rowUndo)
                assertEquals(rejected, settled.rowActionFailures.singleOrNull()?.fromUndo == true)
                assertFalse(CHAT_PERSONAL in settled.pendingRowActions)
                assertEquals(!rejected, settled.isUnread(CHAT_PERSONAL))

                complete(readback, if (rejected) EmptyIndicators else unread, settle = true)
                assertEquals(!rejected, model.isUnread())
            }
        }
    }

    @Test
    fun anUnreadUndoWithALostResponseSettlesTheOriginalReadProjection() {
        val earlierReadback = deferred<Indicators>()
        val unread = unreadIndicators()
        refreshedModelTest(
            settle = true,
            setup = {
                statusRead = { unread }
                readWrite = { _, _ -> ReadState(CHAT_DATE) }
                unreadWrite = {
                    statusRead = { unread }
                    throw lostResponse()
                }
            },
        ) { source, model ->
            model.selectFilter(Filter.Unread)
            source.statusRead = { earlierReadback.await() }
            runRowAction(model, Action.MarkRead)
            undoRow(model)
            assertEquals(ChatUndoPhase.Applying, model.state.rowUndo?.phase)
            assertTrue(model.isUnread())
            complete(earlierReadback, EmptyIndicators, settle = true)
            assertNull(model.state.rowUndo)
            assertTrue(model.isUnread())
        }
    }

    @Test
    fun anUnconfirmedUnreadUndoRollsBackAndAcceptsLaterReadback() {
        val unread = unreadIndicators()
        var inverseWrites = 0
        refreshedModelTest(
            settle = true,
            setup = {
                statusRead = { unread }
                readWrite = { _, _ -> ReadState(CHAT_DATE) }
                unreadWrite = {
                    inverseWrites++
                    throw lostResponse()
                }
                detailRead = { ThreadDetail(CHAT_DATE) }
            },
        ) { source, model ->
            model.selectFilter(Filter.Unread)
            source.statusRead = { EmptyIndicators }
            runRowAction(model, Action.MarkRead, settle = true)
            model.undoRowAction(checkNotNull(model.state.rowUndo))
            model.clearListRowUndo()
            advanceUntilIdle()

            val pending = model.state
            pending.assertRowIdle(checkUndo = true, checkFailed = false)
            assertTrue(pending.rowActionFailures.single().fromUndo)
            assertEquals(EmptyIndicators, pending.indicators)
            assertFalse(pending.isUnread(CHAT_PERSONAL))

            source.statusRead = { unread }
            refreshIndicators(model, settle = true)
            assertTrue(model.isUnread())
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
                    unread.associateWith { IndicatorValue.UNREAD },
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
    fun reopeningAChatSettlesAnEarlierUnconfirmedUnreadUndo() =
        refreshedModelTest(ReopenedChatService(applyUndo = false), settle = true) { _, model ->
            model.selectFilter(Filter.Unread)
            runRowAction(model, Action.MarkRead, settle = true)
            undoRow(model, settle = true)
            val awaitingReadback = model.state
            assertFalse(awaitingReadback.isUnread(CHAT_PERSONAL))
            assertNull(awaitingReadback.rowUndo)
            assertTrue(awaitingReadback.rowActionFailures.single().fromUndo)

            assertEquals(HistoryReadState.Confirmed, openAndDisplayPersonal(model).readState.value)
            assertFalse(model.isUnread())
            assertNull(model.state.rowUndo)
        }

    @Test
    fun aConfirmedReadSupersedesUnreadUndoRegardlessOfReadbackOrder() = runTest {
        for (readbackFirst in listOf(true, false)) {
            val source = ReopenedChatService(applyUndo = true)
            source.unread.add(CHAT_IN_PROJECT)
            source.listRead = {
                page(
                    chatEventWire(),
                    chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, thread = CHAT_IN_PROJECT),
                )
            }
            withRefreshedModel(source, settle = true) { model ->
                model.selectFilter(Filter.Unread)
                runRowAction(model, Action.MarkRead, settle = true)

                val captured = gate()
                val releaseReadback = gate()
                source.beforeIndicatorResponse = {
                    captured.complete(Unit)
                    releaseReadback.await()
                }
                assertTrue(model.undoRowAction(checkNotNull(model.state.rowUndo)))
                captured.await()
                assertEquals(Action.MarkUnread, model.state.pendingRowActions[CHAT_PERSONAL])
                assertTrue(model.isUnread())

                if (readbackFirst) {
                    release(releaseReadback, settle = true)
                    assertTrue(model.isUnread())
                    assertNull(model.state.rowUndo)
                }
                runRowAction(model, Action.MarkRead, CHAT_IN_PROJECT, settle = true)
                val otherUndo = checkNotNull(model.state.rowUndo)
                assertEquals(CHAT_IN_PROJECT, otherUndo.threadId)

                assertEquals(
                    HistoryReadState.Confirmed,
                    openAndDisplayPersonal(model).readState.value,
                )
                if (!readbackFirst) release(releaseReadback, settle = true)
                val settled = model.state
                settled.assertRowIdle()
                assertFalse(settled.isUnread(CHAT_PERSONAL))
                assertFalse(CHAT_PERSONAL in source.unread)
                assertSame(otherUndo, settled.rowUndo)
            }
        }
    }

    @Test
    fun undoWaitsForAnEarlierReadBeforeSubmittingTheInverse() {
        val displayedRead = gate()
        val unread = unreadIndicators()
        val latestReply = HistoryCursor(HISTORY_LAST_EVENT, 37)
        var reads = 0
        var inverseWrites = 0
        refreshedModelTest(
            settle = true,
            setup = {
                statusRead = { unread }
                detailRead = { ThreadDetail(null) }
                historySnapshotRead = { throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND") }
                historyRowsRead = { _, cursor ->
                    if (latestReply.seqId <= cursor.seqId) HistoryPage(emptyList(), cursor, false)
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
                }
                readWrite = { _, _ ->
                    if (++reads == 2) displayedRead.await()
                    ReadState(CHAT_DATE)
                }
                unreadWrite = {
                    inverseWrites++
                    ReadState(null)
                }
            },
        ) { source, model ->
            model.selectFilter(Filter.Unread)
            source.statusRead = { EmptyIndicators }
            runRowAction(model, Action.MarkRead, settle = true)
            val offer = checkNotNull(model.state.rowUndo)
            val visit = openAndDisplayPersonal(model, settle = false)
            assertEquals(HistoryReadState.Pending, visit.readState.value)

            undoRow(model, offer)
            assertEquals(ChatUndoPhase.Applying, model.state.rowUndo?.phase)
            assertTrue(model.isUnread())
            assertEquals(0, inverseWrites)
            release(displayedRead, settle = true)
            assertEquals(1, inverseWrites)
            assertNull(model.state.rowUndo)
        }
    }

    @Test
    fun bulkReadUsesOneWriteAndRefreshesAfterAnOlderIndicatorRequest() {
        val original = unreadIndicators()
        val newer = unreadIndicators(at = "2026-11-13T00:01:00.000Z")
        val write = gate()
        val olderRead = deferred<Indicators>()
        val readback = deferred<Indicators>()
        val readbackStarted = gate()
        var submissions = 0
        refreshedModelTest(
            settle = true,
            setup = {
                statusRead = { original }
                markAllReadWrite = {
                    submissions++
                    write.await()
                }
            },
        ) { source, model ->
            source.statusRead = { olderRead.await() }
            refreshIndicators(model)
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
            release(write)
            assertFalse(readbackStarted.isCompleted)
            assertTrue(model.isUnread())

            complete(olderRead, original)
            assertTrue(readbackStarted.isCompleted)
            complete(readback, newer, settle = true)

            val settled = model.state
            assertEquals(newer, settled.indicators)
            assertFalse(settled.markingAllRead)
            assertTrue(settled.markAllReadFailures.isEmpty())
            assertEquals(1, submissions)
        }
    }

    @Test
    fun bulkReadDoesNotSettleAnInFlightIndividualReadWrite() {
        val original = unreadIndicators()
        val outstanding = deferred<ReadState>()
        val bulk = gate()
        var readbacks = 0
        refreshedModelTest(
            settle = true,
            setup = {
                statusRead = { original }
                markAllReadWrite = { bulk.await() }
                readWrite = { _, _ -> outstanding.await() }
            },
        ) { source, model ->
            model.markAllRead()
            runCurrent()
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())

            source.statusRead = { EmptyIndicators }
            release(bulk, settle = true)
            val pending = model.state
            assertFalse(pending.markingAllRead)
            assertEquals(EmptyIndicators, pending.indicators)
            assertEquals(Action.MarkRead, pending.pendingRowActions[CHAT_PERSONAL])
            assertEquals(Action.MarkRead, pending.readIntents[CHAT_PERSONAL]?.action)

            source.statusRead = {
                readbacks++
                EmptyIndicators
            }
            complete(outstanding, ReadState(CHAT_DATE), settle = true)
            val settled = model.state
            assertEquals(1, readbacks)
            settled.assertRowIdle(checkFailed = false, checkReadIntents = true)
            assertFalse(settled.isUnread(CHAT_PERSONAL))
        }
    }

    @Test
    fun aBulkReceiptFromARetiredWorkspaceDoesNotPublishNotificationReadback() {
        val original = unreadIndicators()
        val write = gate()
        var authorized = true
        val notificationReads = mutableListOf<Long>()
        refreshedModelTest(
            settle = true,
            authorized = { authorized },
            onNotificationsMayBeRead = { notificationReads += it },
            setup = {
                statusRead = { original }
                markAllReadWrite = { write.await() }
            },
        ) { _, model ->
            model.markAllRead()
            runCurrent()
            assertTrue(model.state.markingAllRead)
            notificationReads.clear()
            authorized = false
            release(write, settle = true)
            assertTrue(notificationReads.isEmpty())
            assertEquals(original, model.state.indicators)
        }
    }

    @Test
    fun aLostBulkReadResponseReportsOneFailureAndUsesTheServerReadback() {
        val original = unreadIndicators()
        val readback = deferred<Indicators>()
        var submissions = 0
        refreshedModelTest(
            settle = true,
            setup = {
                statusRead = { original }
                markAllReadWrite = {
                    submissions++
                    statusRead = { readback.await() }
                    throw lostResponse("response lost")
                }
            },
        ) { _, model ->
            model.markAllRead()
            runCurrent()
            val failed = model.state
            assertFalse(failed.markingAllRead)
            assertEquals(1, failed.markAllReadFailures.size)
            assertTrue(failed.isUnread(CHAT_PERSONAL))

            complete(readback, EmptyIndicators, settle = true)
            assertEquals(1, submissions)
            assertFalse(model.isUnread())
            assertFalse(model.state.canMarkAllRead())
        }
    }

    @Test
    fun readMutationRollsBackOnUpdateRequiredAndUnauthenticatedButKeeps409ForReadback() {
        val failures = mutableListOf<Exception>()
        var nextFailure: Exception = ApiFailure.UpdateRequired(RequiredUpdate("0.3.0"))
        var readbackGate: CompletableDeferred<Unit>? = null
        var serverUnread = true
        refreshedModelTest(
            onFailure = failures::add,
            setup = {
                statusRead = {
                    readbackGate?.await()
                    if (serverUnread) unreadIndicators(CHAT_PERSONAL) else EmptyIndicators
                }
                detailRead = { ThreadDetail(if (serverUnread) null else CHAT_DATE) }
                readWrite = { _, _ -> throw nextFailure }
            },
        ) { _, model ->
            assertTrue(model.isUnread())

            for ((index, failure) in
                listOf(
                        ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")),
                        ApiFailure.Unauthenticated(),
                    )
                    .withIndex()) {
                nextFailure = failure
                val gate = gate()
                readbackGate = gate
                runRowAction(model, Action.MarkRead)
                assertTrue(model.isUnread())
                assertEquals(index + 1, model.state.rowActionFailures.size)
                assertSame(failure, failures.last())
                release(gate)
            }

            nextFailure = httpError(409)
            val conflictGate = gate()
            readbackGate = conflictGate
            serverUnread = false
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())
            assertEquals(2, model.state.rowActionFailures.size)
            release(conflictGate)
            assertFalse(model.isUnread())
            assertEquals(2, model.state.rowActionFailures.size)
            assertTrue(model.state.pendingRowActions.isEmpty())
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListRowActionsModelTest : ChatListModelTestFixture() {
    private fun archiveTest(
        setup: ArchiveService.() -> Unit = {},
        exercise: suspend TestScope.(ArchiveService, ChatListModel) -> Unit,
    ) = refreshedModelTest(ArchiveService().apply(setup), settle = true, exercise = exercise)

    private fun TestScope.archiveForUndo(
        model: ChatListModel,
        threadId: String = CHAT_PERSONAL,
    ) = run {
        runRowAction(model, Action.Archive, threadId, settle = true)
        checkNotNull(model.state.rowUndo)
    }

    @Test
    fun crossClientArchiveDuringRetrySettlesWithoutAnotherWriteOrUndo() {
        val events = mutableListOf(chatEventWire())
        var writes = 0
        refreshedModelTest(
            setup = {
                eventsRead = { page(events) }
                archiveWrite = { _, _, _ ->
                    writes++
                    throw connectFailure()
                }
            },
        ) { _, model ->
            runRowAction(model, Action.Archive)
            events.add(chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, kind = "archived"))
            refreshList(model)
            advance(3_000)
            assertEquals(1, writes)
            assertTrue(model.singleThread.archived)
            model.state.assertRowIdle(checkUndo = true)
        }
    }

    @Test
    fun aLaterRejectedArchiveDoesNotHideAnEarlierConfirmedUndo() {
        val firstArchive = gate()
        val secondArchive = gate()
        val indicators = deferred<Indicators>()
        archiveTest(
            setup = {
                beforeArchive = { threadId ->
                    if (threadId == CHAT_IN_PROJECT) {
                        secondArchive.await()
                        throw httpError(400)
                    }
                    firstArchive.await()
                }
            },
        ) { source, model ->
            source.statusRead = { indicators.await() }
            model.performRowAction(CHAT_PERSONAL, Action.Archive)
            model.performRowAction(CHAT_IN_PROJECT, Action.Archive)
            runCurrent()
            release(firstArchive, settle = true)
            val undo = model.state.rowUndo
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            assertEquals(CHAT_PERSONAL, undo?.threadId)

            release(secondArchive, settle = true)
            assertSame(undo, model.state.rowUndo)
            assertTrue(model.state.thread(CHAT_PERSONAL).archived)
            assertFalse(model.state.thread(CHAT_IN_PROJECT).archived)

            undoRow(model, checkNotNull(undo), settle = true)
            assertFalse(model.state.thread(CHAT_PERSONAL).archived)
            assertNull(model.state.rowUndo)
            complete(indicators, EmptyIndicators, settle = true)
        }
    }

    @Test
    fun archiveUndoAttemptsTheWriteAndDistinguishesRejectionFromAnUnknownResult() = runTest {
        for (error in listOf(httpError(403), IOException("Lost response"))) {
            val source = ArchiveService()
            val release = gate()
            var inverseWrites = 0
            source.beforeUnarchive = {
                inverseWrites++
                release.await()
                throw error
            }
            withRefreshedModel(source, settle = true) { model ->
                val offer = archiveForUndo(model)
                undoRow(model, offer)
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
                val readback = gate()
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
                    state.assertRowIdle(checkUndo = true, checkFailed = false)
                    assertTrue(state.rowActionFailures.single().fromUndo)
                    assertTrue(state.thread(CHAT_PERSONAL).archived)
                    readback.complete(Unit)
                }
                advanceUntilIdle()
                val state = model.state
                state.assertRowIdle(checkUndo = true, checkFailed = false)
                assertTrue(state.thread(CHAT_PERSONAL).archived)
                assertTrue(state.rowActionFailures.single().fromUndo)
                assertEquals(1, inverseWrites)
            }
        }
    }

    @Test
    fun undoRetriesKnownDeliveryFailuresAndRollsBackWhenTheBudgetEnds() {
        var inverseWrites = 0
        archiveTest(
            setup = {
                beforeUnarchive = {
                    inverseWrites++
                    throw connectFailure("Unreachable")
                }
            },
        ) { _, model ->
            val offer = archiveForUndo(model)
            undoRow(model, offer)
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
                runRowAction(model, Action.Archive, settle = true)

                val offer =
                    checkNotNull(model.state.rowUndo) {
                        "An acknowledged archive can be undone while list verification fails"
                    }
                assertEquals(Action.Archive, offer.action)
                undoRow(model, offer, settle = true)
                val settled = model.state
                assertNull(settled.rowUndo)
                val failedUndo = settled.rowActionFailures.singleOrNull()?.fromUndo == true
                assertEquals(responseLost, failedUndo)
                assertEquals(responseLost, settled.thread(CHAT_PERSONAL).archived)
                assertEquals(1, inverseWrites)

                source.beforeEvents = {}
                refreshList(model, settle = true)
                assertNull(model.state.rowUndo)
                assertFalse(model.state.thread(CHAT_PERSONAL).archived)
                assertEquals(1, inverseWrites)
            }
        }
    }

    @Test
    fun newerArchiveUndoSurvivesRejectedPriorUndoAndLateEarlierConfirmation() {
        val releaseInverse = gate()
        archiveTest(
            setup = {
                beforeUnarchive = {
                    releaseInverse.await()
                    throw httpError(403)
                }
            },
        ) { _, model ->
            val firstUndo = archiveForUndo(model)
            undoRow(model, firstUndo)
            assertEquals(ChatUndoPhase.Applying, model.state.rowUndo?.phase)
            val newerUndo = archiveForUndo(model, CHAT_IN_PROJECT)
            assertEquals(CHAT_IN_PROJECT, newerUndo.threadId)
            release(releaseInverse, settle = true)
            val state = model.state
            assertSame(newerUndo, state.rowUndo)
            assertTrue(state.thread(CHAT_PERSONAL).archived)
            val failure = state.rowActionFailures.single()
            assertTrue(failure.fromUndo)
            assertEquals(Action.Unarchive, failure.action)
        }
        val firstArchive = gate()
        archiveTest(
            setup = { beforeArchive = { if (it == CHAT_PERSONAL) firstArchive.await() } },
        ) { _, model ->
            model.performRowAction(CHAT_PERSONAL, Action.Archive)
            model.performRowAction(CHAT_IN_PROJECT, Action.Archive)
            advanceUntilIdle()
            val undo = model.state.rowUndo
            assertEquals(CHAT_IN_PROJECT, undo?.threadId)
            release(firstArchive, settle = true)
            assertTrue(model.state.threads.all { it.archived })
            assertSame(undo, model.state.rowUndo)
            undoRow(model, checkNotNull(undo), settle = true)
            val archivedIds = model.state.threads.filter { it.archived }.map { it.id }
            assertEquals(listOf(CHAT_PERSONAL), archivedIds)
        }
    }

    @Test
    fun deleteReconcilesAcknowledgementRejectionLostResponseAndConcurrentDeletion() = runTest {
        for (status in listOf(204, 400, 404, null)) {
            var deletion: String? = null
            var readbackUnavailable = false
            val readbackStarted = gate()
            val releaseReadback = gate()
            val source =
                Service().apply {
                    detailRead = { ThreadDetail(null) }
                    historyRowsRead = { _, cursor -> HistoryPage(emptyList(), cursor, false) }
                    eventsRead = { since ->
                        if (deletion != null) {
                            readbackStarted.complete(Unit)
                            releaseReadback.await()
                        }
                        when {
                            readbackUnavailable -> throw IOException("List readback unavailable")
                            since == null -> page()
                            since < 18 -> page(listOfNotNull(deletion))
                            else -> EmptyChatEvents
                        }
                    }
                    deleteWrite = { threadId, eventId ->
                        if (status != 400) {
                            deletion =
                                deletedEvent(
                                    18,
                                    if (status == 404) AltEventId else eventId,
                                    threadId,
                                )
                        }
                        when (status) {
                            204 -> readbackUnavailable = true
                            null -> throw IOException("Unavailable response")
                            else -> throw httpError(status)
                        }
                    }
                }
            val cache = testCache()
            val position = ConversationAnchor("event", 24f)
            val history = historyCheckpoint(CHAT_PERSONAL)
            cache.withLease {
                it.saveReadingAnchor(CHAT_PERSONAL, position)
                it.saveHistory(history, 1234)
            }
            withRefreshedModel(source, chatCache = cache, settle = true) { model ->
                model.history.open(model.singleThread)
                model.history.uiState.first { it.phase == HistoryPhase.Ready }
                assertEquals(position, model.restoreAnchor())
                model.performRowAction(CHAT_PERSONAL, Action.Delete)
                if (status != 400) {
                    readbackStarted.await()
                    try {
                        assertEquals(if (status == 204) null else position, model.restoreAnchor())
                        assertEquals(status == 204, model.history.uiState.value.transcript == null)
                    } finally {
                        releaseReadback.complete(Unit)
                    }
                }
                advanceUntilIdle()
                val state = model.state
                assertEquals(status == 400, model.history.uiState.value.transcript != null)
                if (status == 204) {
                    assertEquals(Phase.Failed, state.listPhase)
                    readbackUnavailable = false
                }
                val expectedPos = if (status == 400) position else null
                assertEquals(expectedPos, model.restoreAnchor())
                state.assertRowIdle(checkUndo = true, checkFailed = false)
                if (status == 400) {
                    assertEquals(CHAT_PERSONAL, state.threads.single().id)
                    assertEquals(Action.Delete, state.failedRowAction?.action)
                } else {
                    if (status == 204) assertTrue(state.threads.single().hidden == true)
                    else assertTrue(state.threads.isEmpty())
                    assertNull(state.failedRowAction)
                    refreshAll(model, settle = true)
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
    fun deleteReadbackAfterInboxExitRestoresTheRowWithoutPublishingOldFeedback() {
        val started = gate()
        val rejection = gate()
        var listReads = 0
        refreshedModelTest(
            settle = true,
            setup = {
                eventsRead = { since ->
                    listReads++
                    if (since == null) page() else EmptyChatEvents
                }
                deleteWrite = { _, _ ->
                    started.complete(Unit)
                    rejection.await()
                    // A 404 alone does not establish that the chat was already deleted.
                    throw httpError(404)
                }
            },
        ) { _, model ->
            val readsBeforeDelete = listReads
            runRowAction(model, Action.Delete)
            assertTrue(started.isCompleted)
            assertEquals(Action.Delete, model.state.pendingRowActions[CHAT_PERSONAL])
            model.listPaneVisibilityChanged(false)
            model.listPaneVisibilityChanged(true)

            release(rejection, settle = true)
            val settled = model.state
            assertEquals(CHAT_PERSONAL, settled.threads.single().id)
            assertTrue(listReads > readsBeforeDelete)
            settled.assertRowIdle()
        }
    }

    @Test
    fun rejectedDeleteRestoresTheRowWhileRefreshIsHeldAndLeavesOtherActionsUsable() = runTest {
        for (updateRequired in listOf(false, true)) {
            val refresh = gate()
            val rejection = gate()
            val failures = mutableListOf<Exception>()
            val events =
                mutableListOf(
                    chatEventWire(),
                    chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, thread = CHAT_IN_PROJECT),
                )
            var reads = 0
            val source =
                Service().apply {
                    eventsRead = { since ->
                        if (since != null && ++reads == 1) {
                            refresh.await()
                            throw lostResponse("Unavailable list")
                        }
                        page(events)
                    }
                    deleteWrite = { _, _ ->
                        rejection.await()
                        throw if (updateRequired) ApiFailure.UpdateRequired(RequiredUpdate("0.3.0"))
                        else httpError(400)
                    }
                    archiveWrite = { threadId, _, eventId ->
                        events.add(
                            chatEventWire(
                                id = eventId,
                                seq = 19,
                                thread = threadId,
                                kind = "archived",
                            ),
                        )
                    }
                }
            withRefreshedModel(source, onFailure = failures::add) { model ->
                refreshList(model)
                runRowAction(model, Action.Delete)
                assertTrue(model.state.thread(CHAT_PERSONAL).hidden == true)

                release(rejection)
                val rolledBack = model.state
                assertEquals(Phase.Loading, rolledBack.listPhase)
                assertTrue(rolledBack.pendingRowActions.isEmpty())
                assertEquals(Action.Delete, rolledBack.failedRowAction?.action)
                assertEquals(bothChats.toSet(), rolledBack.groupThreadIds().toSet())
                if (updateRequired) {
                    val failure = failures.single() as ApiFailure.UpdateRequired
                    assertEquals("0.3.0", failure.requirement.minimumSupportedVersion)
                    release(refresh)
                } else {
                    assertEquals(400, (failures.single() as ApiFailure.Http).status)
                    release(refresh)
                    assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
                    assertTrue(Action.Pin in model.state.actionsFor(CHAT_IN_PROJECT))
                    runRowAction(model, Action.Archive, CHAT_IN_PROJECT)
                    assertEquals(CHAT_IN_PROJECT, model.state.rowUndo?.threadId)
                    assertEquals(Phase.Ready, model.state.listPhase)
                }
            }
        }
    }

    @Test
    fun chatRenameKeepsItsReceiptWhileEarlierFeedResponsesArrive() {
        val write = gate()
        val earlierRead = gate()
        val read = gate()
        var tail = EmptyChatEvents
        val writes = mutableListOf<String>()
        refreshedModelTest(
            setup = {
                eventsRead = { since ->
                    when {
                        since == null -> page()
                        since < 18 -> {
                            earlierRead.await()
                            page(renamedEvent(18, "Earlier remote title"))
                        }
                        else -> read.await().let { tail }
                    }
                }
                renameWrite = { _, _, eventId ->
                    writes += eventId
                    write.await()
                }
            },
        ) { _, model ->
            assertNotNull(renameThread(model, "Receipt title"))
            assertEquals("Personal chat", model.singleThread.title)
            refreshList(model)
            assertEquals(Phase.Loading, model.state.listPhase)
            release(write)
            assertEquals("Receipt title", model.state.threadsByRecency.single().title)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            assertNotNull(renameThread(model, "Second title"))
            assertEquals(2, writes.size)
            assertEquals("Second title", model.state.threadsByRecency.single().title)
            release(earlierRead)
            assertEquals("Second title", model.state.threadsByRecency.single().title)
            assertEquals(Phase.Loading, model.state.listPhase)

            tail = page(renamedEvent(19, "Receipt title", writes.first()))
            release(read, settle = true)
            assertEquals("Second title", model.singleThread.title)

            tail =
                page(
                    renamedEvent(20, "Second title", writes.last()),
                    renamedEvent(21, "Remote title", HISTORY_LAST_EVENT),
                )
            refreshList(model, settle = true)
            assertEquals("Remote title", model.singleThread.title)
        }
    }

    @Test
    fun rejectedRenameKeepsTheTitleWhileReadingTheMissingTarget() {
        val rejection = gate()
        val readback = gate()
        refreshedModelTest(
            setup = {
                eventsRead = { since ->
                    if (since == null) page()
                    else {
                        readback.await()
                        page(deletedEvent(18, HISTORY_LAST_EVENT))
                    }
                }
                renameWrite = { _, _, _ ->
                    rejection.await()
                    throw httpError(404)
                }
            },
        ) { _, model ->
            renameThread(model, "Requested title")
            assertEquals("Personal chat", model.singleThread.title)

            release(rejection)
            val rolledBack = model.state
            assertEquals(Phase.Loading, rolledBack.listPhase)
            assertEquals("Personal chat", rolledBack.threads.single().title)
            assertTrue(rolledBack.pendingRowActions.isEmpty())
            assertEquals(Action.Rename, rolledBack.failedRowAction?.action)

            release(readback)
            assertTrue(model.state.threads.isEmpty())
        }
    }

    @Test
    fun aLostRenameResponseSettlesWhileTheNormalListReadCanRetry() {
        val events = mutableListOf(chatEventWire())
        var attempts = 0
        refreshedModelTest(
            setup = {
                eventsRead = { since ->
                    if (since != null && ++attempts == 1) throw httpError(503)
                    page(events)
                }
                renameWrite = { _, title, eventId ->
                    events.add(renamedEvent(18, title, eventId))
                    throw lostResponse("Response lost after commit")
                }
            },
        ) { _, model ->
            renameThread(model, "Local title")
            val failed = model.state
            assertEquals("Personal chat", failed.threads.single().title)
            assertEquals(Action.Rename, checkNotNull(failed.failedRowAction).action)
            assertEquals(0, attempts)
            refreshList(model)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)

            events.add(renamedEvent(19, "Newer title", HISTORY_LAST_EVENT))
            advance(3_000)
            val settled = model.state
            assertEquals(Phase.Ready, settled.listPhase)
            assertEquals("Newer title", settled.threads.single().title)
            assertNull(settled.failedRowAction)
            assertNull(settled.confirmedRenameIds[CHAT_PERSONAL])
            assertEquals(2, attempts)
        }
    }

    @Test
    fun retiredWorkspaceRowResponseCannotPublishOrScheduleReadback() = runTest {
        for (action in listOf(Action.Archive, Action.Delete)) {
            val response = gate()
            var authorized = true
            var reads = 0
            val source =
                if (action == Action.Archive)
                    ArchiveService().apply {
                        beforeEvents = { reads++ }
                        beforeArchive = {
                            withContext(NonCancellable) {
                                response.await()
                                throw httpError(404)
                            }
                        }
                    }
                else
                    Service().apply {
                        eventsRead = { since ->
                            reads++
                            if (since == null) page() else EmptyChatEvents
                        }
                        deleteWrite = { _, _ -> response.await() }
                    }
            withRefreshedModel(source, authorized = { authorized }, settle = true) { model ->
                try {
                    runRowAction(model, action)
                    val pending = model.state
                    val readsBeforeRetirement = reads
                    if (action == Action.Archive) assertTrue(pending.thread(CHAT_PERSONAL).archived)
                    assertEquals(action, pending.pendingRowActions[CHAT_PERSONAL])
                    authorized = false
                    release(response, settle = true)
                    assertSame(pending, model.state)
                    assertEquals(readsBeforeRetirement, reads)
                } finally {
                    response.complete(Unit)
                }
            }
        }
    }

    @Test
    fun uncertainArchiveAndUnarchiveEachRollBackUntilCanonicalEventsArrive() {
        val events = mutableListOf(chatEventWire())
        val requests = mutableListOf<String>()
        refreshedModelTest(
            setup = {
                eventsRead = { page(events) }
                archiveWrite = { _, _, eventId ->
                    requests.add(eventId)
                    throw lostResponse()
                }
            },
        ) { _, model ->
            runRowAction(model, Action.Archive)
            assertFalse(model.singleThread.archived)
            assertEquals(Action.Archive, model.state.failedRowAction?.action)
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertFalse(model.performRowAction(CHAT_PERSONAL, Action.Unarchive))

            events.add(chatEventWire(id = requests.first(), seq = 18, kind = "archived"))
            refreshList(model)
            assertTrue(model.singleConfirmed.archived)
            assertTrue(model.singleThread.archived)
            runRowAction(model, Action.Unarchive)
            assertEquals(Action.Unarchive, model.state.failedRowAction?.action)
            assertTrue(model.singleThread.archived)

            events.add(chatEventWire(id = HISTORY_LAST_EVENT, seq = 19, kind = "unarchived"))
            refreshList(model)
            assertFalse(model.singleConfirmed.archived)
            assertFalse(model.singleThread.archived)
            assertNull(model.state.rowUndo)
            assertEquals(2, requests.size)
        }
    }

    @Test
    fun anEarlierReadbackCannotSettleTheNextIntent() {
        val commitRead = deferred<ReadState>()
        val stale = deferred<Indicators>()
        val commitUnread = deferred<ReadState>()
        refreshedModelTest(
            settle = true,
            setup = {
                statusRead = { unreadIndicators() }
                readWrite = { _, _ -> commitRead.await() }
                unreadWrite = { commitUnread.await() }
            },
        ) { source, model ->
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())
            assertTrue(model.state.groupThreadIds(Filter.Unread).isEmpty())

            source.statusRead = { stale.await() }
            complete(commitRead, ReadState(CHAT_DATE))
            assertFalse(model.isUnread())

            runRowAction(model, Action.MarkUnread)
            assertTrue(model.isUnread())
            complete(stale, EmptyIndicators)
            assertTrue(model.isUnread())
            source.statusRead = { EmptyIndicators }
            reject(commitUnread, httpError(404), settle = true)
            assertFalse(model.isUnread())
            assertEquals(Action.MarkUnread, model.state.failedRowAction?.action)
        }
    }

    @Test
    fun mixedOptimisticRowsSurviveAnOlderReadAndSettleWithTheirOwnEvidence() {
        val events = mutableListOf(chatEventWire(), laterChatEvent(HISTORY_LAST_EVENT))
        var reads = 0
        val olderRead = gate()
        val trailingRead = gate()
        val preview = ProvisionalChat("cccccccc-cccc-4ccc-8ccc-cccccccccccc", CHAT_PROJECT)
        val outgoing = pendingOutgoing()
        refreshedModelTest(
            settle = true,
            setup = {
                listRead = {
                    reads++
                    page(events)
                }
                renameWrite = { _, title, eventId ->
                    events.add(renamedEvent(19, title, eventId))
                }
            },
        ) { source, model ->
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

            refreshList(model)
            model.renameThread(CHAT_PERSONAL, "Local edit")
            model.showOutgoingActivity(outgoing)
            model.retainAcceptedNewChats(listOf(preview))
            refreshList(model)
            assertEquals(initialReads + 1, reads)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])

            events.add(projectMemberEvent(20, preview.threadId, CHAT_PROJECT, AltEventId))
            release(olderRead)
            assertEquals(initialReads + 2, reads)
            val held = model.state
            assertEquals("Local edit", held.thread(CHAT_PERSONAL).title)
            assertEquals(listOf(preview), held.acceptedNewChats)
            assertEquals(CHAT_PERSONAL, held.threadsByRecency.first().id)

            release(trailingRead, settle = true)
            val confirmed = model.state
            confirmed.assertRowIdle()
            assertTrue(confirmed.acceptedNewChats.isEmpty())
            assertEquals(CHAT_PROJECT, confirmed.thread(preview.threadId).projectId)
            assertEquals(CHAT_PERSONAL, confirmed.threadsByRecency.first().id)

            events.add(renamedEvent(21, "Remote edit", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
            refreshList(model, settle = true)
            assertEquals("Remote edit", model.state.thread(CHAT_PERSONAL).title)
            model.refreshAfterSendFailure(outgoing, rejected = true)
            assertEquals(CHAT_IN_PROJECT, model.state.threadsByRecency.first().id)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListProjectMembershipModelTest : ChatListModelTestFixture() {
    private val otherProject = "bcf53013-dfc9-4136-9de3-d3d070d8c488"

    private fun orgTest(
        additionalProjectId: String? = null,
        settle: Boolean = false,
        setup: ProjectOrganizationService.() -> Unit = {},
        exercise: suspend TestScope.(ProjectOrganizationService, ChatListModel) -> Unit,
    ) =
        refreshedModelTest(
            ProjectOrganizationService(additionalProjectId).apply(setup),
            settle = settle,
            exercise = exercise,
        )

    private fun assertProjectDeletedAndSettled(state: ChatListUiState) {
        assertTrue(state.projects.isEmpty())
        assertNull(state.thread(CHAT_IN_PROJECT).projectId)
        assertNull(state.confirmedThread(CHAT_IN_PROJECT).projectId)
        assertTrue(state.projectList.deleteFeedback.isEmpty())
        assertFalse(state.projectList.isDeleting(CHAT_PROJECT))
    }

    @Test
    fun projectMoveShowsTheDestinationImmediatelyAndSettlesALostResponseFromTheExactEvent() {
        val response = gate()
        orgTest(
            setup = {
                moveResponse = { thread, project, event ->
                    response.await()
                    publishMembership(thread, project, event)
                    throw lostResponse("Response lost after commit")
                }
            },
        ) { source, model ->
            val before = model.state.thread(CHAT_PERSONAL)
            assertFalse(model.moveThreadToProject(CHAT_PERSONAL, CHAT_IN_PROJECT))
            moveThread(model, CHAT_PERSONAL, CHAT_PROJECT)
            val pending = model.state
            assertEquals(bothChats, chatListGroups(pending).first().threads.map { it.id })
            assertEquals(before.copy(projectId = CHAT_PROJECT), pending.thread(CHAT_PERSONAL))
            assertFalse(model.moveThreadToProject(CHAT_PERSONAL, null))
            assertEquals(7, UUID.fromString(source.moveIds.single()).version())
            release(response)
            val confirmed = model.state
            assertEquals(CHAT_PROJECT, confirmed.thread(CHAT_PERSONAL).projectId)
            assertEquals(before.pinOrder, confirmed.thread(CHAT_PERSONAL).pinOrder)
            assertEquals(CHAT_PROJECT, confirmed.confirmedThread(CHAT_PERSONAL).projectId)
            confirmed.assertRowIdle()
        }
    }

    @Test
    fun projectMovesRestoreSourceOnRejectionAndConfirmAcrossPanes() =
        orgTest(setup = { moveResponse = { _, _, _ -> throw httpError(409) } }) { source, model ->
            moveThread(model, CHAT_PERSONAL, CHAT_PROJECT)
            val failed = model.state
            assertEquals(Action.MoveProject, failed.failedRowAction?.action)
            val chat = failed.thread(CHAT_PERSONAL)
            assertNull(chat.projectId)
            assertEquals("a0", chat.pinOrder)
            model.dismissRowActionFailure(checkNotNull(failed.failedRowAction))

            source.moveResponse = source::publishMembership
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
            assertTrue(model.moveThreadToProject(CHAT_IN_PROJECT, null, fromConversation = true))
            runCurrent()
            val state = model.state
            assertEquals(CHAT_PROJECT, state.confirmedThread(CHAT_PERSONAL).projectId)
            assertNull(state.confirmedThread(CHAT_IN_PROJECT).projectId)
            state.assertRowIdle()
        }

    @Test
    fun unknownProjectDeletionSettlesWithoutReadbackAndLateSyncRegroupsChats() {
        val response = gate()
        orgTest(
            setup = {
                deleteResponse = {
                    response.await()
                    throw lostResponse("Response unavailable")
                }
            },
        ) { source, model ->
            val original = model.state.threads.associateBy { it.id }
            source.projectReadUnavailable = true
            source.chatReadUnavailable = true
            deleteProject(model)
            val deleting = model.state
            assertEquals(setOf(CHAT_PROJECT), deleting.projectList.pendingDeletes.keys)
            assertTrue(deleting.projects.isEmpty())
            assertNull(deleting.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT), deleting.singleGroupIds())
            assertEquals(
                original[CHAT_IN_PROJECT]?.pinOrder,
                deleting.thread(CHAT_IN_PROJECT).pinOrder,
            )
            assertEquals(CHAT_PROJECT, deleting.confirmedThread(CHAT_IN_PROJECT).projectId)

            model.deleteProject(CHAT_PROJECT)
            release(response)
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
            model.assertPhases(list = Phase.Ready, projects = Phase.Ready)
            assertTrue(failed.projectList.pendingDeletes.isEmpty())
            assertTrue(failed.canDeleteProject(CHAT_PROJECT))

            source.publishDeletion(eventId)
            source.projectReadUnavailable = false
            source.chatReadUnavailable = false
            refreshAll(model)
            val confirmed = model.state
            assertTrue(confirmed.projects.isEmpty())
            assertEquals(3, source.deleteIds.size)
            assertSame(feedback, confirmed.projectList.deleteFeedback.single())
            assertEquals(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT), confirmed.singleGroupIds())
            assertEquals(
                original[CHAT_IN_PROJECT]?.pinOrder,
                confirmed.thread(CHAT_IN_PROJECT).pinOrder,
            )
            assertEquals(IndicatorValue.ACTIVE, confirmed.indicatorOf(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun failedProjectDeletionKeepsFeedbackOnTheSameListAfterBackgrounding() {
        val response = gate()
        orgTest(
            setup = {
                deleteResponse = {
                    response.await()
                    throw httpError(503)
                }
            },
        ) { source, model ->
            deleteProject(model)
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
    fun acknowledgedDeletionRecoversThroughNormalSynchronization() =
        orgTest(setup = { deleteResponse = ::publishDeletion }) { source, model ->
            source.projectReadUnavailable = true
            source.chatReadUnavailable = true
            deleteProject(model)
            val waiting = model.state
            assertTrue(waiting.projectList.pendingDeletes.isEmpty())
            assertTrue(waiting.projectList.isDeleting(CHAT_PROJECT))
            assertTrue(waiting.projectList.deleteFeedback.isEmpty())
            assertTrue(waiting.projects.isEmpty())
            assertNull(waiting.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(CHAT_PROJECT, waiting.confirmedThread(CHAT_IN_PROJECT).projectId)
            assertEquals(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT), waiting.singleGroupIds())
            deleteProject(model)
            assertEquals(1, source.deleteIds.size)

            source.projectReadUnavailable = false
            source.chatReadUnavailable = false
            advance(3_000)
            assertProjectDeletedAndSettled(model.state)
        }

    @Test
    fun aFailedRenameLetsAnAcknowledgedDeletionFinishSyncing() =
        orgTest(
            additionalProjectId = otherProject,
            setup = { deleteResponse = ::publishDeletion },
        ) { source, model ->
            source.projectReadUnavailable = true
            deleteProject(model)
            assertTrue(model.state.projectList.isDeleting(CHAT_PROJECT))
            assertEquals(listOf(otherProject), model.state.projectIds)

            val rename = checkNotNull(renameProject(model, "Planning", otherProject))
            assertNull(model.state.renamingProjectId)
            val rejection = ProjectRenameRejection(otherProject, rename.eventId)
            assertEquals(rejection, model.state.projectRenameRejection)
            deleteProject(model)
            assertEquals(1, source.deleteIds.size)

            source.projectReadUnavailable = false
            advance(3_000)
            val synced = model.state
            assertEquals(listOf(otherProject), synced.projectIds)
            assertFalse(synced.projectList.isDeleting(CHAT_PROJECT))
            assertEquals(1, source.deleteIds.size)
            assertEquals(rejection, synced.projectRenameRejection)

            source.deleteResponse = { event -> source.publishDeletion(event, otherProject) }
            deleteProject(model, otherProject, settle = true)
            assertTrue(model.state.projects.isEmpty())
            assertNull(model.state.projectRenameRejection)
        }

    @Test
    fun confirmedProjectDeletionKeepsMembershipAfterAnUnconfirmedMoveRollsBack() =
        orgTest(
            setup = {
                moveResponse = { _, _, _ -> throw lostResponse("Move response unavailable") }
                deleteResponse = ::publishDeletion
            },
        ) { _, model ->
            val original = model.state.thread(CHAT_PERSONAL)
            moveThread(model, CHAT_PERSONAL, CHAT_PROJECT)
            val moving = model.state
            assertEquals(original, moving.thread(CHAT_PERSONAL))
            assertEquals(Action.MoveProject, moving.failedRowAction?.action)
            model.dismissRowActionFailure(checkNotNull(moving.failedRowAction))

            deleteProject(model)
            val deleted = model.state
            assertTrue(deleted.projects.isEmpty())
            assertEquals(original, deleted.thread(CHAT_PERSONAL))
            assertEquals(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT), deleted.singleGroupIds())
            assertNull(deleted.failedRowAction)
        }

    @Test
    fun deletionRegroupsChatsAfterAnUnconfirmedMoveWhenTheChatFeedRecovers() {
        val destination = otherProject
        orgTest(
            additionalProjectId = destination,
            setup = {
                moveResponse = { _, _, _ -> throw lostResponse("Move response unavailable") }
                deleteResponse = ::publishDeletion
            },
        ) { source, model ->
            moveThread(model, CHAT_IN_PROJECT, destination)
            val uncertainMove = model.state
            assertEquals(CHAT_PROJECT, uncertainMove.thread(CHAT_IN_PROJECT).projectId)
            val failure = checkNotNull(uncertainMove.failedRowAction)
            assertEquals(Action.MoveProject, failure.action)

            source.chatReadUnavailable = true
            deleteProject(model)
            val waiting = model.state
            assertEquals(listOf(destination), waiting.projectIds)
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
            refreshList(model)
            assertEquals(destination, model.state.thread(CHAT_IN_PROJECT).projectId)
            assertNull(model.state.failedRowAction)
            assertEquals(listOf(originalMove), source.moveIds)
        }
    }

    @Test
    fun anUnconfirmedMoveYieldsToMembershipObservedWhileItWasInFlight() {
        val response = gate()
        orgTest(
            additionalProjectId = otherProject,
            setup = {
                moveResponse = { _, _, _ ->
                    response.await()
                    throw lostResponse("Move response unavailable")
                }
            },
        ) { source, model ->
            moveThread(model, CHAT_IN_PROJECT, null)
            source.publishMembership(CHAT_IN_PROJECT, otherProject, seqId(21))
            refreshList(model)
            assertNull(model.state.thread(CHAT_IN_PROJECT).projectId)

            release(response)
            val unconfirmed = model.state
            assertEquals(otherProject, unconfirmed.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(Action.MoveProject, unconfirmed.failedRowAction?.action)

            source.publishMembership(CHAT_IN_PROJECT, CHAT_PROJECT, seqId(22))
            refreshList(model)
            assertEquals(CHAT_PROJECT, model.state.thread(CHAT_IN_PROJECT).projectId)
        }
    }

    @Test
    fun moveToProjectDeletedDuringTheRequestKeepsConfirmedMembershipAndDetachment() = runTest {
        for (case in listOf("lost", "unavailableChat", "detachedBeforeResponse")) {
            val responseLost = case == "lost"
            val source = ProjectOrganizationService()
            val response = gate()
            source.moveResponse = { thread, project, event ->
                if (!responseLost) source.publishMembership(thread, project, event)
                response.await()
                if (responseLost) throw lostResponse("Move response unavailable")
            }
            withRefreshedModel(source) { model ->
                val original = model.state.thread(CHAT_PERSONAL)
                moveThread(model, CHAT_PERSONAL, CHAT_PROJECT)
                source.publishDeletion(seqId(22))
                if (!responseLost) source.publishMembership(CHAT_PERSONAL, null, seqId(23))
                if (case == "unavailableChat") source.chatReadUnavailable = true
                if (case == "detachedBeforeResponse") refreshAll(model) else refreshMetadata(model)
                val beforeRelease = model.state
                assertTrue(beforeRelease.projects.isEmpty())
                if (case == "detachedBeforeResponse") {
                    assertNull(beforeRelease.thread(CHAT_PERSONAL).projectId)
                }
                assertEquals(Action.MoveProject, beforeRelease.pendingRowActions[CHAT_PERSONAL])

                release(response)
                val settled = model.state
                assertTrue(settled.projects.isEmpty())
                assertEquals(original, settled.thread(CHAT_PERSONAL))
                assertNull(settled.pendingRowActions[CHAT_PERSONAL])
                assertEquals(
                    if (responseLost) Action.MoveProject else null,
                    settled.rowActionFailures.singleOrNull()?.action,
                )
            }
        }
    }

    @Test
    fun projectCommandsWaitForTheirOwnConnectionFailure() =
        orgTest(
            settle = true,
            setup = {
                moveResponse = { _, _, _ -> throw connectFailure() }
                deleteResponse = { throw connectFailure() }
            },
        ) { source, model ->
            assertTrue(model.state.canRenameProject(CHAT_PROJECT))
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
            advanceUntilIdle()
            assertEquals(3, source.moveIds.size)
            assertEquals(1, source.moveIds.distinct().size)
            assertNull(model.state.thread(CHAT_PERSONAL).projectId)
            assertTrue(model.state.failedRowAction?.connectionFailed == true)

            deleteProject(model, settle = true)
            val failed = model.state
            assertEquals(3, source.deleteIds.size)
            assertEquals(1, source.deleteIds.distinct().size)
            assertEquals(CHAT_PROJECT, failed.projectList.deleteFeedback.single().projectId)
            assertEquals(CHAT_PROJECT, failed.projects.single().id)
            assertEquals(CHAT_PROJECT, failed.thread(CHAT_IN_PROJECT).projectId)
            assertTrue(failed.canDeleteProject(CHAT_PROJECT))

            source.deleteResponse = { source.publishDeletion(it) }
            deleteProject(model, settle = true)
            assertEquals(4, source.deleteIds.size)
            assertEquals(2, source.deleteIds.distinct().size)
            assertTrue(model.state.projects.isEmpty())
            assertNull(model.state.thread(CHAT_IN_PROJECT).projectId)
            assertTrue(model.state.projectList.deleteFeedback.isEmpty())
        }

    @Test
    fun optimisticProjectDeletionUpdatesFiltersAndPreservesNewerConfirmedStateOnRollback() {
        val response = gate()
        orgTest(
            setup = {
                publishProjectArchived(true, seqId(25))
                deleteResponse = {
                    response.await()
                    throw httpError(409)
                }
            },
        ) { source, model ->
            assertEquals(listOf(CHAT_PERSONAL), model.state.groupThreadIds(Filter.Inbox))
            assertEquals(listOf(CHAT_PROJECT), model.state.archivedProjectIds())

            deleteProject(model)
            val deleting = model.state
            assertTrue(deleting.projects.isEmpty())
            assertEquals(bothChats, deleting.singleGroupIds(Filter.Inbox))
            assertTrue(
                chatListGroups(deleting, Filter.Archived).none {
                    it.project != null || it.threads.isNotEmpty()
                },
            )

            // Newer confirmed updates arriving while deletion is in flight survive rollback.
            source.publishProjectRename("Renamed", seqId(26))
            refreshMetadata(model)
            assertTrue(model.state.projects.isEmpty())

            release(response)
            val rolledBack = model.state
            assertEquals(1, source.deleteIds.size)
            assertEquals(listOf("Renamed"), rolledBack.projects.map { it.name })
            assertEquals(CHAT_PROJECT, rolledBack.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(listOf(CHAT_PROJECT), rolledBack.archivedProjectIds())
            assertEquals(CHAT_PROJECT, rolledBack.projectList.deleteFeedback.single().projectId)
        }
    }

    @Test
    fun projectDeletionRetriesShortCircuitsOnReceiptAndSettlesConcurrent404() {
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
        refreshedModelTest(service) { _, model ->
            deleteProject(model)
            assertEquals(1, source.deleteIds.size)

            model.deleteProject(CHAT_PROJECT)
            deleteProject(model, otherProject)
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
            refreshMetadata(model)
            advance(3_000)
            assertEquals(2, source.deleteIds.size)
            assertProjectDeletedAndSettled(model.state)
        }
        orgTest(
            setup = {
                deleteResponse = {
                    publishDeletion(seqId(27))
                    throw httpError(404)
                }
            },
        ) { concurrent, model ->
            deleteProject(model, settle = true)
            assertEquals(1, concurrent.deleteIds.size)
            assertProjectDeletedAndSettled(model.state)
        }
    }

    @Test
    fun projectDeletionDuringUnconfirmedMoveAvoidsOrphanGroupAndRestoresOnRollback() {
        val response = gate()
        orgTest(
            setup = {
                moveResponse = { _, _, _ -> }
                deleteResponse = {
                    response.await()
                    throw httpError(409)
                }
            },
        ) { source, model ->
            source.chatReadUnavailable = true
            moveThread(model, CHAT_PERSONAL, CHAT_PROJECT)
            assertEquals(CHAT_PROJECT, model.state.thread(CHAT_PERSONAL).projectId)

            deleteProject(model)
            val deleting = model.state
            assertTrue(deleting.projects.isEmpty())
            assertNull(deleting.thread(CHAT_PERSONAL).projectId)
            assertNull(deleting.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(1, chatListGroups(deleting).size)

            release(response)
            val rolledBack = model.state
            assertEquals(listOf(CHAT_PROJECT), rolledBack.projectIds)
            assertEquals(CHAT_PROJECT, rolledBack.thread(CHAT_PERSONAL).projectId)
            assertEquals(CHAT_PROJECT, rolledBack.projectList.deleteFeedback.single().projectId)
        }
    }

    @Test
    fun projectArchiveRetriesWithRetryAfterShortCircuitsOnReceiptAndRespectsFreshness() {
        var attempts = 0
        orgTest(
            setup = {
                archiveResponse = { _, _ ->
                    when (++attempts) {
                        1 -> throw httpError(429, retryAfterSeconds = 5)
                        2 -> throw httpError(503)
                        else -> error("Should short-circuit after feed receipt")
                    }
                }
            },
        ) { source, model ->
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
            refreshMetadata(model)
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
            assertEquals(true, model.singleProject.archived)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListProjectMetadataModelTest : ChatListModelTestFixture() {
    private fun researchProjectService() =
        Service().apply {
            projectSnapshotRead = { singleProjectSnapshot("Research") }
            projectEventsRead = { EmptyProjectEvents }
        }

    private fun cachedRenameTest(
        setup: HeldProjectRenameService.() -> Unit = {},
        exercise:
            suspend TestScope.(
                HeldProjectRenameService,
                CompletableDeferred<Unit>,
                ChatListModel,
                ChatCacheStore,
            ) -> Unit,
    ) = runTest {
        val initialRead = gate()
        val service = HeldProjectRenameService(initialRead).apply(setup)
        withCachedProjectRename(service) { model, diskCache ->
            exercise(service, initialRead, model, diskCache)
        }
    }

    @Test
    fun temporaryCreateAndMoveFailuresUseTheSameOperationAndLookItUpBeforeRetrying() {
        val calls = mutableListOf<Pair<String, String>>()
        catchUpModelTest(
            setup = {
                createProjectWrite = { projectId, name, fromThreadId ->
                    calls += "POST" to projectId
                    assertEquals("Research", name)
                    assertEquals(CHAT_PERSONAL, fromThreadId)
                    if (calls.count { it.first == "POST" } == 1) throw httpError(503)
                    confirmedProject(name, projectId, "a0")
                }
                projectDetailRead = { projectId ->
                    calls += "GET" to projectId
                    throw httpError(404)
                }
            },
        ) { _, model ->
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
            assertEquals(creation.id, model.singleProject.id)
        }
    }

    @Test
    fun editingAnUnconfirmedCreationStartsAnotherOperation() {
        val writes = mutableListOf<Pair<String, String>>()
        val lookups = mutableListOf<String>()
        catchUpModelTest(
            setup = {
                createProjectWrite = { projectId, name, _ ->
                    writes += projectId to name
                    if (writes.size == 1) throw ApiFailure.IncompatibleResponse()
                    confirmedProject(name, projectId, "a0")
                }
                projectDetailRead = { projectId ->
                    lookups += projectId
                    throw httpError(404)
                }
            },
        ) { _, model ->
            model.createProject("First name")
            advanceUntilIdle()
            val first = checkNotNull(model.state.projectList.creation)
            assertEquals(ProjectCreatePhase.Unconfirmed, first.phase)
            model.createProject("New name")
            advanceUntilIdle()
            val created = model.singleProject
            assertNotEquals(first.id, created.id)
            assertEquals(listOf(first.id to "First name", created.id to "New name"), writes)
            assertEquals(listOf(first.id), lookups)
        }
    }

    @Test
    fun matchingProjectEventConfirmsHeldRequestAndPreventsReplayAfterLookup() = runTest {
        for (lookupPending in listOf(false, true)) {
            val pendingReceipt = deferred<ConfirmedProject>()
            val realtime = TestRealtimeService()
            val calls = mutableListOf<String>()
            var receipt: ProjectEventsEventsItem? = null
            val service =
                Service().apply {
                    createProjectWrite = { _, _, _ ->
                        calls += "POST"
                        if (lookupPending) throw httpError(503)
                        pendingReceipt.await()
                    }
                    projectDetailRead = {
                        calls += "GET"
                        pendingReceipt.await()
                    }
                    projectEventsRead = { since ->
                        ProjectEvents(listOfNotNull(receipt).filter { it.seqId > since }, false)
                    }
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
                        kind = ProjectEventKind.CREATED,
                        name = "Research",
                        id = attempt.id,
                        projectId = attempt.id,
                        sortOrder = "a0",
                    )
                realtime.invalidate(ChatChanges(list = true))
                advanceUntilIdle()
                assertEquals(ProjectCreatePhase.Confirmed, model.state.projectList.creation?.phase)
                assertEquals("Research", model.singleProject.name)

                model.dismissProjectCreation()
                if (lookupPending) reject(pendingReceipt, httpError(404), settle = true)
                else
                    complete(
                        pendingReceipt,
                        confirmedProject("Research", attempt.id, "a0"),
                        settle = true,
                    )
                assertNull(model.state.projectList.creation)
                assertEquals(attempt.id, model.singleProject.id)
                assertEquals(expectedCalls, calls)
            }
        }
    }

    @Test
    fun projectCreationTreatsRateLimitAsUnexecutedInsteadOfUnconfirmed() {
        var attempts = 0
        var lookups = 0
        catchUpModelTest(
            setup = {
                createProjectWrite = { _, _, _ ->
                    attempts++
                    throw httpError(429, retryAfterSeconds = 0L)
                }
                projectDetailRead = {
                    lookups++
                    throw httpError(404)
                }
            },
        ) { _, model ->
            model.createProject("Launch")
            advanceUntilIdle()
            assertEquals(3, attempts)
            assertEquals(0, lookups)
            assertEquals(ProjectCreatePhase.Rejected, model.state.projectList.creation?.phase)
        }
    }

    @Test
    fun projectRenamePublishesTheReturnedNameBeforeAnEarlierReadFinishes() {
        val earlierRead = gate()
        val readback = gate()
        val service = HeldProjectRenameService().apply { responseName = "Current name" }
        refreshedModelTest(service, settle = true) { _, model ->
            val submission = checkNotNull(renameProject(model, "Submitted name"))
            val exactEvent = projectEvent(name = submission.name, id = submission.eventId)
            service.receipt = exactEvent
            service.nextProjectRead = earlierRead
            refreshMetadata(model)
            release(service.response)
            assertEquals("Current name", model.singleProject.name)
            assertEquals(
                submission.eventId,
                model.state.projectList.confirmedRenameIds[CHAT_PROJECT],
            )

            service.receipt = exactEvent.copy(id = CHAT_EVENT, seqId = 2, name = "Latest name")
            service.nextProjectRead = readback
            release(earlierRead)
            assertEquals("Current name", model.singleProject.name)

            release(readback, settle = true)
            assertEquals("Latest name", model.singleProject.name)
        }
    }

    @Test
    fun projectRenameKeepsItsReceiptWhileAnEarlierFeedResponseArrives() {
        val readback = gate()
        // An earlier rename and the write receipt can share the same wire timestamp.
        val earlierEvent = projectEvent(name = "Earlier remote name")
        cachedRenameTest(setup = { receipt = earlierEvent }) { service, earlierRead, model, _ ->
            assertNotNull(renameProject(model, "After"))
            assertEquals("Before", model.singleProject.name)
            release(service.response)
            assertEquals(Phase.Loading, model.state.projectsPhase)
            assertEquals("After", model.singleProject.name)
            service.nextProjectRead = readback
            service.receipt =
                earlierEvent.copy(id = service.sent.single(), seqId = 2, name = "After")
            release(earlierRead)
            assertEquals(Phase.Loading, model.state.projectsPhase)
            assertEquals("After", model.singleProject.name)
            release(readback, settle = true)
            assertEquals("After", model.singleProject.name)
        }
    }

    @Test
    fun rejectedCachedProjectRenameKeepsConfirmedNameWhileInitialReadIsHeld() =
        cachedRenameTest { service, initialRead, model, _ ->
            val projectReads = service.projectReads
            renameProject(model, "Rejected")
            assertEquals("Before", model.singleProject.name)

            reject(service.response, httpError(404), settle = true)
            val state = model.state
            assertEquals("Before", state.projects.single().name)
            assertNull(state.renamingProjectId)
            state.assertProjectRenameRejected(service.sent.single())
            assertEquals(projectReads, service.projectReads)
            assertEquals(1, service.sent.size)

            release(initialRead, settle = true)
            service.receipt = projectEvent(kind = ProjectEventKind.DELETED)
            refreshMetadata(model, settle = true)
            assertTrue(model.state.projects.isEmpty())
        }

    @Test
    fun unchangedProjectRefreshKeepsPendingRenameAndHidesAnUnavailableCollection() =
        cachedRenameTest { service, initialRead, model, _ ->
            renameProject(model, "Pending")
            assertEquals("Before", model.singleProject.name)

            release(initialRead, settle = true)
            val refreshed = model.state
            assertEquals(Phase.Ready, refreshed.projectsPhase)
            assertEquals(ChatListSource.Network, refreshed.projectsSource)
            assertEquals("Before", refreshed.projects.single().name)
            assertEquals(CHAT_PROJECT, refreshed.renamingProjectId)

            service.collectionUnavailable = true
            refreshMetadata(model, settle = true)
            val unavailable = model.state
            assertEquals(Phase.Failed, unavailable.projectsPhase)
            assertNull(unavailable.projectsSource)
            assertTrue(unavailable.projects.isEmpty())
            assertFalse(unavailable.canRenameProject(CHAT_PROJECT))

            reject(service.response, lostResponse("Lost response"), settle = true)
            assertTrue(model.state.projects.isEmpty())
            assertNull(model.state.renamingProjectId)

            service.collectionUnavailable = false
            refreshMetadata(model, settle = true)
            val recovered = model.state
            assertEquals(Phase.Ready, recovered.projectsPhase)
            assertEquals("Before", recovered.projects.single().name)
            assertTrue(recovered.canRenameProject(CHAT_PROJECT))
            assertEquals(0, service.projectSnapshots)
        }

    @Test
    fun cachedProjectRenameEndsBeforeTheInitialReadAndAppliesTheLateEventSilently() =
        cachedRenameTest { service, initialRead, model, diskCache ->
            renameProject(model, "After")
            val eventId = service.sent.single()
            assertEquals("Before", model.singleProject.name)
            diskCache.withLease { assertEquals("Before", it.savedProjectName()) }
            service.receipt = projectEvent(name = "After", id = eventId)
            reject(service.response, lostResponse("Lost response"))
            val failed = model.state
            assertEquals("Before", failed.projects.single().name)
            assertNull(failed.renamingProjectId)
            failed.assertProjectRenameRejected(eventId)
            release(initialRead, settle = true)
            // The held read captured its response before the mutation.
            assertEquals("Before", model.singleProject.name)
            refreshMetadata(model, settle = true)

            val state = model.state
            assertEquals(ChatListSource.Network, state.projectsSource)
            assertEquals("After", state.projects.single().name)
            assertNull(state.renamingProjectId)
            assertNull(state.projectRenameRejection)
            assertNull(state.projectList.confirmedRenameIds[CHAT_PROJECT])
            diskCache.withLease {
                assertEquals(eventId, checkNotNull(it.loadProjects()).checkpoint.cursor.eventId)
                assertEquals("After", it.savedProjectName())
            }
        }

    @Test
    fun projectRenameIgnoresARejectionFromARetiredWorkspace() {
        var authorized = true
        refreshedModelTest(
            HeldProjectRenameService(),
            authorized = { authorized },
            settle = true,
        ) { service, model ->
            renameProject(model, "After")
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
                refreshAll(replacement, settle = true)
                val replacementProjects = replacement.state.projectList
                assertEquals("Other workspace", replacementProjects.rows.single().name)

                reject(service.response, httpError(404), settle = true)
                assertNull(model.state.projectRenameRejection)
                assertEquals(replacementProjects, replacement.state.projectList)
            } finally {
                replacementStore.clear()
                runCurrent()
            }
        }
    }

    @Test
    fun observedProjectRenameReceiptTakesPrecedenceOverLateRejection() =
        refreshedModelTest(HeldProjectRenameService(), settle = true) { service, model ->
            val firstResponse = service.response
            renameProject(model, "After")
            val originalId = service.sent.single()
            service.receipt = projectEvent(name = "From another client")
            refreshMetadata(model, settle = true)
            assertEquals("From another client", model.singleProject.name)
            assertEquals(CHAT_PROJECT, model.state.renamingProjectId)

            service.receipt = projectEvent(name = "After", id = originalId, seqId = 2)
            refreshMetadata(model, settle = true)
            assertNull(model.state.renamingProjectId)

            service.response = gate()
            assertNotNull(renameProject(model, "Second name"))
            reject(firstResponse, httpError(409, "CONFLICT"))
            assertEquals(CHAT_PROJECT, model.state.renamingProjectId)
            assertNull(model.state.projectRenameRejection)
            assertEquals("After", model.singleProject.name)

            release(service.response, settle = true)
            val state = model.state
            assertEquals("Second name", state.projects.single().name)
            assertNull(state.projectRenameRejection)
            assertNull(state.renamingProjectId)
        }

    @Test
    fun laterProjectRenameReceiptClearsOnlyItsRejection() =
        refreshedModelTest(HeldProjectRenameService(), settle = true) { service, model ->
            renameProject(model, "After")
            val originalId = service.sent.single()
            val unrelated = projectEvent(name = "After")
            val eventRead = gate()
            service.receipt = unrelated
            service.nextProjectRead = eventRead
            refreshMetadata(model)

            reject(service.response, httpError(409, "CONFLICT"))
            val rejection = ProjectRenameRejection(CHAT_PROJECT, originalId)
            val rejected = model.state
            assertEquals(Phase.Loading, rejected.projectsPhase)
            assertEquals("Before", rejected.projects.single().name)
            assertEquals(rejection, rejected.projectRenameRejection)

            release(eventRead, settle = true)
            val afterUnrelatedReceipt = model.state
            assertEquals("After", afterUnrelatedReceipt.projects.single().name)
            assertEquals(rejection, afterUnrelatedReceipt.projectRenameRejection)
            assertNull(afterUnrelatedReceipt.projectList.confirmedRenameIds[CHAT_PROJECT])

            service.receipt = unrelated.copy(id = originalId, seqId = 2)
            refreshMetadata(model, settle = true)
            val afterMatchingReceipt = model.state
            assertEquals("After", afterMatchingReceipt.projects.single().name)
            assertNull(afterMatchingReceipt.projectRenameRejection)
            assertNull(afterMatchingReceipt.projectList.confirmedRenameIds[CHAT_PROJECT])
        }

    @Test
    fun projectRenameKeepsTheAttemptedNameAfterAConnectionFailure() =
        refreshedModelTest(HeldProjectRenameService(), settle = true) { service, model ->
            renameProject(model, "Field notes")
            assertEquals("Before", model.singleProject.name)
            reject(service.response, connectFailure(), settle = true)
            val failed = model.state
            assertEquals("Before", failed.projects.single().name)
            val eventId = service.sent.single()
            failed.assertProjectRenameRejected(eventId)

            service.receipt = projectEvent(name = "Field notes")
            service.response = CompletableDeferred(Unit)
            val next = checkNotNull(renameProject(model, "Field notes", settle = true))
            assertNotEquals(eventId, next.eventId)
            assertEquals(listOf(eventId, next.eventId), service.sent)
            assertEquals("Field notes", model.singleProject.name)
        }

    @Test
    fun legacyProjectCacheRendersThenRepairsArchiveMetadataAtTheSameCursor() = runTest {
        val root = temporary.newFolder()
        val oldCache = testCache(root)
        val project = confirmedProject(sortOrder = "a0")
        oldCache.saveProjectCheckpoint(project, 1234, CHAT_EVENT, 17)
        oldCache.close()
        execute(root, "ALTER TABLE project_scopes DROP COLUMN hasArchiveMetadata")
        execute(root, "PRAGMA user_version = 6")

        val snapshot = gate()
        var snapshotReads = 0
        val service =
            Service().apply {
                projectSnapshotRead = {
                    snapshotReads++
                    snapshot.await()
                    json.decodeFromString<ProjectSnapshot>(
                        """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","sortOrder":"a0","archived":true,"lastArchivedAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                    )
                }
            }
        val upgraded = testCache(root)
        withRefreshedModel(service, chatCache = upgraded, settle = true) { model ->
            val cached = model.state
            assertEquals(ChatListSource.Cache, cached.projectsSource)
            assertEquals(listOf(project), cached.projects)
            assertFalse(cached.projectList.canOrganize(CHAT_PROJECT))
            assertEquals(1, snapshotReads)

            release(snapshot, settle = true)
            val updated = model.state
            assertEquals(ChatListSource.Network, updated.projectsSource)
            assertEquals(
                project.copy(archived = true, lastArchivedAt = CHAT_DATE),
                updated.projects.single(),
            )
            assertTrue(updated.projectList.canOrganize(CHAT_PROJECT))

            refreshMetadata(model, settle = true)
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
        val root = temporary.newFolder()
        val cache = testCache(root)
        val disk = testCache(root)
        var page = EmptyProjectEvents
        val service =
            Service().apply {
                projectSnapshotRead = { singleProjectSnapshot("Before") }
                projectEventsRead = { page }
            }
        withRefreshedModel(service, settle = true, chatCache = cache) { model ->
            assertEquals("Before", model.singleProject.name)
            page =
                projectEvents(
                    projectEvent(seqId = 17, projectId = CHAT_IN_PROJECT, name = "Missing project"),
                )
            refreshMetadata(model, settle = true)
            assertEquals(Phase.Failed, model.state.projectsPhase)
            assertEquals("Before", model.singleProject.name)

            page = EmptyProjectEvents
            execute(root, "UPDATE project_scopes SET confirmedAt = 1")
            refreshMetadata(model, settle = true)
            assertEquals(Phase.Ready, model.state.projectsPhase)
            disk.withLease { assertEquals(1L, it.loadProjects()?.confirmedAt) }

            execute(
                root,
                "CREATE TRIGGER fail_project_write BEFORE INSERT ON project_scopes BEGIN SELECT RAISE(ABORT, 'disk failure fixture'); END",
            )
            page = projectEvents(projectEvent(seqId = 17, name = "After"))
            refreshMetadata(model, settle = true)
            assertEquals(Phase.Ready, model.state.projectsPhase)
            assertEquals("After", model.singleProject.name)
            disk.withLease {
                val saved = checkNotNull(it.loadProjects())
                assertEquals(0L, saved.checkpoint.cursor.seqId)
                assertEquals("Before", checkNotNull(saved.rows).single().name)
            }

            execute(root, "DROP TRIGGER fail_project_write")
            page = EmptyProjectEvents
            refreshMetadata(model, settle = true)
            assertEquals("After", model.singleProject.name)
            disk.withLease {
                val saved = checkNotNull(it.loadProjects())
                assertEquals(17L, saved.checkpoint.cursor.seqId)
                assertEquals("After", checkNotNull(saved.rows).single().name)
            }
        }
    }

    @Test
    fun unchangedSyncRestoresBothListsAfterTheSharedDatabaseIsRecreated() = runTest {
        var corruptNextHistoryRead = false
        val service = researchProjectService()
        withInterceptedCache(
            this@ChatListProjectMetadataModelTest,
            onPrepare = { sql ->
                if (corruptNextHistoryRead && sql.startsWith("SELECT * FROM history_scopes")) {
                    corruptNextHistoryRead = false
                    throw SQLException("Error code: 11, message: malformed database")
                }
            },
        ) { cache ->
            withRefreshedModel(service, chatCache = cache, settle = true) { model ->
                val chats = checkNotNull(model.cache.load()).checkpoint
                val projects = checkNotNull(model.cache.loadProjects()).checkpoint

                corruptNextHistoryRead = true
                assertNull(model.cache.loadHistory(CHAT_PERSONAL))
                assertNull(model.cache.load())
                assertNull(model.cache.loadProjects())
                assertEquals("Personal chat", model.singleThread.title)
                assertEquals("Research", model.singleProject.name)

                service.listRead = { EmptyChatEvents }
                refreshAll(model, settle = true)
                assertEquals(chats, model.cache.load()?.checkpoint)
                assertEquals(projects, model.cache.loadProjects()?.checkpoint)
            }
        }
    }

    @Test
    fun corruptWriteRecoveryRecordsTheNewEpochForLaterUnchangedSyncs() = runTest {
        var corruptNextChatWrite = false
        var corruptNextProjectWrite = false
        var chatScopeInserts = 0
        var projectScopeInserts = 0
        val service = researchProjectService()
        withInterceptedCache(
            this@ChatListProjectMetadataModelTest,
            onPrepare = { sql ->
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
            },
        ) { cache ->
            withCatchUpModel(service, chatCache = cache) { model ->
                corruptNextChatWrite = true
                refreshList(model, settle = true)
                assertEquals(1, chatScopeInserts)
                val chats = checkNotNull(model.cache.load()).checkpoint

                service.listRead = { EmptyChatEvents }
                chatScopeInserts = 0
                refreshList(model, settle = true)
                assertEquals(0, chatScopeInserts)

                corruptNextProjectWrite = true
                refreshMetadata(model, settle = true)
                assertEquals(1, projectScopeInserts)
                val projects = checkNotNull(model.cache.loadProjects()).checkpoint

                projectScopeInserts = 0
                refreshMetadata(model, settle = true)
                assertEquals(0, projectScopeInserts)

                // Project write corruption recreated the shared DB, so the next unchanged chat
                // sync repopulates chats once and returns to the fast path afterward.
                refreshList(model, settle = true)
                assertEquals(1, chatScopeInserts)
                assertEquals(chats, model.cache.load()?.checkpoint)
                assertEquals(projects, model.cache.loadProjects()?.checkpoint)

                chatScopeInserts = 0
                refreshList(model, settle = true)
                assertEquals(0, chatScopeInserts)
            }
        }
    }

    @Test
    fun projectRefreshHandlesExpiredCursorReplacementAndNewerDiskCheckpoint() {
        val project = projectItem("Before")
        var snapshot = ProjectSnapshotVariant1(listOf(project), null, 0)
        refreshedModelTest(
            settle = true,
            setup = {
                projectSnapshotRead = { snapshot }
                projectEventsRead = { since ->
                    if (since < snapshot.latestSeqId) throw httpError(410)
                    EmptyProjectEvents
                }
            },
        ) { _, model ->
            assertEquals("Before", model.singleProject.name)
            snapshot =
                ProjectSnapshotVariant1(listOf(project.copy(name = "Replacement")), CHAT_EVENT, 17)
            refreshMetadata(model, settle = true)
            val replaced = model.state
            assertEquals(Phase.Ready, replaced.projectsPhase)
            assertEquals("Replacement", replaced.projects.single().name)

            refreshMetadata(model, settle = true)
            assertEquals(replaced.projectList, model.state.projectList)
        }
        runTest {
            val root = temporary.newFolder()
            val modelCache = testCache(root)
            val diskCache = testCache(root)
            val fromDisk = confirmedProject("From disk")
            val service =
                Service().apply {
                    projectSnapshotRead = {
                        diskCache.saveProjectCheckpoint(fromDisk, 100, CHAT_EVENT, 17)
                        ProjectSnapshotVariant1(emptyList(), null, 0)
                    }
                    projectEventsRead = { EmptyProjectEvents }
                }
            withRefreshedModel(service, settle = true, chatCache = modelCache) { model ->
                assertEquals(listOf(fromDisk), model.state.projects)
            }
        }
    }

    @Test
    fun heldProjectSnapshotDoesNotBlockTheListAndFailureRetainsConfirmedContent() = runTest {
        val cache = testCache()
        val snapshot = deferred<ProjectSnapshot>()
        val service = Service().apply { projectSnapshotRead = { snapshot.await() } }
        try {
            withRefreshedModel(service, chatCache = cache) { model ->
                assertEquals(ChatListSource.Network, model.state.source)
                assertEquals("Personal chat", model.singleThread.title)
                assertEquals(Phase.Ready, model.state.indicatorsPhase)
                reject(snapshot, IOException("offline"), settle = true)
                assertEquals(Phase.Failed, model.state.projectsPhase)
                assertEquals("Personal chat", model.singleThread.title)
            }
        } finally {
            snapshot.cancel()
        }
        cache.withLease { assertEquals("Personal chat", it.savedChatTitle()) }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListPinModelTest : ChatListModelTestFixture() {
    private val outsideFirst = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
    private val outsideSecond = "33333333-3333-4333-8333-333333333333"
    private val outsideThird = CHAT_PERSONAL
    private val projectPinned = CHAT_IN_PROJECT
    private val projectUnpinned = "44444444-4444-4444-8444-444444444444"

    private fun pinEvent(
        id: String,
        seq: Long,
        thread: String,
        kind: String = "sort_touched",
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

    private fun twoGroupPinEvents() =
        (pinnedEvents(outsideFirst, outsideSecond, outsideThird) +
                listOf(
                    projectMemberEvent(25, projectPinned),
                    pinEvent(seqId(26), 26, projectPinned, "pinned", "a0"),
                    projectMemberEvent(27, projectUnpinned),
                ))
            .toMutableList()

    @Test
    fun unreadFilterMovesNextToTheVisiblePinAndPreservesOtherRanks() {
        val first = outsideFirst
        val hidden = CHAT_IN_PROJECT
        val last = CHAT_PERSONAL
        val events = pinnedEvents(first, hidden, last).toMutableList()
        val writes = mutableListOf<String>()
        refreshedModelTest(
            settle = true,
            setup = {
                eventsRead = { page(events) }
                pinReorderWrite = { threadId, pinOrder, eventId ->
                    writes.add(threadId)
                    events.add(pinEvent(eventId, 23, threadId, pinOrder = pinOrder))
                }
                statusRead = {
                    Indicators(
                        mapOf(first to IndicatorValue.UNREAD, last to IndicatorValue.UNREAD),
                        mapOf(first to CHAT_DATE, last to CHAT_DATE),
                    )
                }
            },
        ) { _, model ->
            model.selectFilter(Filter.Unread)
            assertEquals(listOf(first, last), model.state.group().threads.map { it.id })
            runRowAction(model, Action.MovePinUp, last, settle = true)
            val state = model.state
            assertEquals(listOf(last), writes)
            assertEquals(listOf(last, first), state.group().threads.map { it.id })
            assertEquals(listOf(last, first, hidden), state.threadIds())
            assertEquals("a0", state.thread(hidden).pinOrder)
        }
    }

    @Test
    fun aPinMoveRetryUsesTheConfirmedOrderAndAcceptsAnAuthoritativeRank() {
        val first = outsideFirst
        val middle = CHAT_IN_PROJECT
        val last = CHAT_PERSONAL
        val events = pinnedEvents(first, middle, last, pinOrder = { "a$it" }).toMutableList()
        val requested = mutableListOf<String>()
        refreshedModelTest(
            setup = {
                eventsRead = { page(events) }
                pinReorderWrite = { threadId, pinOrder, _ ->
                    assertEquals(first, threadId)
                    requested.add(pinOrder)
                    if (requested.size == 1) throw lostResponse()
                    throw connectFailure("Request not delivered")
                }
            },
        ) { _, model ->
            runRowAction(model, Action.MovePinDown, first)
            assertEquals(listOf(first, middle, last), model.state.threadIds())
            assertEquals(Action.MovePinDown, model.state.failedRowAction?.action)
            model.dismissRowActionFailure(checkNotNull(model.state.failedRowAction))

            runRowAction(model, Action.MovePinDown, first)
            events.add(pinEvent(HISTORY_LAST_EVENT, 23, first, pinOrder = "a1V"))
            refreshList(model)
            advance(3_000)

            val confirmed = model.state
            assertEquals(listOf("a1V", "a1V"), requested)
            assertEquals(listOf(middle, first, last), confirmed.threadIds())
            assertNull(confirmed.failedRowAction)
        }
    }

    @Test
    fun rejectedPinReorderKeepsTheSubmittedStepAndDiscardsTheUnsentStep() {
        val moved = outsideFirst
        val next = CHAT_IN_PROJECT
        val rejected = outsideSecond
        val submitted = CHAT_PERSONAL
        val events = pinnedEvents(moved, next, rejected, submitted).toMutableList()
        val hold = gate()
        val readback = gate()
        val requested = mutableListOf<String>()
        refreshedModelTest(
            setup = {
                eventsRead = { since ->
                    if (since != null) readback.await()
                    page(events)
                }
                pinReorderWrite = { threadId, pinOrder, eventId ->
                    requested.add(threadId)
                    if (threadId == rejected) {
                        hold.await()
                        throw httpError(400)
                    }
                    events.add(pinEvent(eventId, 25, threadId, pinOrder = pinOrder))
                }
            },
        ) { _, model ->
            runRowAction(model, Action.MovePinDown, moved)
            assertEquals(listOf(next, moved, rejected, submitted), model.state.threadIds())

            release(hold)
            val partial = model.state
            assertEquals(Phase.Loading, partial.listPhase)
            assertEquals(Action.MovePinDown, partial.failedRowAction?.action)
            assertEquals(listOf(submitted, rejected), requested)
            assertEquals(
                mapOf(moved to "a0", next to "a0", rejected to "a0", submitted to "a3"),
                partial.threads.associate { it.id to it.pinOrder },
            )

            events.add(pinEvent(HISTORY_LAST_EVENT, 26, submitted, pinOrder = "a4"))
            release(readback)
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertEquals("a4", model.state.thread(submitted).pinOrder)
        }
    }

    @Test
    fun aPartialPinMoveRestoresItsUnknownRankAndAppliesTheLateEvent() {
        val moved = outsideFirst
        val submitted = CHAT_PERSONAL
        val events = pinnedEvents(moved, CHAT_IN_PROJECT, submitted).toMutableList()
        val attempted = mutableListOf<String>()
        var readUnavailable = false
        refreshedModelTest(
            setup = {
                eventsRead = { since ->
                    if (since != null && readUnavailable) throw httpError(503)
                    page(events)
                }
                pinReorderWrite = { threadId, _, _ ->
                    attempted.add(threadId)
                    throw lostResponse()
                }
            },
        ) { _, model ->
            runRowAction(model, Action.MovePinDown, moved)
            val partial = model.state
            val failure = checkNotNull(partial.failedRowAction)
            assertEquals(Action.MovePinDown, failure.action)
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
            assertEquals(Phase.Ready, recovered.listPhase)
            assertEquals("a0", recovered.thread(submitted).pinOrder)
            assertEquals("a0", recovered.confirmedThread(submitted).pinOrder)

            events.add(pinEvent(HISTORY_LAST_EVENT, 23, submitted, pinOrder = "a2"))
            refreshList(model)
            assertEquals("a2", model.state.confirmedThread(submitted).pinOrder)
            assertEquals(listOf(submitted), attempted)
        }
    }

    @Test
    fun backToBackPinningInSameGroupUsesOptimisticRanksWhileWriteAndReadbackWait() {
        val existing = outsideFirst
        val first = CHAT_PERSONAL
        val second = CHAT_IN_PROJECT
        val events = backToBackPinEvents(existing, first, second)
        val firstWrite = gate()
        val secondWrite = gate()
        val readback = gate()
        val writes = mutableListOf<Pair<String, String?>>()
        var nextSeq = 21L
        refreshedModelTest(
            setup = {
                eventsRead = { since ->
                    if (since != null) readback.await()
                    page(events)
                }
                pinWrite = { threadId, pinOrder, eventId ->
                    writes += threadId to pinOrder
                    if (threadId == first) firstWrite.await() else secondWrite.await()
                    events += pinEvent(eventId, nextSeq++, threadId, "pinned", pinOrder)
                }
            },
        ) { _, model ->
            runRowAction(model, Action.Pin, first)

            val afterFirst = model.state
            assertEquals(Action.Pin, afterFirst.pendingRowActions[first])
            assertTrue(Action.Pin in afterFirst.actionsFor(second))
            assertTrue(Action.Unpin in afterFirst.actionsFor(existing))

            runRowAction(model, Action.Pin, second)

            assertEquals(listOf(second, first, existing), model.state.threadIds())
            val firstRank = checkNotNull(writes.single { it.first == first }.second)
            val secondRank = checkNotNull(writes.single { it.first == second }.second)
            assertTrue(secondRank < firstRank && firstRank < "a0")

            firstWrite.complete(Unit)
            release(secondWrite)
            // Even while confirmation readback is held, pin actions stay available on other rows.
            assertTrue(Action.MovePinUp in model.state.actionsFor(existing))

            release(readback)
            val settled = model.state
            assertTrue(settled.pendingRowActions.isEmpty())
            assertEquals(listOf(second, first, existing), settled.confirmedThreads.map { it.id })
        }
    }

    @Test
    fun rejectedFirstBackToBackPinLeavesSecondPinValidlyOrdered() {
        val existing = outsideFirst
        val first = CHAT_PERSONAL
        val second = CHAT_IN_PROJECT
        val events = backToBackPinEvents(existing, first, second)
        val firstWrite = gate()
        refreshedModelTest(
            setup = {
                eventsRead = { page(events) }
                pinWrite = { threadId, pinOrder, eventId ->
                    if (threadId == first) {
                        firstWrite.await()
                        throw httpError(400)
                    }
                    events += pinEvent(eventId, 21, threadId, "pinned", pinOrder)
                }
            },
        ) { _, model ->
            runRowAction(model, Action.Pin, first)
            runRowAction(model, Action.Pin, second)
            release(firstWrite)

            val settled = model.state
            assertEquals(Action.Pin, settled.failedRowAction?.action)
            assertEquals(listOf(second, existing, first), settled.threadIds())
            assertNull(settled.thread(first).pinnedAt)
            assertNotNull(settled.thread(second).pinnedAt)
            assertTrue(checkNotNull(settled.thread(second).pinOrder) < "a0")
        }
    }

    @Test
    fun pinReorderLocksOwnGroupOnlyDuringSubmitAndNeverBlocksOtherGroupsOrUnpin() {
        val events = twoGroupPinEvents()
        val reorderWrite = gate()
        val unpinWrite = gate()
        val readback = gate()
        var nextSeq = 28L
        refreshedModelTest(
            setup = {
                eventsRead = { since ->
                    if (since != null) readback.await()
                    page(events)
                }
                projectSnapshotRead = { singleProjectSnapshot() }
                pinReorderWrite = { threadId, pinOrder, eventId ->
                    reorderWrite.await()
                    events += pinEvent(eventId, nextSeq++, threadId, pinOrder = pinOrder)
                }
                pinWrite = { threadId, pinOrder, eventId ->
                    if (pinOrder == null) unpinWrite.await()
                    val kind = if (pinOrder == null) "unpinned" else "pinned"
                    events += pinEvent(eventId, nextSeq++, threadId, kind, pinOrder)
                }
            },
        ) { _, model ->
            // Start tied-suffix MovePinDown in Outside Projects and hold it during submit.
            runRowAction(model, Action.MovePinDown, outsideFirst)

            val duringSubmit = model.state
            // Same group locks Pin/Unpin/MovePin* while tied-suffix reorder writes are in flight.
            val sameGroupActions = duringSubmit.actionsFor(outsideThird)
            assertFalse(Action.Unpin in sameGroupActions)
            assertFalse(Action.MovePinUp in sameGroupActions)
            assertFalse(Action.Unpin in duringSubmit.rowActions(duringSubmit.thread(outsideThird)))

            // Independent Project group remains completely unlocked (including Conversation Unpin).
            assertTrue(Action.Pin in duringSubmit.actionsFor(projectUnpinned, CHAT_PROJECT))
            assertTrue(Action.Unpin in duringSubmit.actionsFor(projectPinned, CHAT_PROJECT))
            assertTrue(Action.Unpin in duringSubmit.rowActions(duringSubmit.thread(projectPinned)))

            // Unpin in Project group never blocks pinning another chat in that same Project group.
            runRowAction(model, Action.Unpin, projectPinned)
            assertTrue(Action.Pin in model.state.actionsFor(projectUnpinned, CHAT_PROJECT))

            // Releasing submit unlocks Outside Projects immediately even while awaitListRead waits.
            release(reorderWrite)
            val readbackPeerActions = model.state.actionsFor(outsideThird)
            assertTrue(Action.Unpin in readbackPeerActions)
            assertTrue(Action.MovePinUp in readbackPeerActions)

            unpinWrite.complete(Unit)
            release(readback)
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertTrue(model.state.activePinOrderLocks.isEmpty())
        }
    }

    @Test
    fun pinActionsRemainAvailableOnNetworkReadFailureWhileCacheWaitsForNetwork() = runTest {
        val root = temporary.newFolder()
        val existingCache = testCache(root)
        val firstChat = confirmedChat(pinnedAt = CHAT_DATE, pinOrder = "a0")
        val secondChat = confirmedChat(CHAT_IN_PROJECT, "Second")
        existingCache.withLease {
            val cursor = ChatCursor(CHAT_EVENT, 17)
            val archive = ChatArchive(listOf(firstChat, secondChat))
            it.save(ChatCheckpoint(archive, cursor, emptyList(), cursor), 100L)
        }
        existingCache.close()

        val initialRead = gate()
        var failFollowUpRead = false
        val events =
            mutableListOf(
                chatEventWire(id = seqId(18), seq = 18, thread = CHAT_PERSONAL),
                pinEvent(seqId(19), 19, CHAT_PERSONAL, "pinned", "a0"),
                chatEventWire(id = seqId(20), seq = 20, thread = CHAT_IN_PROJECT),
            )
        val source =
            Service().apply {
                eventsRead = { since ->
                    if (since == 17L && !initialRead.isCompleted) initialRead.await()
                    if (failFollowUpRead) throw httpError(500)
                    page(events)
                }
            }
        withRefreshedModel(source, chatCache = testCache(root)) { model ->
            val cached = model.state
            assertEquals(ChatListSource.Cache, cached.source)
            assertFalse(Action.Pin in cached.actionsFor(CHAT_IN_PROJECT))

            release(initialRead)
            assertEquals(ChatListSource.Network, model.state.source)

            failFollowUpRead = true
            refreshList(model)
            val failed = model.state
            assertEquals(Phase.Failed, failed.listPhase)
            assertEquals(ChatListReadFailure.Retrying, failed.listReadFailure)
            assertTrue(Action.Pin in failed.actionsFor(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun moveProjectOnlyGatesDeletionOfInvolvedProjectsDuringSubmit() {
        val otherProject = "55555555-5555-4555-8555-555555555555"
        val source = ProjectOrganizationService(additionalProjectId = otherProject)
        val moveWrite = gate()
        val readback = gate()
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
        refreshedModelTest(wrapped) { _, model ->
            assertTrue(model.state.canDeleteProject(CHAT_PROJECT))
            assertTrue(model.state.canDeleteProject(otherProject))

            blockReadback = true
            moveThread(model, CHAT_PERSONAL, CHAT_PROJECT)

            val duringSubmit = model.state
            assertFalse(duringSubmit.canDeleteProject(CHAT_PROJECT))
            assertTrue(duringSubmit.canDeleteProject(otherProject))

            release(moveWrite)

            val duringReadback = model.state
            assertEquals(Action.MoveProject, duringReadback.pendingRowActions[CHAT_PERSONAL])
            assertTrue(duringReadback.canDeleteProject(CHAT_PROJECT))
            assertTrue(duringReadback.canDeleteProject(otherProject))

            release(readback)
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertTrue(model.state.inFlightProjectMoves.isEmpty())
        }
    }

    @Test
    fun uncertainPinMoveKeepsOwnGroupLockUntilReadbackSettlesWhileLeavingOtherGroupsUnlocked() {
        val events = twoGroupPinEvents()
        val readback = gate()
        refreshedModelTest(
            setup = {
                eventsRead = { since ->
                    if (since != null) readback.await()
                    page(events)
                }
                projectSnapshotRead = { singleProjectSnapshot() }
                pinReorderWrite = { _, _, _ -> throw lostResponse() }
            },
        ) { _, model ->
            runRowAction(model, Action.MovePinDown, outsideFirst)

            // While confirm waits for readback on the uncertain write, own group stays locked.
            val waitingReadback = model.state
            assertTrue(outsideFirst in waitingReadback.activePinOrderLocks)
            val lockedActions = waitingReadback.actionsFor(outsideThird)
            assertFalse(Action.Unpin in lockedActions)
            assertFalse(Action.MovePinUp in lockedActions)
            assertTrue(Action.Pin in waitingReadback.actionsFor(projectUnpinned, CHAT_PROJECT))

            release(readback)
            val settled = model.state
            assertEquals(Action.MovePinDown, settled.failedRowAction?.action)
            assertTrue(settled.pendingRowActions.isEmpty())
            assertTrue(settled.activePinOrderLocks.isEmpty())
            val settledActions = settled.actionsFor(outsideThird)
            assertTrue(Action.Unpin in settledActions)
            assertTrue(Action.MovePinUp in settledActions)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListUnreadReconciliationModelTest : ChatListModelTestFixture() {
    @Test
    fun earlierUnreadReadbackCannotUndoAReadWithoutAPreviousWatermark() {
        val unreadReadback = deferred<Indicators>()
        val readResponse = deferred<ReadState>()
        val unread = unreadIndicators()
        refreshedModelTest(
            settle = true,
            setup = {
                statusRead = { EmptyIndicators }
                unreadWrite = { ReadState(null) }
                readWrite = { _, _ -> readResponse.await() }
            },
        ) { source, model ->
            source.statusRead = { unreadReadback.await() }
            runRowAction(model, Action.MarkUnread)
            assertTrue(model.isUnread())

            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())
            complete(unreadReadback, unread)
            assertFalse(model.isUnread())

            source.statusRead = { unread }
            reject(readResponse, httpError(404), settle = true)
            assertTrue(model.isUnread())
        }
    }

    @Test
    fun rejectedUnreadKeepsAnEarlierReadReceiptWhileIndicatorsArePending() {
        val readback = deferred<Indicators>()
        refreshedModelTest(
            settle = true,
            setup = {
                statusRead = { unreadIndicators() }
                readWrite = { _, _ -> ReadState(CHAT_DATE) }
                unreadWrite = { throw httpError(404) }
            },
        ) { source, model ->
            source.statusRead = { readback.await() }
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())

            model.performRowAction(CHAT_PERSONAL, Action.MarkUnread)
            assertTrue(model.isUnread())
            runCurrent()
            assertFalse(model.isUnread())
            assertEquals(Action.MarkUnread, model.state.failedRowAction?.action)

            model.dismissRowActionFailure(checkNotNull(model.state.failedRowAction))
            reject(readback, IOException("status unavailable"), settle = true)
            assertEquals(Phase.Failed, model.state.indicatorsPhase)
            assertNull(model.state.failedRowAction)
            assertFalse(model.isUnread())

            source.statusRead = { EmptyIndicators }
            refreshIndicators(model, settle = true)
            assertFalse(model.isUnread())
        }
    }

    @Test
    fun lostReadResponseRollsBackAndLaterAcceptsAnAuthoritativeWatermark() {
        var confirmedAt: String? = null
        var writes = 0
        foregroundModelTest(
            setup = {
                statusRead = { unreadIndicators() }
                readWrite = { _, _ ->
                    writes++
                    throw lostResponse()
                }
                detailRead = { ThreadDetail(confirmedAt) }
            },
        ) { _, realtime, model ->
            model.selectFilter(Filter.Unread)
            runRowAction(model, Action.MarkRead, settle = true)
            val pending = model.state
            assertTrue(pending.isUnread(CHAT_PERSONAL))
            assertTrue(pending.readIntents.isEmpty())
            assertEquals(Action.MarkRead, pending.failedRowAction?.action)
            assertNull(pending.rowUndo)
            model.dismissRowActionFailure(checkNotNull(pending.failedRowAction))

            confirmedAt = CHAT_DATE
            realtime.invalidate(ChatChanges(readCursor = true))
            advanceUntilIdle()
            val confirmed = model.state
            assertEquals(1, writes)
            assertFalse(confirmed.isUnread(CHAT_PERSONAL))
            confirmed.assertRowIdle(checkUndo = true, checkReadIntents = true)
        }
    }

    @Test
    fun indicatorRefreshConfirmsALostUnreadResponseOutsideTheUnreadWindow() {
        var lastReadAt: String? = CHAT_DATE
        var writes = 0
        refreshedModelTest(
            setup = {
                statusRead = { EmptyIndicators }
                unreadWrite = {
                    writes++
                    throw lostResponse()
                }
                detailRead = { ThreadDetail(lastReadAt) }
            },
        ) { _, model ->
            runRowAction(model, Action.MarkUnread)
            val pending = model.state
            assertFalse(pending.isUnread(CHAT_PERSONAL))
            assertEquals(Action.MarkUnread, pending.failedRowAction?.action)
            model.dismissRowActionFailure(checkNotNull(pending.failedRowAction))

            lastReadAt = null
            refreshIndicators(model)
            model.state.assertRowIdle(checkUndo = true, checkReadIntents = true)
            assertEquals(1, writes)
        }
    }

    @Test
    fun readCursorDenialsClearOrPreserveHistoryAcrossForegroundAndRetryRaces() = runTest {
        // Direct 404 from read-cursor check clears open history and position.
        checkCursorDenial(retained = false) { model, service ->
            service.detail = { throw httpError(404) }
            assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkUnread))
        }

        // Late read-cursor 404 cannot erase a reconfirmed history.
        checkCursorDenial(retained = true) { model, service ->
            val held = service.holdNextDetail {
                assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkUnread))
            }
            model.history.refresh()
            model.history.uiState.first { it.phase == HistoryPhase.Ready }
            held.completeExceptionally(httpError(404))
        }

        // Successful detail retry supersedes a read-cursor denial started during backoff.
        checkCursorDenial(retained = true) { model, service ->
            service.detail = { throw httpError(503) }
            model.history.invalidateDetail(CHAT_PERSONAL)
            runCurrent()
            assertEquals(Phase.Loading, model.history.uiState.value.detailPhase)
            val held = service.holdNextDetail {
                assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkUnread))
            }
            model.history.uiState.first { it.detailPhase == Phase.Ready }
            held.completeExceptionally(httpError(404))
        }

        // Newer read-cursor check supersedes an older foreground detail denial.
        checkCursorDenial(retained = true) { model, service ->
            val held = service.holdNextDetail { model.history.invalidateDetail(CHAT_PERSONAL) }
            assertEquals(Phase.Loading, model.history.uiState.value.detailPhase)
            runRowAction(model, Action.MarkUnread)
            assertTrue(model.state.readIntents.isEmpty())
            assertEquals(Phase.Ready, model.history.uiState.value.detailPhase)
            assertEquals(ThreadDetail(null), model.history.uiState.value.detail)
            held.completeExceptionally(httpError(403))
        }

        // Read-cursor check during backoff cannot hide a later detail denial.
        checkCursorDenial(retained = false) { model, service ->
            service.detail = { throw httpError(503) }
            model.history.invalidateDetail(CHAT_PERSONAL)
            runCurrent()
            val held = service.holdNextDetail {
                assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkUnread))
            }
            complete(held, ThreadDetail(null))
            assertEquals(Phase.Loading, model.history.uiState.value.detailPhase)
            service.detail = { throw httpError(403) }
        }

        // Another chat's detail success cannot hide the open chat's denial.
        checkCursorDenial(retained = false) { model, service ->
            val held = service.holdNextDetail { model.history.invalidateDetail(CHAT_PERSONAL) }
            assertEquals(false, model.acceptedChatIsMissing(CHAT_IN_PROJECT))
            assertEquals(Phase.Loading, model.history.uiState.value.detailPhase)
            held.completeExceptionally(httpError(403))
        }
    }

    private inner class LostReadReceipt : Service() {
        init {
            statusRead = { EmptyIndicators }
        }

        var detail: suspend () -> ThreadDetail = { ThreadDetail(CHAT_DATE) }

        suspend fun holdNextDetail(start: () -> Unit): CompletableDeferred<ThreadDetail> {
            val started = gate()
            val held = deferred<ThreadDetail>()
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
            val chat = model.singleThread
            val checkpoint = historyCheckpoint(chat.id)
            model.cache.saveHistory(checkpoint, 1234)
            val position = ConversationAnchor(HISTORY_LAST_EVENT, 12f)
            model.cache.saveReadingAnchor(chat.id, position)
            model.history.open(chat)
            model.history.uiState.first {
                it.phase == HistoryPhase.Ready && it.detailPhase == Phase.Ready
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

    private fun lostReadThenUnreadTest(
        setup: Service.() -> Unit,
        exercise:
            suspend TestScope.(
                Service,
                ChatListModel,
                CompletableDeferred<Indicators>,
                suspend () -> Indicators,
            ) -> Unit,
    ) {
        val firstReadback = deferred<Indicators>()
        refreshedModelTest(
            setup = {
                statusRead = { unreadIndicators() }
                readWrite = { _, _ -> throw lostResponse() }
                detailRead = { ThreadDetail(null) }
                setup()
            },
        ) { source, model ->
            val unreadSnapshot = source.statusRead
            source.statusRead = { firstReadback.await() }
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())
            runRowAction(model, Action.MarkUnread)
            exercise(source, model, firstReadback, unreadSnapshot)
        }
    }

    @Test
    fun canonical401FromReadCursorConfirmationReachesTheSessionOwner() {
        val rejected = httpError(401)
        val failures = mutableListOf<Exception>()
        var confirmations = 0
        refreshedModelTest(
            onFailure = { failures.add(it) },
            setup = {
                statusRead = { EmptyIndicators }
                unreadWrite = { throw lostResponse() }
                detailRead = {
                    confirmations++
                    throw rejected
                }
            },
        ) { _, model ->
            runRowAction(model, Action.MarkUnread)
            assertEquals(1, confirmations)
            assertTrue(failures.contains(rejected))
        }
    }

    @Test
    fun anOldUnreadSnapshotCannotConfirmTheInverseOfAnUnconfirmedRead() {
        var lastReadAt: String? = null
        lostReadThenUnreadTest(
            setup = {
                readWrite = { _, _ -> throw lostResponse("Read response lost") }
                unreadWrite = { throw lostResponse("Unread response lost") }
                detailRead = { ThreadDetail(lastReadAt) }
            },
        ) { source, model, firstReadback, unreadSnapshot ->
            source.statusRead = unreadSnapshot
            complete(firstReadback, unreadSnapshot())
            val pending = checkNotNull(model.state.failedRowAction)
            assertEquals(Action.MarkUnread, pending.action)
            assertTrue(model.isUnread())

            // The first write appears after the indicator snapshot was taken.
            lastReadAt = CHAT_DATE
            refreshIndicators(model)
            assertSame(pending, model.state.failedRowAction)
            assertTrue(model.isUnread())

            lastReadAt = null
            model.dismissRowActionFailure(pending)
            refreshIndicators(model)
            val confirmed = model.state
            assertTrue(confirmed.isUnread(CHAT_PERSONAL))
            confirmed.assertRowIdle(checkUndo = true, checkReadIntents = true)
        }
    }

    @Test
    fun unreadWriteWinsOverEarlierUnconfirmedReadEvenAfterRetry() {
        lostReadThenUnreadTest(setup = { unreadWrite = { ReadState(null) } }) {
            source,
            model,
            firstReadback,
            unreadSnapshot ->
            source.statusRead = unreadSnapshot
            complete(firstReadback, EmptyIndicators)
            assertTrue(model.isUnread())
            model.state.assertRowIdle(checkReadIntents = true)
        }
        var unreadWrites = 0
        lostReadThenUnreadTest(
            setup = {
                unreadWrite = {
                    if (++unreadWrites == 1) throw connectFailure("Request not delivered")
                    ReadState(null)
                }
            },
        ) { source, model, firstReadback, unreadSnapshot ->
            assertEquals(1, unreadWrites)
            advance(3_000)
            assertEquals(2, unreadWrites)
            source.statusRead = unreadSnapshot
            complete(firstReadback, unreadSnapshot())
            assertTrue(model.isUnread())
            assertNull(model.state.failedRowAction)
        }
    }

    @Test
    fun aRetryPreflightCannotEraseANewerUnreadSnapshot() {
        var confirmedReadAt: String? = null
        var writes = 0
        refreshedModelTest(
            setup = {
                statusRead = {
                    if (confirmedReadAt == null) unreadIndicators() else EmptyIndicators
                }
                readWrite = { _, _ ->
                    writes++
                    throw connectFailure("Request not delivered")
                }
                detailRead = {
                    val snapshot = ThreadDetail(confirmedReadAt)
                    // Another client marks unread before the trailing indicators request.
                    confirmedReadAt = null
                    snapshot
                }
            },
        ) { _, model ->
            model.selectFilter(Filter.Unread)
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())

            confirmedReadAt = CHAT_DATE
            advance(3_000)

            val settled = model.state
            assertEquals(1, writes)
            assertTrue(settled.isUnread(CHAT_PERSONAL))
            settled.assertRowIdle(checkUndo = true, checkFailed = false, checkReadIntents = true)
        }
    }

    @Test
    fun ambiguousUnreadWriteRollsBackOfflineAndReconcilesAfterReconnect() {
        val response = deferred<ReadState>()
        refreshedModelTest(
            settle = true,
            setup = {
                statusRead = { EmptyIndicators }
                unreadWrite = { response.await() }
            },
        ) { source, model ->
            runRowAction(model, Action.MarkUnread)
            assertTrue(model.isUnread())
            source.statusRead = { throw IOException("offline") }
            reject(response, IOException("response lost"), settle = true)
            assertEquals(Phase.Failed, model.state.indicatorsPhase)
            assertEquals(Action.MarkUnread, model.state.failedRowAction?.action)
            assertFalse(model.isUnread())

            source.statusRead = { unreadIndicators() }
            refreshIndicators(model, settle = true)
            assertTrue(model.isUnread())
            assertTrue(model.state.readIntents.isEmpty())
        }
    }

    @Test
    fun realtimeReadStartedBeforeWriteResponseCanConfirmWithoutAnotherListRead() {
        val events = mutableListOf(chatEventWire())
        val writeResponse = gate()
        val readResponse = gate()
        val statusResponse = deferred<Indicators>()
        var reads = 0
        foregroundModelTest(
            setup = {
                listRead = {
                    reads++
                    page(events)
                }
                muteWrite = { threadId, muted, eventId ->
                    events.add(mutedEvent(18, muted, eventId, threadId))
                    writeResponse.await()
                }
            },
        ) { source, realtime, model ->
            val initialReads = reads

            source.statusRead = { statusResponse.await() }
            model.refreshIndicators()
            runRowAction(model, Action.Mute)

            source.listRead = {
                reads++
                val captured = page(events)
                readResponse.await()
                captured
            }
            realtime.invalidate(ChatChanges(list = true))
            runCurrent()
            assertEquals(initialReads + 1, reads)
            release(writeResponse)
            release(readResponse)
            model.assertPhases(list = Phase.Ready, indicators = Phase.Loading)

            complete(statusResponse, EmptyIndicators, settle = true)
            assertEquals(initialReads + 1, reads)
            val state = model.state
            assertEquals(true, state.threads.single().muted)
            state.assertRowIdle()
        }
    }

    @Test
    fun aRejectedUnmuteKeepsItsReadReceiptWhileIndicatorsAreHeld() {
        val refresh = deferred<Indicators>()
        val unread = unreadOnly()
        refreshedModelTest(
            setup = {
                statusRead = { unread }
                eventsRead = { page(chatEventWire(), mutedEvent(18, true, HISTORY_LAST_EVENT)) }
                readWrite = { _, _ -> ReadState(CHAT_DATE) }
                muteWrite = { _, _, _ -> throw httpError(400) }
            },
        ) { source, model ->
            assertTrue(model.isUnread())

            source.statusRead = { refresh.await() }
            runRowAction(model, Action.Unmute)
            val state = model.state
            assertTrue(state.threads.single().muted == true)
            assertFalse(state.isUnread(CHAT_PERSONAL))
            assertTrue(state.pendingRowActions.isEmpty())
            assertEquals(Phase.Loading, state.indicatorsPhase)
            assertEquals(Action.Unmute, state.failedRowAction?.action)

            complete(refresh, EmptyIndicators)
            assertFalse(model.isUnread())
        }
    }

    @Test
    fun unmuteConfirmsListIndependentlyOfIndicatorReadbackFailure() {
        val oldStatus = deferred<Indicators>()
        val tail = mutableListOf(chatEventWire(), mutedEvent(18, true, AltEventId))
        refreshedModelTest(
            settle = true,
            setup = {
                listRead = { page(tail) }
                statusRead = { EmptyIndicators }
                readWrite = { _, _ -> ReadState(CHAT_DATE) }
                muteWrite = { threadId, muted, eventId ->
                    tail.add(mutedEvent(17L + tail.size, muted, eventId, threadId))
                }
            },
        ) { source, model ->
            source.statusRead = { oldStatus.await() }
            refreshIndicators(model)
            source.statusRead = { throw IOException("offline") }

            runRowAction(model, Action.Unmute)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            assertEquals(false, model.singleThread.muted)
            assertEquals(Phase.Ready, model.state.listPhase)
            runRowAction(model, Action.Mute)
            assertEquals(true, model.singleThread.muted)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            source.listRead = { throw IOException("offline") }

            complete(
                oldStatus,
                Indicators(
                    mapOf(
                        CHAT_PERSONAL to IndicatorValue.UNREAD,
                        CHAT_IN_PROJECT to IndicatorValue.ACTIVE,
                    ),
                    mapOf(CHAT_PERSONAL to CHAT_DATE),
                ),
                settle = true,
            )

            val state = model.state
            assertEquals(true, state.threads.single().muted)
            state.assertRowIdle()
            model.assertPhases(list = Phase.Ready, indicators = Phase.Failed)
            val indicators = checkNotNull(state.indicators)
            assertEquals(activeIndicators(CHAT_IN_PROJECT).threads, indicators.threads)
            assertTrue(indicators.unreadAt.isEmpty())
        }
    }

    @Test
    fun failedIndicatorWriteReadbackContinuesTheExistingBackoff() {
        val attempts = mutableListOf<Long>()
        refreshedModelTest(
            wallMillis = { 1_000L },
            setup = {
                statusRead = { unreadOnly() }
                readWrite = { _, _ -> ReadState(CHAT_DATE) }
            },
        ) { service, model ->
            model.selectFilter(Filter.Unread)
            assertTrue(model.isUnread())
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

            refreshIndicators(model)
            advanceTimeBy(4_000)
            assertEquals(listOf(0L, 3_000L), attempts)
            assertNull(model.state.indicatorsRefreshFailureOrder)
            runRowAction(model, Action.MarkRead)

            assertEquals(listOf(0L, 3_000L, 4_000L), attempts)
            assertFalse(model.state.listRetryProgressVisible)
            assertFalse(model.isUnread())
            assertFalse(CHAT_PERSONAL in model.state.pendingRowActions)
            model.selectFilter(Filter.Archived)
            model.selectFilter(Filter.Unread)
            assertAtBoundary(5_000, 3, 4) { attempts.size }
            assertEquals(listOf(0L, 3_000L, 4_000L, 9_000L), attempts)

            advance(5_999)
            assertEquals(4, attempts.size)
            advance(1)
            assertEquals(listOf(0L, 3_000L, 4_000L, 9_000L, 15_000L), attempts)
            assertEquals(emptyMap<String, String>(), model.state.displayUnreadAt)
            assertNull(model.state.indicatorsRefreshFailureOrder)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListIndicatorReadBatchModelTest : ChatListModelTestFixture() {
    private val thirdChat = "88888888-8888-4888-8888-888888888888"
    private val threadIds = listOf(CHAT_PERSONAL, CHAT_IN_PROJECT, thirdChat)
    private val unread = Indicators(emptyMap(), threadIds.associateWith { CHAT_DATE })
    private val singleUnread = Indicators(emptyMap(), mapOf(CHAT_PERSONAL to CHAT_DATE))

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
            val response = deferred<Indicators>()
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

    private inner class MuteService(initiallyMuted: Boolean = false) : Service() {
        val events = mutableListOf(chatEventWire())
        val commands = mutableListOf<String>()
        var acknowledgeRead: suspend () -> ReadState = { ReadState(CHAT_DATE) }

        init {
            if (initiallyMuted) events.add(mutedEvent(18, true, HISTORY_LAST_EVENT))
            listRead = { page(events) }
            statusRead = { singleUnread }
        }

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState {
            commands.add("mark-read")
            return acknowledgeRead()
        }

        override suspend fun markUnread(threadId: String): ReadState {
            commands.add("mark-unread")
            return ReadState(null)
        }

        override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) {
            commands.add(if (muted) "mute" else "unmute")
            events.add(mutedEvent(17L + events.size, muted, eventId, threadId))
        }
    }

    private fun projectChatEvent() =
        chatEventWire(id = AltEventId, seq = 18, thread = CHAT_IN_PROJECT)

    private fun <S : Service> ownedModelTest(
        service: S,
        block: suspend TestScope.(S, ChatListModel, ViewModelStore) -> Unit,
    ) = runTest {
        val store = ViewModelStore()
        withMainDispatcher(store) { dispatcher ->
            val model =
                unreadModel(store, cache(temporary.newFolder(), dispatcher), service, dispatcher) {
                    1_000L
                }
            refreshAll(model)
            block(service, model, store)
        }
    }

    private fun TestScope.startSharedReadVerification(
        model: ChatListModel,
        service: HeldIndicatorsService,
    ) {
        refreshIndicators(model)
        assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkRead))
        assertTrue(model.performRowAction(CHAT_IN_PROJECT, Action.MarkRead))
        runCurrent()
        complete(service.reads[0], unread)
        assertEquals(2, service.reads.size)
    }

    @Test
    fun writesWaitingBehindAnOlderIndicatorReadShareOneVerification() =
        refreshedModelTest(HeldIndicatorsService()) { service, model ->
            refreshIndicators(model)
            assertEquals(1, service.reads.size)

            assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkRead))
            assertTrue(model.performRowAction(CHAT_IN_PROJECT, Action.MarkRead))
            runCurrent()
            assertEquals(setOf(CHAT_PERSONAL, CHAT_IN_PROJECT), service.writes.toSet())
            assertEquals(1, service.reads.size)
            assertFalse(model.isUnread())
            assertFalse(model.isUnread(CHAT_IN_PROJECT))

            complete(service.reads[0], unread)
            assertEquals(2, service.reads.size)
            complete(service.reads[1], EmptyIndicators)

            assertEquals(3, service.indicatorRequests)
            model.state.assertRowIdle(checkReadIntents = true)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
        }

    @Test
    fun aWriteFinishedDuringVerificationRequiresTheNextRequest() =
        refreshedModelTest(HeldIndicatorsService().apply { loseWriteResponses = true }) {
            service,
            model ->
            startSharedReadVerification(model, service)

            runRowAction(model, Action.MarkRead, thirdChat)
            assertEquals(threadIds.toSet(), service.writes.toSet())
            complete(service.reads[1], unread)

            assertEquals(3, service.reads.size)
            assertEquals(setOf(CHAT_PERSONAL, CHAT_IN_PROJECT), service.cursorReads.toSet())
            assertEquals(2, service.cursorReads.size)
            assertFalse(model.isUnread())
            assertFalse(model.isUnread(CHAT_IN_PROJECT))
            assertEquals(setOf(thirdChat), model.state.readIntents.keys)
            assertFalse(model.isUnread(thirdChat))

            complete(service.reads[2], Indicators(emptyMap(), mapOf(thirdChat to CHAT_DATE)))
            assertEquals(4, service.indicatorRequests)
            assertEquals(threadIds.toSet(), service.cursorReads.toSet())
            assertFalse(model.isUnread(thirdChat))
            model.state.assertRowIdle(checkReadIntents = true)
        }

    @Test
    fun sharedFailureEndsWriteConfirmationWhileBackgroundRecoveryContinues() =
        refreshedModelTest(HeldIndicatorsService().apply { loseWriteResponses = true }) {
            service,
            model ->
            startSharedReadVerification(model, service)
            reject(service.reads[1], httpError(503))

            val failed = model.state
            assertTrue(failed.readIntents.isEmpty())
            assertTrue(failed.isUnread(CHAT_PERSONAL))
            assertTrue(failed.isUnread(CHAT_IN_PROJECT))
            assertEquals(Action.MarkRead, failed.failedRowAction?.action)
            assertEquals(3, service.indicatorRequests)

            advance(3_000)
            assertEquals(3, service.reads.size)
            complete(service.reads[2], EmptyIndicators)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            assertFalse(model.isUnread())
            assertFalse(model.isUnread(CHAT_IN_PROJECT))
            assertEquals(4, service.indicatorRequests)
        }

    @Test
    fun ownerRetirementCancelsActiveQueuedAndPostMuteIndicatorVerification() {
        ownedModelTest(HeldIndicatorsService()) { service, model, store ->
            startSharedReadVerification(model, service)
            runRowAction(model, Action.MarkRead, thirdChat)
            assertEquals(threadIds.toSet(), service.writes.toSet())
            store.clear()
            runCurrent()
            val retired = model.state
            assertEquals(2, service.finishedIndicatorRequests)
            complete(service.reads[1], EmptyIndicators)
            assertEquals(3, service.indicatorRequests)
            assertEquals(retired, model.state)
        }
        val response = deferred<Indicators>()
        var finishedIndicatorReads = 0
        ownedModelTest(MuteService()) { service, model, store ->
            service.statusRead = {
                try {
                    response.await()
                } finally {
                    finishedIndicatorReads++
                }
            }
            runRowAction(model, Action.Mute)
            assertEquals(true, model.singleConfirmed.muted)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            store.clear()
            runCurrent()
            val retired = model.state
            assertEquals(1, finishedIndicatorReads)
            complete(response, EmptyIndicators)
            assertEquals(retired, model.state)
            assertFalse(model.performRowAction(CHAT_PERSONAL, Action.Unmute))
        }
    }

    @Test
    fun muteWaitsForItsListConfirmationThenAllowsUnmuteWhileIndicatorsAreHeld() {
        val listResponse = gate()
        val statusResponse = deferred<Indicators>()
        refreshedModelTest(MuteService()) { service, model ->
            service.listRead = {
                listResponse.await()
                page(service.events)
            }
            service.statusRead = { statusResponse.await() }

            runRowAction(model, Action.Mute)
            val pending = model.state
            assertEquals(true, pending.threads.single().muted)
            assertTrue(pending.confirmedThreads.single().muted != true)
            assertEquals(Action.Mute, pending.pendingRowActions[CHAT_PERSONAL])
            assertFalse(model.performRowAction(CHAT_PERSONAL, Action.Unmute))
            assertEquals(listOf("mute"), service.commands)

            release(listResponse)
            val confirmed = model.state
            assertEquals(true, confirmed.confirmedThreads.single().muted)
            assertNull(confirmed.pendingRowActions[CHAT_PERSONAL])
            assertEquals(Phase.Loading, confirmed.indicatorsPhase)
            runRowAction(model, Action.Unmute)
            assertEquals(listOf("mute", "mark-read", "unmute"), service.commands)
            assertEquals(false, model.singleConfirmed.muted)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])

            complete(statusResponse, EmptyIndicators)
            assertEquals(false, model.singleThread.muted)
            assertTrue(model.state.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun anOlderMuteIndicatorResponseDoesNotReleaseANewerUnmuteWrite() {
        val statusResponse = deferred<Indicators>()
        val readReceipt = deferred<ReadState>()
        refreshedModelTest(MuteService()) { service, model ->
            service.statusRead = { statusResponse.await() }
            runRowAction(model, Action.Mute)
            assertEquals(true, model.singleConfirmed.muted)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])

            service.acknowledgeRead = { readReceipt.await() }
            runRowAction(model, Action.Unmute)
            assertEquals(listOf("mute", "mark-read"), service.commands)
            assertEquals(Action.Unmute, model.state.pendingRowActions[CHAT_PERSONAL])

            complete(statusResponse, EmptyIndicators)
            assertEquals(Action.Unmute, model.state.pendingRowActions[CHAT_PERSONAL])
            assertFalse(model.performRowAction(CHAT_PERSONAL, Action.Mute))
            assertEquals(listOf("mute", "mark-read"), service.commands)

            complete(readReceipt, ReadState(CHAT_DATE))
            assertEquals(listOf("mute", "mark-read", "unmute"), service.commands)
            assertEquals(false, model.singleConfirmed.muted)
            model.state.assertRowIdle()
        }
    }

    @Test
    fun unmuteAcknowledgesReadBeforeItsWriteAndRetainsANewerUnreadIntent() {
        val oldStatus = deferred<Indicators>()
        val nextStatus = deferred<Indicators>()
        val readReceipt = deferred<ReadState>()
        var reads = 0
        refreshedModelTest(MuteService(initiallyMuted = true)) { service, model ->
            service.statusRead = { if (++reads == 1) oldStatus.await() else nextStatus.await() }
            refreshIndicators(model)

            service.acknowledgeRead = { readReceipt.await() }
            runRowAction(model, Action.Unmute)
            assertEquals(listOf("mark-read"), service.commands)
            assertEquals(Action.Unmute, model.state.pendingRowActions[CHAT_PERSONAL])
            assertFalse(model.performRowAction(CHAT_PERSONAL, Action.MarkUnread))

            complete(readReceipt, ReadState(CHAT_DATE))
            assertEquals(listOf("mark-read", "unmute"), service.commands)
            assertEquals(false, model.singleConfirmed.muted)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            assertFalse(model.isUnread())

            runRowAction(model, Action.MarkUnread)
            assertEquals(listOf("mark-read", "unmute", "mark-unread"), service.commands)
            assertTrue(model.isUnread())
            complete(oldStatus, EmptyIndicators)
            assertEquals(2, reads)
            assertTrue(model.isUnread())
            assertEquals(Action.MarkUnread, model.state.readIntents[CHAT_PERSONAL]?.action)

            complete(nextStatus, singleUnread)
            assertTrue(model.isUnread())
            model.state.assertRowIdle(checkReadIntents = true)
        }
    }

    @Test
    fun theFirstProjectReadStartsInTheForegroundListScope() {
        var projectReads = 0
        catchUpModelTest(
            setup = {
                projectSnapshotRead = {
                    projectReads++
                    throw httpError(400)
                }
            },
        ) { _, model ->
            model.activityForegroundChanged(false)
            refreshAll(model)
            assertEquals(0, projectReads)

            model.activityForegroundChanged(true)
            runCurrent()
            val state = model.state
            assertEquals(1, projectReads)
            assertEquals(Phase.Failed, state.projectsPhase)
            assertTrue(state.projectList.refreshFailureOrder != null)
        }
    }

    @Test
    fun backgroundingCancelsBothInFlightRequestsAndResumesWithConfirmedContent() =
        refreshedModelTest { service, model ->
            val cached = model.state
            assertFalse(cached.threads.isEmpty())
            val cancelled = mutableSetOf<String>()
            val releaseCancelledIndicator = gate()

            service.listRead = {
                try {
                    awaitCancellation()
                } finally {
                    cancelled.add("list")
                }
            }
            service.statusRead = {
                try {
                    awaitCancellation()
                } finally {
                    cancelled.add("indicators")
                    withContext(NonCancellable) { releaseCancelledIndicator.await() }
                }
            }
            val returnedUnread = mapOf(CHAT_PERSONAL to CHAT_DATE)
            try {
                refreshAll(model)
                model.assertPhases(list = Phase.Loading, indicators = Phase.Loading)

                model.activityForegroundChanged(false)
                runCurrent()
                assertEquals(setOf("list", "indicators"), cancelled)
                assertEquals(cached.threads, model.state.threads)
                assertEquals(cached.indicators, model.state.indicators)

                service.listRead = { EmptyChatEvents }
                service.statusRead = { Indicators(emptyMap(), returnedUnread) }
                model.activityForegroundChanged(true)
                runCurrent()
                assertEquals(Phase.Ready, model.state.listPhase)
                assertEquals(cached.indicators, model.state.indicators)
            } finally {
                releaseCancelledIndicator.complete(Unit)
            }
            runCurrent()
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            assertEquals(cached.threads, model.state.threads)
            assertEquals(returnedUnread, model.state.displayUnreadAt)
        }

    @Test
    fun aCancelledListReadCannotRestoreItsRetryDeadlineAfterReopening() =
        refreshedModelTest { service, model ->
            val obsolete = deferred<ChatEvents>()
            service.listRead = { obsolete.await() }
            refreshList(model)
            assertEquals(Phase.Loading, model.state.listPhase)

            obsolete.completeExceptionally(httpError(503, retryAfterSeconds = 60))
            model.listVisibilityChanged(false)
            service.listRead = { page(projectChatEvent()) }
            model.listVisibilityChanged(true)
            runCurrent()

            assertEquals(Phase.Ready, model.state.listPhase)
            assertTrue(model.state.threads.any { it.id == CHAT_IN_PROJECT })
        }

    @Test
    fun aWriteReadbackFromBeforeBackgroundingCannotDelayTheResumedListRead() =
        refreshedModelTest(ArchiveService()) { service, model ->
            val readbackStarted = gate()
            val readback = gate()
            service.beforeEvents = {
                readbackStarted.complete(Unit)
                readback.await()
            }
            runRowAction(model, Action.Archive)
            assertTrue(readbackStarted.isCompleted)

            model.activityForegroundChanged(false)
            model.activityForegroundChanged(true)
            runCurrent()
            assertEquals(Phase.Loading, model.state.listPhase)
            assertFalse(model.state.confirmedThread(CHAT_PERSONAL).archived)

            service.beforeEvents = {}
            reject(readback, httpError(503, retryAfterSeconds = 60))

            assertEquals(Phase.Ready, model.state.listPhase)
            assertTrue(model.state.confirmedThread(CHAT_PERSONAL).archived)
        }

    @Test
    fun resumingQueuesFreshIndicatorsBehindAnExplicitWriteReadback() {
        val initialUnread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        val updatedUnread = mapOf(CHAT_PERSONAL to "2026-11-14T00:00:00.000Z")
        refreshedModelTest(
            setup = {
                statusRead = { Indicators(emptyMap(), initialUnread) }
                readWrite = { _, _ -> ReadState(CHAT_DATE) }
            },
        ) { service, model ->
            assertEquals(initialUnread, model.state.displayUnreadAt)

            val writeReadback = deferred<Indicators>()
            service.statusRead = { writeReadback.await() }
            runRowAction(model, Action.MarkRead)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)

            model.activityForegroundChanged(false)
            service.statusRead = { Indicators(emptyMap(), updatedUnread) }
            model.activityForegroundChanged(true)
            runCurrent()
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            assertEquals(initialUnread, model.state.displayUnreadAt)

            complete(writeReadback, EmptyIndicators)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            assertEquals(updatedUnread, model.state.displayUnreadAt)
        }
    }

    @Test
    fun hiddenListSupportsExplicitThreadAndSearchCatchUpWithoutAutomaticReads() =
        refreshedModelTest { service, model ->
            model.listVisibilityChanged(false)
            service.listRead = { throw httpError(503, retryAfterSeconds = 60) }
            assertEquals(ThreadResolution.ReadFailed, model.resolveThread(CHAT_IN_PROJECT))
            assertEquals(Phase.Ready, model.state.listPhase)

            service.listRead = { EmptyChatEvents }
            assertEquals(ThreadResolution.Missing, model.resolveThread(CHAT_IN_PROJECT))

            var reads = 0
            service.listRead = {
                reads++
                page(projectChatEvent())
            }
            refreshList(model)
            assertEquals(0, reads)
            assertTrue(model.resolveSearchChats(setOf(CHAT_IN_PROJECT)).isEmpty())
            assertEquals(1, reads)
        }

    @Test
    fun chatListMutationsAndAblySignalsTriggerNotificationReconciliation() {
        val threadId = "11111111-1111-4111-8111-111111111111"
        val projectId = "22222222-2222-4222-8222-222222222222"
        val triggers = mutableListOf<Long>()
        val events =
            mutableListOf(
                1L to
                    chatEventWire(
                        id = "10000000-0000-4000-8000-000000000001",
                        seq = 1L,
                        thread = threadId,
                        kind = "created",
                        title = "Test",
                    ),
            )
        var nextSeq = 1L
        fun appendEvent(id: String, kind: String, extra: String = "") {
            val seq = ++nextSeq
            events +=
                seq to
                    chatEventWire(id = id, seq = seq, thread = threadId, kind = kind, extra = extra)
        }
        val realtime = TestRealtimeService()
        refreshedModelTest(
            realtime = realtime,
            onNotificationsMayBeRead = { triggers += it },
            setup = {
                eventsRead = { since ->
                    val floor = since ?: 0L
                    page(events.filter { it.first > floor }.map { it.second })
                }
                statusRead = { unreadIndicators(threadId, "2026-01-01T00:00:00Z") }
                readWrite = { _, _ -> ReadState("2026-01-02T00:00:00Z") }
                markAllReadWrite = {}
                muteWrite = { _, muted, eventId ->
                    appendEvent(eventId, "sort_touched", ""","muted":$muted""")
                }
                archiveWrite = { _, archived, eventId ->
                    appendEvent(eventId, if (archived) "archived" else "unarchived")
                }
                deleteWrite = { _, eventId -> appendEvent(eventId, "deleted") }
                deleteProjectWrite = { _, _ -> }
                projectSnapshotRead = { singleProjectSnapshot("Project A", projectId) }
            },
        ) { _, model ->
            fun assertImmediate(action: () -> Unit) {
                triggers.clear()
                action()
                assertEquals(listOf(0L), triggers)
            }
            // MarkRead triggers immediate reconcile (0L).
            runRowAction(model, Action.MarkRead, threadId)
            assertTrue(0L in triggers)

            // MarkAllRead triggers immediate reconcile (0L).
            assertImmediate {
                refreshAll(model)
                assertTrue(model.state.canMarkAllRead())
                model.markAllRead()
                runCurrent()
            }
            for (action in listOf(Action.Mute, Action.Archive)) {
                assertImmediate { runRowAction(model, action, threadId) }
            }
            // Undoing Unarchive (re-archiving via undoRequest) also triggers immediate reconcile.
            triggers.clear()
            runRowAction(model, Action.Unarchive, threadId)
            assertTrue(triggers.isEmpty())
            assertImmediate { undoRow(model) }
            assertImmediate { runRowAction(model, Action.Delete, threadId) }
            assertImmediate { deleteProject(model, projectId) }

            // Ably read-cursor invalidation triggers debounced reconcile (350L).
            triggers.clear()
            model.updates.foreground(true)
            runCurrent()
            realtime.invalidate(ChatChanges(readCursor = true))
            runCurrent()
            assertTrue(AndroidNotificationReconciler.ABLY_RECONCILE_DEBOUNCE_MILLIS in triggers)
            model.updates.foreground(false)
            runCurrent()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListRefreshModelTest : ChatListModelTestFixture() {
    @Test
    fun draftIndexDoesNotGateRowsAndKeepsSavesMadeDuringTheRead() {
        val reply = deferred<List<String>>()
        var requests = 0
        catchUpModelTest(
            setup = {
                draftThreadIdsRead = {
                    if (++requests == 1) reply.await() else throw lostResponse("No response")
                }
            },
        ) { _, model ->
            val earlierDetailRead = model.draftIndexRequestVersion
            refreshAll(model)
            assertTrue(model.state.threads.isNotEmpty())
            assertNull(model.state.draftThreadIds)
            refreshAll(model)
            assertEquals(1, requests)

            model.confirmDraftPresence(CHAT_PERSONAL, true)
            model.confirmDraftPresence(CHAT_IN_PROJECT, false)
            model.confirmDraftPresence("opened-thread", true, model.draftIndexRequestVersion)
            complete(reply, listOf(CHAT_IN_PROJECT, "unrelated-thread"))
            model.confirmDraftPresence("unrelated-thread", false, earlierDetailRead)
            val expectedDrafts = setOf(CHAT_PERSONAL, "opened-thread", "unrelated-thread")
            assertEquals(expectedDrafts, model.state.draftThreadIds)

            refreshAll(model)
            assertEquals(2, requests)
            assertEquals(expectedDrafts, model.state.draftThreadIds)
        }
    }

    @Test
    fun listRetriesUseTheDesignScheduleAndResetAfterSuccess() {
        var now = 1_000L
        refreshedModelTest(wallMillis = { now }) { service, model ->
            val cachedRows = model.state.threads
            assertTrue(cachedRows.isNotEmpty())

            val firstAttempt = deferred<ChatEvents>()
            val recovery = deferred<ChatEvents>()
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
            refreshList(model)
            assertEquals(listOf(0L), attempts)
            now++
            reject(firstAttempt, unavailable)
            var notice: Long? = null
            for ((index, time) in retryTimes.withIndex()) {
                val state = model.state
                assertEquals(ChatListReadFailure.Retrying, state.listReadFailure)
                assertEquals(index >= 2, state.listRetryProgressVisible)
                // The list says so on the third failure, and once for the whole streak.
                if (index == 2) notice = checkNotNull(state.listRefreshFailureOrder)
                assertEquals(notice, state.listRefreshFailureOrder)
                assertEquals(cachedRows, state.threads)

                val wait = startedAt + time - testScheduler.currentTime
                assertAtBoundary(wait, index + 1, index + 2) { attempts.size }
            }
            assertEquals(listOf(0L) + retryTimes, attempts)
            assertEquals(Phase.Loading, model.state.listPhase)
            assertTrue(model.state.listRetryProgressVisible)

            complete(recovery, page())
            assertEquals(Phase.Ready, model.state.listPhase)
            assertNull(model.state.listReadFailure)
            assertNull(model.state.listRefreshFailureOrder)
            assertFalse(model.state.listRetryProgressVisible)

            var subsequentAttempts = 0
            service.listRead = {
                if (++subsequentAttempts == 1) throw httpError(503)
                page()
            }
            refreshList(model)
            assertFalse(model.state.listRetryProgressVisible)
            advance(3_000)
            assertEquals(2, subsequentAttempts)
            assertEquals(Phase.Ready, model.state.listPhase)
        }
    }

    @Test
    fun serverDelaysOverrideOnlyTheCurrentListAndIndicatorRetrySlots() {
        var fail = false
        val listAttempts = mutableListOf<Long>()
        val indicatorAttempts = mutableListOf<Long>()
        refreshedModelTest { service, model ->
            val startedAt = testScheduler.currentTime
            service.listRead = {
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
            service.statusRead = {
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
            fail = true
            refreshAll(model)
            assertEquals(listOf(0L), listAttempts)
            assertEquals(listOf(0L), indicatorAttempts)

            assertAtBoundary(1_000, 1, 3) { listAttempts.size }
            assertEquals(listOf(0L, 1_000L, 1_000L), listAttempts)
            assertEquals(listOf(0L), indicatorAttempts)
            assertNotNull(model.state.listRefreshFailureOrder)

            advance(1_000)
            assertEquals(listOf(0L, 2_000L, 2_000L), indicatorAttempts)
            // Only Unread depends on this read, so the inbox does not report it.
            assertNull(model.state.indicatorsRefreshFailureOrder)
            advance(1_999)
            assertEquals(3, listAttempts.size)
            assertEquals(3, indicatorAttempts.size)
            advance(1)
            assertEquals(listOf(0L, 1_000L, 1_000L, 4_000L), listAttempts)
            assertNull(model.state.listRefreshFailureOrder)
            advance(1_000)
            assertEquals(listOf(0L, 2_000L, 2_000L, 5_000L), indicatorAttempts)
        }
    }

    @Test
    fun coldAndStaleEmptyListsKeepRetryingWithoutReportingTheFirstFailure() {
        var now = 1_000L
        val firstAttempt = deferred<ChatEvents>()
        val recovery = deferred<ChatEvents>()
        refreshedModelTest(wallMillis = { now }, setup = { listRead = { EmptyChatEvents } }) {
            service,
            model ->
            val confirmed = model.state
            assertEquals(now, confirmed.confirmedAt)
            assertTrue(confirmed.threads.isEmpty())
            now += 600_001L
            service.listRead = { firstAttempt.await() }
            refreshList(model)
            assertEquals(Phase.Loading, model.state.listPhase)
            service.listRead = { recovery.await() }
            reject(firstAttempt, httpError(503))
            assertEquals(Phase.Failed, model.state.listPhase)
            assertNull(model.state.listRefreshFailureOrder)
            assertTrue(model.state.threads.isEmpty())
            advance(3_000)
            assertEquals(Phase.Loading, model.state.listPhase)
            assertFalse(model.state.listRetryProgressVisible)
            complete(recovery, EmptyChatEvents)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals(now, model.state.confirmedAt)
            assertNull(model.state.listRefreshFailureOrder)
        }
        var attempts = 0
        refreshedModelTest(
            setup = {
                listRead = {
                    when (++attempts) {
                        1 -> throw httpError(503, retryAfterSeconds = 0)
                        2 -> throw httpError(503, retryAfterSeconds = 1)
                        3 -> throw httpError(503)
                    }
                    page()
                }
            },
        ) { _, model ->
            assertEquals(2, attempts)
            assertAtBoundary(1_000, 2, 3) { attempts }
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertNull(model.state.confirmedAt)
            assertFalse(model.state.listRetryProgressVisible)
            advance(6_000)
            assertEquals(4, attempts)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertTrue(model.state.threads.isNotEmpty())
        }
    }

    @Test
    fun endingTheListScopeDiscardsBothServerRetryDeadlines() {
        var attempts = 0
        var indicatorAttempts = 0
        refreshedModelTest(
            setup = {
                val defaultStatus = statusRead
                chatSnapshotRead = { chatSnapshot("https://example.test/archive", null, null) }
                chatArchiveRead = {
                    if (++attempts == 1)
                        throw SignedTransferHttpException(429, retryAfterSeconds = 20)
                    ChatArchive(emptyList())
                }
                statusRead = {
                    if (++indicatorAttempts == 1) throw httpError(503, retryAfterSeconds = 18)
                    defaultStatus()
                }
            },
        ) { _, model ->
            assertEquals(1, attempts)
            assertEquals(1, indicatorAttempts)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)

            advanceTimeBy(1_000)
            model.selectFilter(Filter.Archived)
            model.selectFilter(Filter.Unread)
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(1, indicatorAttempts)
            model.listVisibilityChanged(false)
            assertNull(model.state.listReadFailure)
            assertEquals(Phase.Idle, model.state.indicatorsPhase)

            advanceTimeBy(4_000)
            model.listVisibilityChanged(true)
            runCurrent()
            assertEquals(2, attempts)
            assertEquals(2, indicatorAttempts)
            model.assertPhases(list = Phase.Ready, indicators = Phase.Ready)
            advance(20_000)
            assertEquals(2, attempts)
            assertEquals(2, indicatorAttempts)
        }
    }

    @Test
    fun projectAndIndicatorReadsRecoverIndependentlyAndKeepConfirmedContent() {
        val projectAttempts = mutableListOf<Long>()
        val indicatorAttempts = mutableListOf<Long>()
        var failing = false
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        foregroundModelTest(settle = false) { service, realtime, model ->
            service.projectEventsRead = {
                if (failing) {
                    projectAttempts.add(testScheduler.currentTime)
                    if (projectAttempts.size == 1) throw httpError(429, retryAfterSeconds = 5)
                }
                EmptyProjectEvents
            }
            service.statusRead = {
                if (!failing) Indicators(emptyMap(), unread)
                else {
                    indicatorAttempts.add(testScheduler.currentTime)
                    if (indicatorAttempts.size <= 3) throw lostResponse("No response")
                    EmptyIndicators
                }
            }
            refreshAll(model)
            val confirmed = model.state
            assertNotNull(confirmed.projectsSource)
            assertEquals(unread, confirmed.displayUnreadAt)
            assertFalse(confirmed.threads.isEmpty())

            failing = true
            val start = testScheduler.currentTime
            refreshAll(model)
            realtime.invalidate(ChatChanges(list = true, indicators = true))
            runCurrent()
            advance(2_999)
            assertEquals(listOf(start), projectAttempts)
            assertEquals(listOf(start), indicatorAttempts)
            model.assertPhases(indicators = Phase.Loading, projects = Phase.Loading)
            assertEquals(confirmed.projects, model.state.projects)
            assertEquals(confirmed.threads, model.state.threads)
            assertEquals(unread, model.state.displayUnreadAt)

            advance(1)
            assertEquals(listOf(start, start + 3_000), indicatorAttempts)
            assertEquals(listOf(start), projectAttempts)
            advance(2_000)
            assertEquals(listOf(start, start + 5_000), projectAttempts)
            model.assertPhases(indicators = Phase.Loading, projects = Phase.Ready)
            advance(1_000)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            assertEquals(unread, model.state.displayUnreadAt)
            advance(9_000)
            assertEquals(listOf(0L, 3_000L, 6_000L, 12_000L), indicatorAttempts.map { it - start })
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            assertEquals(emptyMap<String, String>(), model.state.displayUnreadAt)
            assertEquals(listOf(start, start + 5_000), projectAttempts)
        }
    }

    @Test
    fun switchingFiltersKeepsIndicatorBackoffUntilTheFourthAttemptSucceeds() {
        var now = 1_000L
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        val firstAttempt = deferred<Indicators>()
        val unavailable = httpError(503)
        val attempts = mutableListOf<Long>()
        var failing = false
        refreshedModelTest(wallMillis = { now }, setup = { statusRead = { unreadOnly() } }) {
            service,
            model ->
            service.statusRead = {
                if (failing) {
                    attempts.add(testScheduler.currentTime)
                    if (attempts.size == 1) firstAttempt.await()
                    if (attempts.size <= 3) throw unavailable
                }
                unreadOnly()
            }
            assertEquals(unread, model.state.displayUnreadAt)
            val start = testScheduler.currentTime
            failing = true
            now += 600_000L
            refreshIndicators(model)
            now++
            reject(firstAttempt, httpError(503, retryAfterSeconds = 1L))
            assertNull(model.state.indicatorsRefreshFailureOrder)
            advanceTimeBy(500)
            model.selectFilter(Filter.Archived)
            advanceTimeBy(1_500)
            model.selectFilter(Filter.Unread)
            advance(1_999)
            assertEquals(listOf(start, start + 1_000), attempts)
            assertNull(model.state.indicatorsRefreshFailureOrder)
            advance(1)
            assertNotNull(model.state.indicatorsRefreshFailureOrder)
            assertEquals(unread, model.state.displayUnreadAt)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            model.selectFilter(Filter.Muted)
            advance(2_999)
            assertEquals(3, attempts.size)
            advance(1)
            assertEquals(listOf(start, start + 1_000, start + 4_000, start + 7_000), attempts)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            assertNull(model.state.indicatorsRefreshFailureOrder)
        }
    }

    @Test
    fun retryFromTheNoticeReadsAtOnceAndReportsTheNextFailure() {
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        var listAttempts = 0
        var indicatorAttempts = 0
        var failing = false
        refreshedModelTest(
            setup = {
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
            },
        ) { _, model ->
            model.selectFilter(Filter.Unread)
            failing = true
            refreshAll(model)
            advance(6_000)
            assertEquals(3, listAttempts)
            assertEquals(3, indicatorAttempts)
            val list = checkNotNull(model.state.listRefreshFailureOrder)
            val indicators = checkNotNull(model.state.indicatorsRefreshFailureOrder)
            model.dismissListRefreshFailure(list)
            model.dismissListRefreshFailure(indicators)

            model.retryListReads()
            runCurrent()
            assertEquals(4, listAttempts)
            assertEquals(4, indicatorAttempts)
            assertTrue(checkNotNull(model.state.listRefreshFailureOrder) > list)
            assertTrue(checkNotNull(model.state.indicatorsRefreshFailureOrder) > indicators)

            failing = false
            model.retryListReads()
            runCurrent()
            model.assertPhases(list = Phase.Ready, indicators = Phase.Ready)
            assertNull(model.state.listRefreshFailureOrder)
            assertNull(model.state.indicatorsRefreshFailureOrder)
        }
    }

    @Test
    fun reopeningTheListRestartsBackoffAndKeepsConfirmedUnread() {
        var listAttempts = 0
        var indicatorAttempts = 0
        var failing = false
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        refreshedModelTest(
            setup = {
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
            },
        ) { _, model ->
            failing = true
            refreshAll(model)
            advance(6_000)
            assertEquals(3, listAttempts)
            assertEquals(3, indicatorAttempts)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            assertTrue(model.state.listRetryProgressVisible)
            assertNotNull(model.state.listRefreshFailureOrder)
            model.listVisibilityChanged(false)
            advance(60_000)
            assertEquals(3, listAttempts)
            assertEquals(3, indicatorAttempts)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            assertFalse(model.state.listRetryProgressVisible)
            assertNull(model.state.listRefreshFailureOrder)
            assertEquals(unread, model.state.displayUnreadAt)

            model.listVisibilityChanged(true)
            runCurrent()
            assertEquals(4, listAttempts)
            assertEquals(4, indicatorAttempts)
            assertFalse(model.state.listRetryProgressVisible)
            assertNull(model.state.listRefreshFailureOrder)
            assertEquals(unread, model.state.displayUnreadAt)
            failing = false
            advance(3_000)
            model.assertPhases(list = Phase.Ready, indicators = Phase.Ready)
        }
    }

    @Test
    fun rowWriteVerificationDoesNotWaitForBackgroundIndicatorRetry() {
        var now = 1_000L
        val verification = deferred<Indicators>()
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        var attempts = 0
        refreshedModelTest(
            wallMillis = { now },
            setup = {
                statusRead = {
                    when (++attempts) {
                        1 -> Indicators(emptyMap(), unread)
                        2 -> throw httpError(503)
                        else -> verification.await()
                    }
                }
                readWrite = { _, _ -> ReadState(CHAT_DATE) }
            },
        ) { _, model ->
            assertTrue(model.isUnread())
            now += 600_001L
            refreshIndicators(model)
            assertEquals(2, attempts)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)

            runRowAction(model, Action.MarkRead)
            assertEquals(3, attempts)
            complete(verification, EmptyIndicators)
            assertFalse(model.isUnread())
            assertNull(model.state.failedRowAction)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            advance(6_000)
            assertEquals(3, attempts)
        }
    }

    @Test
    fun listRetriesContinueAcrossFilterChangesAndStopOnAccessFailure() {
        val first = deferred<ChatEvents>()
        refreshedModelTest { service, model ->
            val unavailable = httpError(503)
            service.listRead = { first.await() }
            refreshList(model)
            assertEquals(Phase.Loading, model.state.listPhase)
            model.selectFilter(Filter.Unread)
            model.selectFilter(Filter.Inbox)
            var attempts = 1
            service.listRead = {
                attempts++
                throw unavailable
            }
            reject(first, unavailable)
            advance(5_999)
            assertFalse(model.state.listRetryProgressVisible)
            advance(1)
            assertEquals(3, attempts)
            assertTrue(model.state.listRetryProgressVisible)
            model.selectFilter(Filter.Archived)
            assertTrue(model.state.listRetryProgressVisible)
            service.listRead = {
                attempts++
                page()
            }
            advance(6_000)
            assertEquals(4, attempts)
            assertEquals(Filter.Archived, model.state.filter)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertFalse(model.state.listRetryProgressVisible)
        }
        refreshedModelTest { service, model ->
            var attempts = 0
            service.listRead = { throw httpError(if (++attempts <= 3) 503 else 403) }
            refreshList(model)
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
    fun reconnectRetainsTrailingListDemandAndDoesNotBlockProjectsOrIndicators() {
        val events = mutableListOf(chatEventWire())
        val olderRead = gate()
        var listReads = 0
        var projectReads = 0
        var indicatorReads = 0
        foregroundModelTest(
            setup = {
                listRead = {
                    listReads++
                    page(events)
                }
                statusRead = {
                    indicatorReads++
                    EmptyIndicators
                }
                projectEventsRead = {
                    projectReads++
                    EmptyProjectEvents
                }
            },
        ) { source, realtime, model ->
            val initialList = listReads
            val initialProjects = projectReads
            val initialIndicators = indicatorReads
            source.listRead = {
                listReads++
                val captured = page(events)
                if (listReads == initialList + 1) olderRead.await()
                captured
            }
            refreshList(model)

            events.add(renamedEvent(18, "Seen after reconnect", AltEventId))
            realtime.invalidate()
            refreshAll(model)
            assertEquals(initialList + 1, listReads)
            assertTrue(projectReads > initialProjects)
            assertTrue(indicatorReads > initialIndicators)

            release(olderRead, settle = true)
            assertEquals(initialList + 2, listReads)
            assertEquals("Seen after reconnect", model.singleThread.title)
        }
    }

    @Test
    fun heldListDoesNotBlockMetadataStatusRefreshAndItsFailureCanRetry() {
        val response = deferred<ChatEvents>()
        refreshedModelTest(setup = { listRead = { response.await() } }) { service, model ->
            try {
                assertEquals(Phase.Loading, model.state.listPhase)
                assertEquals(IndicatorValue.UNREAD, model.state.indicatorOf())
                service.statusRead = { activeIndicators() }
                refreshIndicators(model)
                assertEquals(IndicatorValue.ACTIVE, model.state.indicatorOf())
                service.statusRead = { throw IOException("offline") }
                refreshIndicators(model)
                assertEquals(Phase.Failed, model.state.indicatorsPhase)
                assertEquals(IndicatorValue.ACTIVE, model.state.indicatorOf())
                reject(response, IOException("offline"), settle = true)
                assertEquals(Phase.Failed, model.state.listPhase)
                assertNull(model.state.confirmedAt)
                service.listRead = { page() }
                refreshList(model, settle = true)
                assertEquals("Personal chat", model.singleThread.title)
                assertEquals(Phase.Ready, model.state.listPhase)
            } finally {
                response.complete(page())
            }
        }
    }

    @Test
    fun unchangedRefreshRenewsTimeAndRetriesUnsavedRows() = runTest {
        val root = temporary.newFolder()
        val cache = testCache(root)
        val disk = testCache(root)
        var confirmedAt = 10_000L
        val service = Service()
        withRefreshedModel(
            service,
            settle = true,
            chatCache = cache,
            wallMillis = { confirmedAt },
        ) { model ->
            val initial = model.state
            assertEquals(Phase.Ready, initial.listPhase)
            execute(
                root,
                "CREATE TRIGGER fail_chat_write BEFORE INSERT ON chat_scopes BEGIN SELECT RAISE(ABORT, 'disk failure fixture'); END",
            )
            confirmedAt += 1_000L
            refreshAll(model, settle = true)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals(confirmedAt, model.state.confirmedAt)
            assertSame(initial.threads, model.state.threads)
            assertSame(initial.threadsByRecency, model.state.threadsByRecency)
            disk.withLease { assertEquals(confirmedAt, it.load()?.confirmedAt) }
            service.listRead = { page(renamedEvent(23, "Updated", AltEventId)) }
            refreshList(model, settle = true)
            val unsaved = model.state
            assertEquals(Phase.Ready, unsaved.listPhase)
            assertEquals("Updated", unsaved.threads.single().title)
            disk.withLease { assertEquals("Personal chat", it.savedChatTitle()) }
            execute(root, "DROP TRIGGER fail_chat_write")
            service.listRead = { EmptyChatEvents }
            confirmedAt += 1_000L
            refreshList(model, settle = true)
            assertSame(unsaved.threads, model.state.threads)
            assertEquals(confirmedAt, model.state.confirmedAt)
            disk.withLease {
                assertEquals(23L, checkNotNull(it.load()).checkpoint.cursor.seqId)
                assertEquals("Updated", it.savedChatTitle())
            }
        }
    }

    @Test
    fun cacheStartupUsesNewerStoredCheckpointAndToleratesFirstWriteFailure() = runTest {
        val cache = testCache()
        val checkpoint = checkpointOf(page(chatEventWire(seq = 23, title = "Newer on disk")))
        cache.withLease { it.save(checkpoint, 1234) }
        withCatchUpModel(Service(), chatCache = cache) { model ->
            refreshList(model, settle = true)
            val state = model.state
            assertEquals(Phase.Ready, state.listPhase)
            assertEquals(listOf("Newer on disk"), state.threads.map { it.title })
            assertEquals(1234L, state.confirmedAt)
        }
        val blocked = testCache(temporary.newFile())
        withRefreshedModel(
            Service(),
            settle = true,
            chatCache = blocked,
            onFailure = { fail("Cache failure must not retire the workspace") },
        ) { model ->
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals("Personal chat", model.singleThread.title)
            assertEquals(ChatListSource.Network, model.state.source)
        }
    }

    @Test
    fun backgroundRebaseYieldsToNewerReadsAndPreservesPendingMutationConfirmation() = runTest {
        val store = ViewModelStore()
        val superseded = deferred<ChatSnapshot>()
        val current = deferred<ChatSnapshot>()
        val renameEventId = deferred<String>()
        val renameResponse = gate()
        val checkpoint =
            checkpointOf(
                page(
                    listOf(chatEventWire(seq = 1)) + (2L..101L).map { renamedEvent(it, "Cached") },
                ),
            )
        val row = replayChats(checkpoint).single()
        val oldSnapshot = chatSnapshot("https://fixture.test/old", seqId(103), 103)
        val newSnapshot = chatSnapshot("https://fixture.test/new", seqId(105), 105)
        var snapshotReads = 0
        val service =
            Service().apply {
                chatSnapshotRead = {
                    if (++snapshotReads == 1) withContext(NonCancellable) { superseded.await() }
                    else current.await()
                }
                chatArchiveRead = { url ->
                    val title = if (url == oldSnapshot.url) "Superseded" else "Other device"
                    ChatArchive(listOf(row.copy(title = title)))
                }
                renameWrite = { _, _, eventId ->
                    renameEventId.complete(eventId)
                    renameResponse.await()
                }
                eventsRead = { since ->
                    when (since) {
                        101L -> page(renamedEvent(102, "First increment"))
                        102L -> page(renamedEvent(103, "Newest"))
                        103L ->
                            if (renameEventId.isCompleted)
                                page(
                                    renamedEvent(104, "Local rename", renameEventId.await()),
                                    renamedEvent(105, "Other device"),
                                )
                            else EmptyChatEvents
                        105L -> EmptyChatEvents
                        else -> error("Unexpected cursor $since")
                    }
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
            refreshAll(model)
            assertEquals(1, snapshotReads)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals("First increment", model.singleThread.title)

            refreshList(model)
            assertEquals(2, snapshotReads)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals("Newest", model.singleThread.title)
            complete(superseded, oldSnapshot)
            assertEquals("Newest", model.singleThread.title)

            model.renameThread(CHAT_PERSONAL, "Local rename")
            runCurrent()
            assertTrue(renameEventId.isCompleted)
            complete(current, newSnapshot)
            assertEquals("Newest", model.singleThread.title)

            release(renameResponse, settle = true)
            assertNull(model.state.failedRowAction)
            assertEquals("Other device", model.singleThread.title)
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
        val entered = gate()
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
            assertEquals(Phase.Loading, model.state.listPhase)
            assertNull(model.state.source)
            assertTrue(model.state.threads.isEmpty())
            release.countDown()
            val published = model.uiState.first { it.listPhase == Phase.Ready }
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
}

internal class ChatListDraftIdsUnitTest {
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
}
