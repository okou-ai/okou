package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ChatListAutomaticReadModelTest : ChatListWorkspaceTestFixture() {
    private suspend fun ConversationHistoryModel.awaitConfirmation() =
        checkNotNull(uiState.first { it.confirmation != null }.confirmation)

    private fun ChatListModel.thread(id: String) = uiState.value.threads.single { it.id == id }

    private suspend fun TestScope.displayLatest(model: ChatListModel): ConversationReadSession {
        val chat = model.thread(CHAT_IN_PROJECT)
        val history = workspaceHistory
        history.open(chat)
        val visit = checkNotNull(history.beginVisit(chat.id, history.uiState.value.generation))
        runStep { visit.confirmDisplayed(history.awaitConfirmation()) }
        return visit
    }

    private suspend fun ConversationHistoryModel.synchronizeNextTerminal(): HistoryConfirmation {
        refresh()
        return checkNotNull(uiState.first { it.confirmation?.cursor?.seqId == 38L }.confirmation)
    }

    private fun ChatListModel.isProjectChatUnread() = uiState.value.isUnread(CHAT_IN_PROJECT)

    private fun ChatListModel.assertProjectUnreadViews(expected: Boolean) {
        val state = uiState.value
        assertEquals(expected, state.isUnread(CHAT_IN_PROJECT))
        assertEquals(expected, CHAT_IN_PROJECT in state.unreadChatIds())
        assertEquals(expected, CHAT_IN_PROJECT in state.projectUnreadChatIds())
    }

    private fun ChatListModel.assertNoRowActionFailures() =
        assertFalse(uiState.value.hasRowActionFailures)

    private fun TestScope.advanceRetry() = advanceAndRun(3_000)

    private fun gated() = CompletableDeferred<ReadState>().let { it to gatedService(it) }

    private fun gatedService(vararg receipts: CompletableDeferred<ReadState>) =
        HistoryService().apply { mark = { receipts[submissions - 1].await() } }

    private fun failingConnectService(message: String? = null) =
        HistoryService().apply {
            val error = message?.let(::ConnectException) ?: ConnectException()
            mark = { throw ApiFailure.Network(error) }
        }

    private fun displayedTest(
        service: HistoryService = HistoryService(),
        setup: HistoryService.() -> Unit = {},
        authorized: () -> Boolean = { true },
        block: suspend TestScope.(HistoryService, ChatListModel, ConversationReadSession) -> Unit,
    ) = runTest {
        service.setup()
        withRefreshedModel(service, settle = true, authorized = authorized) { model ->
            block(service, model, displayLatest(model))
        }
    }

    private fun gatedDisplayedTest(
        setup: HistoryService.() -> Unit = {},
        authorized: () -> Boolean = { true },
        block:
            suspend TestScope.(
                CompletableDeferred<ReadState>,
                HistoryService,
                ChatListModel,
                ConversationReadSession,
            ) -> Unit,
    ) {
        val (receipt, service) = gated()
        displayedTest(service, setup, authorized) { s, model, visit ->
            block(receipt, s, model, visit)
        }
    }

    private suspend fun TestScope.syncAndDisplayNext(
        service: HistoryService,
        visit: ConversationReadSession,
        at: String = newerReadAt,
        settle: Boolean = false,
    ) {
        service.followingTerminal = at
        visit.confirmDisplayed(workspaceHistory.synchronizeNextTerminal())
        if (settle) advanceUntilIdle() else runCurrent()
    }

    private fun assertRead(s: HistoryService, m: ChatListModel, count: Int, unread: Boolean) {
        assertEquals(count, s.submissions)
        assertEquals(unread, m.isProjectChatUnread())
    }

    private fun TestScope.completeRead(d: CompletableDeferred<ReadState>) {
        val _ = d.complete(ReadState(CHAT_DATE))
        runCurrent()
    }

    private fun TestScope.failRead(
        d: CompletableDeferred<ReadState>,
        err: Throwable? = null,
        settle: Boolean = false,
    ) {
        val _ = d.completeExceptionally(err ?: ApiFailure.Network(IOException("Response lost")))
        if (settle) advanceUntilIdle() else runCurrent()
    }

    private fun TestScope.publishUnread(s: HistoryService, m: ChatListModel) {
        s.statusRead = { unreadIndicators(CHAT_IN_PROJECT, newerReadAt) }
        refreshIndicators(m, settle = true)
    }

    @Test
    fun authoritativeSynchronizationKeepsTheUndisplayedTerminalUnreadAfterTheOlderReceipt() =
        runTest {
            val realtime = TestRealtimeService()
            val releaseFirst = CompletableDeferred<Unit>()
            val service = HistoryService()
            var serverReadAt: String? = null
            service.statusRead = {
                val latest = service.followingTerminal ?: CHAT_DATE
                if (serverReadAt == latest) readIndicators
                else unreadIndicators(CHAT_IN_PROJECT, latest)
            }
            service.mark = {
                val through = service.readBoundaries.last()
                if (service.submissions == 1) releaseFirst.await()
                val receipt =
                    when (through) {
                        HISTORY_LAST_EVENT -> CHAT_DATE
                        nextTerminalId -> newerReadAt
                        null -> service.followingTerminal ?: CHAT_DATE
                        else -> error("Unexpected read boundary")
                    }
                serverReadAt = receipt
                ReadState(receipt)
            }
            withCatchUpModel(service, realtime) { model ->
                model.refresh()
                settleAfter { updates.foreground(true) }
                val visit = displayLatest(model)
                assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
                model.assertProjectUnreadViews(false)
                service.followingTerminal = newerReadAt
                val next = workspaceHistory.synchronizeNextTerminal()
                runStep { releaseFirst.complete(Unit) }
                settleAfter { realtime.invalidate(ChatChanges(readCursor = true)) }
                assertEquals(CHAT_DATE, serverReadAt)
                assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
                val actual = model.uiState.value.indicators?.unreadAt?.get(CHAT_IN_PROJECT)
                assertEquals(newerReadAt, actual)
                model.assertProjectUnreadViews(true)
                settleAfter { visit.confirmDisplayed(next) }
                settleAfter { realtime.invalidate(ChatChanges(readCursor = true)) }
                assertEquals(newerReadAt, serverReadAt)
                assertEquals(listOf(HISTORY_LAST_EVENT, nextTerminalId), service.readBoundaries)
                assertEquals(emptyMap<String, String>(), model.uiState.value.indicators?.unreadAt)
                model.assertProjectUnreadViews(false)
            }
        }

    @Test
    fun rejectedBoundaryRestoresUnreadSilentlyWithoutAnUnboundedRequest() =
        gatedDisplayedTest { receipt, service, model, visit ->
            assertFalse(model.isProjectChatUnread())
            val failure = httpError(404, "NOT_FOUND", message = "Read boundary not found")
            failRead(receipt, failure, settle = true)
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertEquals(HistoryReadState.Failed, visit.readState.value)
            assertTrue(model.isProjectChatUnread())
            model.assertNoRowActionFailures()
        }

    @Test
    fun aLaterTerminalWithTheSameTimestampStaysUnreadWhileTheOlderReadIsPending() =
        gatedDisplayedTest { receipt, service, model, visit ->
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertFalse(model.isProjectChatUnread())
            service.followingTerminal = CHAT_DATE
            val latest = workspaceHistory.synchronizeNextTerminal()
            assertEquals(HistoryReadState.Pending, visit.readState.value)
            model.assertProjectUnreadViews(true)
            val failure =
                httpError(400, "BAD_REQUEST", "Read boundary overlaps a later terminal event")
            failRead(receipt, failure)
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertTrue(model.isProjectChatUnread())
            model.assertNoRowActionFailures()
            service.succeedRead()
            settleAfter { visit.confirmDisplayed(latest) }
            assertEquals(listOf(HISTORY_LAST_EVENT, nextTerminalId), service.readBoundaries)
            assertFalse(model.isProjectChatUnread())
        }

    @Test
    fun aSuccessfulOlderReceiptCannotClearALaterTerminalAtTheSameTimestamp() =
        gatedDisplayedTest { receipt, service, model, visit ->
            service.followingTerminal = CHAT_DATE
            val latest = workspaceHistory.synchronizeNextTerminal()
            model.assertProjectUnreadViews(true)

            // The server prepared the receipt before the later terminal became visible.
            val refresh = CompletableDeferred<Indicators>()
            service.statusRead = { refresh.await() }
            completeRead(receipt)
            model.assertProjectUnreadViews(true)
            refresh.complete(unreadIndicators(CHAT_IN_PROJECT))
            service.succeedRead()
            settleAfter { visit.confirmDisplayed(latest) }
            assertEquals(listOf(HISTORY_LAST_EVENT, nextTerminalId), service.readBoundaries)
            model.assertProjectUnreadViews(false)
        }

    @Test
    fun aWarmedTerminalAtTheSameTimestampSurvivesTheOldReceiptBeforeNetworkSync() =
        gatedDisplayedTest { receipt, service, model, _ ->
            val history = workspaceHistory
            history.open(model.thread(CHAT_PERSONAL))
            service.followingTerminal = CHAT_DATE
            val baselines = workspaceCache.historyBaselines(listOf(CHAT_IN_PROJECT))
            val cursor = baselines.getValue(CHAT_IN_PROJECT).requestCursor
            val tail = service.historyRows(CHAT_IN_PROJECT, cursor).rows
            workspaceCache.appendWarmedHistories(
                baselines,
                mapOf(CHAT_IN_PROJECT to tail),
                confirmedAt = 200L,
            ) {
                history.uiState.value.thread?.id
            }

            service.beforeHistoryRows = { service.syncGate.await() }
            history.open(model.thread(CHAT_IN_PROJECT))
            val restored =
                history.uiState.first {
                    it.cachedConfirmation?.readBoundary?.eventId == nextTerminalId
                }
            model.assertProjectUnreadViews(true)
            service.statusRead = { readIndicators }
            completeRead(receipt)
            model.assertProjectUnreadViews(true)

            val visit = checkNotNull(history.beginVisit(CHAT_IN_PROJECT, restored.generation))
            service.succeedRead()
            runStep { visit.confirmDisplayed(checkNotNull(restored.cachedConfirmation)) }
            assertEquals(listOf(HISTORY_LAST_EVENT, nextTerminalId), service.readBoundaries)
            model.assertProjectUnreadViews(false)
            service.syncGate.complete(Unit)
        }

    @Test
    fun staleIndicatorsStayHiddenAndAReceiptDoesNotConsumeANewerUnreadTerminal() = runTest {
        val (receipt, service) = gated()
        val nextIndicators = CompletableDeferred<Indicators>()
        withRefreshedModel(service, settle = true) { model ->
            assertTrue(model.isProjectChatUnread())
            val _ = displayLatest(model)
            assertFalse(model.isProjectChatUnread())
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.projectUnreadChatIds())
            refreshIndicators(model, settle = true)
            assertEquals(mapOf(CHAT_IN_PROJECT to CHAT_DATE), workspaceCache.loadUnread()?.unreadAt)
            assertFalse(model.isProjectChatUnread())
            publishUnread(service, model)
            assertTrue(model.isProjectChatUnread())
            service.statusRead = { nextIndicators.await() }
            completeRead(receipt)
            val expected = mapOf(CHAT_IN_PROJECT to newerReadAt)
            assertEquals(expected, model.uiState.value.indicators?.unreadAt)
            assertTrue(model.isProjectChatUnread())
            val _ = nextIndicators.complete(unreadIndicators(CHAT_IN_PROJECT, newerReadAt))
        }
    }

    @Test
    fun displayingANewerTerminalProjectsItBeforeTheOlderReceipt() {
        val oldReceipt = CompletableDeferred<ReadState>()
        val newReceipt = CompletableDeferred<ReadState>()
        displayedTest(gatedService(oldReceipt, newReceipt)) { service, model, visit ->
            assertRead(service, model, 1, unread = false)
            publishUnread(service, model)
            service.followingTerminal = newerReadAt
            val latest = workspaceHistory.synchronizeNextTerminal()
            assertTrue(model.isProjectChatUnread())
            runStep { visit.confirmDisplayed(latest) }
            assertRead(service, model, 1, unread = false)
            workspaceHistory.endVisit(visit)
            completeRead(oldReceipt)
            assertRead(service, model, 2, unread = false)
            failRead(newReceipt)
            assertTrue(model.isProjectChatUnread())
        }
    }

    @Test
    fun leavingTheReaderKeepsTheProjectionUntilSafeRetriesAreExhausted() =
        displayedTest(failingConnectService("Could not connect")) { service, model, visit ->
            assertRead(service, model, 1, unread = false)
            workspaceHistory.endVisit(visit)
            advanceRetry()
            assertRead(service, model, 2, unread = false)
            advanceRetry()
            assertRead(service, model, 3, unread = true)
            assertEquals(List(3) { HISTORY_LAST_EVENT }, service.readBoundaries)
            model.assertNoRowActionFailures()
        }

    @Test
    fun refreshingTheSameHistoryKeepsOneAutomaticReadRetryBudget() =
        displayedTest(failingConnectService()) { service, model, visit ->
            val historyRows = CompletableDeferred<Unit>()
            assertRead(service, model, 1, unread = false)
            service.beforeHistoryRows = { historyRows.await() }
            runStep { workspaceHistory.refresh() }
            assertEquals(HistoryPhase.Loading, workspaceHistory.uiState.value.phase)
            advanceRetry()
            assertRead(service, model, 2, unread = false)
            historyRows.complete(Unit)
            visit.confirmDisplayed(workspaceHistory.awaitConfirmation())
            advanceRetry()
            assertRead(service, model, 3, unread = true)
            model.assertNoRowActionFailures()
        }

    @Test
    fun losingHistoryAccessWithdrawsTheProjectionUntilAReadableDisplayReturns() =
        displayedTest(failingConnectService()) { service, model, visit ->
            assertRead(service, model, 1, unread = false)
            service.beforeHistoryRows = { throw httpError(403) }
            workspaceHistory.refresh()
            workspaceHistory.uiState.first { it.phase == HistoryPhase.Missing }
            assertTrue(model.isProjectChatUnread())
            service.beforeHistoryRows = {}
            service.succeedRead()
            workspaceHistory.refresh()
            visit.confirmDisplayed(workspaceHistory.awaitConfirmation())
            assertRead(service, model, 1, unread = false)
            advanceRetry()
            assertEquals(2, service.submissions)
            assertEquals(emptyMap<String, String>(), model.uiState.value.displayUnreadAt)
        }

    @Test
    fun aNewTerminalSynchronizedAfterBackStopsTheOlderReadFromRetrying() =
        displayedTest(
            setup = {
                mark = {
                    if (submissions == 1) throw ApiFailure.Network(ConnectException())
                    ReadState(newerReadAt)
                }
            },
        ) { service, model, visit ->
            assertRead(service, model, 1, unread = false)
            workspaceHistory.endVisit(visit)
            service.followingTerminal = newerReadAt
            val _ = workspaceHistory.synchronizeNextTerminal()
            workspaceHistory.open(model.thread(CHAT_PERSONAL))
            advanceRetry()
            assertRead(service, model, 1, unread = true)
        }

    @Test
    fun aNewerKnownUnreadTerminalWaitsForItsOwnDisplay() =
        displayedTest(
            setup = {
                statusRead = { unreadIndicators(CHAT_IN_PROJECT, newerReadAt) }
                mark = { ReadState(newerReadAt) }
            },
        ) { service, model, _ ->
            assertRead(service, model, 0, unread = true)
        }

    @Test
    fun anUnreadIndicatorWaitsForTheFirstTerminalToBeDisplayed() =
        displayedTest(
            setup = {
                firstEventType = "output.message"
                succeedRead()
            },
        ) { service, model, visit ->
            assertRead(service, model, 0, unread = true)
            syncAndDisplayNext(service, visit, at = CHAT_DATE, settle = true)
            assertRead(service, model, 1, unread = false)
        }

    @Test
    fun anUncertainReceiptKeepsReadbackFromAnotherDevice() =
        gatedDisplayedTest { receipt, service, model, visit ->
            assertFalse(model.isProjectChatUnread())
            service.statusRead = { readIndicators }
            refreshIndicators(model, settle = true)
            failRead(receipt)
            assertEquals(HistoryReadState.Failed, visit.readState.value)
            assertFalse(model.isProjectChatUnread())
            model.assertNoRowActionFailures()
        }

    @Test
    fun anOlderManualReadDoesNotDelayTheAutomaticProjectionOfNewlyDisplayedContent() = runTest {
        val manualReceipt = CompletableDeferred<ReadState>()
        val automaticReceipt = CompletableDeferred<ReadState>()
        val readbackStarted = CompletableDeferred<Unit>()
        val readback = CompletableDeferred<Indicators>()
        val service = gatedService(manualReceipt, automaticReceipt)
        withRefreshedModel(service, settle = true) { model ->
            model.selectFilter(ChatListFilter.Unread)
            runRowAction(model, ChatRowAction.MarkRead, CHAT_IN_PROJECT)
            assertEquals(1, service.submissions)
            publishUnread(service, model)
            assertTrue(model.isProjectChatUnread())
            service.followingTerminal = newerReadAt
            val _ = displayLatest(model)
            assertRead(service, model, 1, unread = false)
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.projectUnreadChatIds())
            service.statusRead = {
                readbackStarted.signalAndAwait { readback.await() }
            }
            manualReceipt.complete(ReadState(CHAT_DATE))
            runStep { readbackStarted.await() }
            assertEquals(2, service.submissions)
            assertEquals(listOf(null, nextTerminalId), service.readBoundaries)
            runStep { readback.complete(unreadIndicators(CHAT_IN_PROJECT, newerReadAt)) }
            assertFalse(model.isProjectChatUnread())
            val undo = checkNotNull(model.uiState.value.rowUndo)
            failRead(automaticReceipt)
            assertTrue(model.isProjectChatUnread())
            assertNull(model.uiState.value.rowUndo)
            assertFalse(model.undoRowAction(undo))
            model.assertNoRowActionFailures()
        }
    }

    @Test
    fun markingUnreadAfterSwitchingChatsTakesPrecedenceOverTheOutstandingAutomaticRead() {
        val explicit = CompletableDeferred<ReadState>()
        var markingUnread = false
        gatedDisplayedTest({
            markExplicitlyUnread = {
                markingUnread = true
                explicit.await()
            }
        }) { receipt, service, model, visit ->
            assertFalse(model.isProjectChatUnread())
            syncAndDisplayNext(service, visit)
            assertEquals(1, service.submissions)
            workspaceHistory.open(model.thread(CHAT_PERSONAL))
            runRowAction(model, ChatRowAction.MarkUnread, CHAT_IN_PROJECT)
            assertFalse(markingUnread)
            assertTrue(model.isProjectChatUnread())
            completeRead(receipt)
            assertTrue(markingUnread)
            assertTrue(model.isProjectChatUnread())
            val _ = explicit.complete(ReadState(null))
            advanceUntilIdle()
            assertRead(service, model, 1, unread = true)
            assertFalse(model.uiState.value.isUnread(CHAT_PERSONAL))
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
        }
    }

    @Test
    fun manualUnreadProceedsAsSoonAsAnAutomaticSubmissionFailsBeforeRetry() {
        var unreadWrites = 0
        gatedDisplayedTest({
            markExplicitlyUnread = {
                unreadWrites++
                ReadState(null)
            }
        }) { receipt, service, model, visit ->
            workspaceHistory.endVisit(visit)
            runRowAction(model, ChatRowAction.MarkUnread, CHAT_IN_PROJECT)
            assertEquals(0, unreadWrites)

            failRead(receipt, ApiFailure.Network(ConnectException("Offline")))
            assertEquals(1, unreadWrites)
            model.assertProjectUnreadViews(true)
            advanceUntilIdle()
            assertRead(service, model, 1, unread = true)
            model.assertNoRowActionFailures()
        }
    }

    @Test
    fun reopeningWhileMarkUnreadWaitsAllowsLaterDisplayedRepliesToBeRead() =
        verifyReopenedRead(displayBeforeReceipt = false)

    @Test
    fun aDisplayQueuedOnReopenWaitsForMarkUnreadToFinish() =
        verifyReopenedRead(displayBeforeReceipt = true)

    private fun verifyReopenedRead(displayBeforeReceipt: Boolean) {
        val receipt = CompletableDeferred<ReadState>()
        val explicit = CompletableDeferred<ReadState>()
        val writes = mutableListOf<String>()
        displayedTest(
            setup = {
                mark = {
                    val event = checkNotNull(readBoundaries.last())
                    writes += event
                    if (event == HISTORY_LAST_EVENT) receipt.await()
                    else {
                        statusRead = { readIndicators }
                        ReadState(newerReadAt)
                    }
                }
                markExplicitlyUnread = {
                    writes += "unread"
                    explicit.await()
                }
            },
        ) { service, model, first ->
            val history = workspaceHistory
            assertEquals(HistoryReadState.Pending, first.readState.value)
            history.endVisit(first)
            assertTrue(model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkUnread))
            val reopened =
                checkNotNull(history.beginVisit(CHAT_IN_PROJECT, history.uiState.value.generation))
            runCurrent()
            suspend fun displayNextReply() {
                service.followingTerminal = newerReadAt
                service.statusRead = { unreadIndicators(CHAT_IN_PROJECT, newerReadAt) }
                model.refreshIndicators()
                val next = history.synchronizeNextTerminal()
                expectCurrent { assertTrue(model.isProjectChatUnread()) }
                assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
                runStep { reopened.confirmDisplayed(next) }
            }
            if (displayBeforeReceipt) displayNextReply()
            assertEquals(listOf(HISTORY_LAST_EVENT), writes)
            completeRead(receipt)
            assertEquals(listOf(HISTORY_LAST_EVENT, "unread"), writes)
            val _ = explicit.complete(ReadState(null))
            advanceUntilIdle()
            if (!displayBeforeReceipt) displayNextReply()
            advanceUntilIdle()
            assertEquals(listOf(HISTORY_LAST_EVENT, "unread", nextTerminalId), writes)
            assertEquals(HistoryReadState.Confirmed, reopened.readState.value)
            assertFalse(model.isProjectChatUnread())
        }
    }

    @Test
    fun aReceiptAfterWorkspaceRetirementCannotChangeConfirmedIndicators() {
        var active = true
        gatedDisplayedTest(authorized = { active }) { receipt, service, model, visit ->
            assertFalse(model.isProjectChatUnread())
            syncAndDisplayNext(service, visit)
            assertEquals(1, service.submissions)
            active = false
            completeRead(receipt)
            val expected = mapOf(CHAT_IN_PROJECT to CHAT_DATE)
            assertEquals(expected, model.uiState.value.indicators?.unreadAt)
            assertRead(service, model, 1, unread = true)
        }
    }
}
