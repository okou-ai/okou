package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ContentReadFreshnessMillis
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.httpError
import ai.okou.android.testConfirmedChat
import ai.okou.android.testHistoryEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationHistoryRetryCancellationTest {
    private class WarmableHistoryCache(
        private val delegate: FakeConversationHistoryCache = FakeConversationHistoryCache(),
    ) : ConversationHistoryCache by delegate {
        var pendingWarm: Deferred<Set<String>>? = null

        override fun pendingWarmWrite(threadId: String): Deferred<Set<String>>? =
            pendingWarm?.takeIf {
                threadId == CHAT_PERSONAL
            }
    }

    private class Service(
        var onSnapshot: suspend (String) -> HistorySnapshot = {
            throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")
        },
        var onRows: suspend (String, HistoryCursor) -> HistoryPage = { threadId, cursor ->
            if (cursor.seqId == 0L) {
                HistoryPage(
                    listOf(testHistoryEvent(thread = threadId)),
                    HistoryCursor(HISTORY_LAST_EVENT, 37),
                    false,
                )
            } else {
                HistoryPage(emptyList(), cursor, false)
            }
        },
    ) : ConversationHistoryService {
        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
            onSnapshot(threadId)

        override suspend fun historyArchive(url: String): List<HistoryEvent> = error("No archive")

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage =
            onRows(threadId, cursor)

        override suspend fun threadDetail(threadId: String): ThreadDetail = ThreadDetail(null)

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState =
            ReadState(CHAT_DATE)
    }

    private fun checkpoint(threadId: String = CHAT_PERSONAL) =
        HistoryCheckpoint(
            threadId,
            listOf(testHistoryEvent(thread = threadId)),
            HistoryCursor(HISTORY_LAST_EVENT, 37),
        )

    private suspend fun TestScope.withModel(
        service: ConversationHistoryService,
        cache: ConversationHistoryCache = WarmableHistoryCache(),
        wallMillis: () -> Long = { 1_000_000L },
        gates: List<CompletableDeferred<Unit>> = emptyList(),
        block: suspend (ConversationHistoryModel) -> Unit,
    ) {
        val ownerJob = SupervisorJob()
        val ownerScope = CoroutineScope(ownerJob + UnconfinedTestDispatcher(testScheduler))
        val readerDispatcher = StandardTestDispatcher(testScheduler)
        val model =
            ConversationHistoryModel(
                service = service,
                cache = cache,
                parentScope = ownerScope,
                authorized = { true },
                onFailure = { throw AssertionError(it) },
                onRead = {},
                dispatcher = readerDispatcher,
                wallMillis = wallMillis,
                clock = testScheduler.timeSource,
            )
        try {
            block(model)
        } finally {
            gates.forEach {
                val _ = it.complete(Unit)
            }
            model.close()
            ownerJob.cancel()
            runCurrent()
        }
    }

    private suspend fun TestScope.withRateLimitedHistory(
        firstResponse: Deferred<Unit>? = null,
        retryAfter: Long? = 8,
        warming: Deferred<Set<String>>? = null,
        onRetry: suspend (HistoryCursor) -> HistoryPage = { HistoryPage(emptyList(), it, false) },
        block: suspend (ConversationHistoryModel, ConversationReadSession, List<Long>) -> Unit,
    ) {
        val cache = WarmableHistoryCache().apply { pendingWarm = warming }
        cache.saveHistory(checkpoint(), 900_000L)
        cache.saveHistory(checkpoint(CHAT_IN_PROJECT), 900_000L)
        val start = testScheduler.currentTime
        val reads = mutableListOf<Long>()
        val service =
            Service(
                onRows = { _, cursor ->
                    reads += testScheduler.currentTime - start
                    if (reads.size == 1) {
                        firstResponse?.await()
                        throw httpError(429, retryAfter = retryAfter)
                    }
                    onRetry(cursor)
                },
            )
        withModel(service, cache) { model ->
            model.open(testConfirmedChat(CHAT_PERSONAL))
            val visit =
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            advanceTimeBy(1_000)
            block(model, visit, reads)
        }
    }

    @Test
    fun queuedUpdatesWaitForTheNextVisitEvenAfterRetryAfterExpires() = runTest {
        suspend fun checkExit(notify: (ConversationHistoryModel) -> Unit) {
            withRateLimitedHistory { model, visit, reads ->
                assertEquals(1, model.uiState.value.consecutiveReadFailures)
                notify(model)
                runCurrent()
                advanceTimeBy(500)
                model.endVisit(visit)
                advanceTimeBy(6_600)
                runCurrent()
                assertEquals(listOf(0L), reads)
                assertNull(model.uiState.value.readRound)

                model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation)
                runCurrent()
                assertEquals(listOf(0L, 8_100L), reads)
                assertEquals(37L, model.awaitConfirmedHistory(CHAT_PERSONAL)?.cursor?.seqId)
            }
        }

        checkExit { it.invalidate() }
        checkExit { it.invalidateLive(CHAT_PERSONAL) }
        checkExit {
            it.invalidate()
            runCurrent()
            it.invalidateLive(CHAT_PERSONAL)
        }
    }

    @Test
    fun returningEarlyKeepsTheOriginalDeadlineAndConfirmsOnce() = runTest {
        withRateLimitedHistory { model, visit, reads ->
            model.invalidateLive(CHAT_PERSONAL)
            val confirmation = async { model.awaitConfirmedHistory(CHAT_PERSONAL) }
            runCurrent()
            model.endVisit(visit)
            advanceTimeBy(1_000)
            model.invalidate()
            runCurrent()
            model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation)
            advanceTimeBy(6_000)
            assertEquals(listOf(0L), reads)
            assertFalse(confirmation.isCompleted)
            runCurrent()
            assertEquals(listOf(0L, 8_000L), reads)
            assertTrue(confirmation.isCompleted)
            assertEquals(37L, confirmation.await()?.cursor?.seqId)
        }
    }

    @Test
    fun limitReceivedAfterExitStillAppliesToQueuedUpdatesAndReentry() = runTest {
        for ((retryAfter, wait) in listOf(null to 3_000L, 8L to 8_000L)) {
            val release = CompletableDeferred<Unit>()
            withRateLimitedHistory(release, retryAfter) { model, visit, reads ->
                model.invalidateLive(CHAT_PERSONAL)
                model.endVisit(visit)
                release.complete(Unit)
                advanceTimeBy(500)
                assertEquals(listOf(0L), reads)

                model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation)
                advanceTimeBy(wait - 500)
                assertEquals(listOf(0L), reads)
                runCurrent()
                assertEquals(listOf(0L, 1_000L + wait), reads)
                assertEquals(HistoryPhase.Ready, model.uiState.value.phase)
            }
        }
    }

    @Test
    fun resourcesResumeHistoryAtTheDeadlineWithoutOpeningAConversationVisit() = runTest {
        for (late in listOf(false, true)) {
            val release = if (late) CompletableDeferred<Unit>() else null
            val warming = CompletableDeferred<Set<String>>()
            withRateLimitedHistory(release, warming = warming) { model, visit, reads ->
                model.endVisit(visit)
                model.setResourcesVisible(CHAT_PERSONAL, true)
                release?.complete(Unit)
                advanceTimeBy(if (late) 8_000L else 7_000L)
                assertEquals(listOf(0L), reads)
                runCurrent()
                assertEquals(listOf(0L, if (late) 9_000L else 8_000L), reads)
                assertNull(model.readSessionFor(CHAT_PERSONAL))
                assertEquals(37L, model.uiState.value.confirmation?.cursor?.seqId)
                warming.complete(emptySet())
                model.setResourcesVisible(CHAT_PERSONAL, false)
            }
        }
    }

    @Test
    fun resourcesStopAfterTheQueuedRefreshFails() = runTest {
        val release = CompletableDeferred<Unit>()
        withRateLimitedHistory(release, onRetry = { throw httpError(503) }) { model, visit, reads ->
            model.endVisit(visit)
            model.setResourcesVisible(CHAT_PERSONAL, true)
            release.complete(Unit)
            advanceTimeBy(15_000)
            assertEquals(listOf(0L, 9_000L), reads)
            assertEquals(HistoryPhase.Failed, model.uiState.value.phase)
            assertNotNull(model.uiState.value.transcript)
            model.setResourcesVisible(CHAT_PERSONAL, false)
        }
    }

    @Test
    fun pausingResourcesDefersHistoryUntilTheNextForegroundRequest() = runTest {
        withRateLimitedHistory { model, visit, reads ->
            model.setResourcesVisible(CHAT_PERSONAL, true)
            model.endVisit(visit)
            advanceTimeBy(1_000)
            model.setResourcesVisible(CHAT_PERSONAL, false)
            model.invalidate(CHAT_PERSONAL)
            advanceTimeBy(7_000)
            assertEquals(listOf(0L), reads)

            model.setResourcesVisible(CHAT_PERSONAL, true)
            runCurrent()
            assertEquals(listOf(0L, 9_000L), reads)
            assertEquals(HistoryPhase.Ready, model.uiState.value.phase)
            model.setResourcesVisible(CHAT_PERSONAL, false)
        }
    }

    @Test
    fun returningAfterLateLimitTakesOverTheWarmObserverWithOneRead() = runTest {
        val release = CompletableDeferred<Unit>()
        val warming = CompletableDeferred<Set<String>>()
        withRateLimitedHistory(firstResponse = release, warming = warming) { model, visit, reads ->
            model.invalidateLive(CHAT_PERSONAL)
            runCurrent()
            model.endVisit(visit)
            release.complete(Unit)
            advanceTimeBy(8_000)
            assertEquals(listOf(0L), reads)

            model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation)
            runCurrent()
            assertEquals(listOf(0L, 9_000L), reads)
            assertEquals(HistoryPhase.Ready, model.uiState.value.phase)
            warming.complete(emptySet())
        }
    }

    @Test
    fun immediateSecondExitClearsLoadingWithoutLosingTheRetryDeadline() = runTest {
        withRateLimitedHistory { model, visit, reads ->
            model.endVisit(visit)
            runCurrent()
            val generation = model.uiState.value.generation
            // Deliver both lifecycle changes in one turn, before a queued read can start.
            launch(UnconfinedTestDispatcher(testScheduler)) {
                val resumed = checkNotNull(model.beginVisit(CHAT_PERSONAL, generation))
                model.endVisit(resumed)
            }
            runCurrent()
            assertNull(model.uiState.value.readRound)
            assertEquals(0, model.uiState.value.consecutiveReadFailures)

            model.beginVisit(CHAT_PERSONAL, generation)
            advanceTimeBy(7_000)
            assertEquals(listOf(0L), reads)
            runCurrent()
            assertEquals(listOf(0L, 8_000L), reads)
            assertEquals(HistoryPhase.Ready, model.uiState.value.phase)
        }
    }

    @Test
    fun leavingAgainDuringTheResumedRetryCancelsTheTrailingRead() = runTest {
        val release = CompletableDeferred<Unit>()
        withRateLimitedHistory(
            onRetry = { cursor ->
                release.await()
                HistoryPage(emptyList(), cursor, false)
            },
        ) { model, visit, reads ->
            model.endVisit(visit)
            val resumed =
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            advanceTimeBy(7_000)
            runCurrent()
            model.invalidateLive(CHAT_PERSONAL)
            model.endVisit(resumed)
            release.complete(Unit)
            runCurrent()
            assertEquals(listOf(0L, 8_000L), reads)
            assertNull(model.uiState.value.readRound)
        }
    }

    @Test
    fun retryCoversEarlierSignalsAndOnlyLaterChangesNeedOneMoreRead() = runTest {
        for (changedDuringRead in listOf(false, true)) {
            val release = CompletableDeferred<Unit>()
            val event = testHistoryEvent(id = "next", seq = 38)
            withRateLimitedHistory(
                onRetry = { cursor ->
                    if (!release.isCompleted) {
                        release.await()
                        HistoryPage(emptyList(), cursor, false)
                    } else {
                        HistoryPage(listOf(event), HistoryCursor(event.id, event.seqId), false)
                    }
                },
            ) { model, _, reads ->
                model.invalidate()
                runCurrent()
                model.invalidateLive(CHAT_PERSONAL)
                advanceTimeBy(7_000)
                runCurrent()
                assertEquals(listOf(0L, 8_000L), reads)
                if (changedDuringRead) repeat(2) { model.invalidateLive(CHAT_PERSONAL) }
                val confirmation = async { model.awaitConfirmedHistory(CHAT_PERSONAL) }
                advanceTimeBy(100)
                assertFalse(confirmation.isCompleted)
                release.complete(Unit)
                runCurrent()
                val expected =
                    if (changedDuringRead) listOf(0L, 8_000L, 8_100L) else listOf(0L, 8_000L)
                assertEquals(expected, reads)
                assertTrue(confirmation.isCompleted)
                assertEquals(
                    if (changedDuringRead) 38L else 37L,
                    confirmation.await()?.cursor?.seqId,
                )
            }
        }
    }

    @Test
    fun changingChatsRetiresTheQueuedReadAndItsDeadline() = runTest {
        withRateLimitedHistory { model, visit, reads ->
            model.invalidate()
            val previous = async { model.awaitConfirmedHistory(CHAT_PERSONAL) }
            runCurrent()
            model.endVisit(visit)
            model.open(testConfirmedChat(CHAT_IN_PROJECT))
            runCurrent()
            assertTrue(previous.isCancelled)
            assertEquals(37L, model.awaitConfirmedHistory(CHAT_IN_PROJECT)?.cursor?.seqId)
            advanceTimeBy(8_000)
            runCurrent()
            assertEquals(listOf(0L, 1_000L), reads)
        }
    }

    private suspend fun TestScope.verifyReentryOrders(
        cleanupBeforeReentry: Boolean,
        withWarmCommit: Boolean,
    ) {
        val retryStarted = CompletableDeferred<Unit>()
        val retryGate = CompletableDeferred<Unit>()
        val replacementStarted = CompletableDeferred<Unit>()
        val replacementGate = CompletableDeferred<Unit>()
        val warming = if (withWarmCommit) CompletableDeferred<Set<String>>() else null
        val cache = WarmableHistoryCache().apply { pendingWarm = warming }
        var snapshotCalls = 0
        val service =
            Service(
                onSnapshot = {
                    snapshotCalls++
                    when (snapshotCalls) {
                        1 -> throw httpError(503)
                        2 -> {
                            val _ = retryStarted.complete(Unit)
                            retryGate.await()
                            throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")
                        }
                        3 -> {
                            val _ = replacementStarted.complete(Unit)
                            replacementGate.await()
                            throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")
                        }
                        else -> throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")
                    }
                },
            )
        withModel(
            service = service,
            cache = cache,
            gates = listOf(retryGate, replacementGate),
        ) { model ->
            model.open(testConfirmedChat(CHAT_PERSONAL))
            val generation = model.uiState.value.generation
            val firstVisit = checkNotNull(model.beginVisit(CHAT_PERSONAL, generation))
            runCurrent()
            assertEquals(1, snapshotCalls)
            assertEquals(1, model.uiState.value.consecutiveReadFailures)
            val initialRound = checkNotNull(model.uiState.value.readRound)

            advanceTimeBy(3_000L)
            runCurrent()
            assertTrue(retryStarted.isCompleted)
            assertEquals(2, snapshotCalls)

            model.endVisit(firstVisit)
            if (cleanupBeforeReentry) {
                runCurrent()
                assertNull(model.uiState.value.readRound)
            } else {
                assertSame(initialRound, model.uiState.value.readRound)
            }

            val secondVisit = checkNotNull(model.beginVisit(CHAT_PERSONAL, generation))
            runCurrent()
            assertTrue(replacementStarted.isCompleted)
            assertEquals(3, snapshotCalls)
            assertEquals(HistoryPhase.Loading, model.uiState.value.phase)
            val replacementRound = checkNotNull(model.uiState.value.readRound)
            if (!cleanupBeforeReentry) {
                assertSame(initialRound, replacementRound)
            }
            assertEquals(0, model.uiState.value.consecutiveReadFailures)

            if (warming != null) {
                cache.saveHistory(checkpoint(), 900_000L)
                assertTrue(warming.complete(setOf(CHAT_PERSONAL)))
                runCurrent()
                val cached = model.uiState.value
                assertEquals(HistoryPhase.Loading, cached.phase)
                assertEquals(ChatListSource.Cache, cached.source)
                assertNotNull(cached.transcript)
                assertSame(replacementRound, cached.readRound)
                assertEquals(0, cached.consecutiveReadFailures)
            } else {
                model.endVisit(secondVisit)
                val thirdVisit = checkNotNull(model.beginVisit(CHAT_PERSONAL, generation))
                runCurrent()
                assertEquals(3, snapshotCalls)
                assertEquals(HistoryPhase.Loading, model.uiState.value.phase)
                assertSame(replacementRound, model.uiState.value.readRound)
                model.endVisit(thirdVisit)
            }

            assertTrue(replacementGate.complete(Unit))
            runCurrent()
            val ready = model.uiState.value
            assertEquals(HistoryPhase.Ready, ready.phase)
            assertEquals(ChatListSource.Network, ready.source)
            assertNotNull(ready.transcript)
            assertNull(ready.readRound)
            assertEquals(0, ready.consecutiveReadFailures)
        }
    }

    @Test
    fun quickReentryKeepsReplacementHealthyAcrossWarmCommitInBothCancellationOrders() = runTest {
        verifyReentryOrders(cleanupBeforeReentry = true, withWarmCommit = true)
        verifyReentryOrders(cleanupBeforeReentry = false, withWarmCommit = true)
    }

    @Test
    fun quickReentryReusesHealthyReplacementRequestInBothCancellationOrders() = runTest {
        verifyReentryOrders(cleanupBeforeReentry = true, withWarmCommit = false)
        verifyReentryOrders(cleanupBeforeReentry = false, withWarmCommit = false)
    }

    @Test
    fun retryWhilePreviousReadIsSuspendedPreservesReplacementLoadingAndFreshness() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val firstGate = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        val confirmedAt = 100_000L
        val staleNow = confirmedAt + ContentReadFreshnessMillis + 1_000L
        val cache = WarmableHistoryCache()
        cache.saveHistory(checkpoint(), confirmedAt)
        var rowsCalls = 0
        val service =
            Service(
                onRows = { _, cursor ->
                    rowsCalls++
                    when (rowsCalls) {
                        1 -> {
                            val _ = firstStarted.complete(Unit)
                            firstGate.await()
                        }
                        2 -> {
                            val _ = secondStarted.complete(Unit)
                            secondGate.await()
                        }
                    }
                    HistoryPage(emptyList(), cursor, false)
                },
            )
        withModel(
            service = service,
            cache = cache,
            wallMillis = { staleNow },
            gates = listOf(firstGate, secondGate),
        ) { model ->
            model.open(testConfirmedChat(CHAT_PERSONAL))
            runCurrent()
            assertTrue(firstStarted.isCompleted)
            assertEquals(1, rowsCalls)
            val initialRound = checkNotNull(model.uiState.value.readRound)
            assertTrue(model.uiState.value.refreshStartedStale)

            model.retry()
            runCurrent()
            assertTrue(secondStarted.isCompleted)
            assertEquals(2, rowsCalls)
            assertEquals(HistoryPhase.Loading, model.uiState.value.phase)
            assertSame(initialRound, model.uiState.value.readRound)
            assertTrue(model.uiState.value.refreshStartedStale)

            model.refresh()
            runCurrent()
            assertEquals(2, rowsCalls)

            assertTrue(secondGate.complete(Unit))
            runCurrent()
            assertEquals(HistoryPhase.Ready, model.uiState.value.phase)
            assertNull(model.uiState.value.readRound)
            assertFalse(model.uiState.value.refreshStartedStale)
        }
    }

    @Test
    fun exitWithoutReplacementClearsReadStateAndTerminalFailureStillSurfaces() = runTest {
        val retryStarted = CompletableDeferred<Unit>()
        val retryGate = CompletableDeferred<Unit>()
        val warming = CompletableDeferred<Set<String>>()
        val cache = WarmableHistoryCache()
        var snapshotCalls = 0
        val service =
            Service(
                onSnapshot = {
                    snapshotCalls++
                    when (snapshotCalls) {
                        1 -> throw httpError(503)
                        2 -> {
                            val _ = retryStarted.complete(Unit)
                            retryGate.await()
                            throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")
                        }
                        else -> throw httpError(400)
                    }
                },
            )
        withModel(service = service, cache = cache, gates = listOf(retryGate)) { model ->
            model.open(testConfirmedChat(CHAT_PERSONAL))
            val generation = model.uiState.value.generation
            val firstVisit = checkNotNull(model.beginVisit(CHAT_PERSONAL, generation))
            runCurrent()
            assertEquals(1, model.uiState.value.consecutiveReadFailures)

            advanceTimeBy(3_000L)
            runCurrent()
            assertTrue(retryStarted.isCompleted)

            model.endVisit(firstVisit)
            runCurrent()
            assertNull(model.uiState.value.readRound)
            assertFalse(model.uiState.value.refreshStartedStale)
            assertEquals(0, model.uiState.value.consecutiveReadFailures)

            cache.pendingWarm = warming
            val failedVisit = checkNotNull(model.beginVisit(CHAT_PERSONAL, generation))
            runCurrent()
            assertEquals(HistoryPhase.Failed, model.uiState.value.phase)
            assertTrue(model.uiState.value.initialReadFailed)
            assertNull(model.uiState.value.readRound)

            cache.saveHistory(checkpoint(), 900_000L)
            assertTrue(warming.complete(setOf(CHAT_PERSONAL)))
            runCurrent()
            val cachedAfterFailure = model.uiState.value
            assertEquals(HistoryPhase.Failed, cachedAfterFailure.phase)
            assertEquals(ChatListSource.Cache, cachedAfterFailure.source)
            assertNotNull(cachedAfterFailure.transcript)
            assertFalse(cachedAfterFailure.initialReadFailed)
            assertNull(cachedAfterFailure.readRound)
            model.endVisit(failedVisit)
        }
    }
}
