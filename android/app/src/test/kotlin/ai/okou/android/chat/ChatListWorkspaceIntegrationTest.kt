@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.api.httpError
import ai.okou.android.chat.ChatListFilter as Filter
import ai.okou.android.chat.ChatReadPhase as Phase
import ai.okou.android.chat.ChatRowAction as Action
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class ChatListWorkspaceIntegrationTest : ChatListWorkspaceTestFixture() {
    @Test
    fun aNewerDetailCheckSupersedesOnlyAnOlderDetailDenial() {
        val started = gate()
        val response = deferred<ThreadDetail>()
        catchUpModelTest({
            detailRead = {
                if (started.complete(Unit)) response.await() else ThreadDetail(null)
            }
        }) { _, model ->
            val id = CHAT_IN_PROJECT
            val history = historyCheckpoint(id)
            workspaceCache.saveHistory(history, 1234)
            val warming = workspaceCache.warmBaselineFor(id)
            val earlier = async { model.acceptedChatIsMissing(id) }
            started.await()
            assertEquals(false, model.acceptedChatIsMissing(id))
            response.completeExceptionally(httpError(404))
            assertNull(earlier.await())
            assertEquals(history, workspaceCache.loadHistory(id)?.checkpoint)
            workspaceHistory.denyWarmRead(warming)
            assertNull(workspaceCache.loadHistory(id))
        }
    }

    @Test
    fun acceptedChatMissingCheckHandlesDeletion403AndServiceFailure() {
        var status = 503
        catchUpModelTest(setup = { detailRead = { throw httpError(status) } }) { _, model ->
            val id = CHAT_IN_PROJECT
            val history = historyCheckpoint(id)
            workspaceCache.saveHistory(history, 1234)
            assertNull(model.acceptedChatIsMissing(id))
            assertEquals(history, workspaceCache.loadHistory(id)?.checkpoint)
            status = 403
            // Forbidden revokes cached content without proving that the chat was deleted.
            assertNull(model.acceptedChatIsMissing(id))
            advanceUntilIdle()
            assertNull(workspaceCache.loadHistory(id))
            status = 404
            workspaceCache.saveHistory(history, 1234)
            // forgetDeletedHistory registers the running removal synchronously before yielding IO.
            workspaceHistory.forgetDeletedHistory(id)
            val missing =
                async(start = CoroutineStart.UNDISPATCHED) { model.acceptedChatIsMissing(id) }
            assertEquals(true, missing.await())
            advanceUntilIdle()
            assertNull(workspaceCache.loadHistory(id))
        }
    }

    private inner class ReopenedChatService(private val applyUndo: Boolean = false) : Service() {
        private val reply = testHistoryEvent(type = "run.completed")
        val unread = mutableSetOf(CHAT_PERSONAL)
        var beforeIndicatorResponse: suspend () -> Unit = {}

        override suspend fun indicators() =
            Indicators(
                    unread.associateWith { IndicatorValue.UNREAD },
                    unread.associateWith { CHAT_DATE },
                )
                .also { beforeIndicatorResponse() }

        override suspend fun threadDetail(threadId: String) =
            detailRead?.invoke(threadId)
                ?: ThreadDetail(if (threadId in unread) null else CHAT_DATE)

        override suspend fun historySnapshot(threadId: String): Nothing =
            throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
            if (cursor.seqId < reply.seqId)
                HistoryPage(listOf(reply), HistoryCursor(reply.id, reply.seqId), false)
            else HistoryPage(emptyList(), cursor, false)

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState =
            readWrite?.invoke(threadId, throughEventId)
                ?: run {
                    unread.remove(threadId)
                    ReadState(CHAT_DATE)
                }

        override suspend fun markUnread(threadId: String): ReadState =
            unreadWrite?.invoke(threadId)
                ?: run {
                    if (applyUndo) unread.add(threadId)
                    throw lostResponse()
                }
    }

    private suspend fun TestScope.openAndDisplayPersonal(
        model: ChatListModel,
        settle: Boolean = true,
    ) = run {
        val history = workspaceHistory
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
            assertTrue(awaitingReadback.hasRowActionFailures)
            assertEquals(HistoryReadState.Confirmed, openAndDisplayPersonal(model).readState.value)
            assertFalse(model.isUnread())
            assertNull(model.state.rowUndo)
        }

    @Test
    fun deleteReconcilesAcknowledgementRejectionLostResponseAndConcurrentDeletion() = runTest {
        for (status in listOf(204, 400, 404, null)) {
            var deletion: String? = null
            var readbackUnavailable = false
            val readbackGate = SuspendGate()
            val source =
                Service().apply {
                    detailRead = { ThreadDetail(null) }
                    historyRowsRead = { _, cursor -> HistoryPage(emptyList(), cursor, false) }
                    eventsRead = { since ->
                        if (deletion != null) readbackGate.hold()
                        when {
                            readbackUnavailable -> throw IOException("List readback unavailable")
                            since == null -> page()
                            since < 18 -> page(listOfNotNull(deletion))
                            else -> EmptyChatEvents
                        }
                    }
                    deleteWrite = { threadId, eventId ->
                        if (status != 400)
                            deletion =
                                deletedEvent(
                                    18,
                                    if (status == 404) AltEventId else eventId,
                                    threadId,
                                )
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
                workspaceHistory.open(model.singleThread)
                workspaceHistory.uiState.first { it.phase == HistoryPhase.Ready }
                assertEquals(position, workspaceHistory.restoreAnchor())
                model.performRowAction(CHAT_PERSONAL, Action.Delete)
                if (status != 400) {
                    readbackGate.started.await()
                    completeOnExit(readbackGate.release) {
                        val expected = if (status == 204) null else position
                        assertEquals(expected, workspaceHistory.restoreAnchor())
                        assertEquals(
                            status == 204,
                            workspaceHistory.uiState.value.transcript == null,
                        )
                    }
                }
                advanceUntilIdle()
                val state = model.state
                assertEquals(status == 400, workspaceHistory.uiState.value.transcript != null)
                if (status == 204) {
                    assertEquals(Phase.Failed, state.listPhase)
                    readbackUnavailable = false
                }
                val expectedPos = if (status == 400) position else null
                assertEquals(expectedPos, workspaceHistory.restoreAnchor())
                state.assertRowIdle(checkUndo = true, checkFailed = false)
                if (status == 400) {
                    assertEquals(CHAT_PERSONAL, state.threads.single().id)
                    assertTrue(state.hasRowActionFailures)
                } else {
                    if (status == 204) assertTrue(state.threads.single().hidden == true)
                    else assertTrue(state.threads.isEmpty())
                    assertFalse(state.hasRowActionFailures)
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
                started.signalAndAwait { held.await() }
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
            workspaceCache.saveHistory(checkpoint, 1234)
            val position = ConversationAnchor(HISTORY_LAST_EVENT, 12f)
            workspaceCache.saveReadingAnchor(chat.id, position)
            workspaceHistory.open(chat)
            workspaceHistory.uiState.first {
                it.phase == HistoryPhase.Ready && it.detailPhase == Phase.Ready
            }
            assertEquals(position, workspaceHistory.restoreReadingAnchor(chat.id))
            settleAfter { exercise(model, source) }
            assertEquals(retained, workspaceHistory.uiState.value.transcript != null)
            assertEquals(
                if (retained) position else null,
                workspaceHistory.restoreReadingAnchor(chat.id),
            )
            assertEquals(
                if (retained) checkpoint else null,
                workspaceCache.loadHistory(chat.id)?.checkpoint,
            )
            assertEquals(
                if (retained) position else null,
                workspaceCache.loadReadingAnchor(chat.id),
            )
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
            workspaceHistory.refresh()
            workspaceHistory.uiState.first { it.phase == HistoryPhase.Ready }
            held.completeExceptionally(httpError(404))
        }
        // Successful detail retry supersedes a read-cursor denial started during backoff.
        checkCursorDenial(retained = true) { model, service ->
            service.detail = { throw httpError(503) }
            runStep { workspaceHistory.invalidateDetail(CHAT_PERSONAL) }
            assertEquals(Phase.Loading, workspaceHistory.uiState.value.detailPhase)
            val held = service.holdNextDetail {
                assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkUnread))
            }
            workspaceHistory.uiState.first { it.detailPhase == Phase.Ready }
            held.completeExceptionally(httpError(404))
        }
        // Newer read-cursor check supersedes an older foreground detail denial.
        checkCursorDenial(retained = true) { model, service ->
            val held = service.holdNextDetail { workspaceHistory.invalidateDetail(CHAT_PERSONAL) }
            assertEquals(Phase.Loading, workspaceHistory.uiState.value.detailPhase)
            runRowAction(model, Action.MarkUnread)
            assertFalse(model.isUnread(CHAT_PERSONAL))
            assertEquals(Phase.Ready, workspaceHistory.uiState.value.detailPhase)
            assertEquals(ThreadDetail(null), workspaceHistory.uiState.value.detail)
            held.completeExceptionally(httpError(403))
        }
        // Read-cursor check during backoff cannot hide a later detail denial.
        checkCursorDenial(retained = false) { model, service ->
            service.detail = { throw httpError(503) }
            runStep { workspaceHistory.invalidateDetail(CHAT_PERSONAL) }
            val held = service.holdNextDetail {
                assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkUnread))
            }
            complete(held, ThreadDetail(null))
            assertEquals(Phase.Loading, workspaceHistory.uiState.value.detailPhase)
            service.detail = { throw httpError(403) }
        }
        // Another chat's detail success cannot hide the open chat's denial.
        checkCursorDenial(retained = false) { model, service ->
            val held = service.holdNextDetail { workspaceHistory.invalidateDetail(CHAT_PERSONAL) }
            assertEquals(false, model.acceptedChatIsMissing(CHAT_IN_PROJECT))
            assertEquals(Phase.Loading, workspaceHistory.uiState.value.detailPhase)
            held.completeExceptionally(httpError(403))
        }
    }
}
