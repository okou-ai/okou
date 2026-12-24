@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.ProjectEventsEventsItemKind as ProjectEventKind
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceIdentity
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*

internal val ChatListUiState.failedRowAction
    get() = rowActionFailures.lastOrNull()

internal fun confirmedChat(
    id: String = CHAT_PERSONAL,
    title: String = "Personal",
    pinnedAt: String? = null,
    pinOrder: String? = null,
) = testConfirmedChat(id = id, title = title, pinnedAt = pinnedAt, pinOrder = pinOrder)

internal fun ChatListUiState.assertRowIdle(
    checkUndo: Boolean = false,
    checkFailed: Boolean = true,
    checkReadIntents: Boolean,
) {
    assertTrue(pendingRowActions.isEmpty())
    if (checkFailed) assertNull(failedRowAction)
    if (checkUndo) assertNull(rowUndo)
    if (checkReadIntents) assertTrue(readIntents.isEmpty())
}

internal fun ChatListUiState.assertProjectRenameRejected(eventId: String) =
    assertEquals(ProjectRenameRejection(CHAT_PROJECT, eventId), projectRenameRejection)

/** Pure list-only test fixture without Room, workspace history, warming, or realtime owners. */
internal abstract class ChatListTestFixture : ChatListTestSteps {
    protected lateinit var listCache: InMemoryChatListCache
        private set

    protected val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
    protected val readIndicators = EmptyIndicators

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
        draftReadOrder: () -> Long = ChatDraftOrder::current,
    ): ChatListModel = store.testModel {
        listOnlyModel(
            service = service,
            cache = cache,
            projectCache = cache,
            identity = workspace,
            dispatcher = dispatcher,
            readDetail = {
                (service as? FakeChatListService)?.readThreadDetail(it)
                    ?: error("Unexpected thread detail")
            },
            authorized = authorized,
            monotonicMillis = { testScheduler.currentTime },
            wallMillis = wallMillis,
            onFailure = onFailure,
            onNotificationsMayBeRead = onNotificationsMayBeRead,
            automaticReadSubmission = automaticReadSubmission,
            stopAutomaticRead = stopAutomaticRead,
            draftReadOrder = draftReadOrder,
        )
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
            draftReadOrder = draftReadOrder,
        ) { model ->
            model.refresh()
            step(settle)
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
        setup: Service.() -> Unit = {},
        exercise: suspend TestScope.(Service, ChatListModel) -> Unit,
    ) = runTest {
        val service = Service().apply(setup)
        withCatchUpModel(service, wallMillis = wallMillis) { model ->
            exercise(service, model)
        }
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
