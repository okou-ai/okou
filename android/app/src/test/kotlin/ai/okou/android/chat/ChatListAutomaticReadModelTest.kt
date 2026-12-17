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
        var mark: suspend () -> ReadState = { ReadState(CHAT_DATE) }
        var markExplicitlyUnread: suspend () -> ReadState = { ReadState(null) }
        var firstEventType = "run.completed"
        var followingTerminal: String? = null
        var beforeHistoryRows: suspend () -> Unit = {}

        init {
            listRead = {
                page(
                    listOf(
                        chatEventWire(),
                        chatEventWire(
                            id = "77777777-7777-4777-8777-777777777777",
                            seq = 23,
                            thread = CHAT_IN_PROJECT,
                            extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                        ),
                    ),
                )
            }
            statusRead = { unread(CHAT_DATE) }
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

    private suspend fun displayLatest(model: ChatListModel): ConversationReadSession {
        val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
        val history = model.history
        history.open(chat)
        val visit = checkNotNull(history.beginVisit(chat.id, history.uiState.value.generation))
        val displayed = history.uiState.first { it.confirmation != null }.confirmation
        visit.confirmDisplayed(checkNotNull(displayed))
        return visit
    }

    private suspend fun ConversationHistoryModel.synchronizeNextTerminal(): HistoryConfirmation {
        refresh()
        return checkNotNull(uiState.first { it.confirmation?.cursor?.seqId == 38L }.confirmation)
    }

    private fun ChatListModel.isProjectChatUnread() = uiState.value.isUnread(CHAT_IN_PROJECT)

    private fun TestScope.refreshIndicatorsAndSettle(model: ChatListModel) {
        model.refreshIndicators()
        advanceUntilIdle()
    }

    private fun TestScope.advanceRetry() {
        advanceTimeBy(3_000)
        runCurrent()
    }

    private fun responseLost() = ApiFailure.Network(IOException("Response lost"))

    private fun failingConnectService(
        message: String? = null,
        onMark: () -> Unit,
    ) =
        HistoryService().apply {
            mark = {
                onMark()
                throw ApiFailure.Network(
                    if (message == null) ConnectException() else ConnectException(message),
                )
            }
        }

    private suspend fun TestScope.withLoadedModel(
        service: HistoryService,
        realtime: TestRealtimeService = TestRealtimeService(),
        authorized: () -> Boolean = { true },
        block: suspend (ChatListModel) -> Unit,
    ) =
        withCatchUpModel(service, realtime, authorized = authorized) { model ->
            model.refresh()
            advanceUntilIdle()
            block(model)
        }

    private suspend fun TestScope.withDisplayedChat(
        service: HistoryService,
        realtime: TestRealtimeService = TestRealtimeService(),
        authorized: () -> Boolean = { true },
        block: suspend (ChatListModel, ConversationReadSession) -> Unit,
    ) =
        withLoadedModel(service, realtime, authorized) { model ->
            val visit = displayLatest(model)
            runCurrent()
            block(model, visit)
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
                if (service.readBoundaries.size == 1) releaseFirst.await()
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
                assertFalse(CHAT_IN_PROJECT in model.uiState.value.unreadChatIds())
                assertFalse(CHAT_IN_PROJECT in model.uiState.value.projectUnreadChatIds())

                service.followingTerminal = newer
                val next = model.history.synchronizeNextTerminal()
                releaseFirst.complete(Unit)
                runCurrent()
                realtime.invalidate(ChatChanges(readCursor = true))
                advanceUntilIdle()

                assertEquals(CHAT_DATE, serverReadAt)
                assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
                val unread = model.uiState.value
                assertEquals(newer, unread.indicators?.unreadAt?.get(CHAT_IN_PROJECT))
                assertTrue(unread.isUnread(CHAT_IN_PROJECT))
                assertTrue(CHAT_IN_PROJECT in unread.unreadChatIds())
                assertTrue(CHAT_IN_PROJECT in unread.projectUnreadChatIds())

                visit.confirmDisplayed(next)
                advanceUntilIdle()
                realtime.invalidate(ChatChanges(readCursor = true))
                advanceUntilIdle()

                assertEquals(newer, serverReadAt)
                assertEquals(listOf(HISTORY_LAST_EVENT, nextTerminalId), service.readBoundaries)
                val confirmed = model.uiState.value
                assertEquals(emptyMap<String, String>(), confirmed.indicators?.unreadAt)
                assertFalse(confirmed.isUnread(CHAT_IN_PROJECT))
                assertFalse(CHAT_IN_PROJECT in confirmed.unreadChatIds())
                assertFalse(CHAT_IN_PROJECT in confirmed.projectUnreadChatIds())
            }
        }

    @Test
    fun rejectedBoundaryRestoresUnreadSilentlyWithoutAnUnboundedRequest() = runTest {
        val receipt = CompletableDeferred<ReadState>()
        val service = HistoryService().apply { mark = { receipt.await() } }
        withDisplayedChat(service) { model, visit ->
            assertFalse(model.isProjectChatUnread())

            receipt.completeExceptionally(
                ApiFailure.Http(404, "NOT_FOUND", "Read boundary not found", null),
            )
            advanceUntilIdle()

            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertEquals(HistoryReadState.Failed, visit.readState.value)
            assertTrue(model.isProjectChatUnread())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun aLaterTerminalWithTheSameTimestampStaysUnreadWhileTheOlderReadIsPending() = runTest {
        val receipt = CompletableDeferred<ReadState>()
        val service = HistoryService().apply { mark = { receipt.await() } }
        withDisplayedChat(service) { model, visit ->
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertFalse(model.isProjectChatUnread())

            service.followingTerminal = CHAT_DATE
            val latest = model.history.synchronizeNextTerminal()
            val pending = model.uiState.value
            assertEquals(HistoryReadState.Pending, visit.readState.value)
            assertTrue(pending.isUnread(CHAT_IN_PROJECT))
            assertTrue(CHAT_IN_PROJECT in pending.unreadChatIds())
            assertTrue(CHAT_IN_PROJECT in pending.projectUnreadChatIds())

            receipt.completeExceptionally(
                ApiFailure.Http(
                    400,
                    "BAD_REQUEST",
                    "Read boundary overlaps a later terminal event",
                    null,
                ),
            )
            runCurrent()
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertTrue(model.isProjectChatUnread())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())

            service.mark = {
                service.statusRead = { read }
                ReadState(CHAT_DATE)
            }
            visit.confirmDisplayed(latest)
            advanceUntilIdle()
            assertEquals(listOf(HISTORY_LAST_EVENT, nextTerminalId), service.readBoundaries)
            assertFalse(model.isProjectChatUnread())
        }
    }

    @Test
    fun staleIndicatorsStayHiddenAndAReceiptDoesNotConsumeANewerUnreadTerminal() = runTest {
        val receipt = CompletableDeferred<ReadState>()
        val nextIndicators = CompletableDeferred<Indicators>()
        val service = HistoryService().apply { mark = { receipt.await() } }
        withLoadedModel(service) { model ->
            assertTrue(model.isProjectChatUnread())
            displayLatest(model)
            runCurrent()

            assertFalse(model.isProjectChatUnread())
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.projectUnreadChatIds())
            refreshIndicatorsAndSettle(model)
            assertEquals(mapOf(CHAT_IN_PROJECT to CHAT_DATE), model.cache.loadUnread()?.unreadAt)
            assertFalse(model.isProjectChatUnread())

            service.statusRead = { unread(newer) }
            refreshIndicatorsAndSettle(model)
            assertTrue(model.isProjectChatUnread())

            service.statusRead = { nextIndicators.await() }
            receipt.complete(ReadState(CHAT_DATE))
            runCurrent()
            assertEquals(mapOf(CHAT_IN_PROJECT to newer), model.uiState.value.indicators?.unreadAt)
            assertTrue(model.isProjectChatUnread())
            nextIndicators.complete(unread(newer))
        }
    }

    @Test
    fun displayingANewerTerminalProjectsItBeforeTheOlderReceipt() = runTest {
        val oldReceipt = CompletableDeferred<ReadState>()
        val newReceipt = CompletableDeferred<ReadState>()
        var submissions = 0
        val service =
            HistoryService().apply {
                mark = { if (++submissions == 1) oldReceipt.await() else newReceipt.await() }
            }
        withDisplayedChat(service) { model, visit ->
            assertEquals(1, submissions)
            assertFalse(model.isProjectChatUnread())

            service.statusRead = { unread(newer) }
            refreshIndicatorsAndSettle(model)
            service.followingTerminal = newer
            val latest = model.history.synchronizeNextTerminal()
            assertTrue(model.isProjectChatUnread())

            visit.confirmDisplayed(latest)
            runCurrent()
            assertFalse(model.isProjectChatUnread())
            assertEquals(1, submissions)

            model.history.endVisit(visit)
            oldReceipt.complete(ReadState(CHAT_DATE))
            runCurrent()
            assertFalse(model.isProjectChatUnread())
            assertEquals(2, submissions)

            newReceipt.completeExceptionally(responseLost())
            runCurrent()
            assertTrue(model.isProjectChatUnread())
        }
    }

    @Test
    fun leavingTheReaderKeepsTheProjectionUntilSafeRetriesAreExhausted() = runTest {
        var submissions = 0
        val service = failingConnectService("Could not connect") { submissions++ }
        withDisplayedChat(service) { model, visit ->
            assertEquals(1, submissions)
            assertFalse(model.isProjectChatUnread())
            model.history.endVisit(visit)

            advanceRetry()
            assertEquals(2, submissions)
            assertFalse(model.isProjectChatUnread())
            advanceRetry()
            assertEquals(3, submissions)
            assertEquals(List(3) { HISTORY_LAST_EVENT }, service.readBoundaries)
            assertTrue(model.isProjectChatUnread())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun refreshingTheSameHistoryKeepsOneAutomaticReadRetryBudget() = runTest {
        val historyRows = CompletableDeferred<Unit>()
        var submissions = 0
        val service = failingConnectService { submissions++ }
        withDisplayedChat(service) { model, visit ->
            assertEquals(1, submissions)
            assertFalse(model.isProjectChatUnread())

            service.beforeHistoryRows = { historyRows.await() }
            model.history.refresh()
            runCurrent()
            assertEquals(HistoryPhase.Loading, model.history.uiState.value.phase)
            advanceRetry()
            assertEquals(2, submissions)
            assertFalse(model.isProjectChatUnread())

            historyRows.complete(Unit)
            val refreshed = model.history.uiState.first { it.confirmation != null }
            visit.confirmDisplayed(checkNotNull(refreshed.confirmation))
            advanceRetry()
            assertEquals(3, submissions)
            assertTrue(model.isProjectChatUnread())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun losingHistoryAccessWithdrawsTheProjectionUntilAReadableDisplayReturns() = runTest {
        var submissions = 0
        val service = failingConnectService { submissions++ }
        withDisplayedChat(service) { model, visit ->
            assertEquals(1, submissions)
            assertFalse(model.isProjectChatUnread())

            service.beforeHistoryRows = { throw ApiFailure.Http(403, null, null, null) }
            model.history.refresh()
            model.history.uiState.first { it.phase == HistoryPhase.Missing }
            assertTrue(model.isProjectChatUnread())

            service.beforeHistoryRows = {}
            service.mark = {
                submissions++
                service.statusRead = { read }
                ReadState(CHAT_DATE)
            }
            model.history.refresh()
            val authorized = model.history.uiState.first { it.confirmation != null }
            visit.confirmDisplayed(checkNotNull(authorized.confirmation))
            assertFalse(model.isProjectChatUnread())
            assertEquals(1, submissions)

            advanceRetry()
            assertEquals(2, submissions)
            assertEquals(emptyMap<String, String>(), model.uiState.value.displayUnreadAt)
        }
    }

    @Test
    fun aNewTerminalSynchronizedAfterBackStopsTheOlderReadFromRetrying() = runTest {
        var submissions = 0
        val service =
            HistoryService().apply {
                mark = {
                    if (++submissions == 1) throw ApiFailure.Network(ConnectException())
                    ReadState(newer)
                }
            }
        withDisplayedChat(service) { model, visit ->
            assertEquals(1, submissions)
            assertFalse(model.isProjectChatUnread())
            model.history.endVisit(visit)

            service.followingTerminal = newer
            model.history.synchronizeNextTerminal()
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_PERSONAL })
            advanceRetry()
            assertEquals(1, submissions)
            assertTrue(model.isProjectChatUnread())
        }
    }

    @Test
    fun aNewerKnownUnreadTerminalWaitsForItsOwnDisplay() = runTest {
        var submissions = 0
        val service =
            HistoryService().apply {
                statusRead = { unread(newer) }
                mark = {
                    submissions++
                    ReadState(newer)
                }
            }
        withDisplayedChat(service) { model, _ ->
            assertEquals(0, submissions)
            assertTrue(model.isProjectChatUnread())
        }
    }

    @Test
    fun anUnreadIndicatorWaitsForTheFirstTerminalToBeDisplayed() = runTest {
        var submissions = 0
        val service =
            HistoryService().apply {
                firstEventType = "output.message"
                mark = {
                    submissions++
                    statusRead = { read }
                    ReadState(CHAT_DATE)
                }
            }
        withDisplayedChat(service) { model, visit ->
            assertEquals(0, submissions)
            assertTrue(model.isProjectChatUnread())

            service.followingTerminal = CHAT_DATE
            val terminal = model.history.synchronizeNextTerminal()
            visit.confirmDisplayed(terminal)
            advanceUntilIdle()
            assertEquals(1, submissions)
            assertFalse(model.isProjectChatUnread())
        }
    }

    @Test
    fun anUncertainReceiptKeepsReadbackFromAnotherDevice() = runTest {
        val receipt = CompletableDeferred<ReadState>()
        val service = HistoryService().apply { mark = { receipt.await() } }
        withDisplayedChat(service) { model, visit ->
            assertFalse(model.isProjectChatUnread())

            service.statusRead = { read }
            refreshIndicatorsAndSettle(model)
            receipt.completeExceptionally(responseLost())
            runCurrent()

            assertEquals(HistoryReadState.Failed, visit.readState.value)
            assertFalse(model.isProjectChatUnread())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun anOlderManualReadDoesNotDelayTheAutomaticProjectionOfNewlyDisplayedContent() = runTest {
        val manualReceipt = CompletableDeferred<ReadState>()
        val automaticReceipt = CompletableDeferred<ReadState>()
        val readbackStarted = CompletableDeferred<Unit>()
        val readback = CompletableDeferred<Indicators>()
        var submissions = 0
        val service =
            HistoryService().apply {
                mark = {
                    if (++submissions == 1) manualReceipt.await() else automaticReceipt.await()
                }
            }
        withLoadedModel(service) { model ->
            assertTrue(model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkRead))
            runCurrent()
            assertEquals(1, submissions)

            service.statusRead = { unread(newer) }
            refreshIndicatorsAndSettle(model)
            assertTrue(model.isProjectChatUnread())
            service.followingTerminal = newer
            displayLatest(model)
            runCurrent()
            assertEquals(1, submissions)
            assertFalse(model.isProjectChatUnread())
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.projectUnreadChatIds())

            service.statusRead = {
                readbackStarted.complete(Unit)
                readback.await()
            }
            manualReceipt.complete(ReadState(CHAT_DATE))
            readbackStarted.await()
            runCurrent()
            assertEquals(2, submissions)
            assertEquals(listOf(null, nextTerminalId), service.readBoundaries)
            readback.complete(unread(newer))
            runCurrent()
            assertFalse(model.isProjectChatUnread())

            automaticReceipt.completeExceptionally(responseLost())
            runCurrent()
            assertTrue(model.isProjectChatUnread())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun markingUnreadAfterSwitchingChatsTakesPrecedenceOverTheOutstandingAutomaticRead() = runTest {
        val receipt = CompletableDeferred<ReadState>()
        val explicit = CompletableDeferred<ReadState>()
        var submissions = 0
        var markingUnread = false
        val service =
            HistoryService().apply {
                mark = {
                    submissions++
                    receipt.await()
                }
                markExplicitlyUnread = {
                    markingUnread = true
                    explicit.await()
                }
            }
        withDisplayedChat(service) { model, visit ->
            assertFalse(model.isProjectChatUnread())

            service.followingTerminal = newer
            val latest = model.history.synchronizeNextTerminal()
            visit.confirmDisplayed(latest)
            runCurrent()
            assertEquals(1, submissions)

            model.history.open(model.uiState.value.threads.single { it.id == CHAT_PERSONAL })
            model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkUnread)
            runCurrent()
            assertFalse(markingUnread)
            assertTrue(model.isProjectChatUnread())

            receipt.complete(ReadState(CHAT_DATE))
            runCurrent()
            assertTrue(markingUnread)
            assertTrue(model.isProjectChatUnread())
            explicit.complete(ReadState(null))
            advanceUntilIdle()
            assertTrue(model.isProjectChatUnread())
            assertFalse(model.uiState.value.isUnread(CHAT_PERSONAL))
            assertEquals(1, submissions)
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
            receipt.complete(ReadState(CHAT_DATE))
            runCurrent()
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
        val receipt = CompletableDeferred<ReadState>()
        var active = true
        var submissions = 0
        val service =
            HistoryService().apply {
                mark = {
                    submissions++
                    receipt.await()
                }
            }
        withDisplayedChat(service, authorized = { active }) { model, visit ->
            assertFalse(model.isProjectChatUnread())

            service.followingTerminal = newer
            visit.confirmDisplayed(model.history.synchronizeNextTerminal())
            runCurrent()
            assertEquals(1, submissions)

            active = false
            receipt.complete(ReadState(CHAT_DATE))
            runCurrent()

            assertEquals(
                mapOf(CHAT_IN_PROJECT to CHAT_DATE),
                model.uiState.value.indicators?.unreadAt,
            )
            assertTrue(model.isProjectChatUnread())
            assertEquals(1, submissions)
        }
    }
}
