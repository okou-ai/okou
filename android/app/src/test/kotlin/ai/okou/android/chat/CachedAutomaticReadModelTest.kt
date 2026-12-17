package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class CachedAutomaticReadModelTest : ChatListModelTestFixture() {
    private val read = Indicators(emptyMap(), emptyMap())
    private val newer = "2026-11-13T00:00:01.000Z"
    private val nextTerminalId = "88888888-8888-4888-8888-888888888889"

    private fun cachedCheckpoint(createdAt: String = CHAT_DATE): HistoryCheckpoint {
        val event =
            HistoryEvent.decode(
                historyEventWire(
                    HISTORY_LAST_EVENT,
                    37,
                    CHAT_IN_PROJECT,
                    "run.completed",
                    createdAt = createdAt,
                ),
            )
        return HistoryCheckpoint(
            CHAT_IN_PROJECT,
            listOf(event),
            HistoryCursor(event.id, event.seqId),
        )
    }

    private inner class HistoryService : Service() {
        val readBoundaries = mutableListOf<String?>()
        val syncGate = CompletableDeferred<Unit>()
        var mark: suspend () -> ReadState = { ReadState(CHAT_DATE) }
        var markExplicitlyUnread: suspend () -> ReadState = { ReadState(null) }
        var followingTerminal: String? = null
        var beforeHistoryRows: suspend () -> Unit = { syncGate.await() }

        init {
            val proj =
                chatEventWire(
                    "77777777-7777-4777-8777-777777777777",
                    23,
                    CHAT_IN_PROJECT,
                    extra = ""","projectId":"$CHAT_PROJECT"""",
                )
            listRead = { page(listOf(chatEventWire(), proj)) }
            statusRead = { unreadIndicators(CHAT_IN_PROJECT, CHAT_DATE) }
        }

        fun submissions() = readBoundaries.size

        fun succeedRead(at: String = CHAT_DATE) {
            mark = {
                statusRead = { read }
                ReadState(at)
            }
        }

        override suspend fun historySnapshot(threadId: String): Nothing =
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            beforeHistoryRows()
            val first = historyEventWire(HISTORY_LAST_EVENT, 37, threadId, "run.completed")
            val following = followingTerminal?.let {
                historyEventWire(
                    nextTerminalId,
                    38,
                    threadId,
                    "run.completed",
                    run = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    createdAt = it,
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

    private inner class VisitEnv(
        val scope: TestScope,
        val service: HistoryService,
        val model: ChatListModel,
        val visit: ConversationReadSession,
        val cachedState: ConversationUiState,
        val cached: HistoryConfirmation,
    ) {
        fun unread() = model.uiState.value.isUnread(CHAT_IN_PROJECT)

        fun assertRead(count: Int, isUnread: Boolean) {
            assertEquals(count, service.submissions())
            assertEquals(isUnread, unread())
        }

        fun canConfirmCached() =
            model.uiState.value.canConfirmCachedRead(CHAT_IN_PROJECT, cached.readBoundary)

        suspend fun awaitSynced() = model.history.uiState.first { it.confirmation != null }

        fun confirm(c: HistoryConfirmation = cached, settle: Boolean = false) {
            visit.confirmDisplayed(c)
            if (settle) scope.advanceUntilIdle() else scope.runCurrent()
        }

        suspend fun syncAndConfirm(checkCacheCleared: Boolean = false) {
            service.syncGate.complete(Unit)
            val synced = awaitSynced()
            if (checkCacheCleared) assertNull(synced.cachedConfirmation)
            confirm(checkNotNull(synced.confirmation), settle = true)
        }

        fun advance(ms: Long) {
            scope.advanceTimeBy(ms)
            scope.runCurrent()
        }
    }

    private fun cachedVisitTest(
        createdAt: String = CHAT_DATE,
        setup: HistoryService.() -> Unit = {},
        beforeOpen: TestScope.(ChatListModel) -> Unit = {},
        block: suspend VisitEnv.() -> Unit,
    ) = runTest {
        val service = HistoryService().apply(setup)
        withRefreshedModel(service, settle = true) { model ->
            model.cache.saveHistory(cachedCheckpoint(createdAt), 100L)
            beforeOpen(model)
            val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
            model.history.open(chat)
            val visit =
                checkNotNull(
                    model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                )
            val cachedState = model.history.uiState.first { it.cachedConfirmation != null }
            VisitEnv(
                    this,
                    service,
                    model,
                    visit,
                    cachedState,
                    checkNotNull(cachedState.cachedConfirmation),
                )
                .block()
        }
    }

    @Test
    fun upToDateCachedTranscriptMarksUnreadImmediatelyAndDeduplicatesNetworkSync() =
        cachedVisitTest(
            setup = { succeedRead() },
            beforeOpen = { assertTrue(it.uiState.value.isUnread(CHAT_IN_PROJECT)) },
        ) {
            assertEquals(ChatListSource.Cache, cachedState.source)
            assertNull(cachedState.confirmation)
            assertTrue(canConfirmCached())
            confirm()
            assertRead(1, false)
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.unreadChatIds())
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.projectUnreadChatIds())
            assertNull(model.history.uiState.value.confirmation)

            syncAndConfirm(checkCacheCleared = true)
            assertRead(1, false)
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
        }

    @Test
    fun leavingAfterCachedDisplayKeepsProjectionThroughRetriesAndRollsBackOnTerminalFailure() =
        cachedVisitTest(
            setup = { mark = { throw ApiFailure.Network(ConnectException("Offline")) } },
        ) {
            confirm()
            assertRead(1, false)
            model.history.endVisit(visit)
            advance(3_000)
            assertRead(2, false)
            advance(3_000)
            assertRead(3, true)
            assertEquals(List(3) { HISTORY_LAST_EVENT }, service.readBoundaries)
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
            service.syncGate.complete(Unit)
        }

    @Test
    fun staleCacheLocallyReadChatAndPendingManualUnreadRejectCachedAdmission() {
        cachedVisitTest(
            createdAt = CHAT_DATE,
            setup = {
                statusRead = { unreadIndicators(CHAT_IN_PROJECT, newer) }
                followingTerminal = newer
                succeedRead(newer)
            },
        ) {
            assertFalse(canConfirmCached())
            confirm()
            assertRead(0, true)
            syncAndConfirm()
            assertRead(1, false)
            assertEquals(listOf(nextTerminalId), service.readBoundaries)
        }

        cachedVisitTest(setup = { statusRead = { read } }) {
            assertFalse(canConfirmCached())
            confirm()
            assertEquals(0, service.submissions())
            syncAndConfirm()
            assertEquals(1, service.submissions())
        }

        val manualUnreadGate = CompletableDeferred<ReadState>()
        cachedVisitTest(
            setup = {
                statusRead = { read }
                markExplicitlyUnread = { manualUnreadGate.await() }
            },
            beforeOpen = { model ->
                assertTrue(model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkUnread))
                runCurrent()
            },
        ) {
            assertFalse(canConfirmCached())
            confirm()
            assertRead(0, true)
            manualUnreadGate.complete(ReadState(null))
            service.syncGate.complete(Unit)
        }
    }

    @Test
    fun failedCachedReadDoesNotLoopOnRecompositionOrSameOpenSyncAndRetriesOnRefresh() =
        cachedVisitTest(
            setup = {
                mark = {
                    if (submissions() == 1) throw ApiFailure.Http(503, null, null, null)
                    statusRead = { read }
                    ReadState(CHAT_DATE)
                }
            },
        ) {
            visit.confirmDisplayed(cached)
            val _ = visit.readState.first { it == HistoryReadState.Failed }
            scope.runCurrent()
            assertRead(1, true)

            // Simulate recomposition seeing unread again with the same cached confirmation.
            confirm()
            assertEquals(1, service.submissions())

            // Unchanged sync completion in the same open round must not hammer a failing 503 again.
            service.syncGate.complete(Unit)
            val synced = awaitSynced()
            assertEquals(cached, synced.confirmation)
            confirm(checkNotNull(synced.confirmation))
            assertEquals(1, service.submissions())
            assertEquals(HistoryReadState.Failed, visit.readState.value)

            // A subsequent refresh starts a new round and retries cleanly once.
            model.history.refresh()
            val refreshed =
                model.history.uiState.first {
                    it.confirmation != null && it.confirmation != synced.confirmation
                }
            visit.confirmDisplayed(checkNotNull(refreshed.confirmation))
            val _ = visit.readState.first { it == HistoryReadState.Confirmed }
            scope.advanceUntilIdle()
            assertRead(2, false)
        }

    @Test
    fun sameMillisecondNewerTerminalOrMissingAccessWithdrawsPendingCachedProjection() {
        val firstReceipt = CompletableDeferred<ReadState>()
        cachedVisitTest(
            setup = {
                followingTerminal = CHAT_DATE
                mark = {
                    if (submissions() == 1) firstReceipt.await()
                    else {
                        statusRead = { read }
                        ReadState(CHAT_DATE)
                    }
                }
            },
        ) {
            confirm()
            assertFalse(unread())
            service.syncGate.complete(Unit)
            val synced = awaitSynced()
            assertTrue(unread())
            firstReceipt.completeExceptionally(
                ApiFailure.Http(
                    400,
                    "BAD_REQUEST",
                    "Read boundary overlaps a later terminal event",
                    null,
                ),
            )
            scope.runCurrent()
            assertTrue(unread())
            confirm(checkNotNull(synced.confirmation), settle = true)
            assertEquals(listOf(HISTORY_LAST_EVENT, nextTerminalId), service.readBoundaries)
            assertFalse(unread())
        }

        val missingReceipt = CompletableDeferred<ReadState>()
        cachedVisitTest(
            setup = {
                beforeHistoryRows = {
                    syncGate.await()
                    throw ApiFailure.Http(403, null, null, null)
                }
                mark = { missingReceipt.await() }
            },
        ) {
            confirm()
            assertFalse(unread())
            service.syncGate.complete(Unit)
            assertNull(
                model.history.uiState.first { it.phase == HistoryPhase.Missing }.cachedConfirmation,
            )
            assertTrue(unread())
            missingReceipt.completeExceptionally(ApiFailure.Http(403, null, null, null))
        }
    }

    @Test
    fun inMemoryRecentCacheAdmitsImmediateReadWhenUnreadWhileKeepingNetworkConfirmationNull() =
        runTest {
            var holdSync: CompletableDeferred<Unit>? = null
            val service =
                HistoryService().apply {
                    beforeHistoryRows = {
                        val gate = holdSync
                        if (gate != null) gate.await()
                    }
                    succeedRead()
                }
            withRefreshedModel(service, settle = true) { model ->
                val projectChat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
                val personalChat = model.uiState.value.threads.single { it.id == CHAT_PERSONAL }
                for (chat in listOf(projectChat, personalChat)) {
                    model.history.open(chat)
                    val _ = model.history.uiState.first { it.phase == HistoryPhase.Ready }
                }

                holdSync = service.syncGate
                model.history.open(projectChat)
                val restored = model.history.uiState.value
                assertEquals(ChatListSource.Cache, restored.source)
                assertNull(restored.confirmation)
                assertNotNull(restored.cachedConfirmation)

                val visit =
                    checkNotNull(model.history.beginVisit(projectChat.id, restored.generation))
                val env =
                    VisitEnv(
                        this,
                        service,
                        model,
                        visit,
                        restored,
                        checkNotNull(restored.cachedConfirmation),
                    )
                env.confirm()
                env.assertRead(1, false)
                assertNull(model.history.uiState.value.confirmation)
                env.syncAndConfirm(checkCacheCleared = true)
                assertEquals(1, service.submissions())
            }
        }
}
