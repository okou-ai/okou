package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListAutomaticReadModelTest : ChatListModelTestFixture() {
    private val read = Indicators(emptyMap(), emptyMap())
    private val newer = "2026-11-13T00:00:01.000Z"
    private val nextTerminalId = "88888888-8888-4888-8888-888888888889"

    private inner class HistoryService : Service() {
        val readBoundaries = mutableListOf<String?>()
        val submissions
            get() = readBoundaries.size

        var mark: suspend () -> ReadState = { ReadState(CHAT_DATE) }
        var markExplicitlyUnread: suspend () -> ReadState = { ReadState(null) }
        var firstEventType = "run.completed"
        var followingTerminal: String? = null
        var beforeHistoryRows: suspend () -> Unit = {}

        init {
            val projectChat =
                chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 23,
                    thread = CHAT_IN_PROJECT,
                    extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                )
            listRead = { page(chatEventWire(), projectChat) }
            statusRead = { unreadIndicators(CHAT_IN_PROJECT, CHAT_DATE) }
        }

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

    private suspend fun ConversationHistoryModel.awaitConfirmation() =
        checkNotNull(uiState.first { it.confirmation != null }.confirmation)

    private fun ChatListModel.thread(id: String) = uiState.value.threads.single { it.id == id }

    private suspend fun TestScope.displayLatest(model: ChatListModel): ConversationReadSession {
        val chat = model.thread(CHAT_IN_PROJECT)
        val history = model.history
        history.open(chat)
        val visit = checkNotNull(history.beginVisit(chat.id, history.uiState.value.generation))
        visit.confirmDisplayed(history.awaitConfirmation())
        runCurrent()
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
        assertTrue(uiState.value.rowActionFailures.isEmpty())

    private fun TestScope.advanceRetry() {
        advanceTimeBy(3_000)
        runCurrent()
    }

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
        model: ChatListModel,
        visit: ConversationReadSession,
        at: String = newer,
        settle: Boolean = false,
    ) {
        service.followingTerminal = at
        visit.confirmDisplayed(model.history.synchronizeNextTerminal())
        if (settle) advanceUntilIdle() else runCurrent()
    }

    private fun assertRead(s: HistoryService, m: ChatListModel, count: Int, unread: Boolean) {
        assertEquals(count, s.submissions)
        assertEquals(unread, m.isProjectChatUnread())
    }

    private fun TestScope.completeRead(d: CompletableDeferred<ReadState>, at: String? = CHAT_DATE) {
        val _ = d.complete(ReadState(at))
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
        s.statusRead = { unreadIndicators(CHAT_IN_PROJECT, newer) }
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
                if (serverReadAt == latest) read else unreadIndicators(CHAT_IN_PROJECT, latest)
            }
            service.mark = {
                val through = service.readBoundaries.last()
                if (service.submissions == 1) releaseFirst.await()
                val receipt =
                    when (through) {
                        HISTORY_LAST_EVENT -> CHAT_DATE
                        nextTerminalId -> newer
                        null -> service.followingTerminal ?: CHAT_DATE
                        else -> error("Unexpected read boundary")
                    }
                serverReadAt = receipt
                ReadState(receipt)
            }
            withCatchUpModel(service, realtime) { model ->
                model.refresh()
                model.updates.foreground(true)
                advanceUntilIdle()
                val visit = displayLatest(model)
                assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
                model.assertProjectUnreadViews(false)
                service.followingTerminal = newer
                val next = model.history.synchronizeNextTerminal()
                releaseFirst.complete(Unit)
                runCurrent()
                realtime.invalidate(ChatChanges(readCursor = true))
                advanceUntilIdle()
                assertEquals(CHAT_DATE, serverReadAt)
                assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
                assertEquals(newer, model.uiState.value.indicators?.unreadAt?.get(CHAT_IN_PROJECT))
                model.assertProjectUnreadViews(true)
                visit.confirmDisplayed(next)
                advanceUntilIdle()
                realtime.invalidate(ChatChanges(readCursor = true))
                advanceUntilIdle()
                assertEquals(newer, serverReadAt)
                assertEquals(listOf(HISTORY_LAST_EVENT, nextTerminalId), service.readBoundaries)
                assertEquals(emptyMap<String, String>(), model.uiState.value.indicators?.unreadAt)
                model.assertProjectUnreadViews(false)
            }
        }

    @Test
    fun rejectedBoundaryRestoresUnreadSilentlyWithoutAnUnboundedRequest() =
        gatedDisplayedTest { receipt, service, model, visit ->
            assertFalse(model.isProjectChatUnread())
            failRead(
                receipt,
                ApiFailure.Http(404, "NOT_FOUND", "Read boundary not found", null),
                settle = true,
            )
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
            val latest = model.history.synchronizeNextTerminal()
            assertEquals(HistoryReadState.Pending, visit.readState.value)
            model.assertProjectUnreadViews(true)
            failRead(
                receipt,
                ApiFailure.Http(
                    400,
                    "BAD_REQUEST",
                    "Read boundary overlaps a later terminal event",
                    null,
                ),
            )
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertTrue(model.isProjectChatUnread())
            model.assertNoRowActionFailures()
            service.succeedRead()
            visit.confirmDisplayed(latest)
            advanceUntilIdle()
            assertEquals(listOf(HISTORY_LAST_EVENT, nextTerminalId), service.readBoundaries)
            assertFalse(model.isProjectChatUnread())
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
            assertEquals(mapOf(CHAT_IN_PROJECT to CHAT_DATE), model.cache.loadUnread()?.unreadAt)
            assertFalse(model.isProjectChatUnread())
            publishUnread(service, model)
            assertTrue(model.isProjectChatUnread())
            service.statusRead = { nextIndicators.await() }
            completeRead(receipt)
            assertEquals(mapOf(CHAT_IN_PROJECT to newer), model.uiState.value.indicators?.unreadAt)
            assertTrue(model.isProjectChatUnread())
            val _ = nextIndicators.complete(unreadIndicators(CHAT_IN_PROJECT, newer))
        }
    }

    @Test
    fun displayingANewerTerminalProjectsItBeforeTheOlderReceipt() {
        val oldReceipt = CompletableDeferred<ReadState>()
        val newReceipt = CompletableDeferred<ReadState>()
        displayedTest(gatedService(oldReceipt, newReceipt)) { service, model, visit ->
            assertRead(service, model, 1, unread = false)
            publishUnread(service, model)
            service.followingTerminal = newer
            val latest = model.history.synchronizeNextTerminal()
            assertTrue(model.isProjectChatUnread())
            visit.confirmDisplayed(latest)
            runCurrent()
            assertRead(service, model, 1, unread = false)
            model.history.endVisit(visit)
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
            model.history.endVisit(visit)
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
            model.history.refresh()
            runCurrent()
            assertEquals(HistoryPhase.Loading, model.history.uiState.value.phase)
            advanceRetry()
            assertRead(service, model, 2, unread = false)
            historyRows.complete(Unit)
            visit.confirmDisplayed(model.history.awaitConfirmation())
            advanceRetry()
            assertRead(service, model, 3, unread = true)
            model.assertNoRowActionFailures()
        }

    @Test
    fun losingHistoryAccessWithdrawsTheProjectionUntilAReadableDisplayReturns() =
        displayedTest(failingConnectService()) { service, model, visit ->
            assertRead(service, model, 1, unread = false)
            service.beforeHistoryRows = { throw ApiFailure.Http(403, null, null, null) }
            model.history.refresh()
            model.history.uiState.first { it.phase == HistoryPhase.Missing }
            assertTrue(model.isProjectChatUnread())
            service.beforeHistoryRows = {}
            service.succeedRead()
            model.history.refresh()
            visit.confirmDisplayed(model.history.awaitConfirmation())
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
                    ReadState(newer)
                }
            },
        ) { service, model, visit ->
            assertRead(service, model, 1, unread = false)
            model.history.endVisit(visit)
            service.followingTerminal = newer
            val _ = model.history.synchronizeNextTerminal()
            model.history.open(model.thread(CHAT_PERSONAL))
            advanceRetry()
            assertRead(service, model, 1, unread = true)
        }

    @Test
    fun aNewerKnownUnreadTerminalWaitsForItsOwnDisplay() =
        displayedTest(
            setup = {
                statusRead = { unreadIndicators(CHAT_IN_PROJECT, newer) }
                mark = { ReadState(newer) }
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
            syncAndDisplayNext(service, model, visit, at = CHAT_DATE, settle = true)
            assertRead(service, model, 1, unread = false)
        }

    @Test
    fun anUncertainReceiptKeepsReadbackFromAnotherDevice() =
        gatedDisplayedTest { receipt, service, model, visit ->
            assertFalse(model.isProjectChatUnread())
            service.statusRead = { read }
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
            runRowAction(model, ChatRowAction.MarkRead, CHAT_IN_PROJECT)
            assertEquals(1, service.submissions)
            publishUnread(service, model)
            assertTrue(model.isProjectChatUnread())
            service.followingTerminal = newer
            val _ = displayLatest(model)
            assertRead(service, model, 1, unread = false)
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.projectUnreadChatIds())
            service.statusRead = {
                readbackStarted.complete(Unit)
                readback.await()
            }
            manualReceipt.complete(ReadState(CHAT_DATE))
            readbackStarted.await()
            runCurrent()
            assertEquals(2, service.submissions)
            assertEquals(listOf(null, nextTerminalId), service.readBoundaries)
            readback.complete(unreadIndicators(CHAT_IN_PROJECT, newer))
            runCurrent()
            assertFalse(model.isProjectChatUnread())
            failRead(automaticReceipt)
            assertTrue(model.isProjectChatUnread())
            model.assertNoRowActionFailures()
        }
    }

    @Test
    fun markingUnreadAfterSwitchingChatsTakesPrecedenceOverTheOutstandingAutomaticRead() {
        val explicit = CompletableDeferred<ReadState>()
        var markingUnread = false
        gatedDisplayedTest(
            setup = {
                markExplicitlyUnread = {
                    markingUnread = true
                    explicit.await()
                }
            },
        ) { receipt, service, model, visit ->
            assertFalse(model.isProjectChatUnread())
            syncAndDisplayNext(service, model, visit)
            assertEquals(1, service.submissions)
            model.history.open(model.thread(CHAT_PERSONAL))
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
                        statusRead = { read }
                        ReadState(newer)
                    }
                }
                markExplicitlyUnread = {
                    writes += "unread"
                    explicit.await()
                }
            },
        ) { service, model, first ->
            val history = model.history
            assertEquals(HistoryReadState.Pending, first.readState.value)
            history.endVisit(first)
            assertTrue(model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkUnread))
            val reopened =
                checkNotNull(history.beginVisit(CHAT_IN_PROJECT, history.uiState.value.generation))
            runCurrent()
            suspend fun displayNextReply() {
                service.followingTerminal = newer
                service.statusRead = { unreadIndicators(CHAT_IN_PROJECT, newer) }
                model.refreshIndicators()
                val next = history.synchronizeNextTerminal()
                runCurrent()
                assertTrue(model.isProjectChatUnread())
                assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
                reopened.confirmDisplayed(next)
                runCurrent()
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
            syncAndDisplayNext(service, model, visit)
            assertEquals(1, service.submissions)
            active = false
            completeRead(receipt)
            assertEquals(
                mapOf(CHAT_IN_PROJECT to CHAT_DATE),
                model.uiState.value.indicators?.unreadAt,
            )
            assertRead(service, model, 1, unread = true)
        }
    }
}
