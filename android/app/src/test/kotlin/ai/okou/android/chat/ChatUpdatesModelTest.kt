package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.httpError
import ai.okou.android.chat.RealtimePhase as Phase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChatUpdatesModelTest {
    @Test
    fun tokenFailureDoesNotPreventCanonicalForegroundReadAndKeepsAuthFailureOwned() = runTest {
        val errors = mutableListOf<Exception>()
        var reads = 0
        val owner =
            ChatUpdatesModel(
                object : RealtimeService {
                    override suspend fun observeRealtime(
                        target: StateFlow<RunOutputTarget?>,
                        output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
                        observe: suspend (RealtimeSnapshot) -> Unit,
                    ): Nothing = throw ApiFailure.Unauthenticated()
                },
                backgroundScope,
                { true },
                errors::add,
            ) {
                reads++
            }
        runStep { owner.foreground(true) }
        assertEquals(1, reads)
        assertEquals(Phase.Unavailable, owner.phase.value)
        assertTrue(errors.single() is ApiFailure.Unauthenticated)
        owner.close()
    }

    @Test
    fun resourceLevel403And404DoNotEscalateToSessionFailure() = runTest {
        for (failure in listOf(httpError(403, "FORBIDDEN"), httpError(404, "NOT_FOUND"))) {
            val errors = mutableListOf<Exception>()
            val owner =
                ChatUpdatesModel(
                    object : RealtimeService {
                        override suspend fun observeRealtime(
                            target: StateFlow<RunOutputTarget?>,
                            output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
                            observe: suspend (RealtimeSnapshot) -> Unit,
                        ): Nothing = throw failure
                    },
                    backgroundScope,
                    { true },
                    errors::add,
                ) {}
            runStep { owner.foreground(true) }
            assertEquals(Phase.Unavailable, owner.phase.value)
            assertTrue(errors.isEmpty())
            owner.close()
        }
    }

    @Test
    fun onlyTheCurrentForegroundObservationCanPublishCatchUp() = runTest {
        val observers = mutableListOf<suspend (RealtimeSnapshot) -> Unit>()
        val service =
            object : RealtimeService {
                override suspend fun observeRealtime(
                    target: StateFlow<RunOutputTarget?>,
                    output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
                    observe: suspend (RealtimeSnapshot) -> Unit,
                ): Nothing {
                    observers += observe
                    awaitCancellation()
                }
            }
        val changes = mutableListOf<ChatChanges>()
        val owner =
            ChatUpdatesModel(service, backgroundScope, { true }, { throw it }) {
                changes += it
            }
        val resync = ChatChanges(resync = true)
        val ready = RealtimeSnapshot(Phase.Connected, changes = resync)
        runStep { owner.foreground(true) }
        val first = observers.single()
        runStep { owner.foreground(false) }
        first(ready)
        assertEquals(Phase.Stopped, owner.phase.value)
        runStep { owner.foreground(true) }
        first(ready)
        assertEquals(Phase.Connecting, owner.phase.value)
        assertEquals(listOf(resync, resync), changes)
        val second = observers.last()
        second(ready)
        assertEquals(Phase.Connected, owner.phase.value)
        owner.close()
        second(ready)
        assertEquals(Phase.Stopped, owner.phase.value)
        assertEquals(listOf(resync, resync, resync), changes)
    }

    private class FailingRealtime(
        private val scope: TestScope,
        private val retryAfter: Long? = 9,
        private val cleanup: suspend () -> Unit = {},
    ) : RealtimeService {
        val starts = mutableListOf<Long>()
        val resyncs = mutableListOf<Long>()
        val failures = mutableListOf<Exception>()
        val owner =
            ChatUpdatesModel(
                this,
                scope.backgroundScope,
                { true },
                failures::add,
                clock = scope.testScheduler.timeSource,
            ) {
                if (it.resync) resyncs += scope.testScheduler.currentTime
            }

        override suspend fun observeRealtime(
            target: StateFlow<RunOutputTarget?>,
            output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
            observe: suspend (RealtimeSnapshot) -> Unit,
        ): Nothing {
            starts += scope.testScheduler.currentTime
            try {
                throw httpError(503, retryAfter = retryAfter)
            } finally {
                cleanup()
            }
        }
    }

    @Test
    fun briefBackgroundResyncsImmediatelyAndKeepsTheForegroundRetrySchedule() = runTest {
        val continuous = FailingRealtime(this)
        val resumed = FailingRealtime(this)
        runStep {
            continuous.owner.foreground(true)
            resumed.owner.foreground(true)
        }
        advanceAndRun(1_000)
        runStep { resumed.owner.foreground(false) }
        advanceAndRun(1_000)
        runStep { resumed.owner.foreground(true) }
        assertEquals(listOf(0L, 2_000L), resumed.resyncs)
        advanceAndRun(16_000)
        assertEquals(listOf(0L, 9_000L, 18_000L), continuous.starts)
        assertEquals(continuous.starts, resumed.starts)
        continuous.owner.close()
        resumed.owner.close()
    }

    @Test
    fun returningDuringCleanupKeepsTheDeadlineButDoesNotPublishTheOldFailure() = runTest {
        val cleanup = CompletableDeferred<Unit>()
        val realtime = FailingRealtime(this) { withContext(NonCancellable) { cleanup.await() } }
        runStep { realtime.owner.foreground(true) }
        realtime.owner.foreground(false)
        runStep { realtime.owner.foreground(true) }
        runStep { cleanup.complete(Unit) }
        expectAfter(8_999) { assertEquals(listOf(0L), realtime.starts) }
        assertEquals(Phase.Connecting, realtime.owner.phase.value)
        assertTrue(realtime.failures.isEmpty())
        expectAfter(1) { assertEquals(listOf(0L, 9_000L), realtime.starts) }
        realtime.owner.close()
    }

    @Test
    fun expiredServerDelayOnlyReopensWhenTheWorkspaceReturns() = runTest {
        val realtime = FailingRealtime(this)
        runStep { realtime.owner.foreground(true) }
        advanceAndRun(1_000)
        runStep { realtime.owner.foreground(false) }
        expectAfter(10_000) { assertEquals(listOf(0L), realtime.starts) }
        runStep { realtime.owner.foreground(true) }
        assertEquals(listOf(0L, 11_000L), realtime.resyncs)
        expectAfter(9_000) { assertEquals(listOf(0L, 11_000L, 20_000L), realtime.starts) }
        realtime.owner.close()
    }

    @Test
    fun retiringAWaitingWorkspaceLeavesItsReplacementFreeToSubscribe() = runTest {
        val previous = FailingRealtime(this)
        runStep { previous.owner.foreground(true) }
        advanceAndRun(1_000)
        previous.owner.close()
        val replacement = FailingRealtime(this)
        runStep { replacement.owner.foreground(true) }
        advanceAndRun(9_000)
        assertEquals(listOf(0L), previous.starts)
        assertEquals(listOf(1_000L, 10_000L), replacement.starts)
        replacement.owner.close()
    }

    @Test
    fun foregroundReturnResetsOrdinaryBackoffWithoutAServerDelay() = runTest {
        val realtime = FailingRealtime(this, retryAfter = null)
        runStep { realtime.owner.foreground(true) }
        advanceAndRun(7_000)
        runStep { realtime.owner.foreground(false) }
        advanceAndRun(1_000)
        runStep { realtime.owner.foreground(true) }
        expectAfter(3_000) {
            assertEquals(listOf(0L, 3_000L, 6_000L, 8_000L, 11_000L), realtime.starts)
        }
        realtime.owner.close()
    }
}
