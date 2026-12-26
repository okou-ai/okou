package ai.okou.android.chat

import ai.okou.android.SuspendGate
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.httpError
import ai.okou.android.cancelAndJoinFixtureJobs
import ai.okou.android.completeOnExit
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserSessionCoalescingModelTest {
    private val otherThread = "55555555-5555-4555-8555-555555555555"

    private fun live(name: String) = BrowserSessionSummary(BrowserSessionStatus.Live, name)

    private fun stopped(name: String) = BrowserSessionSummary(BrowserSessionStatus.Stopped, name)

    private inner class SessionEnv(
        val scope: TestScope,
        val model: BrowserSessionModel,
        val changes: MutableSharedFlow<ChatChanges>,
        val callTimes: MutableMap<String, MutableList<Long>>,
        val sessionFailures: MutableList<ApiFailure>,
    ) {
        fun timesFor(threadId: String = BROWSER_TEST_THREAD): List<Long> =
            callTimes[threadId].orEmpty().toList()

        fun entry(threadId: String = BROWSER_TEST_THREAD): BrowserSessionModel.Entry =
            model.currentEntry(threadId)

        inline fun runStep(action: () -> Unit) {
            action()
            scope.runCurrent()
        }

        fun advanceAndRun(millis: Long) {
            scope.advanceTimeBy(millis)
            scope.runCurrent()
        }

        fun emit(change: ChatChanges) = check(changes.tryEmit(change))

        fun resync() = runStep { emit(ChatChanges(resync = true)) }

        fun notifyThread(threadId: String = BROWSER_TEST_THREAD) = runStep {
            emit(ChatChanges(browserSessionThreads = setOf(threadId)))
        }
    }

    private fun runSessionModel(
        read: suspend (String, Int) -> BrowserSessionSummary,
        retireOnSessionFailure: Boolean = false,
        onSessionFailure: ((ApiFailure) -> Unit)? = null,
        block: suspend SessionEnv.() -> Unit,
    ) = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        val ownerJob = SupervisorJob()
        val ownerScope = CoroutineScope(ownerJob + mainDispatcher)
        Dispatchers.setMain(mainDispatcher)
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 16)
        val callTimes = mutableMapOf<String, MutableList<Long>>()
        val sessionFailures = mutableListOf<ApiFailure>()
        val service =
            object : BrowserSessionService {
                override suspend fun read(threadId: String): BrowserSessionSummary {
                    val times = callTimes.getOrPut(threadId) { mutableListOf() }
                    times += testScheduler.currentTime
                    return read(threadId, times.size)
                }
            }
        try {
            val model =
                BrowserSessionModel(
                    service = service,
                    onSessionFailure = { failure ->
                        sessionFailures += failure
                        onSessionFailure?.invoke(failure)
                        if (retireOnSessionFailure) ownerJob.cancel()
                    },
                    scope = ownerScope,
                )
            ownerScope.launch { changes.collect(model::onChatChanges) }
            SessionEnv(this, model, changes, callTimes, sessionFailures).block()
        } finally {
            try {
                cancelAndJoinFixtureJobs(listOf(ownerJob))
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    @Test
    fun resyncBurstDuringRetryBackoffCoalescesAndAfterDispatchBurstRunsOneFollowUp() {
        // Timing 1: a burst of three notifications at t=1s is covered by the t=3s retry (0, 3).
        val firstRetryGate = SuspendGate()
        runSessionModel(
            read = { _, attempt ->
                when (attempt) {
                    1 -> throw ApiFailure.Network(IOException("offline"))
                    2 -> {
                        firstRetryGate.hold()
                        live("Recovered")
                    }
                    else -> error("Unexpected extra read #$attempt")
                }
            },
        ) {
            runStep { model.activate(BROWSER_TEST_THREAD) }
            assertEquals(listOf(0L), timesFor())
            assertTrue(entry().reading)
            assertFalse(entry().failed)

            advanceAndRun(1_000L)
            runStep {
                emit(ChatChanges(resync = true))
                emit(ChatChanges(browserSessionThreads = setOf(BROWSER_TEST_THREAD)))
                emit(ChatChanges(resync = true))
            }
            assertEquals(listOf(0L), timesFor())

            completeOnExit(firstRetryGate.release) {
                advanceAndRun(1_999L)
                assertEquals(listOf(0L), timesFor())
                advanceAndRun(1L)
                assertTrue(firstRetryGate.started.isCompleted)
                assertEquals(listOf(0L, 3_000L), timesFor())
                runStep { firstRetryGate.release.complete(Unit) }
            }
            advanceAndRun(10_000L)
            assertEquals(listOf(0L, 3_000L), timesFor())
            assertEquals(live("Recovered"), entry().summary)
            assertFalse(entry().reading)
            assertFalse(entry().failed)
        }

        // Timing 2: three notifications after the retry starts coalesce into one follow-up read.
        val retryGate = SuspendGate()
        val followUpGate = SuspendGate()
        runSessionModel(
            read = { _, attempt ->
                when (attempt) {
                    1 -> throw httpError(503)
                    2 -> {
                        retryGate.hold()
                        live("Intermediate")
                    }
                    3 -> {
                        followUpGate.hold()
                        stopped("Latest")
                    }
                    else -> error("Unexpected extra read #$attempt")
                }
            },
        ) {
            runStep { model.activate(BROWSER_TEST_THREAD) }
            assertEquals(listOf(0L), timesFor())

            completeOnExit(retryGate.release, followUpGate.release) {
                advanceAndRun(3_000L)
                assertTrue(retryGate.started.isCompleted)
                assertEquals(listOf(0L, 3_000L), timesFor())

                runStep {
                    emit(ChatChanges(browserSessionThreads = setOf(BROWSER_TEST_THREAD)))
                    emit(ChatChanges(resync = true))
                    emit(ChatChanges(resync = true))
                }
                assertEquals(listOf(0L, 3_000L), timesFor())

                runStep { retryGate.release.complete(Unit) }
                assertTrue(followUpGate.started.isCompleted)
                assertEquals(listOf(0L, 3_000L, 3_000L), timesFor())
                assertEquals(live("Intermediate"), entry().summary)
                assertTrue(entry().reading)
                assertFalse(entry().failed)

                runStep { followUpGate.release.complete(Unit) }
            }
            advanceAndRun(10_000L)
            assertEquals(listOf(0L, 3_000L, 3_000L), timesFor())
            assertEquals(stopped("Latest"), entry().summary)
            assertFalse(entry().reading)
            assertFalse(entry().failed)
        }
    }

    @Test
    fun persistentNetworkAndRetryAfterFailuresKeepSingleBoundedBudgetAfterEarlyNotification() {
        // Persistent network errors with a t=1s resync stop after 0, 3, 6 seconds.
        runSessionModel(read = { _, _ -> throw ApiFailure.Network(IOException("offline")) }) {
            runStep { model.activate(BROWSER_TEST_THREAD) }
            assertEquals(listOf(0L), timesFor())
            assertTrue(entry().reading)
            assertFalse(entry().failed)

            advanceAndRun(1_000L)
            resync()
            assertEquals(listOf(0L), timesFor())

            advanceAndRun(2_000L)
            assertEquals(listOf(0L, 3_000L), timesFor())
            assertTrue(entry().reading)
            assertFalse(entry().failed)

            advanceAndRun(3_000L)
            assertEquals(listOf(0L, 3_000L, 6_000L), timesFor())
            assertFalse(entry().reading)
            assertTrue(entry().failed)

            advanceAndRun(30_000L)
            assertEquals(listOf(0L, 3_000L, 6_000L), timesFor())
        }

        // Persistent 429 Retry-After=9s with a t=1s resync stops after 0, 9, 18 seconds.
        runSessionModel(read = { _, _ -> throw httpError(429, retryAfter = 9) }) {
            runStep { model.activate(BROWSER_TEST_THREAD) }
            assertEquals(listOf(0L), timesFor())
            assertTrue(entry().reading)
            assertFalse(entry().failed)

            advanceAndRun(1_000L)
            resync()
            assertEquals(listOf(0L), timesFor())

            advanceAndRun(7_999L)
            assertEquals(listOf(0L), timesFor())
            advanceAndRun(1L)
            assertEquals(listOf(0L, 9_000L), timesFor())
            assertTrue(entry().reading)
            assertFalse(entry().failed)

            advanceAndRun(8_999L)
            assertEquals(listOf(0L, 9_000L), timesFor())
            advanceAndRun(1L)
            assertEquals(listOf(0L, 9_000L, 18_000L), timesFor())
            assertFalse(entry().reading)
            assertTrue(entry().failed)

            advanceAndRun(30_000L)
            assertEquals(listOf(0L, 9_000L, 18_000L), timesFor())
        }
    }

    @Test
    fun transientFailureDefersFailedStateWhileFollowUpIsQueuedAndPreservesUsableSummary() {
        val firstFinalGate = SuspendGate()
        val recoveryGate = SuspendGate()
        val secondFinalGate = SuspendGate()
        val failingFollowUpGate = SuspendGate()
        runSessionModel(
            read = { _, attempt ->
                when (attempt) {
                    1,
                    2 -> throw ApiFailure.Network(IOException("offline"))
                    3 -> {
                        firstFinalGate.hold()
                        throw ApiFailure.Network(IOException("offline"))
                    }
                    4 -> {
                        recoveryGate.hold()
                        live("Usable")
                    }
                    5,
                    6 -> throw httpError(503)
                    7 -> {
                        secondFinalGate.hold()
                        throw httpError(503)
                    }
                    8 -> {
                        failingFollowUpGate.hold()
                        throw httpError(503)
                    }
                    9,
                    10 -> throw httpError(503)
                    else -> error("Unexpected extra read #$attempt")
                }
            },
        ) {
            val observedFailed = mutableListOf<Boolean>()
            val collector =
                scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                    model.observe(BROWSER_TEST_THREAD).collect { observedFailed += it.failed }
                }
            try {
                // Sequence 1: cold load exhausts 3 attempts with a queued resync, then recovers
                // without ever publishing failed = true.
                completeOnExit(firstFinalGate.release, recoveryGate.release) {
                    runStep { model.activate(BROWSER_TEST_THREAD) }
                    advanceAndRun(3_000L)
                    advanceAndRun(3_000L)
                    assertTrue(firstFinalGate.started.isCompleted)
                    assertEquals(3, timesFor().size)

                    resync()
                    runStep { firstFinalGate.release.complete(Unit) }
                    assertTrue(recoveryGate.started.isCompleted)
                    assertEquals(4, timesFor().size)
                    assertTrue(entry().reading)
                    assertFalse(entry().failed)
                    assertTrue(observedFailed.none { it })

                    runStep { recoveryGate.release.complete(Unit) }
                }
                assertEquals(live("Usable"), entry().summary)
                assertFalse(entry().reading)
                assertFalse(entry().failed)
                assertTrue(observedFailed.none { it })

                // Sequence 2: refresh with a usable summary withholds failed = true until the
                // queued follow-up also exhausts, and preserves the usable summary.
                observedFailed.clear()
                completeOnExit(secondFinalGate.release, failingFollowUpGate.release) {
                    resync()
                    assertEquals(5, timesFor().size)
                    advanceAndRun(3_000L)
                    advanceAndRun(3_000L)
                    assertTrue(secondFinalGate.started.isCompleted)
                    assertEquals(7, timesFor().size)

                    resync()
                    runStep { secondFinalGate.release.complete(Unit) }
                    assertTrue(failingFollowUpGate.started.isCompleted)
                    assertEquals(8, timesFor().size)
                    assertEquals(live("Usable"), entry().summary)
                    assertTrue(observedFailed.none { it })

                    runStep { failingFollowUpGate.release.complete(Unit) }
                }
                advanceAndRun(3_000L)
                assertEquals(9, timesFor().size)
                assertTrue(observedFailed.none { it })
                advanceAndRun(3_000L)
                assertEquals(10, timesFor().size)
                assertEquals(live("Usable"), entry().summary)
                assertFalse(entry().reading)
                assertTrue(entry().failed)
            } finally {
                collector.cancel()
            }
        }
    }

    @Test
    fun duplicateMountsShareRetryAfterBackoffAndFinalUnmountCancelsWork() {
        // Duplicate mount preserves Retry-After across one unmount; final unmount cancels in-flight
        // retry work.
        val retryGate = SuspendGate()
        var cancelled = false
        runSessionModel(
            read = { _, attempt ->
                when (attempt) {
                    1 -> throw httpError(429, retryAfter = 7)
                    else ->
                        try {
                            retryGate.hold()
                            live("Should cancel")
                        } catch (error: CancellationException) {
                            cancelled = true
                            throw error
                        }
                }
            },
        ) {
            completeOnExit(retryGate.release) {
                runStep {
                    model.activate(BROWSER_TEST_THREAD)
                    model.activate(BROWSER_TEST_THREAD)
                }
                assertEquals(listOf(0L), timesFor())

                runStep { model.deactivate(BROWSER_TEST_THREAD) }
                advanceAndRun(6_999L)
                assertEquals(listOf(0L), timesFor())
                advanceAndRun(1L)
                assertTrue(retryGate.started.isCompleted)
                assertEquals(listOf(0L, 7_000L), timesFor())

                runStep { model.deactivate(BROWSER_TEST_THREAD) }
                assertTrue(cancelled)
            }
            scope.advanceUntilIdle()
            assertEquals(listOf(0L, 7_000L), timesFor())
        }

        // Final unmount during a retry backoff delay cancels the scheduled retry and does not flash
        // a cold-load failure state.
        runSessionModel(read = { _, _ -> throw ApiFailure.Network(IOException("offline")) }) {
            runStep { model.activate(BROWSER_TEST_THREAD) }
            assertEquals(listOf(0L), timesFor())
            assertTrue(entry().reading)
            assertFalse(entry().failed)

            advanceAndRun(1_000L)
            runStep { model.deactivate(BROWSER_TEST_THREAD) }
            advanceAndRun(30_000L)
            assertEquals(listOf(0L), timesFor())
            assertTrue(entry().reading)
            assertFalse(entry().failed)
        }
    }

    @Test
    fun unrelatedThreadsCoalesceCancelAndFailIndependently() {
        val mainRefreshGate = SuspendGate()
        val otherRefreshGate = SuspendGate()
        val otherFollowUpGate = SuspendGate()
        val otherBackoffGate = SuspendGate()
        runSessionModel(
            read = { threadId, attempt ->
                if (threadId == BROWSER_TEST_THREAD) {
                    when (attempt) {
                        1 -> throw httpError(429, retryAfter = 9)
                        2 -> live("Main 1")
                        3 -> {
                            mainRefreshGate.hold()
                            throw httpError(403, "FORBIDDEN")
                        }
                        else -> error("Unexpected main thread read #$attempt")
                    }
                } else {
                    when (attempt) {
                        1 -> live("Other 1")
                        2 -> live("Other 2")
                        3 -> {
                            otherRefreshGate.hold()
                            live("Other 3")
                        }
                        4 -> {
                            otherFollowUpGate.hold()
                            live("Other 4")
                        }
                        5 -> throw ApiFailure.Network(IOException("offline"))
                        6 -> {
                            otherBackoffGate.hold()
                            live("Other 5")
                        }
                        else -> error("Unexpected other thread read #$attempt")
                    }
                }
            },
        ) {
            runStep { model.activate(BROWSER_TEST_THREAD) }
            assertEquals(listOf(0L), timesFor(BROWSER_TEST_THREAD))

            // Activating and refreshing another thread proceeds while the first waits in backoff.
            runStep { model.activate(otherThread) }
            assertEquals(live("Other 1"), entry(otherThread).summary)
            notifyThread(otherThread)
            assertEquals(live("Other 2"), entry(otherThread).summary)
            assertEquals(listOf(0L), timesFor(BROWSER_TEST_THREAD))

            advanceAndRun(9_000L)
            assertEquals(listOf(0L, 9_000L), timesFor(BROWSER_TEST_THREAD))
            assertEquals(live("Main 1"), entry(BROWSER_TEST_THREAD).summary)

            // Access loss on one thread clears only that thread and leaves the other thread's
            // queued follow-up intact.
            completeOnExit(
                mainRefreshGate.release,
                otherRefreshGate.release,
                otherFollowUpGate.release,
            ) {
                resync()
                assertTrue(mainRefreshGate.started.isCompleted)
                assertTrue(otherRefreshGate.started.isCompleted)
                resync()

                runStep {
                    mainRefreshGate.release.complete(Unit)
                    otherRefreshGate.release.complete(Unit)
                }
                assertNull(entry(BROWSER_TEST_THREAD).summary)
                assertTrue(entry(BROWSER_TEST_THREAD).failed)
                assertFalse(entry(BROWSER_TEST_THREAD).reading)
                assertTrue(otherFollowUpGate.started.isCompleted)
                assertEquals(live("Other 3"), entry(otherThread).summary)

                runStep { otherFollowUpGate.release.complete(Unit) }
            }
            assertEquals(live("Other 4"), entry(otherThread).summary)
            assertEquals(3, timesFor(BROWSER_TEST_THREAD).size)
            assertTrue(sessionFailures.isEmpty())

            // Deactivating the first thread does not cancel the other thread's retry backoff.
            completeOnExit(otherBackoffGate.release) {
                notifyThread(otherThread)
                assertEquals(5, timesFor(otherThread).size)
                runStep { model.deactivate(BROWSER_TEST_THREAD) }
                advanceAndRun(3_000L)
                assertTrue(otherBackoffGate.started.isCompleted)
                runStep { otherBackoffGate.release.complete(Unit) }
            }
            assertEquals(live("Other 5"), entry(otherThread).summary)
        }
    }

    @Test
    fun accessLossAndWorkspaceSessionFailuresClearSummaryAndStopPendingRefreshes() {
        // Generic 403 clears cached summary and stops queued resync without session failure.
        val deniedGate = SuspendGate()
        runSessionModel(
            read = { _, attempt ->
                when (attempt) {
                    1 -> live("Initial")
                    2 -> {
                        deniedGate.hold()
                        throw httpError(403, "ACCESS_DENIED")
                    }
                    else -> error("Unexpected extra read #$attempt")
                }
            },
        ) {
            runStep { model.activate(BROWSER_TEST_THREAD) }
            assertEquals(live("Initial"), entry().summary)

            completeOnExit(deniedGate.release) {
                notifyThread()
                assertTrue(deniedGate.started.isCompleted)
                resync()
                runStep { deniedGate.release.complete(Unit) }
            }
            scope.advanceUntilIdle()
            assertEquals(2, timesFor().size)
            assertNull(entry().summary)
            assertFalse(entry().reading)
            assertTrue(entry().failed)
            assertTrue(sessionFailures.isEmpty())
        }

        // Workspace session failures clear cached summary before notifying the workspace owner,
        // stop queued refreshes, and work whether or not the callback retires the scope.
        val sessionErrors =
            listOf(
                httpError(401, "UNAUTHORIZED"),
                ApiFailure.Unauthenticated(),
                ApiFailure.UpdateRequired(RequiredUpdate("0.4.0")),
            )
        for (failure in sessionErrors) {
            for (retireOnCallback in listOf(false, true)) {
                val gate = SuspendGate()
                var summaryDuringCallback: BrowserSessionSummary? = live("Unchecked")
                var failedDuringCallback = false
                lateinit var currentModel: BrowserSessionModel
                runSessionModel(
                    read = { _, attempt ->
                        when (attempt) {
                            1 -> live("Initial")
                            2 -> {
                                gate.hold()
                                throw failure
                            }
                            else -> error("Unexpected extra read #$attempt")
                        }
                    },
                    retireOnSessionFailure = retireOnCallback,
                    onSessionFailure = {
                        val current = currentModel.currentEntry(BROWSER_TEST_THREAD)
                        summaryDuringCallback = current.summary
                        failedDuringCallback = current.failed
                    },
                ) {
                    currentModel = model
                    runStep { model.activate(BROWSER_TEST_THREAD) }
                    assertEquals(live("Initial"), entry().summary)

                    completeOnExit(gate.release) {
                        notifyThread()
                        assertTrue(gate.started.isCompleted)
                        resync()
                        runStep { gate.release.complete(Unit) }
                    }
                    scope.advanceUntilIdle()
                    assertEquals(2, timesFor().size)
                    assertNull(summaryDuringCallback)
                    assertTrue(failedDuringCallback)
                    assertNull(entry().summary)
                    assertFalse(entry().reading)
                    assertTrue(entry().failed)
                    assertEquals(listOf(failure), sessionFailures)
                }
            }
        }
    }
}
