@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.MemorySnapshotClock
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
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatListFilter as Filter
import ai.okou.android.chat.ChatReadPhase as Phase
import ai.okou.android.chat.ChatRowAction as Action
import ai.okou.android.chatEventWire
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import java.net.ConnectException
import kotlin.time.TimeMark
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

const val AltEventId = "77777777-7777-4777-8777-777777777777"
const val SortEventId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
val bothChats = listOf(CHAT_PERSONAL, CHAT_IN_PROJECT)
val TestJson = Json { ignoreUnknownKeys = true }
val EmptyIndicators = Indicators(emptyMap(), emptyMap())
val EmptyChatEvents = ChatEvents(emptyList(), false)
val EmptyProjectEvents = ProjectEvents(emptyList(), false)
val EmptyChatSnapshot =
    TestJson.decodeFromString<ChatSnapshot>(
        """{"chatThreads":[],"latestEventId":null,"latestSeqId":null}""",
    )
val EmptyProjectSnapshot =
    TestJson.decodeFromString<ProjectSnapshot>(
        """{"projects":[],"latestEventId":null,"latestSeqId":0}""",
    )

fun unreadOnly() = Indicators(emptyMap(), mapOf(CHAT_PERSONAL to CHAT_DATE))

fun activeIndicators(thread: String = CHAT_PERSONAL) =
    Indicators(mapOf(thread to IndicatorValue.ACTIVE), emptyMap())

fun confirmedProject(
    name: String = "Research",
    id: String = CHAT_PROJECT,
    sortOrder: String? = null,
) = ConfirmedProject(id, name, CHAT_DATE, CHAT_DATE, sortOrder)

fun chatSnapshot(
    url: String = "https://fixture.test/archive",
    eventId: String? = HISTORY_LAST_EVENT,
    seqId: Long? = 18,
) = ChatSnapshotVariant1(url, 60, eventId, seqId)

fun lostResponse(message: String = "Response lost") = ApiFailure.Network(IOException(message))

fun connectFailure(message: String? = null) =
    ApiFailure.Network(if (message == null) ConnectException() else ConnectException(message))

fun seqId(seq: Long) = "${seq.toString().padStart(8, '0')}-0000-4000-8000-000000000000"

fun renamedEvent(
    seq: Long,
    title: String,
    id: String = seqId(seq),
    thread: String = CHAT_PERSONAL,
) = chatEventWire(id = id, seq = seq, thread = thread, kind = "renamed", title = title)

fun mutedEvent(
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

fun deletedEvent(seq: Long, id: String = seqId(seq), thread: String = CHAT_PERSONAL) =
    chatEventWire(id = id, seq = seq, thread = thread, kind = "deleted")

fun archiveEvent(
    seq: Long,
    archived: Boolean = true,
    id: String = seqId(seq),
    thread: String = CHAT_PERSONAL,
) = chatEventWire(id, seq, thread, if (archived) "archived" else "unarchived")

fun pinEvent(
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

fun projectMemberEvent(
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

fun checkpointOf(events: ChatEvents) =
    ChatCheckpoint(
        ChatArchive(emptyList()),
        ChatCursor(),
        events.events,
        events.events.last().cursor(),
    )

fun projectItem(name: String = "Research", id: String = CHAT_PROJECT) =
    ProjectSnapshotVariant1ProjectsItem(id, name, CHAT_DATE, CHAT_DATE)

fun projectEvents(vararg items: ProjectEventsEventsItem) = ProjectEvents(items.toList(), false)

fun singleProjectSnapshot(name: String = "Research") =
    ProjectSnapshotVariant1(listOf(projectItem(name)), null, 0)

fun laterChatEvent(id: String = AltEventId) =
    chatEventWire(id = id, seq = 18, thread = CHAT_IN_PROJECT)
        .replace(CHAT_DATE, "2026-11-14T00:00:00.000Z")

fun TestScope.step(settle: Boolean) = if (settle) advanceUntilIdle() else runCurrent()

fun gate() = CompletableDeferred<Unit>()

fun <T> deferred() = CompletableDeferred<T>()

class RequestQueue<T> {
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

fun TestScope.release(gate: CompletableDeferred<Unit>, settle: Boolean = false) =
    gate.complete(Unit).also { step(settle) }

fun <T> TestScope.complete(
    deferred: CompletableDeferred<T>,
    value: T,
    settle: Boolean = false,
) = deferred.complete(value).also { step(settle) }

fun TestScope.reject(
    deferred: CompletableDeferred<*>,
    error: Throwable,
    settle: Boolean = false,
) = deferred.completeExceptionally(error).also { step(settle) }

fun TestScope.refreshAll(model: ChatListModel, settle: Boolean = false) =
    model.refresh().also { step(settle) }

fun TestScope.deleteProject(
    model: ChatListModel,
    projectId: String = CHAT_PROJECT,
    settle: Boolean = false,
) = model.deleteProject(projectId).also { step(settle) }

fun TestScope.renameThread(model: ChatListModel, title: String) =
    model.renameThread(CHAT_PERSONAL, title).also { runCurrent() }

fun TestScope.renameProject(
    model: ChatListModel,
    name: String,
    projectId: String = CHAT_PROJECT,
    settle: Boolean = false,
) = model.renameProject(projectId, name).also { step(settle) }

fun TestScope.moveThread(model: ChatListModel, threadId: String, projectId: String?) =
    assertTrue(model.moveThreadToProject(threadId, projectId)).also { runCurrent() }

fun TestScope.undoRow(
    model: ChatListModel,
    undo: ChatRowUndo = checkNotNull(model.state.rowUndo),
    settle: Boolean = false,
) = assertTrue(model.undoRowAction(undo)).also { step(settle) }

val ChatListModel.state
    get() = uiState.value
val ChatListModel.singleThread
    get() = state.threads.single()
val ChatListModel.singleConfirmed
    get() = state.confirmedThreads.single()
val ChatListModel.singleProject
    get() = state.projects.single()

fun ChatListModel.isUnread(threadId: String = CHAT_PERSONAL) = state.isUnread(threadId)

fun ChatListModel.assertPhases(
    list: Phase? = null,
    indicators: Phase? = null,
    projects: Phase? = null,
) {
    if (list != null) assertEquals(list, state.listPhase)
    if (indicators != null) assertEquals(indicators, state.indicatorsPhase)
    if (projects != null) assertEquals(projects, state.projectsPhase)
}

fun ChatListUiState.thread(id: String) = threads.single { it.id == id }

fun ChatListUiState.confirmedThread(id: String) = confirmedThreads.single { it.id == id }

fun ChatListUiState.threadIds() = threads.map { it.id }

val ChatListUiState.projectIds
    get() = projects.map { it.id }

fun ChatListUiState.indicatorOf(threadId: String = CHAT_PERSONAL) =
    indicators?.threads?.get(threadId)

fun ChatListUiState.group(projectId: String? = null) =
    chatListGroups(this).single { it.projectId == projectId }

fun ChatListUiState.groupThreadIds(filter: Filter = this.filter) =
    chatListGroups(this, filter).flatMap { it.threads }.map { it.id }

fun ChatListUiState.singleGroupIds(filter: Filter? = null) =
    (if (filter == null) chatListGroups(this) else chatListGroups(this, filter))
        .single()
        .threads
        .map { it.id }

fun ChatListUiState.archivedProjectIds() =
    chatListGroups(this, Filter.Archived).mapNotNull { it.project?.id }

fun ChatListUiState.assertRowIdle(checkUndo: Boolean = false, checkFailed: Boolean = true) {
    assertTrue(pendingRowActions.isEmpty())
    if (checkFailed) assertFalse(hasRowActionFailures)
    if (checkUndo) assertNull(rowUndo)
}

suspend fun ChatListCache.savedChatTitle() =
    replayChats(checkNotNull(load()).checkpoint).single().title

suspend fun ProjectListCache.savedProjectName() =
    replayProjects(checkNotNull(loadProjects()).checkpoint).single().name

fun ChatListUiState.actionsFor(threadId: String, projectId: String? = null) =
    group(projectId).let { g ->
        val row = g.threads.single { it.id == threadId }
        rowActions(row, g, g.threads.indexOf(row))
    }

fun ChatListUiState.withUpdates(
    threads: List<ConfirmedChat> = this.threads,
    listPhase: ChatReadPhase = this.listPhase,
    listReadFailure: ChatListReadFailure? = this.listReadFailure,
    draftListReadOrder: Long = this.draftListReadOrder,
    listSkeletonStartedAt: TimeMark? = this.listSkeletonStartedAt,
    listRetryProgressVisible: Boolean = this.listRetryProgressVisible,
    confirmedAt: Long? = this.confirmedAt,
    source: ChatListSource? = this.source,
    projectList: ProjectListUiState = this.projectList,
    indicators: Indicators? = this.indicators,
    indicatorsPhase: ChatReadPhase = this.indicatorsPhase,
    filter: ChatListFilter = this.filter,
    pendingRowActions: Map<String, ChatRowAction> = this.pendingRowActions,
    markingAllRead: Boolean = this.markingAllRead,
    confirmedThreads: List<ConfirmedChat> = this.confirmedThreads,
    threadsByRecency: List<ConfirmedChat> = this.threadsByRecency,
    acceptedNewChats: List<ProvisionalChat> = this.acceptedNewChats,
): ChatListUiState =
    ChatListUiState(
        threads = threads,
        listPhase = listPhase,
        listReadFailure = listReadFailure,
        draftListReadOrder = draftListReadOrder,
        listSkeletonStartedAt = listSkeletonStartedAt,
        listRetryProgressVisible = listRetryProgressVisible,
        confirmedAt = confirmedAt,
        source = source,
        projectList = projectList,
        indicators = indicators,
        indicatorsPhase = indicatorsPhase,
        filter = filter,
        pendingRowActions = pendingRowActions,
        markingAllRead = markingAllRead,
        confirmedThreads = confirmedThreads,
        threadsByRecency = threadsByRecency,
        acceptedNewChats = acceptedNewChats,
    )

fun ProjectListUiState.withUpdates(
    rows: List<ConfirmedProject> = this.rows,
    phase: ChatReadPhase = this.phase,
    source: ChatListSource? = this.source,
): ProjectListUiState = ProjectListUiState(rows = rows, phase = phase, source = source)

fun <C> listOnlyModel(
    service: ChatListService,
    cache: C,
    identity: WorkspaceIdentity,
    dispatcher: CoroutineDispatcher,
    readDetail: suspend (String) -> ThreadDetail?,
    authorized: () -> Boolean = { true },
    wallMillis: () -> Long = System::currentTimeMillis,
): ChatListModel where C : ChatListCache, C : ProjectListCache =
    listOnlyModel(
        service = service,
        cache = cache,
        projectCache = cache,
        identity = identity,
        dispatcher = dispatcher,
        readDetail = readDetail,
        authorized = authorized,
        wallMillis = wallMillis,
    )

fun listOnlyModel(
    service: ChatListService,
    cache: ChatListCache,
    projectCache: ProjectListCache,
    identity: WorkspaceIdentity,
    dispatcher: CoroutineDispatcher,
    readDetail: suspend (String) -> ThreadDetail?,
    authorized: () -> Boolean = { true },
    monotonicMillis: () -> Long = MemorySnapshotClock::nowMillis,
    wallMillis: () -> Long = System::currentTimeMillis,
    onFailure: (Exception) -> Unit = {},
    onNotificationsMayBeRead: ((Long) -> Unit)? = null,
    automaticReadSubmission: (String) -> Job? = { null },
    stopAutomaticRead: (String) -> Unit = {},
    onDeleted: (String) -> Unit = {},
    draftReadOrder: () -> Long = ChatDraftOrder::current,
): ChatListModel =
    ChatListModel(
        service = service,
        cache = cache,
        projectCache = projectCache,
        identity = identity,
        authorized = authorized,
        onFailure = onFailure,
        dispatcher = dispatcher,
        monotonicMillis = monotonicMillis,
        wallMillis = wallMillis,
        onNotificationsMayBeRead = onNotificationsMayBeRead,
        automaticReadSubmission = automaticReadSubmission,
        stopAutomaticRead = stopAutomaticRead,
        readDetail = readDetail,
        onDeleted = onDeleted,
        draftReadOrder = draftReadOrder,
    )

/** Pure in-memory list/project/unread cache for list-only tests without Room or SQLite. */
class InMemoryChatListCache(initialEpoch: Long = 1L) : ChatListCache, ProjectListCache {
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
open class FakeChatListService : ChatListService {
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

interface ChatListTestSteps {
    fun page(seq: Long = 17) = page(chatEventWire(seq = seq))

    fun page(events: List<String>) =
        TestJson.decodeFromString<ChatEvents>(
            """{"events":[${events.joinToString(",")}],"hasMore":false}""",
        )

    fun page(first: String, vararg rest: String) = page(listOf(first) + rest)

    fun unreadIndicators(thread: String = CHAT_PERSONAL, at: String = CHAT_DATE) =
        Indicators(mapOf(thread to IndicatorValue.UNREAD), mapOf(thread to at))

    fun projectEvent(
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

    suspend fun TestScope.withMainDispatcher(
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

    fun TestScope.runRowAction(
        model: ChatListModel,
        action: Action,
        threadId: String = CHAT_PERSONAL,
        settle: Boolean = false,
    ) {
        assertTrue(model.performRowAction(threadId, action))
        step(settle)
    }

    fun TestScope.refreshList(model: ChatListModel, settle: Boolean = false) {
        model.refreshList()
        step(settle)
    }

    fun TestScope.refreshMetadata(model: ChatListModel, settle: Boolean = false) {
        model.refreshMetadata()
        step(settle)
    }

    fun TestScope.refreshIndicators(model: ChatListModel, settle: Boolean = false) {
        model.refreshIndicators()
        step(settle)
    }
}
