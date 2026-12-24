@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.api.httpError
import ai.okou.android.auth.*
import androidx.lifecycle.ViewModelStore
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.assertTrue

internal fun failWriteTrigger(name: String, table: String) =
    "CREATE TRIGGER $name BEFORE INSERT ON $table BEGIN SELECT RAISE(ABORT, 'disk failure fixture'); END"

internal suspend fun ConversationHistoryModel.restoreAnchor() = restoreReadingAnchor(CHAT_PERSONAL)

/** Workspace-level test fixture for `:app` integration suites using Room, history, and realtime. */
internal abstract class ChatListWorkspaceTestFixture : AppFilesFixture(), ChatListTestSteps {
    private val caches = mutableListOf<ChatCacheStore>()
    protected lateinit var chatModels: WorkspaceChatModels
        private set

    protected val workspaceHistory
        get() = chatModels.history

    protected lateinit var workspaceCache: ChatCacheStore.Lease
        private set

    protected lateinit var warming: ChatHistoryWarming
        private set

    protected lateinit var updates: ChatUpdatesModel
        private set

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
            listOf(testHistoryEvent(thread = id)),
            HistoryCursor(HISTORY_LAST_EVENT, 37),
        )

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
        var deleteWrite: (suspend (String, String) -> Unit)? = null
        var archiveWrite: (suspend (String, Boolean, String) -> Unit)? = null
        var muteWrite: (suspend (String, Boolean, String) -> Unit)? = null
        var projectSnapshotRead: (suspend () -> ProjectSnapshot)? = null
        var projectEventsRead: (suspend (Long) -> ProjectEvents)? = null
        var createProjectWrite: (suspend (String, String, String?) -> ConfirmedProject)? = null
        var projectDetailRead: (suspend (String) -> ConfirmedProject)? = null
        var deleteProjectWrite: (suspend (String, String) -> Unit)? = null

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

        override suspend fun deleteThread(threadId: String, eventId: String) =
            deleteWrite?.invoke(threadId, eventId) ?: super.deleteThread(threadId, eventId)

        override suspend fun setArchived(threadId: String, archived: Boolean, eventId: String) =
            archiveWrite?.invoke(threadId, archived, eventId)
                ?: super.setArchived(threadId, archived, eventId)

        override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) =
            muteWrite?.invoke(threadId, muted, eventId) ?: super.setMuted(threadId, muted, eventId)

        override suspend fun projectSnapshot() =
            projectSnapshotRead?.invoke() ?: super.projectSnapshot()

        override suspend fun projectEvents(since: Long) =
            projectEventsRead?.invoke(since) ?: super.projectEvents(since)

        override suspend fun createProject(projectId: String, name: String, fromThreadId: String?) =
            createProjectWrite?.invoke(projectId, name, fromThreadId)
                ?: super.createProject(projectId, name, fromThreadId)

        override suspend fun projectDetail(projectId: String) =
            projectDetailRead?.invoke(projectId) ?: super.projectDetail(projectId)

        override suspend fun deleteProject(projectId: String, eventId: String) =
            deleteProjectWrite?.invoke(projectId, eventId)
                ?: super.deleteProject(projectId, eventId)
    }

    protected val readIndicators = EmptyIndicators
    protected val newerReadAt = "2026-11-13T00:00:01.000Z"
    protected val nextTerminalId = "88888888-8888-4888-8888-888888888889"

    protected inner class HistoryService(gateHistoryRows: Boolean = false) : Service() {
        val readBoundaries = mutableListOf<String?>()
        val submissions
            get() = readBoundaries.size

        val syncGate = CompletableDeferred<Unit>()
        var mark: suspend () -> ReadState = { ReadState(CHAT_DATE) }
        var markExplicitlyUnread: suspend () -> ReadState = { ReadState(null) }
        var firstEventType = "run.completed"
        var followingTerminal: String? = null
        var beforeHistoryRows: suspend () -> Unit =
            if (gateHistoryRows) ({ syncGate.await() }) else ({})

        init {
            listRead = { page(chatEventWire(), projectMemberEvent(23, id = AltEventId)) }
            statusRead = { unreadIndicators(CHAT_IN_PROJECT) }
        }

        fun succeedRead(at: String = CHAT_DATE) {
            mark = {
                statusRead = { EmptyIndicators }
                ReadState(at)
            }
        }

        override suspend fun historySnapshot(threadId: String): Nothing =
            throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            beforeHistoryRows()
            val first = historyEventWire(thread = threadId, type = firstEventType)
            val following = followingTerminal?.let { at ->
                historyEventWire(
                    id = nextTerminalId,
                    seq = 38,
                    thread = threadId,
                    type = "run.completed",
                    run = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    createdAt = at,
                )
            }
            val events = listOfNotNull(first, following).map { HistoryEvent.decode(it) }
            val last = events.last()
            return HistoryPage(
                events.filter { it.seqId > cursor.seqId },
                HistoryCursor(last.id, last.seqId),
                false,
            )
        }

        override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState {
            readBoundaries += throughEventId
            return mark()
        }

        override suspend fun markUnread(threadId: String) = markExplicitlyUnread()
    }

    internal suspend fun <T> ChatCacheStore.withLease(
        block: suspend (ChatCacheStore.Lease) -> T,
    ): T = open(identity) { true }.use { block(it) }

    internal fun createModel(
        store: ViewModelStore,
        service: TestChatBackend,
        chatCache: ChatCacheStore,
        dispatcher: CoroutineDispatcher,
        workspace: WorkspaceIdentity = identity,
        authorized: () -> Boolean = { true },
        wallMillis: () -> Long = System::currentTimeMillis,
    ): ChatListModel {
        val lease = store.openChatCache(chatCache, workspace, authorized)
        return store.testModel {
            listOnlyModel(
                service,
                lease,
                workspace,
                dispatcher,
                service::threadDetail,
                authorized,
                wallMillis,
            )
        }
    }

    protected suspend fun TestScope.withCatchUpModel(
        service: TestChatBackend,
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
            workspaceCache =
                store.openChatCache(
                    chatCache ?: cache(temporary.newFolder(), dispatcher),
                    identity,
                    authorized,
                )
            chatModels =
                store.workspaceChats(
                    service = service,
                    historyService = service,
                    cache = workspaceCache,
                    identity = identity,
                    authorized = authorized,
                    onFailure = onFailure,
                    dispatcher = dispatcher,
                    monotonicMillis = { testScheduler.currentTime },
                    wallMillis = wallMillis,
                    onNotificationsMayBeRead = onNotificationsMayBeRead,
                )
            val model = chatModels.list
            warming =
                store.openHistoryWarming(
                    service,
                    workspaceCache,
                    model,
                    workspaceHistory,
                    authorized,
                    onFailure,
                    dispatcher,
                    wallMillis,
                )
            if (realtime != null) {
                val workspace = WorkspaceRealtime()
                store.put("realtime", workspace)
                updates =
                    workspace.attach(
                        realtime,
                        model,
                        workspaceHistory,
                        warming,
                        authorized,
                        onFailure,
                        onDraftChanged = {},
                        onNotificationsMayBeRead = { onNotificationsMayBeRead?.invoke(it) },
                    )
            }
            exercise(model)
        }
    }

    internal suspend fun TestScope.withRefreshedModel(
        service: TestChatBackend,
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

    protected fun <S : TestChatBackend> refreshedModelTest(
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
            updates.foreground(true)
            if (settle) advanceUntilIdle() else runCurrent()
            exercise(service, realtime, model)
        }
    }

    protected fun TestScope.testCache(root: File = temporary.newFolder()) =
        cache(root, StandardTestDispatcher(testScheduler))

    protected suspend fun TestScope.withInterceptedCache(
        onPrepare: (String) -> Unit,
        block: suspend (ChatCacheStore) -> Unit,
    ) {
        chatCacheStoreWithDriver(
                temporary.newFolder(),
                interceptingSqliteDriver { connection, sql ->
                    onPrepare(sql)
                    connection.prepare(sql)
                },
                StandardTestDispatcher(testScheduler),
            )
            .useCache { cache ->
                block(cache)
            }
    }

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

    protected fun unreadModel(
        store: ViewModelStore,
        cache: ChatCacheStore,
        service: Service,
        dispatcher: CoroutineDispatcher,
        wallMillis: () -> Long,
    ) = createModel(store, service, cache, dispatcher, wallMillis = wallMillis)
}
