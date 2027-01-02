package ai.okou.android.api

import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CoalescedReadTest {
    private inline fun TestScope.runStep(action: () -> Unit) {
        action()
        runCurrent()
    }

    private fun SlotHarness.assertFinished(attempts: Int, finishes: Int = 1) {
        assertFalse(running)
        assertEquals(attempts, this.attempts)
        assertEquals(finishes, this.finishes)
    }

    private fun SlotHarness.assertRetryOutcome(
        recovers: Boolean,
        result: String,
        errorCode: String,
    ) {
        assertFinished(attempts = 2)
        if (recovers) {
            assertTrue(failures.isEmpty())
            assertEquals(listOf(result), results)
        } else {
            val (error, denied) = failures.single()
            assertFalse(denied)
            assertEquals(errorCode, (error as ApiFailure.Http).code)
        }
    }

    @Test
    fun isAuthorizationLostFailureMatchesSessionAndAccessDeniedFailuresOnly() {
        assertTrue(ApiFailure.Unauthenticated().isAuthorizationLostFailure())
        assertTrue(httpError(401).isAuthorizationLostFailure())
        assertTrue(httpError(403).isAuthorizationLostFailure())
        assertTrue(ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")).isAuthorizationLostFailure())
        assertFalse(httpError(404).isAuthorizationLostFailure())
        assertFalse(httpError(410).isAuthorizationLostFailure())
        assertFalse(httpError(500).isAuthorizationLostFailure())
        assertFalse(ApiFailure.Network(ConnectException()).isAuthorizationLostFailure())
        assertFalse(IllegalStateException("boom").isAuthorizationLostFailure())
    }

    @Test
    fun refreshCoalescesOverlappingCallsIntoOneTrailingReadWithoutIntermediateFinish() = runTest {
        val gate = CompletableDeferred<String>()
        val slot =
            SlotHarness(scope = this) { attempt -> if (attempt == 1) gate.await() else "second" }

        // Two synchronous refresh() calls before initial dispatch coalesce into one read.
        val preDispatch = SlotHarness(scope = this) { "single" }
        preDispatch.refresh()
        runStep { preDispatch.refresh() }
        preDispatch.assertFinished(attempts = 1)
        assertEquals(1, preDispatch.starts)
        assertEquals(listOf("single"), preDispatch.results)

        slot.refresh()
        assertTrue(slot.running)
        runCurrent()
        assertEquals(1, slot.starts)
        assertEquals(1, slot.attempts)
        assertEquals(0, slot.finishes)

        slot.refresh()
        slot.refresh()
        assertTrue(slot.running)

        runStep { gate.complete("first") }

        slot.assertFinished(attempts = 2)
        assertEquals(2, slot.starts)
        assertEquals(listOf("first", "second"), slot.results)
    }

    @Test
    fun joinAttachesToActiveReadWithoutQueueingTrailingRerun() = runTest {
        val gate = CompletableDeferred<String>()
        val slot = SlotHarness(scope = this) { gate.await() }

        slot.join()
        assertTrue(slot.running)
        runCurrent()
        slot.join()
        slot.join()

        runStep { gate.complete("only") }

        slot.assertFinished(attempts = 1)
        assertEquals(1, slot.starts)
        assertEquals(listOf("only"), slot.results)
    }

    @Test
    fun replaceCancelsActiveAndQueuedReadWithoutTransientFinishFlicker() = runTest {
        val firstGate = CompletableDeferred<String>()
        val secondGate = CompletableDeferred<String>()
        val slot =
            SlotHarness(scope = this) { if (it == 1) firstGate.await() else secondGate.await() }

        runStep { slot.refresh() }
        slot.refresh()
        assertEquals(1, slot.attempts)
        assertEquals(0, slot.finishes)

        slot.replace()
        assertTrue(slot.running)
        assertEquals(0, slot.finishes)
        runCurrent()
        assertEquals(2, slot.attempts)
        assertEquals(0, slot.finishes)

        firstGate.complete("stale")
        runStep { secondGate.complete("replacement") }

        slot.assertFinished(attempts = 2)
        assertEquals(listOf("replacement"), slot.results)
    }

    @Test
    fun replacementDuringBackoffDistinguishesSameResourceFromNewTarget() = runTest {
        val slot =
            SlotHarness(scope = this) { attempt ->
                if (attempt < 3) throw httpError(503)
                "new target"
            }
        runStep { slot.refresh() }
        runStep { slot.replace(keepScheduledRetry = true) }
        assertEquals(1, slot.attempts)
        runStep { slot.replace() }
        assertEquals(2, slot.attempts)
        runStep { slot.replace(keepScheduledRetry = true) }
        assertEquals(2, slot.attempts)
        advanceTimeBy(3_000)
        runCurrent()
        slot.assertFinished(attempts = 3)
        assertEquals(listOf("new target"), slot.results)
    }

    @Test
    fun pauseKeepsOnlyScheduledRetriesAndRechecksEligibilityAtDispatch() = runTest {
        var active = true
        val slot =
            SlotHarness(scope = this, canRead = { active }) { attempt ->
                if (attempt == 1) throw httpError(429, retryAfter = 9)
                awaitCancellation()
            }
        runStep { slot.refresh() }
        active = false
        slot.cancel(keepScheduledRetry = true)
        advanceTimeBy(9_000)
        assertTrue(slot.running)
        runCurrent()
        slot.assertFinished(attempts = 1)

        active = true
        runStep { slot.refresh() }
        active = false
        runStep { slot.cancel(keepScheduledRetry = true) }
        slot.assertFinished(attempts = 2, finishes = 2)
    }

    @Test
    fun cancelClearsQueuedRerunAndFiresOnFinishOnce() = runTest {
        val gate = CompletableDeferred<String>()
        val slot = SlotHarness(scope = this) { gate.await() }

        runStep { slot.refresh() }
        slot.refresh()
        slot.cancel()
        slot.cancel()

        assertFalse(slot.running)
        assertEquals(1, slot.finishes)

        runStep { gate.complete("ignored") }

        slot.assertFinished(attempts = 1)
        assertTrue(slot.results.isEmpty())

        // Wrapped cancellation thrown as a non-CancellationException never retries or fails.
        val wrappedGate = CompletableDeferred<String>()
        var wrappedRetryChecks = 0
        val wrapped =
            SlotHarness(
                scope = this,
                retryDelay = { _, _ ->
                    wrappedRetryChecks++
                    100L
                },
                allowFailure = true,
                failOnSuccess = true,
            ) {
                try {
                    wrappedGate.await()
                } catch (cancelled: CancellationException) {
                    throw IOException("Canceled", cancelled)
                }
            }
        runStep { wrapped.refresh() }
        runStep { wrapped.cancel() }

        assertFalse(wrapped.running)
        assertEquals(0, wrappedRetryChecks)
        assertTrue(wrapped.failures.isEmpty())
        assertEquals(1, wrapped.finishes)
    }

    @Test
    fun nullReadResultSkipsOnSuccessAndRunsQueuedRefresh() = runTest {
        val firstGate = CompletableDeferred<String?>()
        val slot = SlotHarness(scope = this) { if (it == 1) firstGate.await() else "ready" }

        runStep { slot.refresh() }
        slot.refresh()
        runStep { firstGate.complete(null) }

        slot.assertFinished(attempts = 2)
        assertEquals(listOf("ready"), slot.results)
    }

    @Test
    fun retriesTransientFailuresWithConfiguredDelayAndRecovers() = runTest {
        val singleRetry: (Exception, Int) -> Long? = { error, retries ->
            if (error.isTransientApiFailure() && retries == 0) 250L else null
        }

        // A refresh during backoff is satisfied by the retry without an extra trailing read.
        for (recovers in listOf(true, false)) {
            val slot =
                SlotHarness(
                    scope = this,
                    retryDelay = singleRetry,
                    allowFailure = true,
                    failOnSuccess = !recovers,
                ) { attempt ->
                    if (!recovers) throw httpError(503, "RETRY-$attempt")
                    if (attempt == 1) throw httpError(503)
                    "fresh-retry"
                }
            runStep { slot.refresh() }
            assertEquals(1, slot.attempts)
            assertTrue(slot.running)
            assertTrue(slot.failures.isEmpty())
            advanceTimeBy(100L)
            slot.refresh()
            advanceTimeBy(150L)
            runCurrent()
            slot.assertRetryOutcome(recovers, "fresh-retry", "RETRY-2")
        }
    }

    @Test
    fun accessDeniedAndWorkspaceSessionFailuresStopQueuedRerunsAndGateSessionCallback() = runTest {
        fun verifyCase(
            failure: Exception,
            customDenied: (Exception) -> Boolean = Throwable::isAccessDeniedFailure,
            expectedSessionCalls: Int,
            expectedDenied: Boolean,
        ) {
            val gate = CompletableDeferred<Unit>()
            val slot =
                SlotHarness(
                    scope = this@runTest,
                    isAccessDenied = customDenied,
                    retryDelay = NO_RETRY,
                    allowFailure = true,
                    failOnSuccess = true,
                ) {
                    gate.await()
                    throw failure
                }

            runStep { slot.refresh() }
            slot.refresh()
            runStep { gate.complete(Unit) }

            slot.assertFinished(attempts = 1)
            assertEquals(expectedSessionCalls, slot.sessionCalls)
            assertEquals(listOf(failure to expectedDenied), slot.failures)
        }

        verifyCase(httpError(403), expectedSessionCalls = 0, expectedDenied = true)
        verifyCase(httpError(401), expectedSessionCalls = 1, expectedDenied = true)
        val updateRequired = ApiFailure.UpdateRequired(RequiredUpdate("0.4.0"))
        verifyCase(failure = updateRequired, expectedSessionCalls = 1, expectedDenied = false)
        verifyCase(
            httpError(404),
            customDenied = { it is ApiFailure.Http && it.status == 404 },
            expectedSessionCalls = 0,
            expectedDenied = true,
        )
    }

    @Test
    fun uniformCancelEvictionInsideSessionOrDeniedCallbackFiresOnFinishOnce() = runTest {
        // 401 eviction inside onSessionFailure skips onFailure and fires onFinish once.
        val session =
            SlotHarness(
                scope = this,
                retryDelay = NO_RETRY,
                onSessionFailure = { cancel() },
                allowFailure = true,
                failOnSuccess = true,
            ) {
                throw httpError(401)
            }
        runStep { session.refresh() }
        assertFalse(session.running)
        assertEquals(1, session.finishes)
        assertTrue(session.failures.isEmpty())

        // 403 eviction inside onFailure runs post-cancel tail cleanly and fires onFinish once.
        var postCancelTailRan = false
        val denied =
            SlotHarness(
                scope = this,
                retryDelay = NO_RETRY,
                failOnSuccess = true,
                onFailure = { _, isDenied ->
                    assertTrue(isDenied)
                    cancel()
                    postCancelTailRan = true
                },
            ) {
                throw httpError(403)
            }
        runStep { denied.refresh() }
        assertFalse(denied.running)
        assertTrue(postCancelTailRan)
        assertEquals(1, denied.finishes)
    }

    @Test
    fun transientFailureSuppressesPrematureOnFailureWhileTrailingRefreshIsQueued() = runTest {
        for (recovers in listOf(true, false)) {
            val gate = CompletableDeferred<Unit>()
            val slot =
                SlotHarness(
                    scope = this,
                    retryDelay = NO_RETRY,
                    allowFailure = true,
                    failOnSuccess = !recovers,
                ) { attempt ->
                    if (attempt == 1) {
                        gate.await()
                        if (recovers) throw httpError(500)
                    }
                    if (!recovers) throw httpError(500, "E$attempt")
                    "ok"
                }
            runStep { slot.refresh() }
            slot.refresh()
            runStep { gate.complete(Unit) }
            slot.assertRetryOutcome(recovers, "ok", "E2")
        }
    }

    @Test
    fun reentrantRefreshInsideOnSuccessQueuesSingleTrailingReadOnQueuedAndImmediateDispatchers() =
        runTest {
            fun verify(dispatcher: TestDispatcher, preQueued: Boolean) {
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val gate = CompletableDeferred<String>()
                val slot =
                    SlotHarness(
                        scope,
                        onSuccess = { value ->
                            results += value
                            if (value == "first") {
                                refresh()
                                refresh()
                            }
                        },
                    ) {
                        if (it == 1) gate.await() else "second"
                    }

                slot.refresh()
                testScheduler.runCurrent()
                if (preQueued) slot.refresh()
                gate.complete("first")
                testScheduler.runCurrent()

                slot.assertFinished(attempts = 2)
                assertEquals(listOf("first", "second"), slot.results)
                scope.cancel()
            }

            verify(StandardTestDispatcher(testScheduler), preQueued = false)
            verify(StandardTestDispatcher(testScheduler), preQueued = true)
            verify(UnconfinedTestDispatcher(testScheduler), preQueued = false)
            verify(UnconfinedTestDispatcher(testScheduler), preQueued = true)
        }

    @Test
    fun reentrantReplaceInsideCallbacksSuppressesStaleTailOnQueuedAndImmediateDispatchers() =
        runTest {
            fun verify(dispatcher: TestDispatcher) {
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                // Case 1: replace() inside onSessionFailure suppresses stale onFailure.
                val session =
                    SlotHarness(
                        scope,
                        retryDelay = NO_RETRY,
                        onSessionFailure = { replace() },
                        allowFailure = true,
                    ) { attempt ->
                        if (attempt == 1) throw httpError(401)
                        "fresh"
                    }

                session.refresh()
                testScheduler.runCurrent()
                session.assertFinished(attempts = 2)
                assertTrue(session.failures.isEmpty())
                assertEquals(listOf("fresh"), session.results)

                // Case 2: replace() inside onStart skips stale read() and runs replacement only.
                val start =
                    SlotHarness(scope, onStart = { if (starts == 1) replace() }) { "replaced" }

                start.refresh()
                testScheduler.runCurrent()
                assertFalse(start.running)
                assertEquals(2, start.starts)
                assertEquals(1, start.attempts)
                assertEquals(1, start.finishes)
                assertEquals(listOf("replaced"), start.results)
                scope.cancel()
            }

            verify(StandardTestDispatcher(testScheduler))
            verify(UnconfinedTestDispatcher(testScheduler))
        }

    @Test
    fun reentrantRefreshInsideOnFinishStartsCleanFollowUpBurst() = runTest {
        suspend fun verify(dispatcher: TestDispatcher) {
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val slot = SlotHarness(scope, onFinish = { if (finishes == 1) refresh() }) { "run-$it" }

            slot.refresh()
            slot.awaitIdle()

            slot.assertFinished(attempts = 2, finishes = 2)
            assertEquals(listOf("run-1", "run-2"), slot.results)
            scope.cancel()
        }

        verify(StandardTestDispatcher(testScheduler))
        verify(UnconfinedTestDispatcher(testScheduler))
    }

    @Test
    fun cancelledScopeNeverLeavesRunningTrueBeforeOrDuringExecution() = runTest {
        fun queuedScope() = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))

        // Case 1: already-cancelled scope does not start.
        val deadScope = queuedScope().apply { cancel() }
        val dead = SlotHarness(scope = deadScope, failOnSuccess = true) { "never" }
        dead.refresh()
        dead.join()
        runStep { dead.replace() }
        assertFalse(dead.running)
        assertEquals(0, dead.starts)
        assertEquals(0, dead.finishes)

        // Case 2: scope cancelled while launch is queued before initial dispatch.
        val queuedScope = queuedScope()
        val queued = SlotHarness(scope = queuedScope, failOnSuccess = true) { "never" }
        queued.refresh()
        assertTrue(queued.running)
        queuedScope.cancel()
        runStep { queued.refresh() }
        queued.assertFinished(attempts = 0)

        // Case 2b: replace() on cancelled scope with active queued job cancels synchronously.
        val replaceDeadScope = queuedScope()
        val replaceDead = SlotHarness(scope = replaceDeadScope, failOnSuccess = true) { "never" }
        replaceDead.refresh()
        assertTrue(replaceDead.running)
        replaceDeadScope.cancel()
        replaceDead.replace()
        assertFalse(replaceDead.running)
        assertEquals(1, replaceDead.finishes)
        runCurrent()
        replaceDead.assertFinished(attempts = 0)

        // Case 3: scope.cancel() inside onStart skips read() and fires onFinish once.
        val startScope = queuedScope()
        val start =
            SlotHarness(startScope, onStart = { startScope.cancel() }, failOnSuccess = true) {
                "never"
            }
        runStep { start.refresh() }
        start.assertFinished(attempts = 0)

        // Case 4: scope.cancel() inside onSessionFailure skips onFailure and fires onFinish once.
        val sessionScope = queuedScope()
        val session =
            SlotHarness(
                scope = sessionScope,
                retryDelay = NO_RETRY,
                onSessionFailure = { sessionScope.cancel() },
                allowFailure = true,
                failOnSuccess = true,
            ) {
                throw httpError(401)
            }
        runStep { session.refresh() }
        assertFalse(session.running)
        assertTrue(session.failures.isEmpty())
        assertEquals(1, session.finishes)
    }

    @Test
    fun canReadFalseGatesLaunchAndDropsInFlightResult() = runTest {
        var allowed = false
        val gate = CompletableDeferred<String>()
        val slot = SlotHarness(scope = this, canRead = { allowed }) { gate.await() }

        slot.refresh()
        slot.join()
        slot.replace()
        slot.assertFinished(attempts = 0, finishes = 0)

        allowed = true
        runStep { slot.refresh() }
        assertEquals(1, slot.attempts)
        slot.refresh()
        allowed = false
        runStep { gate.complete("dropped") }

        slot.assertFinished(attempts = 1)
        assertTrue(slot.results.isEmpty())

        // replace() while active and canRead() == false cancels immediately and drops stale result.
        val replaceGate = CompletableDeferred<String>()
        var replaceAllowed = true
        val replaceSlot =
            SlotHarness(scope = this, canRead = { replaceAllowed }) { replaceGate.await() }
        runStep { replaceSlot.refresh() }
        replaceSlot.refresh()
        assertTrue(replaceSlot.running)
        replaceAllowed = false
        replaceSlot.replace()

        assertFalse(replaceSlot.running)
        assertEquals(1, replaceSlot.finishes)

        replaceAllowed = true
        runStep { replaceGate.complete("stale") }

        replaceSlot.assertFinished(attempts = 1)
        assertTrue(replaceSlot.results.isEmpty())
    }

    @Test
    fun cancelWithReentrantCancellationHandlersMaintainsRunningAndFinishPairing() = runTest {
        fun verify(immediate: Boolean, replaceOnCancel: Boolean) {
            val dispatcher =
                if (immediate) UnconfinedTestDispatcher(testScheduler)
                else StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val firstGate = CompletableDeferred<String>()
            val secondGate = CompletableDeferred<String>()
            val slot =
                SlotHarness(scope, failOnSuccess = !replaceOnCancel) { attempt ->
                    if (attempt > 1) {
                        if (immediate) "restarted" else secondGate.await()
                    } else if (immediate) {
                        try {
                            firstGate.await()
                        } finally {
                            if (replaceOnCancel) replace() else refresh()
                        }
                    } else {
                        suspendCancellableCoroutine { cont ->
                            cont.invokeOnCancellation {
                                if (replaceOnCancel) replace() else refresh()
                            }
                        }
                    }
                }

            slot.refresh()
            if (immediate) assertTrue(slot.running) else testScheduler.runCurrent()
            slot.cancel()
            if (!immediate && replaceOnCancel) {
                assertTrue(slot.running)
                assertFalse(slot.finishObservedRunning)
                assertEquals(0, slot.finishes)
            }
            testScheduler.runCurrent()
            if (!immediate && replaceOnCancel) {
                secondGate.complete("after-cancel")
                testScheduler.runCurrent()
            }

            assertFalse(slot.running)
            assertFalse(slot.finishObservedRunning)
            assertEquals(if (replaceOnCancel) 2 else 1, slot.attempts)
            assertEquals(1, slot.finishes)
            val expectedResults =
                when {
                    !replaceOnCancel -> emptyList()
                    immediate -> listOf("restarted")
                    else -> listOf("after-cancel")
                }
            assertEquals(expectedResults, slot.results)
            scope.cancel()
        }

        for (immediate in listOf(true, false)) {
            for (replaceOnCancel in listOf(false, true)) verify(immediate, replaceOnCancel)
        }
    }

    @Test
    fun uncaughtCallbackExceptionResetsRunningClearsPendingAndAllowsNextRead() = runTest {
        val caught = mutableListOf<Throwable>()
        var runningWhenCaught: Boolean? = null
        lateinit var slot: SlotHarness
        val scope =
            CoroutineScope(
                SupervisorJob() +
                    StandardTestDispatcher(testScheduler) +
                    CoroutineExceptionHandler { _, throwable ->
                        runningWhenCaught = slot.running
                        caught += throwable
                    },
            )
        val gate = CompletableDeferred<String>()
        slot =
            SlotHarness(
                scope,
                onSuccess = { value ->
                    if (value == "boom") throw IllegalStateException("callback boom")
                    results += value
                },
            ) {
                if (it == 1) gate.await() else "recovered"
            }

        runStep { slot.refresh() }
        slot.refresh()
        runStep { gate.complete("boom") }

        assertFalse(slot.running)
        assertEquals(false, runningWhenCaught)
        assertEquals("callback boom", caught.single().message)
        assertEquals(1, slot.attempts)
        assertEquals(1, slot.finishes)

        runStep { slot.refresh() }

        slot.assertFinished(attempts = 2, finishes = 2)
        assertEquals(listOf("recovered"), slot.results)
        scope.cancel()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CoalescedReadBudgetTest {
    @Test
    fun overdueRetryWaitsForAnEligibleDispatchAndKeepsItsRemainingAttempts() = runTest {
        var ready = true
        val times = mutableListOf<Long>()
        val slot =
            SlotHarness(this, canRead = { ready }, allowFailure = true) {
                times += currentTime
                throw httpError(429, retryAfter = 9)
            }
        slot.refresh()
        advanceTimeBy(1_000)
        ready = false
        slot.pause()
        advanceTimeBy(10_000)
        slot.join()
        runCurrent()
        assertEquals(listOf(0L), times)

        ready = true
        slot.join()
        slot.pause()
        advanceTimeBy(1_000)
        slot.refresh()
        advanceUntilIdle()
        assertEquals(listOf(0L, 12_000L, 21_000L), times)
        assertEquals(1, slot.failures.size)
        assertEquals(1, slot.finishes)
    }

    @Test
    fun changingOwnerRetiresAnOverdueRetryWithoutHoldingTheReplacement() = runTest {
        val times = mutableListOf<Long>()
        val slot =
            SlotHarness(this) { attempt ->
                times += currentTime
                if (attempt <= 2) throw httpError(429, retryAfter = 9)
                "replacement"
            }
        slot.refresh()
        advanceTimeBy(1_000)
        slot.pause()
        advanceTimeBy(10_000)
        slot.replace()
        advanceUntilIdle()
        assertEquals(listOf(0L, 11_000L, 20_000L), times)
        assertEquals(listOf("replacement"), slot.results)
        assertEquals(1, slot.finishes)
    }

    @Test
    fun resumeAndSyncDuringBackoffUseTheRemainingAttemptsAtTheirOriginalTimes() = runTest {
        val times = mutableListOf<Long>()
        val slot =
            SlotHarness(scope = this, allowFailure = true) {
                times += currentTime
                throw httpError(429, retryAfter = 9)
            }
        slot.refresh()
        advanceTimeBy(1_000)
        slot.cancel(keepScheduledRetry = true)
        advanceTimeBy(1_000)
        slot.join()
        slot.refresh()
        advanceUntilIdle()

        assertEquals(listOf(0L, 9_000L, 18_000L), times)
        assertFalse(slot.running)
        assertEquals(1, slot.failures.size)
    }

    @Test
    fun syncDuringTheLastAttemptFollowsSuccessButCannotRestartAnExhaustedRead() = runTest {
        for (succeeds in listOf(false, true)) {
            val last = CompletableDeferred<Unit>()
            val slot =
                SlotHarness(scope = this, allowFailure = true) { attempt ->
                    if (attempt == 3) last.await()
                    if (attempt < 3 || attempt == 3 && !succeeds) throw httpError(429)
                    "result-$attempt"
                }
            slot.refresh()
            advanceUntilIdle()
            assertEquals(3, slot.attempts)
            repeat(2) { slot.refresh() }
            last.complete(Unit)
            runCurrent()
            assertFalse(slot.running)
            assertEquals(1, slot.finishes)

            if (succeeds) {
                assertEquals(listOf("result-3", "result-4"), slot.results)
                assertTrue(slot.failures.isEmpty())
            } else {
                assertEquals(3, slot.attempts)
                assertEquals(1, slot.failures.size)
                slot.refresh()
                runCurrent()
                assertEquals(listOf("result-4"), slot.results)
            }
        }
    }
}

private val NO_RETRY: (Exception, Int) -> Long? = { _, _ -> null }

private class SlotHarness(
    scope: CoroutineScope,
    canRead: () -> Boolean = { true },
    isAccessDenied: (Exception) -> Boolean = Throwable::isAccessDeniedFailure,
    retryDelay: (Exception, Int) -> Long? = { error, retries ->
        error.boundedApiRetryDelayMillis(retries)
    },
    onStart: (SlotHarness.() -> Unit)? = null,
    onFinish: (SlotHarness.() -> Unit)? = null,
    onSessionFailure: (SlotHarness.() -> Unit)? = null,
    onSuccess: (SlotHarness.(String) -> Unit)? = null,
    onFailure: (SlotHarness.(Exception, Boolean) -> Unit)? = null,
    allowFailure: Boolean = false,
    failOnSuccess: Boolean = false,
    read: suspend SlotHarness.(Int) -> String?,
) {
    var starts = 0
    var attempts = 0
    var finishes = 0
    var sessionCalls = 0
    var finishObservedRunning = false
    val results = mutableListOf<String>()
    val failures = mutableListOf<Pair<Exception, Boolean>>()
    private val slot: CoalescedRead<String> =
        CoalescedRead(
            scope = scope,
            canRead = canRead,
            isAccessDenied = isAccessDenied,
            retryDelay = retryDelay,
            onStart = {
                starts++
                onStart?.invoke(this)
            },
            onFinish = {
                if (running) finishObservedRunning = true
                finishes++
                onFinish?.invoke(this)
            },
            onSessionFailure = {
                sessionCalls++
                onSessionFailure?.invoke(this)
            },
            read = {
                attempts++
                read(this, attempts)
            },
            onSuccess = { value ->
                if (failOnSuccess) throw AssertionError("Unexpected success")
                if (onSuccess != null) onSuccess(this, value) else results += value
            },
            onFailure = { error, denied ->
                if (onFailure != null) {
                    onFailure(this, error, denied)
                } else if (allowFailure) {
                    failures += error to denied
                } else {
                    throw AssertionError("Unexpected failure: $error")
                }
            },
        )

    val running: Boolean
        get() = slot.running

    fun refresh() = slot.refresh()

    fun join() = slot.join()

    suspend fun awaitIdle() = slot.awaitIdle()

    fun pause() = slot.pause()

    fun replace(keepScheduledRetry: Boolean = false) = slot.replace(keepScheduledRetry)

    fun cancel(keepScheduledRetry: Boolean = false) = slot.cancel(keepScheduledRetry)
}
