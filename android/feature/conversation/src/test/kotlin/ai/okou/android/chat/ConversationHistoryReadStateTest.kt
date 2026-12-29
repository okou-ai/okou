package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.httpError
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import java.net.ConnectException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationHistoryReadStateTest {
    private fun HistoryModel.openVisit(): ConversationReadSession {
        open(testConfirmedChat())
        return beginCurrentVisit()
    }

    private suspend fun HistoryModel.openReadyVisit() =
        openVisit().also { awaitPhase(HistoryPhase.Ready) }

    private fun ConversationReadSession.confirmCurrent(model: HistoryModel) =
        confirmDisplayed(checkNotNull(model.state.confirmation))

    private val completedRunRow
        get() =
            testHistoryEvent(
                id = "completed-event",
                seq = 38,
                type = "run.completed",
                payload = "null",
            )

    private fun TestHistoryService.serveNewReply(): HistoryEvent {
        val reply =
            testHistoryEvent(
                id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                seq = 53,
                type = "run.completed",
                payload = """{"content":"New reply"}""",
            )
        rowsRead = { _, cursor ->
            if (cursor.seqId < reply.seqId) historyPage(reply) else emptyHistoryPage(cursor)
        }
        return reply
    }

    @Test
    fun deniedUsageKeepsLateThreadDetailsOutOfTheConversation() = runTest {
        val detailStarted = CompletableDeferred<Unit>()
        val releaseDetail = CompletableDeferred<Unit>()
        val service =
            readService().apply {
                onThreadDetail = {
                    detailStarted.complete(Unit)
                    withContext(NonCancellable) { releaseDetail.await() }
                    ThreadDetail(CHAT_DATE)
                }
                rowsRead = { _, cursor ->
                    if (cursor.seqId == 0L) historyPage(testHistoryEvent(), completedRunRow)
                    else emptyHistoryPage(cursor)
                }
            }
        withHistoryModel(
            service,
            runUsageService = { _, _ -> throw httpError(404) },
            gates = listOf(releaseDetail),
        ) { model ->
            model.openReady()
            detailStarted.await()
            checkNotNull(model.runUsage).show(CHAT_PERSONAL, Any(), listOf(HISTORY_RUN))
            assertNull(model.awaitPhase(HistoryPhase.Missing).transcript)

            runStep { releaseDetail.complete(Unit) }
            assertNull(model.state.detail)
            assertEquals(ChatReadPhase.Failed, model.state.detailPhase)
        }
    }

    @Test
    fun deniedUsageDropsQueuedHistoryAndDetailInvalidations() = runTest {
        val firstDetailGate = SuspendGate()
        val secondHistoryGate = SuspendGate()
        var detailCalls = 0
        var historyCalls = 0
        var blockHistoryRefresh = false
        val service =
            readService().apply {
                onThreadDetail = {
                    detailCalls++
                    if (detailCalls == 1) firstDetailGate.hold()
                    ThreadDetail(CHAT_DATE)
                }
                rowsRead = { _, cursor ->
                    historyCalls++
                    if (blockHistoryRefresh) {
                        secondHistoryGate.hold()
                        emptyHistoryPage(cursor)
                    } else if (cursor.seqId == 0L) {
                        historyPage(testHistoryEvent(), completedRunRow)
                    } else {
                        emptyHistoryPage(cursor)
                    }
                }
            }
        withHistoryModel(
            service,
            runUsageService = { _, _ -> throw httpError(404) },
            gates = listOf(firstDetailGate.release, secondHistoryGate.release),
        ) { model ->
            model.openReady()
            firstDetailGate.started.await()
            val historyCallsBeforeRefresh = historyCalls
            blockHistoryRefresh = true
            model.refresh()
            secondHistoryGate.started.await()
            // Queue both invalidations while reads are in flight, before usage confirms 404.
            model.invalidate(CHAT_PERSONAL)
            runStep { model.invalidateDetail(CHAT_PERSONAL) }
            runStep { model.invalidate(CHAT_PERSONAL) }

            checkNotNull(model.runUsage).show(CHAT_PERSONAL, Any(), listOf(HISTORY_RUN))
            runStep { model.awaitPhase(HistoryPhase.Missing) }

            assertEquals(HistoryPhase.Missing, model.state.phase)
            assertEquals(ChatReadPhase.Failed, model.state.detailPhase)
            assertEquals(historyCallsBeforeRefresh + 1, historyCalls)
            assertEquals(1, detailCalls)
        }
    }

    @Test
    fun cachedRunSubscribesBeforeNetworkAndOldVisitCleanupCannotRetireItsReplacement() = runTest {
        val held = CompletableDeferred<Unit>()
        val service =
            readService().apply {
                rowsRead = { _, cursor ->
                    held.await()
                    emptyHistoryPage(cursor)
                }
            }
        val cache = FakeConversationHistoryCache().apply { saveHistory(historyCheckpoint(), 100) }
        withHistoryModel(service, cache = cache, gates = listOf(held)) { model ->
            val first = model.openVisit()
            model.uiState.first { it.source == ChatListSource.Cache }
            assertEquals(HISTORY_RUN, model.output.target.value?.runId)
            held.signalAndAwait { model.awaitPhase(HistoryPhase.Ready) }
            assertEquals(HISTORY_RUN, model.output.target.value?.runId)
            val second = model.beginCurrentVisit()
            val target = model.output.target.value
            assertEquals(HISTORY_RUN, target?.runId)
            assertEquals(ChatListSource.Network, model.state.source)
            model.endVisit(first)
            assertEquals(target, model.output.target.value)
            model.awaitPhase(HistoryPhase.Ready)
            assertEquals(target, model.output.target.value)
            service.rowsRead = singlePageRowsRead { testHistoryEvent(thread = it) }
            model.openReady(CHAT_IN_PROJECT)
            assertNull(model.output.target.value)
            model.endVisit(second)
            assertNull(model.output.target.value)
            val third = model.beginCurrentVisit(CHAT_IN_PROJECT)
            assertEquals(CHAT_IN_PROJECT, model.output.target.value?.threadId)
            model.endVisit(third)
            assertNull(model.output.target.value)
        }
    }

    @Test
    fun staleReceiptsAndUncertainWritesWaitForNewConfirmation() = runTest {
        var failRead = true
        val service = readService {
            if (failRead) throw httpError(503)
        }
        val failures = mutableListOf<Exception>()
        withHistoryModel(service, onFailure = { failures += it }) { model ->
            val visit = model.openReadyVisit()
            val previous = checkNotNull(model.state.confirmation)
            service.serveNewReply()
            model.refreshReady()
            runStep { visit.confirmDisplayed(previous) }
            assertEquals(0, service.markCount)
            visit.confirmCurrent(model)
            visit.readState.first { it == HistoryReadState.Failed }
            runCurrent()
            assertEquals(1, service.markCount)
            runStep { visit.confirmCurrent(model) }
            assertEquals(1, service.markCount)
            assertTrue(failures.isEmpty())
            failRead = false
            model.refreshReady()
            visit.confirmCurrent(model)
            runStep { visit.readState.first { it == HistoryReadState.Confirmed } }
            assertEquals(2, service.markCount)
            assertEquals(HistoryReadState.Confirmed, visit.readState.value)
        }
    }

    @Test
    fun automaticReadRetriesSafeConnectionFailuresButYieldsToANewerExplicitWrite() = runTest {
        val reads = ChatReadCoordinator()
        val service = readService {
            throw ApiFailure.Network(ConnectException("Read acknowledgement did not connect"))
        }
        withHistoryModel(service, readCoordinator = reads) { model ->
            val visit = model.openReadyVisit()
            runStep { visit.confirmCurrent(model) }
            assertEquals(1, service.markCount)
            expectAfter(2_999) { assertEquals(1, service.markCount) }
            expectAfter(1) { assertEquals(2, service.markCount) }
            reads.beginManualWrite(CHAT_PERSONAL).use {
                expectAfter(3_000) { assertEquals(2, service.markCount) }
            }
            assertEquals(HistoryReadState.Idle, visit.readState.value)
        }
    }

    @Test
    fun aDisplayReceiptFromAnEarlierSelectionCannotConfirmTheReopenedThread() = runTest {
        val service = readService()
        withHistoryModel(service) { model ->
            var visit = model.openReadyVisit()
            val previous = checkNotNull(model.state.confirmation)
            val earlierVisit = visit
            model.open(testConfirmedChat(CHAT_IN_PROJECT))
            visit = model.openReadyVisit()
            earlierVisit.confirmCurrent(model)
            runStep { visit.confirmDisplayed(previous) }
            assertEquals(0, service.markCount)
            visit.confirmCurrent(model)
            runStep { visit.readState.first { it == HistoryReadState.Confirmed } }
            assertEquals(1, service.markCount)
        }
    }

    @Test
    fun failedLastDetailAttemptWaitsForANewInvalidation() =
        invalidateDuringLastDetailAttempt(fails = true)

    @Test
    fun successfulLastDetailAttemptRunsOneQueuedRefresh() =
        invalidateDuringLastDetailAttempt(fails = false)

    private fun invalidateDuringLastDetailAttempt(fails: Boolean) = runTest {
        val attempts = mutableListOf<Long>()
        val lastAttempt = SuspendGate()
        val service =
            readService(
                onThreadDetail = {
                    attempts += currentTime
                    when (attempts.size) {
                        1,
                        2 -> throw httpError(429, retryAfter = 9)
                        3 -> {
                            lastAttempt.hold()
                            if (fails) throw httpError(429, retryAfter = 9)
                            ThreadDetail(null)
                        }
                        else -> ThreadDetail(CHAT_DATE)
                    }
                },
            )
        withHistoryModel(service, gates = listOf(lastAttempt.release)) { model ->
            model.open(testConfirmedChat())
            advanceAndRun(18_000)
            val budget = listOf(0L, 9_000L, 18_000L)
            assertEquals(budget, attempts)
            assertTrue(lastAttempt.started.isCompleted)

            model.invalidateDetail(CHAT_PERSONAL)
            runStep { lastAttempt.release.complete(Unit) }
            if (fails) {
                assertEquals(ChatReadPhase.Failed, model.state.detailPhase)
                assertEquals(429, (model.state.detailFailure as? ApiFailure.Http)?.status)
                expectAfter(9_000) { assertEquals(budget, attempts) }
                runStep { model.invalidateDetail() }
            }

            assertEquals(budget + currentTime, attempts)
            assertEquals(ChatReadPhase.Ready, model.state.detailPhase)
            assertEquals(CHAT_DATE, model.state.detail?.lastReadAt)
            assertNull(model.state.detailFailure)
        }
    }

    @Test
    fun conversationHistoryRefreshDetailRetriesTransientAndStopsOn403() = runTest {
        var detailAttempts = 0
        var denyDetail = false
        val service =
            readService(
                onThreadDetail = {
                    detailAttempts++
                    if (denyDetail) throw httpError(403)
                    when (detailAttempts) {
                        1 -> throw httpError(429, retryAfter = 2)
                        2 -> throw httpError(503)
                        else -> ThreadDetail(CHAT_DATE)
                    }
                },
            )
        withHistoryModel(service) { model ->
            runStep { model.open(testConfirmedChat()) }
            assertEquals(1, detailAttempts)
            assertEquals(ChatReadPhase.Loading, model.state.detailPhase)

            runStep { model.invalidateDetail(CHAT_PERSONAL) }
            expectAfter(1_999) { assertEquals(1, detailAttempts) }
            expectAfter(1) { assertEquals(2, detailAttempts) }

            runStep { model.invalidateDetail() }
            expectAfter(2_999) { assertEquals(2, detailAttempts) }
            expectAfter(1) { assertEquals(3, detailAttempts) }
            assertEquals(ChatReadPhase.Ready, model.state.detailPhase)
            assertEquals(CHAT_DATE, model.state.detail?.lastReadAt)

            denyDetail = true
            model.refresh()
            model.awaitPhase(HistoryPhase.Missing)
            expectAfter(5_000) { assertEquals(4, detailAttempts) }
            assertEquals(HistoryPhase.Missing, model.state.phase)
        }
    }
}
