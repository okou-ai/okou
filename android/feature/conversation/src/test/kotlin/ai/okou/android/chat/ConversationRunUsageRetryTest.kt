package ai.okou.android.chat

import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.api.httpError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationRunUsageRetryTest {
    private val viewport = Any()
    private val amount = SettledRunUsage(CanonicalInteger1, 42L, "settled", emptyList())

    @Test
    fun scrollingToAnotherReplyReadsItImmediatelyWithoutSettlingTheOffscreenReply() = runTest {
        val reads = mutableListOf<Pair<Long, String>>()
        val settle = CompletableDeferred<Unit>()
        val store = showRun { _, runs ->
            reads += currentTime to runs.single()
            if ("run" in runs) throw httpError(503)
            settle.await()
            mapOf("other" to amount)
        }

        advanceTimeBy(1_000)
        store.show("chat", viewport, listOf("other"))
        runCurrent()
        assertTrue(store.state.value.results.isEmpty())
        settle.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(0L to "run", 1_000L to "other"), reads)
        assertEquals(mapOf("other" to RunUsageResult(0L, amount)), store.state.value.results)
        store.close()
    }

    @Test
    fun emptyDemandRemovedRunsAndHiddenViewportsStopRetries() = runTest {
        fun verify(retire: (ConversationRunUsageStore) -> Unit) {
            var calls = 0
            val store = showRun { _, _ ->
                calls++
                throw httpError(503)
            }
            advanceTimeBy(1_000)
            retire(store)
            advanceUntilIdle()
            assertEquals(1, calls)
            assertTrue(store.state.value.results.isEmpty())
            store.close()
        }

        verify { it.show("chat", viewport, emptyList()) }
        verify { it.historyChanged("chat", setOf("other")) }
        verify { it.hide(viewport) }
    }

    @Test
    fun partialOverlapReadsNewRunsAndRetriesOnlyTheStillVisibleSubset() = runTest {
        val reads = mutableListOf<Pair<Long, List<String>>>()
        val store =
            showRun(listOf("run", "other")) { _, runs ->
                reads += currentTime to runs
                if (reads.size == 1) throw httpError(429, retryAfter = 7)
                runs.associateWith { amount }
            }

        advanceTimeBy(1_000)
        store.show("chat", viewport, listOf("other", "new", "other"))
        advanceUntilIdle()

        assertEquals(
            listOf(
                0L to listOf("run", "other"),
                1_000L to listOf("new"),
                7_000L to listOf("other"),
            ),
            reads,
        )
        assertEquals(setOf("other", "new"), store.state.value.results.keys)
        store.close()
    }

    @Test
    fun returningDuringBackoffPreservesTheDeadlineAndRemainingAttempts() = runTest {
        val reads = mutableListOf<Long>()
        val store = showRun { _, _ ->
            reads += currentTime
            throw httpError(503, retryAfter = 5)
        }

        repeat(6) {
            advanceTimeBy(1_000)
            store.show("chat", viewport, emptyList())
            runCurrent()
            if (it == 1) store.invalidate("chat")
            store.show("chat", viewport, listOf("run"))
        }
        advanceUntilIdle()

        assertEquals(listOf(0L, 5_000L, 10_000L), reads)
        assertEquals(RunUsageResult(1L, null), store.state.value.results["run"])
        store.close()
    }

    @Test
    fun pauseAndShareSelectionPreserveTheDeadlineAndAttemptBudget() = runTest {
        val reads = mutableListOf<Long>()
        val store = showRun { _, _ ->
            reads += currentTime
            throw httpError(429, retryAfter = 5)
        }

        advanceTimeBy(1_000)
        store.hide(viewport)
        advanceTimeBy(1_000)
        val resumed = Any()
        store.show("chat", resumed, listOf("run"))

        advanceTimeBy(4_000)
        store.hide(resumed)
        store.invalidate("chat")
        advanceTimeBy(1_000)
        val afterSharing = Any()
        store.show("chat", afterSharing, listOf("run"))
        advanceUntilIdle()

        store.hide(afterSharing)
        store.show("chat", Any(), listOf("run"))
        advanceUntilIdle()
        assertEquals(listOf(0L, 5_000L, 10_000L), reads)
        assertEquals(RunUsageResult(1L, null), store.state.value.results["run"])
        store.close()
    }

    @Test
    fun retriesCancelledInFlightStillCountTowardTheAttemptLimit() = runTest {
        val reads = mutableListOf<Long>()
        val store = showRun { _, _ ->
            reads += currentTime
            when (reads.size) {
                1 -> throw httpError(429, retryAfter = 5)
                2,
                3 -> awaitCancellation()
                else -> mapOf("run" to amount)
            }
        }

        advanceTimeBy(6_000)
        store.hide(viewport)
        val resumed = Any()
        store.show("chat", resumed, listOf("run"))
        runCurrent()
        store.hide(resumed)
        store.show("chat", Any(), listOf("run"))
        advanceUntilIdle()

        assertEquals(listOf(0L, 5_000L, 6_000L), reads)
        assertEquals(RunUsageResult(0L, null), store.state.value.results["run"])
        store.invalidate("chat")
        runCurrent()
        assertEquals(RunUsageResult(1L, amount), store.state.value.results["run"])
        store.close()
    }

    @Test
    fun retryDueWhileHiddenWaitsForTheNextVisibleViewport() = runTest {
        val reads = mutableListOf<Long>()
        val store = showRun { _, _ ->
            reads += currentTime
            if (reads.size == 1) throw httpError(429, retryAfter = 5)
            mapOf("run" to amount)
        }

        advanceTimeBy(1_000)
        store.hide(viewport)
        advanceTimeBy(6_000)
        assertEquals(listOf(0L), reads)
        store.show("chat", Any(), listOf("run"))
        runCurrent()
        assertEquals(listOf(0L, 7_000L), reads)
        assertEquals(RunUsageResult(0L, amount), store.state.value.results["run"])
        store.close()
    }

    @Test
    fun retryStateEndsWithTheRunHistoryOrAuthorization() = runTest {
        fun verify(authorizedOnHide: Boolean = true, remove: (ConversationRunUsageStore) -> Unit) {
            var authorized = true
            var calls = 0
            val store =
                showRun(authorized = { authorized }) { _, _ ->
                    if (++calls == 1) throw httpError(429, retryAfter = 60)
                    mapOf("run" to amount)
                }
            advanceTimeBy(1_000)
            authorized = authorizedOnHide
            store.hide(viewport)
            remove(store)
            authorized = true
            store.historyChanged("chat", setOf("run"))
            store.show("chat", Any(), listOf("run"))
            runCurrent()
            assertEquals(RunUsageResult(0L, amount), store.state.value.results["run"])
            store.close()
        }

        verify { it.historyChanged("chat", emptySet()) }
        verify { it.historyChanged("another", setOf("run")) }
        verify { it.forget("chat") }
        verify(authorizedOnHide = false) {}
    }

    @Test
    fun removingTheOnlyRunInFlightCancelsItsRetryAndLetsAnotherReplyLoad() = runTest {
        var cancelled = false
        var attempts = 0
        val store = showRun { _, runs ->
            val run = runs.single()
            if (run == "run") {
                if (++attempts == 1) throw httpError(503)
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            mapOf(run to amount)
        }

        advanceTimeBy(3_000)
        runCurrent()
        store.historyChanged("chat", setOf("other"))
        store.show("chat", viewport, listOf("other"))
        runCurrent()

        assertTrue(cancelled)
        assertEquals(mapOf("other" to RunUsageResult(0L, amount)), store.state.value.results)
        store.close()
    }

    @Test
    fun aSharedRetryOnlySettlesRunsThatStayedInTheHistory() = runTest {
        val both = listOf("run", "other")
        val reads = mutableListOf<List<String>>()
        val release = CompletableDeferred<Unit>()
        val updated = amount.copy(totalCredits = 99L)
        val store =
            showRun(both) { _, runs ->
                reads += runs
                if (reads.size == 1) throw httpError(429, retryAfter = 5)
                if (reads.size == 2) release.await()
                runs.associateWith { if (reads.size == 2) amount else updated }
            }

        advanceTimeBy(5_000)
        runCurrent()
        store.historyChanged("chat", setOf("other"))
        store.historyChanged("chat", both.toSet())
        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(both, both, listOf("run")), reads)
        assertEquals(RunUsageResult(0L, amount), store.state.value.results["other"])
        assertEquals(RunUsageResult(0L, updated), store.state.value.results["run"])
        store.close()
    }

    @Test
    fun invalidationDuringAMixedBatchDoesNotRestartExhaustedRuns() = runTest {
        val reads = mutableListOf<Pair<Long, List<String>>>()
        val mixed = CompletableDeferred<Unit>()
        val store = showRun { _, runs ->
            reads += currentTime to runs
            if (reads.size == 3) mixed.await()
            if (reads.size < 5) throw httpError(503)
            mapOf("other" to amount)
        }

        advanceTimeBy(4_000)
        store.show("chat", viewport, emptyList())
        advanceTimeBy(3_000)
        store.show("chat", viewport, listOf("run", "other"))
        runCurrent()
        assertEquals(3, reads.size)
        store.invalidate("chat")
        mixed.complete(Unit)
        runCurrent()
        assertEquals(mapOf("run" to RunUsageResult(1L, null)), store.state.value.results)
        advanceUntilIdle()

        assertEquals(
            listOf(
                0L to listOf("run"),
                3_000L to listOf("run"),
                7_000L to listOf("run", "other"),
                10_000L to listOf("other"),
                13_000L to listOf("other"),
            ),
            reads,
        )
        assertEquals(RunUsageResult(1L, amount), store.state.value.results["other"])
        store.close()
    }

    @Test
    fun invalidationDuringASuccessfulLastAttemptStillRefreshesOnce() = runTest {
        val reads = mutableListOf<Long>()
        val lastAttempt = CompletableDeferred<Unit>()
        val store = showRun { _, _ ->
            reads += currentTime
            when (reads.size) {
                1,
                2 -> throw httpError(429, retryAfter = 9)
                3 -> {
                    lastAttempt.await()
                    mapOf("run" to amount.copy(totalCredits = 5))
                }
                else -> mapOf("run" to amount)
            }
        }

        advanceTimeBy(18_000)
        runCurrent()
        assertEquals(3, reads.size)
        store.invalidate()
        lastAttempt.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(0L, 9_000L, 18_000L, 18_000L), reads)
        assertEquals(RunUsageResult(1L, amount), store.state.value.results["run"])
        store.close()
    }

    @Test
    fun scrollingKeepsTheInFlightReadAndUsesTheLatestDemandAfterItFinishes() = runTest {
        val reads = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val store = showRun { _, runs ->
            val run = runs.single()
            reads += run
            if (run == "run") release.await()
            mapOf(run to amount)
        }
        runCurrent()
        store.show("chat", viewport, listOf("other"))
        runCurrent()
        store.show("chat", viewport, listOf("new"))
        runCurrent()
        assertEquals(listOf("run"), reads)
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("run", "new"), reads)
        assertEquals(setOf("run", "new"), store.state.value.results.keys)
        store.close()
    }

    @Test
    fun changeDuringBackoffDoesNotResetTheRetryBudgetOnFailure() = runTest {
        val reads = mutableListOf<Long>()
        val store = showRun { _, _ ->
            reads += currentTime
            throw httpError(503)
        }

        advanceTimeBy(4_000L)
        store.invalidate("chat")
        advanceUntilIdle()

        assertEquals(listOf(0L, 3_000L, 6_000L), reads)
        assertEquals(RunUsageResult(1L, null), store.state.value.results["run"])
        store.close()
    }

    private fun TestScope.showRun(
        visible: List<String> = listOf("run"),
        authorized: () -> Boolean = { true },
        service: ConversationRunUsageService,
    ) =
        ConversationRunUsageStore(
                service = service,
                scope = this,
                authorized = authorized,
                onFailure = {},
                onDenied = { _, error -> throw error },
                clock = testScheduler.timeSource,
            )
            .apply {
                historyChanged("chat", setOf("run", "other", "new"))
                show("chat", viewport, visible)
            }
}
