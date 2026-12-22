package ai.okou.android.api

import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CoalescedReadTest {
    @Test
    fun isAuthorizationLostFailureMatchesSessionAndAccessDeniedFailuresOnly() {
        assertTrue(ApiFailure.Unauthenticated().isAuthorizationLostFailure())
        assertTrue(ApiFailure.Http(401, null, null, null).isAuthorizationLostFailure())
        assertTrue(ApiFailure.Http(403, null, null, null).isAuthorizationLostFailure())
        assertTrue(ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")).isAuthorizationLostFailure())
        assertFalse(ApiFailure.Http(404, null, null, null).isAuthorizationLostFailure())
        assertFalse(ApiFailure.Http(410, null, null, null).isAuthorizationLostFailure())
        assertFalse(ApiFailure.Http(500, null, null, null).isAuthorizationLostFailure())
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
        preDispatch.refresh()
        runCurrent()
        assertFalse(preDispatch.running)
        assertEquals(1, preDispatch.starts)
        assertEquals(1, preDispatch.attempts)
        assertEquals(1, preDispatch.finishes)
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

        gate.complete("first")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(2, slot.starts)
        assertEquals(2, slot.attempts)
        assertEquals(1, slot.finishes)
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

        gate.complete("only")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(1, slot.starts)
        assertEquals(1, slot.attempts)
        assertEquals(1, slot.finishes)
        assertEquals(listOf("only"), slot.results)
    }

    @Test
    fun replaceCancelsActiveAndQueuedReadWithoutTransientFinishFlicker() = runTest {
        val firstGate = CompletableDeferred<String>()
        val secondGate = CompletableDeferred<String>()
        val slot =
            SlotHarness(scope = this) { attempt ->
                if (attempt == 1) firstGate.await() else secondGate.await()
            }

        slot.refresh()
        runCurrent()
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
        secondGate.complete("replacement")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(2, slot.attempts)
        assertEquals(1, slot.finishes)
        assertEquals(listOf("replacement"), slot.results)
    }

    @Test
    fun cancelClearsQueuedRerunAndFiresOnFinishOnce() = runTest {
        val gate = CompletableDeferred<String>()
        val slot = SlotHarness(scope = this) { gate.await() }

        slot.refresh()
        runCurrent()
        slot.refresh()
        slot.cancel()
        slot.cancel()

        assertFalse(slot.running)
        assertEquals(1, slot.finishes)

        gate.complete("ignored")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(1, slot.attempts)
        assertEquals(1, slot.finishes)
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
        wrapped.refresh()
        runCurrent()
        wrapped.cancel()
        runCurrent()

        assertFalse(wrapped.running)
        assertEquals(0, wrappedRetryChecks)
        assertTrue(wrapped.failures.isEmpty())
        assertEquals(1, wrapped.finishes)
    }

    @Test
    fun nullReadResultSkipsOnSuccessAndRunsQueuedRefresh() = runTest {
        val firstGate = CompletableDeferred<String?>()
        val slot =
            SlotHarness(scope = this) { attempt ->
                if (attempt == 1) firstGate.await() else "ready"
            }

        slot.refresh()
        runCurrent()
        slot.refresh()
        firstGate.complete(null)
        runCurrent()

        assertFalse(slot.running)
        assertEquals(2, slot.attempts)
        assertEquals(1, slot.finishes)
        assertEquals(listOf("ready"), slot.results)
    }

    @Test
    fun retriesTransientFailuresWithConfiguredDelayAndRecovers() = runTest {
        val singleRetry: (Exception, Int) -> Long? = { error, retries ->
            if (error.isTransientApiFailure() && retries == 0) 250L else null
        }

        // Transient failure retries after configured backoff; a refresh() arriving during backoff
        // is satisfied by the upcoming retry without firing a duplicate trailing read.
        val recover =
            SlotHarness(scope = this, retryDelay = singleRetry, allowFailure = true) { attempt ->
                if (attempt == 1) throw ApiFailure.Http(503, null, null, null)
                "fresh-retry"
            }
        recover.refresh()
        runCurrent()
        assertEquals(1, recover.attempts)
        assertTrue(recover.running)
        assertTrue(recover.failures.isEmpty())
        advanceTimeBy(100L)
        recover.refresh()
        advanceTimeBy(150L)
        runCurrent()

        assertFalse(recover.running)
        assertEquals(2, recover.attempts)
        assertEquals(1, recover.finishes)
        assertTrue(recover.failures.isEmpty())
        assertEquals(listOf("fresh-retry"), recover.results)

        // Exhausted retry after backoff-time refresh reports terminal onFailure once.
        val fail =
            SlotHarness(
                scope = this,
                retryDelay = singleRetry,
                allowFailure = true,
                failOnSuccess = true,
            ) { attempt ->
                throw ApiFailure.Http(503, "RETRY-$attempt", null, null)
            }
        fail.refresh()
        runCurrent()
        assertEquals(1, fail.attempts)
        advanceTimeBy(100L)
        fail.refresh()
        advanceTimeBy(150L)
        runCurrent()

        assertFalse(fail.running)
        assertEquals(2, fail.attempts)
        assertEquals(1, fail.finishes)
        assertEquals(1, fail.failures.size)
        assertFalse(fail.failures.single().second)
        assertEquals("RETRY-2", (fail.failures.single().first as ApiFailure.Http).code)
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

            slot.refresh()
            runCurrent()
            slot.refresh()
            gate.complete(Unit)
            runCurrent()

            assertFalse(slot.running)
            assertEquals(1, slot.attempts)
            assertEquals(1, slot.finishes)
            assertEquals(expectedSessionCalls, slot.sessionCalls)
            assertEquals(listOf(failure to expectedDenied), slot.failures)
        }

        verifyCase(
            failure = ApiFailure.Http(403, null, null, null),
            expectedSessionCalls = 0,
            expectedDenied = true,
        )
        verifyCase(
            failure = ApiFailure.Http(401, null, null, null),
            expectedSessionCalls = 1,
            expectedDenied = true,
        )
        verifyCase(
            failure = ApiFailure.UpdateRequired(RequiredUpdate("0.4.0")),
            expectedSessionCalls = 1,
            expectedDenied = false,
        )
        verifyCase(
            failure = ApiFailure.Http(404, null, null, null),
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
                throw ApiFailure.Http(401, null, null, null)
            }
        session.refresh()
        runCurrent()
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
                throw ApiFailure.Http(403, null, null, null)
            }
        denied.refresh()
        runCurrent()
        assertFalse(denied.running)
        assertTrue(postCancelTailRan)
        assertEquals(1, denied.finishes)
    }

    @Test
    fun transientFailureSuppressesPrematureOnFailureWhileTrailingRefreshIsQueued() = runTest {
        // Case 1: trailing refresh recovers -> zero onFailure calls and one onFinish.
        val recoverGate = CompletableDeferred<Unit>()
        val recover =
            SlotHarness(scope = this, retryDelay = NO_RETRY, allowFailure = true) { attempt ->
                if (attempt == 1) {
                    recoverGate.await()
                    throw ApiFailure.Http(500, null, null, null)
                }
                "ok"
            }

        recover.refresh()
        runCurrent()
        recover.refresh()
        recoverGate.complete(Unit)
        runCurrent()

        assertFalse(recover.running)
        assertEquals(2, recover.attempts)
        assertEquals(1, recover.finishes)
        assertTrue(recover.failures.isEmpty())
        assertEquals(listOf("ok"), recover.results)

        // Case 2: trailing refresh also fails -> single terminal onFailure.
        val failGate = CompletableDeferred<Unit>()
        val fail =
            SlotHarness(
                scope = this,
                retryDelay = NO_RETRY,
                allowFailure = true,
                failOnSuccess = true,
            ) { attempt ->
                if (attempt == 1) failGate.await()
                throw ApiFailure.Http(500, "E$attempt", null, null)
            }

        fail.refresh()
        runCurrent()
        fail.refresh()
        failGate.complete(Unit)
        runCurrent()

        assertFalse(fail.running)
        assertEquals(2, fail.attempts)
        assertEquals(1, fail.finishes)
        assertEquals(1, fail.failures.size)
        assertFalse(fail.failures.single().second)
        assertEquals("E2", (fail.failures.single().first as ApiFailure.Http).code)
    }

    @Test
    fun reentrantRefreshInsideOnSuccessQueuesSingleTrailingReadOnQueuedAndImmediateDispatchers() =
        runTest {
            fun verify(dispatcher: TestDispatcher, preQueued: Boolean) {
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val gate = CompletableDeferred<String>()
                val slot =
                    SlotHarness(
                        scope = scope,
                        onSuccess = { value ->
                            results += value
                            if (value == "first") {
                                refresh()
                                refresh()
                            }
                        },
                    ) { attempt ->
                        if (attempt == 1) gate.await() else "second"
                    }

                slot.refresh()
                testScheduler.runCurrent()
                if (preQueued) {
                    slot.refresh()
                }
                gate.complete("first")
                testScheduler.runCurrent()

                assertFalse(slot.running)
                assertEquals(2, slot.attempts)
                assertEquals(1, slot.finishes)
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
                        scope = scope,
                        retryDelay = NO_RETRY,
                        onSessionFailure = { replace() },
                        allowFailure = true,
                    ) { attempt ->
                        if (attempt == 1) throw ApiFailure.Http(401, null, null, null)
                        "fresh"
                    }

                session.refresh()
                testScheduler.runCurrent()
                assertFalse(session.running)
                assertEquals(2, session.attempts)
                assertEquals(1, session.finishes)
                assertTrue(session.failures.isEmpty())
                assertEquals(listOf("fresh"), session.results)

                // Case 2: replace() inside onStart skips stale read() and runs replacement only.
                val start =
                    SlotHarness(scope = scope, onStart = { if (starts == 1) replace() }) {
                        "replaced"
                    }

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
        fun verify(dispatcher: TestDispatcher) {
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val slot =
                SlotHarness(scope = scope, onFinish = { if (finishes == 1) refresh() }) { attempt ->
                    "run-$attempt"
                }

            slot.refresh()
            testScheduler.runCurrent()

            assertFalse(slot.running)
            assertEquals(2, slot.attempts)
            assertEquals(2, slot.finishes)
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
        dead.replace()
        runCurrent()
        assertFalse(dead.running)
        assertEquals(0, dead.starts)
        assertEquals(0, dead.finishes)

        // Case 2: scope cancelled while launch is queued before initial dispatch.
        val queuedScope = queuedScope()
        val queued = SlotHarness(scope = queuedScope, failOnSuccess = true) { "never" }
        queued.refresh()
        assertTrue(queued.running)
        queuedScope.cancel()
        queued.refresh()
        runCurrent()
        assertFalse(queued.running)
        assertEquals(0, queued.attempts)
        assertEquals(1, queued.finishes)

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
        assertFalse(replaceDead.running)
        assertEquals(0, replaceDead.attempts)
        assertEquals(1, replaceDead.finishes)

        // Case 3: scope.cancel() inside onStart skips read() and fires onFinish once.
        val startScope = queuedScope()
        val start =
            SlotHarness(
                scope = startScope,
                onStart = { startScope.cancel() },
                failOnSuccess = true,
            ) {
                "never"
            }
        start.refresh()
        runCurrent()
        assertFalse(start.running)
        assertEquals(0, start.attempts)
        assertEquals(1, start.finishes)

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
                throw ApiFailure.Http(401, null, null, null)
            }
        session.refresh()
        runCurrent()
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
        assertFalse(slot.running)
        assertEquals(0, slot.attempts)
        assertEquals(0, slot.finishes)

        allowed = true
        slot.refresh()
        runCurrent()
        assertEquals(1, slot.attempts)
        slot.refresh()
        allowed = false
        gate.complete("dropped")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(1, slot.attempts)
        assertEquals(1, slot.finishes)
        assertTrue(slot.results.isEmpty())

        // replace() while active and canRead() == false cancels immediately and drops stale result.
        val replaceGate = CompletableDeferred<String>()
        var replaceAllowed = true
        val replaceSlot =
            SlotHarness(scope = this, canRead = { replaceAllowed }) { replaceGate.await() }
        replaceSlot.refresh()
        runCurrent()
        replaceSlot.refresh()
        assertTrue(replaceSlot.running)
        replaceAllowed = false
        replaceSlot.replace()

        assertFalse(replaceSlot.running)
        assertEquals(1, replaceSlot.finishes)

        replaceAllowed = true
        replaceGate.complete("stale")
        runCurrent()

        assertFalse(replaceSlot.running)
        assertEquals(1, replaceSlot.attempts)
        assertEquals(1, replaceSlot.finishes)
        assertTrue(replaceSlot.results.isEmpty())
    }

    @Test
    fun cancelWithReentrantCancellationHandlersMaintainsRunningAndFinishPairing() = runTest {
        fun verify(immediate: Boolean, replaceOnCancel: Boolean) {
            val dispatcher =
                if (immediate) {
                    UnconfinedTestDispatcher(testScheduler)
                } else {
                    StandardTestDispatcher(testScheduler)
                }
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val firstGate = CompletableDeferred<String>()
            val secondGate = CompletableDeferred<String>()
            val slot =
                SlotHarness(scope = scope, failOnSuccess = !replaceOnCancel) { attempt ->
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
            if (immediate) {
                assertTrue(slot.running)
            } else {
                testScheduler.runCurrent()
            }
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
            for (replaceOnCancel in listOf(false, true)) {
                verify(immediate = immediate, replaceOnCancel = replaceOnCancel)
            }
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
                scope = scope,
                onSuccess = { value ->
                    if (value == "boom") throw IllegalStateException("callback boom")
                    results += value
                },
            ) { attempt ->
                if (attempt == 1) gate.await() else "recovered"
            }

        slot.refresh()
        runCurrent()
        slot.refresh()
        gate.complete("boom")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(false, runningWhenCaught)
        assertEquals(1, caught.size)
        assertEquals("callback boom", caught.single().message)
        assertEquals(1, slot.attempts)
        assertEquals(1, slot.finishes)

        slot.refresh()
        runCurrent()

        assertFalse(slot.running)
        assertEquals(2, slot.attempts)
        assertEquals(2, slot.finishes)
        assertEquals(listOf("recovered"), slot.results)
        scope.cancel()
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
    private lateinit var slot: CoalescedRead<String>

    init {
        slot =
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
                    if (slot.running) finishObservedRunning = true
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
                    if (onSuccess != null) {
                        onSuccess(this, value)
                    } else {
                        results += value
                    }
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
    }

    val running: Boolean
        get() = slot.running

    fun refresh() = slot.refresh()

    fun join() = slot.join()

    fun replace() = slot.replace()

    fun cancel() = slot.cancel()
}
