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
