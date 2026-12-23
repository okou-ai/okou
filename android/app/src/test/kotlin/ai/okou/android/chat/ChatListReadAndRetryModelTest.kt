package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListReadAndRetryModelTest : ChatListModelTestFixture() {
    private fun tooMany(retryAfter: Long? = null) = ApiFailure.Http(429, null, null, retryAfter)

    @Test
    fun rowAndReadOwnersWireChatWriteRetriesOnHttp429() = runTest {
        val events = mutableListOf(chatEventWire())
        val archiveWrites = mutableListOf<Pair<Long, String>>()
        val readWrites = mutableListOf<Long>()
        var unread = true
        val source =
            Service().apply {
                listRead = { page(events) }
                statusRead = { if (unread) unreadIndicators() else readIndicators }
                detailRead = { ThreadDetail(if (unread) null else CHAT_DATE) }
                readWrite = { _, _ ->
                    readWrites += testScheduler.currentTime
                    if (readWrites.size == 1) throw tooMany(2L)
                    unread = false
                    ReadState(CHAT_DATE)
                }
                archiveWrite = { _, _, eventId ->
                    archiveWrites += testScheduler.currentTime to eventId
                    if (archiveWrites.size == 1) throw tooMany(2L)
                    events += chatEventWire(eventId, 18, kind = "archived")
                }
            }
        withRefreshedModel(source) { model ->
            val readStart = testScheduler.currentTime
            runRowAction(model, ChatRowAction.MarkRead)
            assertAtBoundary(2_000, 1) { readWrites.size }
            assertEquals(listOf(0L, 2_000L), readWrites.map { it - readStart })
            assertFalse(model.uiState.value.isUnread(CHAT_PERSONAL))

            val archiveStart = testScheduler.currentTime
            runRowAction(model, ChatRowAction.Archive)
            assertAtBoundary(2_000, 1) { archiveWrites.size }
            assertEquals(listOf(0L, 2_000L), archiveWrites.map { it.first - archiveStart })
            assertEquals(1, archiveWrites.map { it.second }.distinct().size)
            assertTrue(model.uiState.value.threads.single().archived)
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun deleteRetries429WithRetryAfterAndShortCircuitsWhenFeedConfirmsDeletion() = runTest {
        val events = mutableListOf(chatEventWire())
        val deletes = mutableListOf<Pair<Long, String>>()
        val source =
            Service().apply {
                listRead = { page(events) }
                deleteWrite = { _, eventId ->
                    deletes += testScheduler.currentTime to eventId
                    when (deletes.size) {
                        1 -> throw tooMany(2L)
                        2 -> throw ApiFailure.Network(ConnectException("Offline"))
                        else -> events += chatEventWire(eventId, 18, kind = "deleted")
                    }
                }
            }
        withRefreshedModel(source) { model ->
            val started = testScheduler.currentTime
            runRowAction(model, ChatRowAction.Delete)
            assertEquals(1, deletes.size)
            assertAtBoundary(2_000, 1, 2) { deletes.size }
            advance(3_000)
            assertEquals(listOf(0L, 2_000L, 5_000L), deletes.map { it.first - started })
            assertEquals(1, deletes.map { it.second }.distinct().size)
            assertTrue(model.uiState.value.threads.isEmpty())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }

        // Concurrent canonical deletion during backoff settles without retrying the delete write.
        val concurrentEvents = mutableListOf(chatEventWire())
        val concurrentDeletes = mutableListOf<String>()
        val concurrent =
            Service().apply {
                listRead = { page(concurrentEvents) }
                deleteWrite = { _, eventId ->
                    concurrentDeletes += eventId
                    throw tooMany(3L)
                }
            }
        withRefreshedModel(concurrent) { model ->
            runRowAction(model, ChatRowAction.Delete)
            assertEquals(1, concurrentDeletes.size)
            concurrentEvents +=
                chatEventWire("77777777-7777-4777-8777-777777777777", 18, kind = "deleted")
            model.refreshList()
            runCurrent()
            advance(3_000)
            assertEquals(1, concurrentDeletes.size)
            assertTrue(model.uiState.value.threads.isEmpty())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    private fun cachedCheckpoint(): HistoryCheckpoint {
        val event =
            HistoryEvent.decode(
                historyEventWire(HISTORY_LAST_EVENT, 37, CHAT_IN_PROJECT, "run.completed"),
            )
        return HistoryCheckpoint(
            CHAT_IN_PROJECT,
            listOf(event),
            HistoryCursor(event.id, event.seqId),
        )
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

        fun assertReadState(submissions: Int, unread: Boolean) {
            assertEquals("submissions", submissions, service.submissions)
            assertEquals("unread", unread, unread())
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
    }

    private fun cachedVisitTest(
        setup: HistoryService.() -> Unit,
        beforeOpen: TestScope.(ChatListModel) -> Unit = {},
        block: suspend VisitEnv.() -> Unit,
    ) = runTest {
        val service = HistoryService(gateHistoryRows = true).apply(setup)
        withRefreshedModel(service, settle = true) { model ->
            workspaceCache.saveHistory(cachedCheckpoint(), 100L)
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
            assertReadState(1, unread = false)
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.unreadChatIds())
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.projectUnreadChatIds())
            assertNull(model.history.uiState.value.confirmation)

            syncAndConfirm(checkCacheCleared = true)
            assertReadState(1, unread = false)
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
        }

    @Test
    fun leavingAfterCachedDisplayKeepsProjectionThroughRetriesAndRollsBackOnTerminalFailure() =
        cachedVisitTest(
            setup = { mark = { throw ApiFailure.Network(ConnectException("Offline")) } },
        ) {
            confirm()
            assertReadState(1, unread = false)
            model.history.endVisit(visit)
            scope.advance(3_000)
            assertReadState(2, unread = false)
            scope.advance(3_000)
            assertReadState(3, unread = true)
            assertEquals(List(3) { HISTORY_LAST_EVENT }, service.readBoundaries)
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
            service.syncGate.complete(Unit)
        }

    @Test
    fun staleCacheLocallyReadChatAndPendingManualUnreadRejectCachedAdmission() {
        cachedVisitTest(
            setup = {
                statusRead = { unreadIndicators(CHAT_IN_PROJECT, newerReadAt) }
                followingTerminal = newerReadAt
                succeedRead(newerReadAt)
            },
        ) {
            assertFalse(canConfirmCached())
            confirm()
            assertReadState(0, unread = true)
            syncAndConfirm()
            assertReadState(1, unread = false)
            assertEquals(listOf(nextTerminalId), service.readBoundaries)
        }

        cachedVisitTest(setup = { statusRead = { readIndicators } }) {
            assertFalse(canConfirmCached())
            confirm()
            assertEquals(0, service.submissions)
            syncAndConfirm()
            assertEquals(1, service.submissions)
        }

        val manualUnreadGate = CompletableDeferred<ReadState>()
        cachedVisitTest(
            setup = {
                statusRead = { readIndicators }
                markExplicitlyUnread = { manualUnreadGate.await() }
            },
            beforeOpen = { model ->
                runRowAction(model, ChatRowAction.MarkUnread, CHAT_IN_PROJECT)
            },
        ) {
            assertFalse(canConfirmCached())
            confirm()
            assertReadState(0, unread = true)
            manualUnreadGate.complete(ReadState(null))
            service.syncGate.complete(Unit)
        }
    }

    @Test
    fun failedCachedReadDoesNotLoopOnRecompositionOrSameOpenSyncAndRetriesOnRefresh() =
        cachedVisitTest(
            setup = {
                mark = {
                    if (submissions == 1) throw ApiFailure.Http(503, null, null, null)
                    statusRead = { readIndicators }
                    ReadState(CHAT_DATE)
                }
            },
        ) {
            visit.confirmDisplayed(cached)
            val _ = visit.readState.first { it == HistoryReadState.Failed }
            scope.runCurrent()
            assertReadState(1, unread = true)

            // Simulate recomposition seeing unread again with the same cached confirmation.
            confirm()
            assertEquals(1, service.submissions)

            // Unchanged sync completion in the same open round must not hammer a failing 503 again.
            service.syncGate.complete(Unit)
            val synced = awaitSynced()
            assertEquals(cached, synced.confirmation)
            confirm(checkNotNull(synced.confirmation))
            assertEquals(1, service.submissions)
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
            assertReadState(2, unread = false)
        }

    @Test
    fun sameMillisecondNewerTerminalOrMissingAccessWithdrawsPendingCachedProjection() {
        val firstReceipt = CompletableDeferred<ReadState>()
        cachedVisitTest(
            setup = {
                followingTerminal = CHAT_DATE
                mark = {
                    if (submissions == 1) firstReceipt.await()
                    else {
                        statusRead = { readIndicators }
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
                env.assertReadState(1, unread = false)
                assertNull(model.history.uiState.value.confirmation)
                env.syncAndConfirm(checkCacheCleared = true)
                assertEquals(1, service.submissions)
            }
        }
}
