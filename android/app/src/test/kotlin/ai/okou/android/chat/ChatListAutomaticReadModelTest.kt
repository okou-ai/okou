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
import ai.okou.android.api.generated.IndicatorsThreadsValue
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
import kotlinx.serialization.json.jsonObject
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

    private fun unread(at: String) =
        Indicators(
            mapOf(CHAT_IN_PROJECT to IndicatorsThreadsValue.UNREAD),
            mapOf(CHAT_IN_PROJECT to at),
        )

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
            listRead = { page(listOf(chatEventWire(), projectChat)) }
            statusRead = { unread(CHAT_DATE) }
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
            val events =
                listOfNotNull(first, following).map {
                    HistoryEvent.decode(json.parseToJsonElement(it).jsonObject)
                }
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

    private suspend fun displayLatest(model: ChatListModel): ConversationReadSession {
        val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
        val history = model.history
        history.open(chat)
        val visit = checkNotNull(history.beginVisit(chat.id, history.uiState.value.generation))
        visit.confirmDisplayed(history.awaitConfirmation())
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
            mark = {
                throw ApiFailure.Network(
                    if (message == null) ConnectException() else ConnectException(message),
                )
            }
        }

    private suspend fun TestScope.withLoadedModel(
        service: HistoryService,
        authorized: () -> Boolean = { true },
        block: suspend (ChatListModel) -> Unit,
    ) =
        withCatchUpModel(service, authorized = authorized) { model ->
            model.refresh()
            advanceUntilIdle()
            block(model)
        }

    private suspend fun TestScope.withDisplayedChat(
        service: HistoryService,
        authorized: () -> Boolean = { true },
        block: suspend (ChatListModel, ConversationReadSession) -> Unit,
    ) =
        withLoadedModel(service, authorized) { model ->
            val visit = displayLatest(model)
            runCurrent()
            block(model, visit)
        }

    private fun assertRead(s: HistoryService, m: ChatListModel, count: Int, unread: Boolean) {
        assertEquals(count, s.submissions)
        assertEquals(unread, m.isProjectChatUnread())
    }

    private fun TestScope.completeRead(d: CompletableDeferred<ReadState>, at: String? = CHAT_DATE) {
        d.complete(ReadState(at))
        runCurrent()
    }

    private fun TestScope.failRead(d: CompletableDeferred<ReadState>, err: Throwable? = null) {
        d.completeExceptionally(err ?: ApiFailure.Network(IOException("Response lost")))
        runCurrent()
    }

    private fun TestScope.publishUnread(s: HistoryService, m: ChatListModel) {
        s.statusRead = { unread(newer) }
        m.refreshIndicators()
        advanceUntilIdle()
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
                if (serverReadAt == latest) read else unread(latest)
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
                runCurrent()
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
    fun rejectedBoundaryRestoresUnreadSilentlyWithoutAnUnboundedRequest() = runTest {
        val (receipt, service) = gated()
        withDisplayedChat(service) { model, visit ->
            assertFalse(model.isProjectChatUnread())
            receipt.completeExceptionally(
                ApiFailure.Http(404, "NOT_FOUND", "Read boundary not found", null),
            )
            advanceUntilIdle()
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertEquals(HistoryReadState.Failed, visit.readState.value)
            assertTrue(model.isProjectChatUnread())
            model.assertNoRowActionFailures()
        }
    }

    @Test
    fun aLaterTerminalWithTheSameTimestampStaysUnreadWhileTheOlderReadIsPending() = runTest {
        val (receipt, service) = gated()
        withDisplayedChat(service) { model, visit ->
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
    }

    @Test
    fun staleIndicatorsStayHiddenAndAReceiptDoesNotConsumeANewerUnreadTerminal() = runTest {
        val (receipt, service) = gated()
        val nextIndicators = CompletableDeferred<Indicators>()
        withLoadedModel(service) { model ->
            assertTrue(model.isProjectChatUnread())
            displayLatest(model)
            runCurrent()
            assertFalse(model.isProjectChatUnread())
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.projectUnreadChatIds())
            model.refreshIndicators()
            advanceUntilIdle()
            assertEquals(mapOf(CHAT_IN_PROJECT to CHAT_DATE), model.cache.loadUnread()?.unreadAt)
            assertFalse(model.isProjectChatUnread())
            publishUnread(service, model)
            assertTrue(model.isProjectChatUnread())
            service.statusRead = { nextIndicators.await() }
            completeRead(receipt)
            assertEquals(mapOf(CHAT_IN_PROJECT to newer), model.uiState.value.indicators?.unreadAt)
            assertTrue(model.isProjectChatUnread())
            nextIndicators.complete(unread(newer))
        }
    }

    @Test
    fun displayingANewerTerminalProjectsItBeforeTheOlderReceipt() = runTest {
        val oldReceipt = CompletableDeferred<ReadState>()
        val newReceipt = CompletableDeferred<ReadState>()
        val service = gatedService(oldReceipt, newReceipt)
        withDisplayedChat(service) { model, visit ->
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
    fun leavingTheReaderKeepsTheProjectionUntilSafeRetriesAreExhausted() = runTest {
        val service = failingConnectService("Could not connect")
        withDisplayedChat(service) { model, visit ->
            assertRead(service, model, 1, unread = false)
            model.history.endVisit(visit)
            advanceRetry()
            assertRead(service, model, 2, unread = false)
            advanceRetry()
            assertRead(service, model, 3, unread = true)
            assertEquals(List(3) { HISTORY_LAST_EVENT }, service.readBoundaries)
            model.assertNoRowActionFailures()
        }
    }

    @Test
    fun refreshingTheSameHistoryKeepsOneAutomaticReadRetryBudget() = runTest {
        val historyRows = CompletableDeferred<Unit>()
        val service = failingConnectService()
        withDisplayedChat(service) { model, visit ->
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
    }

    @Test
    fun losingHistoryAccessWithdrawsTheProjectionUntilAReadableDisplayReturns() = runTest {
        val service = failingConnectService()
        withDisplayedChat(service) { model, visit ->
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
    }

    @Test
    fun aNewTerminalSynchronizedAfterBackStopsTheOlderReadFromRetrying() = runTest {
        val service =
            HistoryService().apply {
                mark = {
                    if (submissions == 1) throw ApiFailure.Network(ConnectException())
                    ReadState(newer)
                }
            }
        withDisplayedChat(service) { model, visit ->
            assertRead(service, model, 1, unread = false)
            model.history.endVisit(visit)
            service.followingTerminal = newer
            model.history.synchronizeNextTerminal()
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_PERSONAL })
            advanceRetry()
            assertRead(service, model, 1, unread = true)
        }
    }

    @Test
    fun aNewerKnownUnreadTerminalWaitsForItsOwnDisplay() = runTest {
        val service =
            HistoryService().apply {
                statusRead = { unread(newer) }
                mark = { ReadState(newer) }
            }
        withDisplayedChat(service) { model, _ -> assertRead(service, model, 0, unread = true) }
    }

    @Test
    fun anUnreadIndicatorWaitsForTheFirstTerminalToBeDisplayed() = runTest {
        val service =
            HistoryService().apply {
                firstEventType = "output.message"
                succeedRead()
            }
        withDisplayedChat(service) { model, visit ->
            assertRead(service, model, 0, unread = true)
            service.followingTerminal = CHAT_DATE
            visit.confirmDisplayed(model.history.synchronizeNextTerminal())
            advanceUntilIdle()
            assertRead(service, model, 1, unread = false)
        }
    }

    @Test
    fun anUncertainReceiptKeepsReadbackFromAnotherDevice() = runTest {
        val (receipt, service) = gated()
        withDisplayedChat(service) { model, visit ->
            assertFalse(model.isProjectChatUnread())
            service.statusRead = { read }
            model.refreshIndicators()
            advanceUntilIdle()
            failRead(receipt)
            assertEquals(HistoryReadState.Failed, visit.readState.value)
            assertFalse(model.isProjectChatUnread())
            model.assertNoRowActionFailures()
        }
    }

    @Test
    fun anOlderManualReadDoesNotDelayTheAutomaticProjectionOfNewlyDisplayedContent() = runTest {
        val manualReceipt = CompletableDeferred<ReadState>()
        val automaticReceipt = CompletableDeferred<ReadState>()
        val readbackStarted = CompletableDeferred<Unit>()
        val readback = CompletableDeferred<Indicators>()
        val service = gatedService(manualReceipt, automaticReceipt)
        withLoadedModel(service) { model ->
            assertTrue(model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkRead))
            runCurrent()
            assertEquals(1, service.submissions)
            publishUnread(service, model)
            assertTrue(model.isProjectChatUnread())
            service.followingTerminal = newer
            displayLatest(model)
            runCurrent()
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
            readback.complete(unread(newer))
            runCurrent()
            assertFalse(model.isProjectChatUnread())
            failRead(automaticReceipt)
            assertTrue(model.isProjectChatUnread())
            model.assertNoRowActionFailures()
        }
    }

    @Test
    fun markingUnreadAfterSwitchingChatsTakesPrecedenceOverTheOutstandingAutomaticRead() = runTest {
        val receipt = CompletableDeferred<ReadState>()
        val explicit = CompletableDeferred<ReadState>()
        var markingUnread = false
        val service =
            gatedService(receipt).apply {
                markExplicitlyUnread = {
                    markingUnread = true
                    explicit.await()
                }
            }
        withDisplayedChat(service) { model, visit ->
            assertFalse(model.isProjectChatUnread())
            service.followingTerminal = newer
            visit.confirmDisplayed(model.history.synchronizeNextTerminal())
            runCurrent()
            assertEquals(1, service.submissions)
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_PERSONAL })
            model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkUnread)
            runCurrent()
            assertFalse(markingUnread)
            assertTrue(model.isProjectChatUnread())
            completeRead(receipt)
            assertTrue(markingUnread)
            assertTrue(model.isProjectChatUnread())
            explicit.complete(ReadState(null))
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

    private fun verifyReopenedRead(displayBeforeReceipt: Boolean) = runTest {
        val receipt = CompletableDeferred<ReadState>()
        val explicit = CompletableDeferred<ReadState>()
        val writes = mutableListOf<String>()
        val service =
            HistoryService().apply {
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
            }
        withDisplayedChat(service) { model, first ->
            val history = model.history
            assertEquals(HistoryReadState.Pending, first.readState.value)
            history.endVisit(first)
            assertTrue(model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkUnread))
            val reopened =
                checkNotNull(history.beginVisit(CHAT_IN_PROJECT, history.uiState.value.generation))
            runCurrent()
            suspend fun displayNextReply() {
                service.followingTerminal = newer
                service.statusRead = { unread(newer) }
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
            explicit.complete(ReadState(null))
            advanceUntilIdle()
            if (!displayBeforeReceipt) displayNextReply()
            advanceUntilIdle()
            assertEquals(listOf(HISTORY_LAST_EVENT, "unread", nextTerminalId), writes)
            assertEquals(HistoryReadState.Confirmed, reopened.readState.value)
            assertFalse(model.isProjectChatUnread())
        }
    }

    @Test
    fun aReceiptAfterWorkspaceRetirementCannotChangeConfirmedIndicators() = runTest {
        val (receipt, service) = gated()
        var active = true
        withDisplayedChat(service, authorized = { active }) { model, visit ->
            assertFalse(model.isProjectChatUnread())
            service.followingTerminal = newer
            visit.confirmDisplayed(model.history.synchronizeNextTerminal())
            runCurrent()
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
