package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.httpError
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import ai.okou.android.chat.HistoryCursor as Cursor
import java.net.ConnectException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationHistoryReadStateTest {
    private fun readService(
        onThreadDetail: suspend (String) -> ThreadDetail = { ThreadDetail(null) },
        beforeReply: suspend TestHistoryService.() -> Unit = {},
    ) =
        TestHistoryService(
                onThreadDetail = onThreadDetail,
                rowsRead =
                    singlePageRowsRead { testHistoryEvent(thread = it, type = "run.completed") },
            )
            .apply { beforeMarkRead = beforeReply }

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

    private fun newReplyRow(threadId: String) =
        testHistoryEvent(
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            53,
            threadId,
            type = "run.completed",
            payload = """{"content":"New reply"}""",
        )

    private suspend fun TestScope.withReadSession(
        service: ConversationHistoryService,
        preceding: () -> Job?,
        vararg gates: CompletableDeferred<Unit>,
        block: suspend (ConversationReadSession, HistoryConfirmation) -> Unit,
    ) {
        val expected =
            HistoryConfirmation(
                1,
                1,
                Cursor(HISTORY_LAST_EVENT, 37),
                HistoryReadBoundary(HISTORY_LAST_EVENT, 37, CHAT_DATE),
            )
        val visit =
            ConversationReadSession(
                CHAT_PERSONAL,
                service,
                backgroundScope,
                { true },
                { expected },
                {},
                {},
                preceding,
                markRead = { id, confirmation ->
                    service.markRead(id, checkNotNull(confirmation.readBoundary).eventId)
                    true
                },
            )
        try {
            block(visit, expected)
        } finally {
            gates.forEach {
                val _ = it.complete(Unit)
            }
            visit.close()
        }
    }

    @Test
    fun delayedCacheAdoptionKeepsTheAgeAtTheStartOfTheHistoryRead() = runTest {
        val confirmedAt = 1_000_000L
        val baseline = historyCheckpoint()
        val cache = FakeConversationHistoryCache().apply { saveHistory(baseline, confirmedAt) }
        val restore = SuspendGate()
        val delayedCache =
            object : ConversationHistoryCache by cache {
                override suspend fun restoreHistory(
                    threadId: String,
                    retained: CachedHistory?,
                    pending: PendingHistory?,
                ): CachedHistory? {
                    restore.hold()
                    return cache.restoreHistory(threadId, retained, pending)
                }
            }
        var now = confirmedAt + ContentReadFreshnessMillis
        val requested = CompletableDeferred<Cursor>()
        val release = CompletableDeferred<Unit>()
        val service =
            readService().apply {
                rowsRead = { _, cursor ->
                    requested.complete(cursor)
                    release.await()
                    emptyHistoryPage(cursor)
                }
            }
        withHistoryModel(
            service,
            delayedCache,
            wallMillis = { now },
            gates = listOf(restore.release, release),
        ) { model ->
            model.open(testConfirmedChat())
            restore.started.await()
            now += 1_000
            restore.release.complete(Unit)
            assertEquals(baseline.cursor, requested.await())
            val reading = model.state
            assertEquals(HistoryPhase.Loading, reading.phase)
            assertEquals(ChatListSource.Cache, reading.source)
            assertEquals("reply", reading.transcript?.messages?.single()?.blocks?.single()?.text)
            assertFalse(reading.refreshStartedStale)
            release.complete(Unit)
            assertFalse(model.awaitPhase(HistoryPhase.Ready).refreshStartedStale)
        }
    }

    @Test
    fun visibleReadEffectsAreSeparateFromLoadingAndThreadFailuresStayLocal() = runTest {
        val service = readService()
        val failures = mutableListOf<Exception>()
        var indicators = 0
        withHistoryModel(
            service,
            onFailure = { failures += it },
            onRead = { indicators++ },
        ) { model ->
            model.openReady()
            assertEquals(0, service.markCount)
            assertEquals(CHAT_PERSONAL, model.state.thread!!.id)
            val visit = model.beginCurrentVisit()
            runStep { model.awaitPhase(HistoryPhase.Ready) }
            assertEquals(0, service.markCount)
            visit.confirmCurrent(model)
            runStep { visit.readState.first { it == HistoryReadState.Confirmed } }
            assertEachCount(1, service.markCount, indicators)
            visit.close()
            service.threadStatus = 404
            model.refresh()
            model.awaitPhase(HistoryPhase.Missing)
            assertNull(model.state.transcript)
            assertTrue(failures.isEmpty())
        }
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
    fun reopeningUnchangedHistoryConfirmsReadStateClearedElsewhere() = runTest {
        var serverReadAt: String? = null
        val service =
            readService().apply {
                onThreadDetail = { ThreadDetail(serverReadAt) }
                beforeMarkRead = { serverReadAt = CHAT_DATE }
            }
        withHistoryModel(service) { model ->
            var visit = model.openReadyVisit()
            visit.confirmCurrent(model)
            runStep { visit.readState.first { it == HistoryReadState.Confirmed } }
            assertEquals(CHAT_DATE, serverReadAt)
            val previous = model.state

            visit.close()
            // The canonical mark-unread endpoint clears this without changing history rows.
            serverReadAt = null
            visit = model.beginCurrentVisit()
            val refreshed = model.awaitPhase(HistoryPhase.Ready)
            val previousConfirmation = checkNotNull(previous.confirmation)
            val newConfirmation = checkNotNull(refreshed.confirmation)
            assertSame(previous.transcript, refreshed.transcript)
            assertEquals(previousConfirmation.cursor, newConfirmation.cursor)
            assertTrue(newConfirmation.revision > previousConfirmation.revision)
            assertNull(serverReadAt)
            runStep { visit.confirmDisplayed(newConfirmation) }
            assertEquals(CHAT_DATE, serverReadAt)
            assertEquals(2, service.markCount)
            runStep { visit.confirmCurrent(model) }
            assertEquals(2, service.markCount)
        }
    }

    @Test
    fun aNewlyDisplayedCheckpointIsMarkedAfterAnOlderReadRequestCompletes() = runTest {
        val firstReadGate = SuspendGate()
        val firstConfirmed = CompletableDeferred<Unit>()
        val service = readService {
            if (markCount == 1) firstReadGate.hold()
        }
        withHistoryModel(
            service,
            onRead = { firstConfirmed.complete(Unit) },
            gates = listOf(firstReadGate.release),
        ) { model ->
            val visit = model.openReadyVisit()
            visit.confirmCurrent(model)
            firstReadGate.started.await()
            service.rowsRead = { id, _ -> historyPage(newReplyRow(id)) }
            model.refreshReady()
            assertEquals("New reply", model.state.transcript!!.messages.last().blocks.single().text)
            visit.confirmCurrent(model)
            assertEquals(1, service.markCount)
            firstReadGate.release.complete(Unit)
            runStep { firstConfirmed.await() }
            assertEquals(2, service.markCount)
        }
    }

    @Test
    fun explicitUnreadWaitsForAcknowledgementAndStopsTheVisibleVisitOnly() = runTest {
        val requestGate = SuspendGate()
        val explicitWrite = CompletableDeferred<Unit>()
        var acknowledgements = 0
        val service = readService { requestGate.hold() }
        withHistoryModel(
            service,
            onRead = { acknowledgements++ },
            precedingReadWrite = { if (requestGate.started.isCompleted) explicitWrite else null },
            gates = listOf(requestGate.release, explicitWrite),
        ) { model ->
            val visit = model.openReadyVisit()
            visit.confirmCurrent(model)
            requestGate.started.await()
            val stopped = checkNotNull(visit.pendingAutomaticRead)
            visit.stopAutomaticRead()

            val reply = newReplyRow(CHAT_PERSONAL)
            service.rowsRead = { _, cursor ->
                if (cursor.seqId < reply.seqId) historyPage(reply) else emptyHistoryPage(cursor)
            }
            val refreshed = model.refreshReady()
            assertEquals(reply.id, refreshed.confirmation?.readBoundary?.eventId)
            runStep { visit.confirmCurrent(model) }
            assertFalse(stopped.isCompleted)
            assertEquals(0, acknowledgements)
            requestGate.release.complete(Unit)
            runStep { stopped.join() }
            // The newer terminal must not supersede this visit's in-flight acknowledgement.
            assertEquals(HistoryReadState.Confirmed, visit.readState.value)
            assertEachCount(1, service.markCount, acknowledgements)

            model.endVisit(visit)
            val next = model.beginCurrentVisit()
            model.awaitPhase(HistoryPhase.Ready)
            runStep { next.confirmCurrent(model) }
            assertEachCount(1, service.markCount, acknowledgements)
            runStep { explicitWrite.complete(Unit) }
            assertEachCount(2, service.markCount, acknowledgements)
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
            service.rowsRead = { id, cursor ->
                if (cursor.seqId < 53) historyPage(newReplyRow(id)) else emptyHistoryPage(cursor)
            }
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
        val explicit = CompletableDeferred<Unit>()
        var preceding: Job? = null
        val service = readService {
            throw ApiFailure.Network(ConnectException("Read acknowledgement did not connect"))
        }
        withReadSession(service, { preceding }, explicit) { visit, expected ->
            runStep { visit.confirmDisplayed(expected) }
            assertEquals(1, service.markCount)
            assertNull(visit.pendingAutomaticRead)
            expectAfter(2_999) { assertEquals(1, service.markCount) }
            expectAfter(1) { assertEquals(2, service.markCount) }
            preceding = explicit
            expectAfter(3_000) { assertEquals(2, service.markCount) }
            assertNull(visit.pendingAutomaticRead)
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
    fun aClosedVisitSettlesItsSubmissionBeforeTheReopenedVisitAcknowledges() = runTest {
        val firstGate = SuspendGate()
        val nextGate = SuspendGate()
        var publications = 0
        val service = readService {
            if (markCount == 1) firstGate.hold() else nextGate.hold()
        }
        val gates = listOf(firstGate.release, nextGate.release)
        withHistoryModel(service, onRead = { publications++ }, gates = gates) { model ->
            val old = model.openReadyVisit()
            val transcript = model.state.transcript
            old.confirmCurrent(model)
            firstGate.started.await()
            model.endVisit(old)
            val next = model.beginCurrentVisit()
            model.awaitPhase(HistoryPhase.Ready)
            assertEquals(transcript, model.state.transcript)
            val displayed = checkNotNull(model.state.confirmation)
            old.confirmDisplayed(displayed)
            runStep { next.confirmDisplayed(displayed) }
            assertEquals(1, service.markCount)
            assertEquals(0, publications)
            assertEquals(HistoryReadState.Idle, next.readState.value)

            firstGate.release.signalAndAwait { nextGate.started.await() }
            assertEquals(1, publications)
            assertEquals(2, service.markCount)
            assertEquals(HistoryReadState.Pending, next.readState.value)

            nextGate.release.complete(Unit)
            next.readState.first { it == HistoryReadState.Confirmed }
            runCurrent()
            assertEquals(2, publications)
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
