package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.ReadState
import ai.okou.android.chat.HistoryCheckpoint as Checkpoint
import java.net.ConnectException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ChatListReadAndRetryModelTest : ChatListWorkspaceTestFixture() {
    private fun cachedCheckpoint(): Checkpoint {
        val event = testHistoryEvent(HISTORY_LAST_EVENT, 37, CHAT_IN_PROJECT, "run.completed")
        return Checkpoint(CHAT_IN_PROJECT, listOf(event), HistoryCursor(event.id, event.seqId))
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

        suspend fun awaitSynced() = workspaceHistory.uiState.first { it.confirmation != null }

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
            workspaceHistory.open(chat)
            val visit =
                checkNotNull(
                    workspaceHistory.beginVisit(chat.id, workspaceHistory.uiState.value.generation),
                )
            val cachedState = workspaceHistory.uiState.first { it.cachedConfirmation != null }
            val cached = checkNotNull(cachedState.cachedConfirmation)
            VisitEnv(this, service, model, visit, cachedState, cached).block()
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
            assertNull(workspaceHistory.uiState.value.confirmation)

            syncAndConfirm(checkCacheCleared = true)
            assertReadState(1, unread = false)
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
        }

    @Test
    fun leavingAfterCachedDisplayKeepsProjectionThroughRetriesAndRollsBackOnTerminalFailure() =
        cachedVisitTest({ mark = { throw ApiFailure.Network(ConnectException("Offline")) } }) {
            confirm()
            assertReadState(1, unread = false)
            workspaceHistory.endVisit(visit)
            scope.expectAfter(3_000) { assertReadState(2, unread = false) }
            scope.expectAfter(3_000) { assertReadState(3, unread = true) }
            assertEquals(List(3) { HISTORY_LAST_EVENT }, service.readBoundaries)
            assertFalse(model.uiState.value.hasRowActionFailures)
            service.syncGate.complete(Unit)
        }

    @Test
    fun sameMillisecondNewerTerminalOrMissingAccessWithdrawsPendingCachedProjection() {
        val firstReceipt = CompletableDeferred<ReadState>()
        cachedVisitTest({
            followingTerminal = CHAT_DATE
            mark = {
                if (submissions == 1) firstReceipt.await()
                else {
                    statusRead = { readIndicators }
                    ReadState(CHAT_DATE)
                }
            }
        }) {
            confirm()
            assertFalse(unread())
            service.syncGate.complete(Unit)
            val synced = awaitSynced()
            assertTrue(unread())
            firstReceipt.completeExceptionally(
                httpError(400, "BAD_REQUEST", "Read boundary overlaps a later terminal event"),
            )
            scope.expectCurrent { assertTrue(unread()) }
            confirm(checkNotNull(synced.confirmation), settle = true)
            assertEquals(listOf(HISTORY_LAST_EVENT, nextTerminalId), service.readBoundaries)
            assertFalse(unread())
        }

        val missingReceipt = CompletableDeferred<ReadState>()
        cachedVisitTest({
            beforeHistoryRows = {
                syncGate.await()
                throw httpError(403)
            }
            mark = { missingReceipt.await() }
        }) {
            confirm()
            assertFalse(unread())
            service.syncGate.complete(Unit)
            assertNull(
                workspaceHistory.uiState
                    .first { it.phase == HistoryPhase.Missing }
                    .cachedConfirmation,
            )
            assertTrue(unread())
            missingReceipt.completeExceptionally(httpError(403))
        }
    }
}
