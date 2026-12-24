@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.advanceAndRun
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ChatSnapshotVariant1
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
import ai.okou.android.api.generated.ReorderProjectRequest
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatListFilter as Filter
import ai.okou.android.chat.ChatReadPhase as Phase
import ai.okou.android.chat.ChatRowAction as Action
import ai.okou.android.chatEventWire
import ai.okou.android.testConfirmedChat
import ai.okou.android.testModel
import ai.okou.android.withTestMain
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

internal val ChatListUiState.failedRowAction
    get() = rowActionFailures.lastOrNull()
internal const val AltEventId = "77777777-7777-4777-8777-777777777777"
internal const val SortEventId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
internal val bothChats = listOf(CHAT_PERSONAL, CHAT_IN_PROJECT)
internal val TestJson = Json { ignoreUnknownKeys = true }
internal val EmptyIndicators = Indicators(emptyMap(), emptyMap())
internal val EmptyChatEvents = ChatEvents(emptyList(), false)
internal val EmptyProjectEvents = ProjectEvents(emptyList(), false)
internal val EmptyChatSnapshot =
    TestJson.decodeFromString<ChatSnapshot>(
        """{"chatThreads":[],"latestEventId":null,"latestSeqId":null}""",
    )
internal val EmptyProjectSnapshot =
    TestJson.decodeFromString<ProjectSnapshot>(
        """{"projects":[],"latestEventId":null,"latestSeqId":0}""",
    )

internal fun unreadOnly() = Indicators(emptyMap(), mapOf(CHAT_PERSONAL to CHAT_DATE))

internal fun activeIndicators(thread: String = CHAT_PERSONAL) =
    Indicators(mapOf(thread to IndicatorValue.ACTIVE), emptyMap())

internal fun confirmedProject(
    name: String = "Research",
    id: String = CHAT_PROJECT,
    sortOrder: String? = null,
) = ConfirmedProject(id, name, CHAT_DATE, CHAT_DATE, sortOrder)

internal fun confirmedChat(
    id: String = CHAT_PERSONAL,
    title: String = "Personal",
    pinnedAt: String? = null,
    pinOrder: String? = null,
) = testConfirmedChat(id = id, title = title, pinnedAt = pinnedAt, pinOrder = pinOrder)

internal fun chatSnapshot(
    url: String = "https://fixture.test/archive",
    eventId: String? = HISTORY_LAST_EVENT,
    seqId: Long? = 18,
) = ChatSnapshotVariant1(url, 60, eventId, seqId)

internal fun lostResponse(message: String = "Response lost") =
    ApiFailure.Network(IOException(message))

internal fun connectFailure(message: String? = null) =
    ApiFailure.Network(if (message == null) ConnectException() else ConnectException(message))

internal fun seqId(seq: Long) = "${seq.toString().padStart(8, '0')}-0000-4000-8000-000000000000"

internal fun renamedEvent(
    seq: Long,
    title: String,
    id: String = seqId(seq),
    thread: String = CHAT_PERSONAL,
) = chatEventWire(id = id, seq = seq, thread = thread, kind = "renamed", title = title)

internal fun mutedEvent(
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

internal fun deletedEvent(seq: Long, id: String = seqId(seq), thread: String = CHAT_PERSONAL) =
    chatEventWire(id = id, seq = seq, thread = thread, kind = "deleted")

internal fun archiveEvent(
    seq: Long,
    archived: Boolean = true,
    id: String = seqId(seq),
    thread: String = CHAT_PERSONAL,
) = chatEventWire(id, seq, thread, if (archived) "archived" else "unarchived")

internal fun pinEvent(
    id: String,
    seq: Long,
    thread: String = CHAT_PERSONAL,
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

internal fun projectMemberEvent(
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

internal fun checkpointOf(events: ChatEvents) =
    ChatCheckpoint(
        ChatArchive(emptyList()),
        ChatCursor(),
        events.events,
        events.events.last().cursor(),
    )

internal fun projectItem(name: String = "Research", id: String = CHAT_PROJECT) =
    ProjectSnapshotVariant1ProjectsItem(id, name, CHAT_DATE, CHAT_DATE)

internal fun projectEvents(vararg items: ProjectEventsEventsItem) =
    ProjectEvents(items.toList(), false)

internal fun singleProjectSnapshot(
    name: String = "Research",
) = ProjectSnapshotVariant1(listOf(projectItem(name)), null, 0)

internal fun laterChatEvent(id: String = AltEventId) =
    chatEventWire(id = id, seq = 18, thread = CHAT_IN_PROJECT)
        .replace(CHAT_DATE, "2026-11-14T00:00:00.000Z")

internal fun TestScope.step(settle: Boolean) = if (settle) advanceUntilIdle() else runCurrent()

internal fun gate() = CompletableDeferred<Unit>()

internal fun <T> deferred() = CompletableDeferred<T>()

internal class RequestQueue<T> {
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

internal fun TestScope.release(gate: CompletableDeferred<Unit>, settle: Boolean = false) =
    gate.complete(Unit).also { step(settle) }

internal fun <T> TestScope.complete(
    deferred: CompletableDeferred<T>,
    value: T,
    settle: Boolean = false,
) = deferred.complete(value).also { step(settle) }

internal fun TestScope.reject(
    deferred: CompletableDeferred<*>,
    error: Throwable,
    settle: Boolean = false,
) = deferred.completeExceptionally(error).also { step(settle) }

internal fun TestScope.refreshAll(model: ChatListModel, settle: Boolean = false) =
    model.refresh().also { step(settle) }

internal fun TestScope.deleteProject(
    model: ChatListModel,
    projectId: String = CHAT_PROJECT,
    settle: Boolean = false,
) = model.deleteProject(projectId).also { step(settle) }

internal fun TestScope.renameThread(model: ChatListModel, title: String) =
    model.renameThread(CHAT_PERSONAL, title).also { runCurrent() }

internal fun TestScope.renameProject(
    model: ChatListModel,
    name: String,
    projectId: String = CHAT_PROJECT,
    settle: Boolean = false,
) = model.renameProject(projectId, name).also { step(settle) }

internal fun TestScope.moveThread(model: ChatListModel, threadId: String, projectId: String?) =
    assertTrue(model.moveThreadToProject(threadId, projectId)).also { runCurrent() }

internal fun TestScope.undoRow(
    model: ChatListModel,
    undo: ChatRowUndo = checkNotNull(model.state.rowUndo),
    settle: Boolean = false,
) = assertTrue(model.undoRowAction(undo)).also { step(settle) }

internal val ChatListModel.state
    get() = uiState.value
internal val ChatListModel.singleThread
    get() = state.threads.single()
internal val ChatListModel.singleConfirmed
    get() = state.confirmedThreads.single()
internal val ChatListModel.singleProject
    get() = state.projects.single()

internal fun ChatListModel.isUnread(threadId: String = CHAT_PERSONAL) = state.isUnread(threadId)

internal fun ChatListModel.assertPhases(
    list: Phase? = null,
    indicators: Phase? = null,
    projects: Phase? = null,
) {
    if (list != null) assertEquals(list, state.listPhase)
    if (indicators != null) assertEquals(indicators, state.indicatorsPhase)
    if (projects != null) assertEquals(projects, state.projectsPhase)
}

internal fun ChatListUiState.thread(id: String) = threads.single { it.id == id }

internal fun ChatListUiState.confirmedThread(id: String) = confirmedThreads.single { it.id == id }

internal fun ChatListUiState.threadIds() = threads.map { it.id }

internal val ChatListUiState.projectIds
    get() = projects.map { it.id }

internal fun ChatListUiState.indicatorOf(threadId: String = CHAT_PERSONAL) =
    indicators?.threads?.get(threadId)

internal fun ChatListUiState.group(projectId: String? = null) =
    chatListGroups(this).single { it.projectId == projectId }

internal fun ChatListUiState.groupThreadIds(filter: Filter = this.filter) =
    chatListGroups(this, filter).flatMap { it.threads }.map { it.id }

internal fun ChatListUiState.singleGroupIds(filter: Filter? = null) =
    (if (filter == null) chatListGroups(this) else chatListGroups(this, filter))
        .single()
        .threads
        .map { it.id }

internal fun ChatListUiState.archivedProjectIds() =
    chatListGroups(this, Filter.Archived).mapNotNull { it.project?.id }

internal fun ChatListUiState.assertRowIdle(
    checkUndo: Boolean = false,
    checkFailed: Boolean = true,
    checkReadIntents: Boolean = false,
) {
    assertTrue(pendingRowActions.isEmpty())
    if (checkFailed) assertNull(failedRowAction)
    if (checkUndo) assertNull(rowUndo)
    if (checkReadIntents) assertTrue(readIntents.isEmpty())
}

internal fun ChatListUiState.assertProjectRenameRejected(eventId: String) =
    assertEquals(ProjectRenameRejection(CHAT_PROJECT, eventId), projectRenameRejection)

internal suspend fun ChatListCache.savedChatTitle() =
    replayChats(checkNotNull(load()).checkpoint).single().title

internal suspend fun ProjectListCache.savedProjectName() =
    replayProjects(checkNotNull(loadProjects()).checkpoint).single().name

internal fun ChatListUiState.actionsFor(threadId: String, projectId: String? = null) =
    group(projectId).let { g ->
        val row = g.threads.single { it.id == threadId }
        rowActions(row, g, g.threads.indexOf(row))
    }

/** Pure in-memory list/project/unread cache for list-only tests without Room or SQLite. */
internal class InMemoryChatListCache(initialEpoch: Long = 1L) : ChatListCache, ProjectListCache {
    private var epoch = initialEpoch
    var chats: CachedChats? = null
    var projects: CachedProjects? = null
    var unread: CachedUnread? = null
    var failChatSaves = false
    var failProjectSaves = false
    var failUnreadSaves = false

    override val databaseEpoch: Long
        get() = epoch

    override suspend fun load(): CachedChats? = chats

    suspend fun save(checkpoint: ChatCheckpoint, confirmedAt: Long): Boolean =
        saveWithEpoch(checkpoint, confirmedAt) != null

    override suspend fun saveWithEpoch(checkpoint: ChatCheckpoint, confirmedAt: Long): Long? {
        checkpoint.validate()
        require(confirmedAt > 0)
        if (failChatSaves) return null
        val existing = chats
        if (existing != null && existing.checkpoint.cursor.seqId > checkpoint.cursor.seqId) {
            return null
        }
        chats = CachedChats(checkpoint, confirmedAt, epoch)
        return epoch
    }

    override suspend fun renewChatConfirmation(saved: CachedChats) {
        val existing = chats ?: return
        if (
            existing.checkpoint.snapshotCursor == saved.checkpoint.snapshotCursor &&
                existing.checkpoint.cursor.seqId == saved.checkpoint.cursor.seqId
        ) {
            chats = existing.copy(confirmedAt = saved.confirmedAt)
        }
    }

    override suspend fun loadUnread(): CachedUnread? = unread

    override suspend fun saveUnread(snapshot: CachedUnread): Boolean {
        if (failUnreadSaves) return false
        unread = snapshot
        return true
    }

    override suspend fun loadProjects(): CachedProjects? = projects

    suspend fun saveProjects(checkpoint: ProjectCheckpoint, confirmedAt: Long): Boolean =
        saveProjectsWithEpoch(checkpoint, confirmedAt) != null

    override suspend fun saveProjectsWithEpoch(
        checkpoint: ProjectCheckpoint,
        confirmedAt: Long,
    ): Long? {
        checkpoint.validate()
        require(confirmedAt > 0)
        if (failProjectSaves) return null
        val existing = projects
        if (existing != null && existing.checkpoint.cursor.seqId > checkpoint.cursor.seqId) {
            return null
        }
        projects =
            CachedProjects(
                checkpoint = checkpoint,
                confirmedAt = confirmedAt,
                hasArchiveMetadata = true,
                rows = replayProjects(checkpoint),
                databaseEpoch = epoch,
            )
        return epoch
    }

    suspend fun saveProjectCheckpoint(
        project: ConfirmedProject,
        confirmedAt: Long = 100,
        eventId: String? = null,
        seqId: Long = 0,
    ) {
        assertTrue(
            saveProjects(
                ProjectCheckpoint(ProjectArchive(listOf(project), eventId, seqId)),
                confirmedAt,
            ),
        )
    }
}

/** Pure list/project service stub without history, warming, or composer endpoints. */
internal open class FakeChatListService : ChatListService {
    var listRead: suspend () -> ChatEvents = {
        TestJson.decodeFromString("""{"events":[${chatEventWire()}],"hasMore":false}""")
    }
    var statusRead: suspend () -> Indicators = {
        Indicators(mapOf(CHAT_PERSONAL to IndicatorValue.UNREAD), emptyMap())
    }
    var eventsRead: (suspend (Long?) -> ChatEvents)? = null
    var detailRead: (suspend (String) -> ThreadDetail)? = null
    var chatSnapshotRead: (suspend () -> ChatSnapshot)? = null
    var chatArchiveRead: (suspend (String) -> ChatArchive)? = null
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

    suspend fun readThreadDetail(threadId: String): ThreadDetail =
        detailRead?.invoke(threadId) ?: error("Unexpected thread detail")

    override suspend fun chatSnapshot() = chatSnapshotRead?.invoke() ?: EmptyChatSnapshot

    override suspend fun chatArchive(url: String) =
        chatArchiveRead?.invoke(url) ?: error("Unexpected archive request")

    override suspend fun chatEvents(since: Long?) = eventsRead?.invoke(since) ?: listRead()

    override suspend fun indicators() = statusRead()

    override suspend fun markRead(threadId: String, throughEventId: String?) =
        readWrite?.invoke(threadId, throughEventId) ?: error("Unexpected mark read")

    override suspend fun markUnread(threadId: String) =
        unreadWrite?.invoke(threadId) ?: error("Unexpected mark unread")

    override suspend fun markAllRead() =
        markAllReadWrite?.invoke() ?: error("Unexpected mark all read")

    override suspend fun renameThread(threadId: String, title: String, eventId: String) =
        renameWrite?.invoke(threadId, title, eventId) ?: error("Unexpected rename")

    override suspend fun deleteThread(threadId: String, eventId: String) =
        deleteWrite?.invoke(threadId, eventId) ?: error("Unexpected deletion")

    override suspend fun setArchived(threadId: String, archived: Boolean, eventId: String) =
        archiveWrite?.invoke(threadId, archived, eventId) ?: error("Unexpected archive change")

    override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) =
        muteWrite?.invoke(threadId, muted, eventId) ?: error("Unexpected mute change")

    override suspend fun setPinned(threadId: String, pinOrder: String?, eventId: String) =
        pinWrite?.invoke(threadId, pinOrder, eventId) ?: error("Unexpected pin change")

    override suspend fun reorderPinnedThread(threadId: String, pinOrder: String, eventId: String) =
        pinReorderWrite?.invoke(threadId, pinOrder, eventId) ?: error("Unexpected pin reorder")

    override suspend fun setThreadModel(threadId: String, request: SetThreadModelRequest): Unit =
        error("Unexpected model change")

    override suspend fun projectSnapshot() = projectSnapshotRead?.invoke() ?: EmptyProjectSnapshot

    override suspend fun projectArchive(url: String): ProjectArchive =
        error("Unexpected archive request")

    override suspend fun projectEvents(since: Long) =
        projectEventsRead?.invoke(since) ?: EmptyProjectEvents

    override suspend fun createProject(projectId: String, name: String, fromThreadId: String?) =
        createProjectWrite?.invoke(projectId, name, fromThreadId)
            ?: error("Unexpected Project creation")

    override suspend fun projectDetail(projectId: String) =
        projectDetailRead?.invoke(projectId) ?: error("Unexpected Project lookup")

    override suspend fun renameProject(
        projectId: String,
        name: String,
        eventId: String,
    ): ConfirmedProject = error("Unexpected Project rename")

    override suspend fun setProjectArchived(
        projectId: String,
        archived: Boolean,
        eventId: String,
    ): Unit = error("Unexpected Project archive change")

    override suspend fun reorderProject(projectId: String, request: ReorderProjectRequest): Unit =
        error("Unexpected Project reorder")

    override suspend fun moveThreadToProject(
        threadId: String,
        projectId: String?,
        eventId: String,
    ): Unit = error("Unexpected Project move")

    override suspend fun deleteProject(projectId: String, eventId: String) =
        deleteProjectWrite?.invoke(projectId, eventId) ?: error("Unexpected Project deletion")
}

/** Pure list-only test fixture without Room, workspace history, warming, or realtime owners. */
internal abstract class ChatListTestFixture {
    protected lateinit var listCache: InMemoryChatListCache
        private set

    protected val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
    protected val json = TestJson
    protected val readIndicators = EmptyIndicators

    protected fun page(seq: Long = 17) =
        json.decodeFromString<ChatEvents>(
            """{"events":[${chatEventWire(seq = seq)}],"hasMore":false}""",
        )

    protected fun page(events: List<String>) =
        json.decodeFromString<ChatEvents>(
            """{"events":[${events.joinToString(",")}],"hasMore":false}""",
        )

    protected fun page(first: String, vararg rest: String) = page(listOf(first) + rest)

    protected open inner class Service : FakeChatListService()

    protected fun TestScope.assertAtBoundary(
        ms: Long,
        before: Int,
        after: Int? = null,
        count: () -> Int,
    ) {
        advanceAndRun(ms - 1)
        assertEquals(before, count())
        advanceAndRun(1)
        if (after != null) assertEquals(after, count())
    }

    protected inner class ArchiveService : Service() {
        private val events =
            mutableListOf(
                17L to chatEventWire(),
                18L to
                    chatEventWire(
                        id = AltEventId,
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
            events.add(seq to archiveEvent(seq, archived, eventId, threadId))
            if (!archived) afterUnarchive()
        }
    }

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

    protected fun TestScope.createListModel(
        store: ViewModelStore,
        service: ChatListService,
        cache: InMemoryChatListCache,
        dispatcher: CoroutineDispatcher,
        workspace: WorkspaceIdentity = identity,
        authorized: () -> Boolean = { true },
        wallMillis: () -> Long = System::currentTimeMillis,
        onFailure: (Exception) -> Unit = {},
        onNotificationsMayBeRead: ((Long) -> Unit)? = null,
        automaticReadSubmission: (String) -> Job? = { null },
        stopAutomaticRead: (String) -> Unit = {},
        readDetail: suspend (String) -> ThreadDetail? = {
            (service as? FakeChatListService)?.readThreadDetail(it)
                ?: error("Unexpected thread detail")
        },
        onDeleted: (String) -> Unit = {},
        draftReadOrder: () -> Long = ChatDraftOrder::current,
    ): ChatListModel =
        store.testModel {
            listOnlyModel(
                service = service,
                cache = cache,
                projectCache = cache,
                identity = workspace,
                dispatcher = dispatcher,
                readDetail = readDetail,
                authorized = authorized,
                monotonicMillis = { testScheduler.currentTime },
                wallMillis = wallMillis,
                onFailure = onFailure,
                onNotificationsMayBeRead = onNotificationsMayBeRead,
                automaticReadSubmission = automaticReadSubmission,
                stopAutomaticRead = stopAutomaticRead,
                onDeleted = onDeleted,
                draftReadOrder = draftReadOrder,
            )
        }

    internal suspend fun TestScope.withMainDispatcher(
        vararg stores: ViewModelStore,
        onFinally: suspend () -> Unit = {},
        afterClear: suspend () -> Unit = {},
        block: suspend (TestDispatcher) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        withTestMain(dispatcher) {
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
        }
    }

    protected suspend fun TestScope.withCatchUpModel(
        service: ChatListService,
        authorized: () -> Boolean = { true },
        cache: InMemoryChatListCache? = null,
        wallMillis: () -> Long = System::currentTimeMillis,
        onNotificationsMayBeRead: ((Long) -> Unit)? = null,
        onFailure: (Exception) -> Unit = {},
        automaticReadSubmission: (String) -> Job? = { null },
        stopAutomaticRead: (String) -> Unit = {},
        readDetail: suspend (String) -> ThreadDetail? = {
            (service as? FakeChatListService)?.readThreadDetail(it)
                ?: error("Unexpected thread detail")
        },
        onDeleted: (String) -> Unit = {},
        draftReadOrder: () -> Long = ChatDraftOrder::current,
        exercise: suspend (ChatListModel) -> Unit,
    ) {
        val store = ViewModelStore()
        withMainDispatcher(store) { dispatcher ->
            listCache = cache ?: InMemoryChatListCache()
            val model =
                createListModel(
                    store = store,
                    service = service,
                    cache = listCache,
                    dispatcher = dispatcher,
                    authorized = authorized,
                    wallMillis = wallMillis,
                    onFailure = onFailure,
                    onNotificationsMayBeRead = onNotificationsMayBeRead,
                    automaticReadSubmission = automaticReadSubmission,
                    stopAutomaticRead = stopAutomaticRead,
                    readDetail = readDetail,
                    onDeleted = onDeleted,
                    draftReadOrder = draftReadOrder,
                )
            exercise(model)
        }
    }

    internal suspend fun TestScope.withRefreshedModel(
        service: ChatListService,
        settle: Boolean = false,
        authorized: () -> Boolean = { true },
        cache: InMemoryChatListCache? = null,
        wallMillis: () -> Long = System::currentTimeMillis,
        onNotificationsMayBeRead: ((Long) -> Unit)? = null,
        onFailure: (Exception) -> Unit = {},
        automaticReadSubmission: (String) -> Job? = { null },
        stopAutomaticRead: (String) -> Unit = {},
        readDetail: suspend (String) -> ThreadDetail? = {
            (service as? FakeChatListService)?.readThreadDetail(it)
                ?: error("Unexpected thread detail")
        },
        onDeleted: (String) -> Unit = {},
        draftReadOrder: () -> Long = ChatDraftOrder::current,
        exercise: suspend (ChatListModel) -> Unit,
    ) =
        withCatchUpModel(
            service = service,
            authorized = authorized,
            cache = cache,
            wallMillis = wallMillis,
            onNotificationsMayBeRead = onNotificationsMayBeRead,
            onFailure = onFailure,
            automaticReadSubmission = automaticReadSubmission,
            stopAutomaticRead = stopAutomaticRead,
            readDetail = readDetail,
            onDeleted = onDeleted,
            draftReadOrder = draftReadOrder,
        ) { model ->
            model.refresh()
            if (settle) advanceUntilIdle() else runCurrent()
            exercise(model)
        }

    protected fun <S : ChatListService> refreshedModelTest(
        service: S,
        settle: Boolean = false,
        authorized: () -> Boolean = { true },
        cache: InMemoryChatListCache? = null,
        wallMillis: () -> Long = System::currentTimeMillis,
        onNotificationsMayBeRead: ((Long) -> Unit)? = null,
        onFailure: (Exception) -> Unit = {},
        draftReadOrder: () -> Long = ChatDraftOrder::current,
        exercise: suspend TestScope.(S, ChatListModel) -> Unit,
    ) = runTest {
        withRefreshedModel(
            service = service,
            settle = settle,
            authorized = authorized,
            cache = cache,
            wallMillis = wallMillis,
            onNotificationsMayBeRead = onNotificationsMayBeRead,
            onFailure = onFailure,
            draftReadOrder = draftReadOrder,
        ) { model ->
            exercise(service, model)
        }
    }

    protected fun refreshedModelTest(
        settle: Boolean = false,
        authorized: () -> Boolean = { true },
        cache: InMemoryChatListCache? = null,
        wallMillis: () -> Long = System::currentTimeMillis,
        onNotificationsMayBeRead: ((Long) -> Unit)? = null,
        onFailure: (Exception) -> Unit = {},
        draftReadOrder: () -> Long = ChatDraftOrder::current,
        setup: Service.() -> Unit = {},
        exercise: suspend TestScope.(Service, ChatListModel) -> Unit,
    ) =
        refreshedModelTest(
            service = Service().apply(setup),
            settle = settle,
            authorized = authorized,
            cache = cache,
            wallMillis = wallMillis,
            onNotificationsMayBeRead = onNotificationsMayBeRead,
            onFailure = onFailure,
            draftReadOrder = draftReadOrder,
            exercise = exercise,
        )

    protected fun catchUpModelTest(
        wallMillis: () -> Long = System::currentTimeMillis,
        cache: InMemoryChatListCache? = null,
        setup: Service.() -> Unit = {},
        exercise: suspend TestScope.(Service, ChatListModel) -> Unit,
    ) = runTest {
        val service = Service().apply(setup)
        withCatchUpModel(service, cache = cache, wallMillis = wallMillis) { model ->
            exercise(service, model)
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

    protected fun pinnedEvents(
        vararg threads: String,
        pinOrder: (Int) -> String = { "a0" },
    ): List<String> = threads.flatMapIndexed { index, thread ->
        val created = 17L + 2 * index
        val pinned = created + 1
        listOf(
            chatEventWire(id = seqId(created), seq = created, thread = thread),
            pinEvent(seqId(pinned), pinned, thread, "pinned", pinOrder(index)),
        )
    }

    protected inner class MuteService(
        initiallyMuted: Boolean = false,
        initialUnread: Indicators = unreadOnly(),
    ) : Service() {
        val events = mutableListOf(chatEventWire())
        val commands = mutableListOf<String>()
        var acknowledgeRead: suspend () -> ReadState = { ReadState(CHAT_DATE) }

        init {
            if (initiallyMuted) events.add(mutedEvent(18, true, HISTORY_LAST_EVENT))
            listRead = { page(events) }
            statusRead = { initialUnread }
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
            muteWrite?.invoke(threadId, muted, eventId)
                ?: run {
                    commands.add(if (muted) "mute" else "unmute")
                    events.add(mutedEvent(17L + events.size, muted, eventId, threadId))
                }
        }
    }

    protected suspend fun TestScope.withCachedProjectRename(
        service: HeldProjectRenameService,
        exercise: suspend (ChatListModel, InMemoryChatListCache) -> Unit,
    ) {
        val cache = InMemoryChatListCache()
        cache.saveProjectCheckpoint(ConfirmedProject(CHAT_PROJECT, "Before", CHAT_DATE, CHAT_DATE))
        withRefreshedModel(service, cache = cache, settle = true) { model ->
            assertEquals(1, service.projectReads)
            assertEquals(ChatListSource.Cache, model.uiState.value.projectsSource)
            assertTrue(model.uiState.value.canRenameProject(CHAT_PROJECT))
            exercise(model, cache)
        }
    }

    protected inner class ProjectOrganizationService(
        private val additionalProjectId: String? = null,
    ) : Service() {
        private val events =
            mutableListOf(
                17L to chatEventWire(),
                18L to projectMemberEvent(18),
                19L to pinEvent(seqId(19), 19, CHAT_PERSONAL, "pinned", "a0"),
                20L to pinEvent(seqId(20), 20, CHAT_IN_PROJECT, "pinned", "a2"),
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
