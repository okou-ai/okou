@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.AppFilesFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ContentComposeFixture
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.OkouTheme
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chatEventWire
import ai.okou.android.entry.HomeScreenSource
import ai.okou.android.entry.HomeScreenSync
import ai.okou.android.rememberChatDraftIds
import ai.okou.android.testModel
import ai.okou.android.waitMainIdle
import ai.okou.android.widget.StatusChatsWidgetPublisher
import ai.okou.android.widget.StatusChatsWidgetSnapshot
import ai.okou.android.widget.WidgetSnapshotStore
import ai.okou.android.withTestMain
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.hasTestTag
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.robolectric.annotation.Config

private class DraftOrderingComposerService(initialText: String = "Send this") :
    ChatComposerService by TestChatComposerService() {
    val target = ServerDraftTarget(CHAT_PERSONAL)
    val drafts =
        ConcurrentHashMap<ServerDraftTarget, ComposerDraft>(
            mapOf(target to plainDraftDocument(initialText)),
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

private fun draftTailEvents(range: LongRange, hasDraft: Boolean): ChatEvents {
    val events = range.map { seq ->
        chatEventWire(
            id = seqId(seq),
            seq = seq,
            kind = "sort_touched",
            extra = ",\"hasDraft\":$hasDraft",
        )
    }
    return TestJson.decodeFromString("""{"events":[${events.joinToString(",")}],"hasMore":false}""")
}

private fun draftTailEvent(id: String, seq: Long, hasDraft: Boolean): ChatEvents =
    TestJson.decodeFromString(
        """{"events":[${chatEventWire(id = id, seq = seq, kind = "sort_touched", extra = ",\"hasDraft\":$hasDraft")}],"hasMore":false}""",
    )

private fun initialDraftChatEvents(): ChatEvents =
    TestJson.decodeFromString(
        """{"events":[${chatEventWire(seq = 16)},${chatEventWire(id = seqId(17), seq = 17, kind = "sort_touched", extra = ",\"hasDraft\":true")}],"hasMore":false}""",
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
        val listService =
            FakeChatListService().apply {
                listRead = { initialDraftChatEvents() }
                statusRead = { EmptyIndicators }
            }
        val composerService = DraftOrderingComposerService("Send this")
        val target = ComposerTarget(threadId = CHAT_PERSONAL)
        withTestMain(dispatcher) {
            try {
                val cache = InMemoryChatListCache()
                val chats = store.testModel {
                    listOnlyModel(
                        service = listService,
                        cache = cache,
                        projectCache = cache,
                        identity = identity,
                        dispatcher = dispatcher,
                        readDetail = { error("Unexpected thread detail") },
                        monotonicMillis = { testScheduler.currentTime },
                        wallMillis = { 1_000L },
                        onFailure = { throw it },
                    )
                }
                val composer =
                    ChatComposerModel(
                            service = composerService,
                            store = journalStore,
                            identity = identity,
                            authorized = { true },
                            onFailure = { throw it },
                            accepted = {},
                            sendActions = chats.composerSendActions(),
                        )
                        .also { store.put("composer", it) }
                homeSync.update(this, HomeScreenSource.Active(identity, chats, composer))
                chats.refresh()
                composer.open(target)
                advanceUntilIdle()
                assertEquals(true, widgetStore.latest?.chats?.single()?.hasDraft)

                // In-flight list read started before send cannot resurrect the sent draft.
                val staleSync = deferred<ChatEvents>()
                val rebaseAfterSend = deferred<ChatSnapshot>()
                listService.eventsRead = { since ->
                    when (since) {
                        17L -> staleSync.await()
                        118L ->
                            draftTailEvent(
                                id = checkNotNull(composerService.lastSortEventId),
                                seq = 119,
                                hasDraft = true,
                            )
                        else -> EmptyChatEvents
                    }
                }
                listService.chatSnapshotRead = { rebaseAfterSend.await() }
                chats.refreshList()
                runCurrent()

                composer.send(target)
                advanceUntilIdle()
                assertEquals(false, widgetStore.latest?.chats?.single()?.hasDraft)

                complete(staleSync, draftTailEvents(18L..118L, hasDraft = true), settle = false)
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
                listService.eventsRead = { since ->
                    when (since) {
                        119L -> draftTailEvents(120L..220L, hasDraft = true)
                        221L -> EmptyChatEvents
                        else -> EmptyChatEvents
                    }
                }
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

@Config(sdk = [35])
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
        val listService =
            FakeChatListService().apply {
                listRead = { initialDraftChatEvents() }
                statusRead = { EmptyIndicators }
            }
        val composerService = DraftOrderingComposerService("Send this")
        val target = ComposerTarget(threadId = CHAT_PERSONAL)
        val cache = InMemoryChatListCache()
        val (chats, composer) =
            compose.runOnUiThread {
                val list = store.testModel {
                    listOnlyModel(
                        service = listService,
                        cache = cache,
                        projectCache = cache,
                        identity = identity,
                        dispatcher = Dispatchers.Unconfined,
                        readDetail = { error("Unexpected thread detail") },
                        wallMillis = { 1_000L },
                        onFailure = { throw it },
                    )
                }
                val editor = store.testModel {
                    ChatComposerModel(
                        service = composerService,
                        store = journalStore,
                        identity = identity,
                        authorized = { true },
                        onFailure = { throw it },
                        accepted = {},
                        sendActions = list.composerSendActions(),
                    )
                }
                list to editor
            }
        val draftIcon = hasTestTag("chat_draft_icon")
        try {
            compose.setContent {
                OkouTheme {
                    val listState = chats.uiState.collectAsState()
                    val composerState = composer.uiState.collectAsState()
                    val state = listState.value
                    ChatListScreen(
                        state = state,
                        draftIds =
                            rememberChatDraftIds(
                                state.threads,
                                composerState,
                                state.draftListReadOrder,
                            ),
                        open = {},
                        provisionalChats = state.acceptedNewChats,
                        openProvisional = {},
                        performRowAction = { _, _ -> false },
                        moveFocus = null,
                        onMoveFocusFinished = {},
                        manageChat = { _, _ -> },
                        renameProject = { _, _ -> },
                        setProjectArchived = { _, _ -> false },
                        stepProject = { _, _ -> false },
                        renameFocus = null,
                        onRenameFocusFinished = {},
                        requestDeleteProject = {},
                        confirmingProjectDelete = null,
                        projectExpansion = null,
                        listState = rememberLazyListState(),
                        undoReturnFocus = remember { DirectoryReturnFocus() },
                        newChat = {},
                        selectFilter = {},
                        selectedChatId = if (wide) CHAT_PERSONAL else null,
                        wide = wide,
                        newChatEnabled = true,
                        chatActionsEnabled = true,
                        cachedRowsOpen = false,
                        startupPending = false,
                        startupRecovery = null,
                        ground = { Color.White },
                        feedback = {},
                    )
                }
            }
            compose.runOnUiThread {
                chats.refresh()
                composer.open(target)
            }
            waitMainIdle("initial draft icon visible") {
                chats.state.threads.singleOrNull()?.hasDraft == true &&
                    composer.uiState.value.journal?.drafts?.get(target.key)?.text == "Send this"
            }
            compose.onNode(draftIcon, useUnmergedTree = true).assertExists()

            // In-flight list read started before send cannot resurrect the sent draft.
            val syncStarted = CompletableDeferred<Unit>()
            val staleSync = CompletableDeferred<ChatEvents>()
            val rebaseStarted = CompletableDeferred<Unit>()
            val rebaseAfterSend = CompletableDeferred<ChatSnapshot>()
            listService.eventsRead = { since ->
                when (since) {
                    17L -> {
                        syncStarted.complete(Unit)
                        staleSync.await()
                    }
                    118L ->
                        draftTailEvent(
                            id = checkNotNull(composerService.lastSortEventId),
                            seq = 119,
                            hasDraft = true,
                        )
                    else -> EmptyChatEvents
                }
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
            compose.onNode(draftIcon, useUnmergedTree = true).assertDoesNotExist()

            compose.runOnUiThread {
                staleSync.complete(draftTailEvents(18L..118L, hasDraft = true))
            }
            waitMainIdle("stale sync published and rebase started") { rebaseStarted.isCompleted }
            compose.onNode(draftIcon, useUnmergedTree = true).assertDoesNotExist()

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
            compose.onNode(draftIcon, useUnmergedTree = true).assertExists()

            // A clear confirmed while a second rebase is in flight beats the stale rebase.
            val secondRebaseStarted = CompletableDeferred<Unit>()
            val rebaseDuringClear = CompletableDeferred<ChatSnapshot>()
            listService.eventsRead = { since ->
                when (since) {
                    119L -> draftTailEvents(120L..220L, hasDraft = true)
                    else -> EmptyChatEvents
                }
            }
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
            compose.onNode(draftIcon, useUnmergedTree = true).assertDoesNotExist()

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
            compose.onNode(draftIcon, useUnmergedTree = true).assertDoesNotExist()

            // Fresh list sync started after the clear reveals another device's replacement.
            listService.eventsRead = { EmptyChatEvents }
            compose.runOnUiThread { chats.refreshList() }
            waitMainIdle("fresh list sync after clear") {
                chats.state.draftListReadOrder >= clearOrder
            }
            compose.onNode(draftIcon, useUnmergedTree = true).assertExists()
        } finally {
            compose.runOnUiThread { store.clear() }
            runBlocking { journalStore.close() }
        }
    }
}
