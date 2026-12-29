package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ContentReadFreshnessMillis
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.api.httpError
import ai.okou.android.testConfirmedChat
import ai.okou.android.testHistoryEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
        try {
            withHistoryModel(
                service = service,
                cache = cache,
                parentScope = ownerScope,
                wallMillis = wallMillis,
                gates = gates,
                block = block,
            )
        } finally {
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
            TestHistoryService(
                rowsRead = { _, cursor ->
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
            TestHistoryService(
                rowsRead = { _, cursor ->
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
}
