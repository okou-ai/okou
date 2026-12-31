package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.api.httpError
import ai.okou.android.chat.RealtimePhase as Phase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatUpdatesModelTest {
    private class Observation(
        val startedAt: Long,
        val target: StateFlow<RunOutputTarget?>,
        val output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
        val snapshot: suspend (RealtimeSnapshot) -> Unit,
    )

    private class Realtime(
        private val scope: TestScope,
        private val connect: suspend (Observation) -> Nothing = { awaitCancellation() },
    ) : RealtimeService {
        var authorized = true
        val observations = mutableListOf<Observation>()
        val starts
            get() = observations.map { it.startedAt }

        val changes = mutableListOf<Pair<Long, ChatChanges>>()
        val failures = mutableListOf<Exception>()
        val target = MutableStateFlow<RunOutputTarget?>(null)
        val signals = mutableListOf<Pair<RunOutputTarget, RunOutputSignal>>()
        val phases = mutableListOf<Phase>()
        val foregrounds = mutableListOf<Boolean>()
        val owner =
            ChatUpdatesModel(
                this,
                scope.backgroundScope,
                authorized = { authorized },
                onFailure = failures::add,
                outputTarget = target,
                onOutput = { selected, signal -> signals += selected to signal },
                onTransport = phases::add,
                foregroundChanged = foregrounds::add,
                clock = scope.testScheduler.timeSource,
                retryDelayMillis = ::dependencyRetryDelayMillis,
                invalidate = { changes += scope.testScheduler.currentTime to it },
            )

        override suspend fun observeRealtime(
            target: StateFlow<RunOutputTarget?>,
            output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
            observe: suspend (RealtimeSnapshot) -> Unit,
        ): Nothing {
            val observation = Observation(scope.testScheduler.currentTime, target, output, observe)
            observations += observation
            connect(observation)
        }

        fun foreground(value: Boolean) {
            owner.foreground(value)
            scope.runCurrent()
        }
    }

    private val resync = ChatChanges(resync = true)

    @Test
    fun tokenFailureDoesNotPreventCanonicalForegroundReadAndKeepsAuthFailureOwned() = runTest {
        val realtime = Realtime(this) { throw ApiFailure.Unauthenticated() }
        realtime.owner.foreground(true)
        assertEquals(listOf(0L to resync), realtime.changes)
        runCurrent()
        assertEquals(Phase.Unavailable, realtime.owner.phase.value)
        assertTrue(realtime.failures.single() is ApiFailure.Unauthenticated)
        realtime.owner.close()
    }

    @Test
    fun resourceLevel403And404DoNotEscalateToSessionFailure() = runTest {
        for (failure in listOf(httpError(403, "FORBIDDEN"), httpError(404, "NOT_FOUND"))) {
            val realtime = Realtime(this) { throw failure }
            realtime.foreground(true)
            assertEquals(Phase.Unavailable, realtime.owner.phase.value)
            assertTrue(realtime.failures.isEmpty())
            realtime.owner.close()
        }
    }

    @Test
    fun onlyTheCurrentForegroundObservationCanPublishCatchUp() = runTest {
        val realtime = Realtime(this)
        val ready = RealtimeSnapshot(Phase.Connected, changes = resync)
        realtime.foreground(true)
        val first = realtime.observations.single()
        realtime.foreground(false)
        first.snapshot(ready)
        assertEquals(Phase.Stopped, realtime.owner.phase.value)
        realtime.foreground(true)
        first.snapshot(ready.copy(failure = ApiFailure.Unauthenticated()))
        assertEquals(Phase.Connecting, realtime.owner.phase.value)
        assertTrue(realtime.failures.isEmpty())
        assertEquals(listOf(0L to resync, 0L to resync), realtime.changes)
        val second = realtime.observations.last()
        second.snapshot(ready)
        assertEquals(Phase.Connected, realtime.owner.phase.value)
        realtime.owner.close()
        second.snapshot(ready)
        assertEquals(Phase.Stopped, realtime.owner.phase.value)
        assertEquals(listOf(0L to resync, 0L to resync, 0L to resync), realtime.changes)
    }

    @Test
    fun outputFollowsTheLiveTargetAndRetiredObservationsCannotReachTheConsumer() = runTest {
        val realtime = Realtime(this)
        realtime.foreground(true)
        val selected = RunOutputTarget("thread", "run", 1)
        realtime.target.value = selected
        val first = realtime.observations.single()
        assertEquals(selected, first.target.value)
        val delta =
            RunOutputSignal.Delta(
                SessionOutputDelta(
                    "thread",
                    "run",
                    "event",
                    "run-event",
                    "2026-01-01T00:00:00Z",
                    0,
                    "a",
                ),
            )
        first.snapshot(RealtimeSnapshot(Phase.Connected))
        first.output(selected, delta)
        realtime.foreground(false)
        first.output(selected, delta)
        realtime.foreground(true)
        first.output(selected, delta)
        val second = realtime.observations.last()
        second.output(selected, RunOutputSignal.Discontinuity)
        realtime.owner.close()
        second.output(selected, delta)
        realtime.foreground(true)

        assertEquals(
            listOf(selected to delta, selected to RunOutputSignal.Discontinuity),
            realtime.signals,
        )
        assertEquals(
            listOf(Phase.Connecting, Phase.Connected, Phase.Stopped, Phase.Connecting),
            realtime.phases,
        )
        assertEquals(listOf(true, false, true, false), realtime.foregrounds)
        assertEquals(Phase.Stopped, realtime.owner.phase.value)
    }

    @Test
    fun revokedWorkspaceCannotPublishOrRestart() = runTest {
        val realtime = Realtime(this)
        val selected = RunOutputTarget("thread", "run", 1)
        realtime.target.value = selected
        realtime.foreground(true)
        val observation = realtime.observations.single()
        realtime.authorized = false
        observation.output(selected, RunOutputSignal.Discontinuity)
        observation.snapshot(
            RealtimeSnapshot(
                Phase.Unavailable,
                failure = ApiFailure.Unauthenticated(),
                changes = resync,
            ),
        )
        assertTrue(realtime.signals.isEmpty())
        assertTrue(realtime.failures.isEmpty())
        assertEquals(listOf(Phase.Connecting), realtime.phases)
        realtime.foreground(false)
        realtime.foreground(true)
        assertEquals(listOf(0L to resync), realtime.changes)
        assertEquals(listOf(0L), realtime.starts)
        realtime.owner.close()
    }

    private fun TestScope.failingRealtime(
        retryAfter: Long? = 9,
        cleanup: suspend () -> Unit = {},
    ) =
        Realtime(this) {
            try {
                throw httpError(503, retryAfter = retryAfter)
            } finally {
                cleanup()
            }
        }

    private fun TestScope.advanceAndRun(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    @Test
    fun briefBackgroundResyncsImmediatelyAndKeepsTheForegroundRetrySchedule() = runTest {
        val continuous = failingRealtime()
        val resumed = failingRealtime()
        continuous.foreground(true)
        resumed.foreground(true)
        advanceAndRun(1_000)
        resumed.foreground(false)
        advanceAndRun(1_000)
        resumed.foreground(true)
        assertEquals(listOf(0L to resync, 2_000L to resync), resumed.changes)
        advanceAndRun(16_000)
        assertEquals(listOf(0L, 9_000L, 18_000L), continuous.starts)
        assertEquals(continuous.starts, resumed.starts)
        continuous.owner.close()
        resumed.owner.close()
    }

    @Test
    fun returningDuringCleanupKeepsTheDeadlineButDoesNotPublishTheOldFailure() = runTest {
        val cleanup = CompletableDeferred<Unit>()
        val realtime = failingRealtime { withContext(NonCancellable) { cleanup.await() } }
        try {
            realtime.foreground(true)
            realtime.foreground(false)
            realtime.foreground(true)
            assertEquals(listOf(0L to resync, 0L to resync), realtime.changes)
            assertEquals(listOf(0L), realtime.starts)
        } finally {
            cleanup.complete(Unit)
        }
        runCurrent()
        advanceAndRun(8_999)
        assertEquals(listOf(0L), realtime.starts)
        assertEquals(Phase.Connecting, realtime.owner.phase.value)
        assertTrue(realtime.failures.isEmpty())
        advanceAndRun(1)
        assertEquals(listOf(0L, 9_000L), realtime.starts)
        realtime.owner.close()
    }

    @Test
    fun expiredServerDelayOnlyReopensWhenTheWorkspaceReturns() = runTest {
        val realtime = failingRealtime()
        realtime.foreground(true)
        advanceAndRun(1_000)
        realtime.foreground(false)
        advanceAndRun(10_000)
        assertEquals(listOf(0L), realtime.starts)
        realtime.foreground(true)
        assertEquals(listOf(0L to resync, 11_000L to resync), realtime.changes)
        advanceAndRun(9_000)
        assertEquals(listOf(0L, 11_000L, 20_000L), realtime.starts)
        realtime.owner.close()
    }

    @Test
    fun retiringAWaitingWorkspaceLeavesItsReplacementFreeToSubscribe() = runTest {
        val previous = failingRealtime()
        previous.foreground(true)
        advanceAndRun(1_000)
        previous.owner.close()
        val replacement = failingRealtime()
        replacement.foreground(true)
        advanceAndRun(9_000)
        assertEquals(listOf(0L), previous.starts)
        assertEquals(listOf(1_000L, 10_000L), replacement.starts)
        replacement.owner.close()
    }

    @Test
    fun foregroundReturnResetsOrdinaryBackoffWithoutAServerDelay() = runTest {
        val realtime = failingRealtime(retryAfter = null)
        realtime.foreground(true)
        advanceAndRun(7_000)
        realtime.foreground(false)
        advanceAndRun(1_000)
        realtime.foreground(true)
        advanceAndRun(3_000)
        assertEquals(listOf(0L, 3_000L, 6_000L, 8_000L, 11_000L), realtime.starts)
        realtime.owner.close()
    }

    @Test
    fun connectedResetsOrdinaryBackoffBeforeTheNextDisconnect() = runTest {
        val realtime =
            Realtime(this) {
                if (it.startedAt == 6_000L) it.snapshot(RealtimeSnapshot(Phase.Connected))
                throw httpError(503)
            }
        realtime.foreground(true)
        advanceAndRun(9_000)
        assertEquals(listOf(0L, 3_000L, 6_000L, 9_000L), realtime.starts)
        realtime.owner.close()
    }
}
