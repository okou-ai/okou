@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.entry.*
import ai.okou.android.widget.*
import androidx.compose.runtime.*
import androidx.compose.ui.test.hasTestTag
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.assertEquals
import org.junit.rules.TemporaryFolder

private class DraftOrderingComposerService : ChatComposerService by TestChatComposerService() {
    val target = ServerDraftTarget(CHAT_PERSONAL)
    val drafts =
        ConcurrentHashMap<ServerDraftTarget, ComposerDraft>(
            mapOf(target to plainDraftDocument("Send this")),
        )
    val savedTexts = CopyOnWriteArrayList<String>()
    @Volatile var lastSortEventId: String? = null

    override suspend fun composerDraft(target: ServerDraftTarget): ComposerDraft =
        drafts[target] ?: plainDraftDocument("")

    override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) {
        drafts[target] = plainDraftDocument(text)
        savedTexts += text
    }

    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
        lastSortEventId = request.chatThreadSortEventId
        return AcceptedInput(checkNotNull(request.threadId))
    }

    override suspend fun observeInput(threadId: String, eventId: String): InputObservation =
        InputObservation(threadId, eventId, TextDisposition.Queued)
}

private class InMemoryWidgetSnapshotStore : WidgetSnapshotStore {
    @Volatile var latest: StatusChatsWidgetSnapshot? = null

    override val hasCachedValue: Boolean = true

    override fun peekCached(): StatusChatsWidgetSnapshot? = latest

    override suspend fun read(): StatusChatsWidgetSnapshot? = latest

    override suspend fun write(snapshot: StatusChatsWidgetSnapshot) {
        latest = snapshot
    }

    override suspend fun clear() {
        latest = null
    }
}

private fun draftEvent(seq: Long, id: String = seqId(seq)) =
    chatEventWire(id, seq, kind = "sort_touched", extra = ",\"hasDraft\":true")

private fun draftPage(events: List<String>): ChatEvents =
    TestJson.decodeFromString("""{"events":[${events.joinToString(",")}],"hasMore":false}""")

private fun draftTailEvents(range: LongRange) = draftPage(range.map { draftEvent(it) })

private fun draftListService() =
    FakeChatListService().apply {
        listRead = { draftPage(listOf(chatEventWire(seq = 16), draftEvent(17))) }
        statusRead = { EmptyIndicators }
    }

private fun FakeChatListService.holdReadBeforeSend(
    composer: DraftOrderingComposerService,
    staleSync: Deferred<ChatEvents>,
    onRead: () -> Unit = {},
) {
    eventsRead = { since ->
        when (since) {
            17L -> {
                onRead()
                staleSync.await()
            }
            118L -> draftPage(listOf(draftEvent(119, checkNotNull(composer.lastSortEventId))))
            else -> EmptyChatEvents
        }
    }
}

private fun FakeChatListService.prepareClearRebase() {
    eventsRead = { since ->
        if (since == 119L) draftTailEvents(120L..220L) else EmptyChatEvents
    }
}

private fun FakeChatListService.draftList(
    cache: InMemoryChatListCache,
    identity: WorkspaceIdentity,
    dispatcher: CoroutineDispatcher,
    monotonicMillis: () -> Long = MemorySnapshotClock::nowMillis,
) =
    listOnlyModel(
        this,
        cache,
        cache,
        identity,
        dispatcher,
        readDetail = { error("Unexpected thread detail") },
        monotonicMillis = monotonicMillis,
        wallMillis = { 1_000L },
        onFailure = { throw it },
    )

private fun DraftOrderingComposerService.editor(
    journal: ComposerJournalStore,
    identity: WorkspaceIdentity,
    chats: ChatListModel,
) =
    ChatComposerModel(
        service = this,
        store = journal,
        identity = identity,
        authorized = { true },
        onFailure = { throw it },
        accepted = {},
        sendActions = chats.composerSendActions(),
    )

internal class HomeScreenWidgetDraftOrderingIntegrationTest : AppFilesFixture() {
    private val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")

    @Test
    fun widgetOrdersInFlightSyncAndRebaseAcrossSendClearAndReplacement() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = ViewModelStore()
        val journalStore =
            ComposerJournalStore(
                ApplicationProvider.getApplicationContext(),
                temporary.newFolder(),
                dispatcher,
            )
        val widgetStore = InMemoryWidgetSnapshotStore()
        val publisher =
            StatusChatsWidgetPublisher(
                store = widgetStore,
                untitledLabel = { "New chat" },
                onChanged = {},
                clock = { 1_000L },
                ioDispatcher = dispatcher,
            )
        val syncScope = CoroutineScope(SupervisorJob() + dispatcher)
        val homeSync =
            HomeScreenSync(
                scope = syncScope,
                dynamicShortcuts = { null },
                widgetSnapshot = { publisher },
                projectionDispatcher = dispatcher,
            )
        val listService = draftListService()
        val composerService = DraftOrderingComposerService()
        val target = ComposerTarget(threadId = CHAT_PERSONAL)
        withTestMain(dispatcher) {
            try {
                val cache = InMemoryChatListCache()
                val chats = store.testModel {
                    listService.draftList(cache, identity, dispatcher) { testScheduler.currentTime }
                }
                val composer =
                    composerService.editor(journalStore, identity, chats).also {
                        store.put("composer", it)
                    }
                homeSync.update(this, HomeScreenSource.Active(identity, chats, composer))
                chats.refresh()
                composer.open(target)
                advanceUntilIdle()
                assertEquals(true, widgetStore.latest?.chats?.single()?.hasDraft)

                // In-flight list read started before send cannot resurrect the sent draft.
                val staleSync = deferred<ChatEvents>()
                val rebaseAfterSend = deferred<ChatSnapshot>()
                listService.holdReadBeforeSend(composerService, staleSync)
                listService.chatSnapshotRead = { rebaseAfterSend.await() }
                chats.refreshList()
                runCurrent()

                composer.send(target)
                advanceUntilIdle()
                assertEquals(false, widgetStore.latest?.chats?.single()?.hasDraft)

                complete(staleSync, draftTailEvents(18L..118L), settle = false)
                assertEquals(true, chats.singleThread.hasDraft)
                assertEquals(false, widgetStore.latest?.chats?.single()?.hasDraft)

                // Background rebase started after send reveals another device's newer draft.
                val row = chats.singleThread
                composerService.drafts[composerService.target] = plainDraftDocument("From Web")
                listService.chatArchiveRead = {
                    ChatArchive(listOf(row.copy(title = "Rebased 1", hasDraft = true)))
                }
                complete(
                    rebaseAfterSend,
                    chatSnapshot(eventId = seqId(118), seqId = 118),
                    settle = true,
                )
                assertEquals("Rebased 1", chats.singleThread.title)
                assertEquals(true, widgetStore.latest?.chats?.single()?.hasDraft)

                // A clear confirmed while a second rebase is in flight beats that stale rebase.
                var secondRebaseStarted = false
                val rebaseDuringClear = deferred<ChatSnapshot>()
                listService.prepareClearRebase()
                listService.chatSnapshotRead = {
                    secondRebaseStarted = true
                    rebaseDuringClear.await()
                }
                chats.refreshList()
                runCurrent()
                assertEquals(true, secondRebaseStarted)

                composer.draftChanged(CHAT_PERSONAL)
                advanceUntilIdle()
                composer.edit(target, "")
                advanceUntilIdle()
                assertEquals("", composerService.savedTexts.last())
                assertEquals(false, widgetStore.latest?.chats?.single()?.hasDraft)

                val rowBeforeClearRebase = chats.singleThread
                listService.chatArchiveRead = {
                    ChatArchive(listOf(rowBeforeClearRebase.copy(hasDraft = true)))
                }
                complete(
                    rebaseDuringClear,
                    chatSnapshot(eventId = seqId(221), seqId = 221),
                    settle = true,
                )
                assertEquals(true, chats.singleThread.hasDraft)
                assertEquals(false, widgetStore.latest?.chats?.single()?.hasDraft)

                // A fresh list sync started after the clear reveals another device's replacement.
                listService.eventsRead = { EmptyChatEvents }
                chats.refreshList()
                advanceUntilIdle()
                assertEquals(true, widgetStore.latest?.chats?.single()?.hasDraft)
            } finally {
                homeSync.close()
                syncScope.cancel()
                store.clear()
                runCurrent()
                journalStore.close()
            }
        }
    }
}

internal class ChatListScreenDraftOrderingIntegrationTest : ContentComposeFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")

    @Test
    fun phoneListOrdersDraftMarkersAcrossSyncRebaseSendClearAndReplacement() =
        verifyListScreenDraftOrdering(wide = false)

    @Test
    fun twoPaneListOrdersDraftMarkersAcrossSyncRebaseSendClearAndReplacement() =
        verifyListScreenDraftOrdering(wide = true)

    private fun verifyListScreenDraftOrdering(wide: Boolean) {
        val store = ViewModelStore()
        val journalStore =
            ComposerJournalStore(
                ApplicationProvider.getApplicationContext(),
                temporary.newFolder(),
                Dispatchers.Unconfined,
            )
        val listService = draftListService()
        val composerService = DraftOrderingComposerService()
        val target = ComposerTarget(threadId = CHAT_PERSONAL)
        val cache = InMemoryChatListCache()
        val (chats, composer) =
            compose.runOnUiThread {
                val list = store.testModel {
                    listService.draftList(cache, identity, Dispatchers.Unconfined)
                }
                val editor = store.testModel {
                    composerService.editor(journalStore, identity, list)
                }
                list to editor
            }
        val draftIcon = hasTestTag("chat_draft_icon")
        try {
            compose.setSystemThemedContent {
                val listState = chats.uiState.collectAsState()
                val composerState = composer.uiState.collectAsState()
                val state = listState.value
                TestChatListScreen(
                    state = state,
                    composerState = composerState,
                    manageChat = { _, _ -> },
                    selectedChatId = if (wide) CHAT_PERSONAL else null,
                    wide = wide,
                )
            }
            compose.runOnUiThread {
                chats.refresh()
                composer.open(target)
            }
            waitMainIdle("initial draft icon visible") {
                chats.state.threads.singleOrNull()?.hasDraft == true &&
                    composer.uiState.value.journal?.drafts?.get(target.key)?.text == "Send this"
            }
            unmergedNode(draftIcon).assertExists()

            // In-flight list read started before send cannot resurrect the sent draft.
            val syncStarted = CompletableDeferred<Unit>()
            val staleSync = CompletableDeferred<ChatEvents>()
            val rebaseStarted = CompletableDeferred<Unit>()
            val rebaseAfterSend = CompletableDeferred<ChatSnapshot>()
            listService.holdReadBeforeSend(composerService, staleSync) {
                syncStarted.complete(Unit)
            }
            listService.chatSnapshotRead = {
                rebaseStarted.complete(Unit)
                rebaseAfterSend.await()
            }
            compose.runOnUiThread { chats.refreshList() }
            waitMainIdle("in-flight sync started") { syncStarted.isCompleted }

            compose.runOnUiThread { composer.send(target) }
            waitMainIdle("send reset draft confirmed") {
                composer.uiState.value.draftFlags.saved[CHAT_PERSONAL]?.hasContent == false &&
                    composerService.savedTexts.lastOrNull() == ""
            }
            unmergedNode(draftIcon).assertDoesNotExist()

            compose.runOnUiThread {
                staleSync.complete(draftTailEvents(18L..118L))
            }
            waitMainIdle("stale sync published and rebase started") { rebaseStarted.isCompleted }
            unmergedNode(draftIcon).assertDoesNotExist()

            // Background rebase started after send reveals another device's draft.
            val rowAfterSync = chats.singleThread
            val clearOrderAfterSend =
                checkNotNull(composer.uiState.value.draftFlags.saved[CHAT_PERSONAL]).order
            composerService.drafts[composerService.target] = plainDraftDocument("From Web")
            listService.chatArchiveRead = {
                ChatArchive(listOf(rowAfterSync.copy(title = "Rebased 1", hasDraft = true)))
            }
            compose.runOnUiThread {
                rebaseAfterSend.complete(chatSnapshot(eventId = seqId(118), seqId = 118))
            }
            waitMainIdle("rebase revealed newer draft") {
                chats.singleThread.title == "Rebased 1" &&
                    chats.state.draftListReadOrder >= clearOrderAfterSend
            }
            unmergedNode(draftIcon).assertExists()

            // A clear confirmed while a second rebase is in flight beats the stale rebase.
            val secondRebaseStarted = CompletableDeferred<Unit>()
            val rebaseDuringClear = CompletableDeferred<ChatSnapshot>()
            listService.prepareClearRebase()
            listService.chatSnapshotRead = {
                secondRebaseStarted.complete(Unit)
                rebaseDuringClear.await()
            }
            compose.runOnUiThread { chats.refreshList() }
            waitMainIdle("second rebase started") { secondRebaseStarted.isCompleted }

            val savesBeforeClear = composerService.savedTexts.size
            compose.runOnUiThread { composer.draftChanged(CHAT_PERSONAL) }
            waitMainIdle("composer loaded Web draft") {
                composer.uiState.value.journal?.drafts?.get(target.key)?.text == "From Web"
            }
            compose.runOnUiThread { composer.edit(target, "") }
            waitMainIdle("clear saved to server") {
                composerService.savedTexts.size > savesBeforeClear &&
                    composer.uiState.value.draftFlags.saved[CHAT_PERSONAL]?.hasContent == false
            }
            unmergedNode(draftIcon).assertDoesNotExist()

            val clearOrder =
                checkNotNull(composer.uiState.value.draftFlags.saved[CHAT_PERSONAL]).order
            val rowBeforeClearRebase = chats.singleThread
            listService.chatArchiveRead = {
                ChatArchive(listOf(rowBeforeClearRebase.copy(title = "Rebased 2", hasDraft = true)))
            }
            compose.runOnUiThread {
                rebaseDuringClear.complete(chatSnapshot(eventId = seqId(221), seqId = 221))
            }
            waitMainIdle("second rebase published") { chats.singleThread.title == "Rebased 2" }
            unmergedNode(draftIcon).assertDoesNotExist()

            // Fresh list sync started after the clear reveals another device's replacement.
            listService.eventsRead = { EmptyChatEvents }
            compose.runOnUiThread { chats.refreshList() }
            waitMainIdle("fresh list sync after clear") {
                chats.state.draftListReadOrder >= clearOrder
            }
            unmergedNode(draftIcon).assertExists()
        } finally {
            compose.runOnUiThread { store.clear() }
            runBlocking { journalStore.close() }
        }
    }
}
