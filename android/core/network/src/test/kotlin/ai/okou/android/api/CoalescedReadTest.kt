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
        var starts = 0
        var attempts = 0
        var finishes = 0
        val results = mutableListOf<String>()
        val slot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                onStart = { starts++ },
                onFinish = { finishes++ },
                read = {
                    attempts++
                    if (attempts == 1) gate.await() else "second"
                },
                onSuccess = { results += it },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )

        // Two synchronous refresh() calls before initial dispatch coalesce into one read.
        var preDispatchStarts = 0
        var preDispatchAttempts = 0
        var preDispatchFinishes = 0
        val preDispatchResults = mutableListOf<String>()
        val preDispatchSlot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                onStart = { preDispatchStarts++ },
                onFinish = { preDispatchFinishes++ },
                read = {
                    preDispatchAttempts++
                    "single"
                },
                onSuccess = { preDispatchResults += it },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )
        preDispatchSlot.refresh()
        preDispatchSlot.refresh()
        runCurrent()
        assertFalse(preDispatchSlot.running)
        assertEquals(1, preDispatchStarts)
        assertEquals(1, preDispatchAttempts)
        assertEquals(1, preDispatchFinishes)
        assertEquals(listOf("single"), preDispatchResults)

        slot.refresh()
        assertTrue(slot.running)
        runCurrent()
        assertEquals(1, starts)
        assertEquals(1, attempts)
        assertEquals(0, finishes)

        slot.refresh()
        slot.refresh()
        assertTrue(slot.running)

        gate.complete("first")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(2, starts)
        assertEquals(2, attempts)
        assertEquals(1, finishes)
        assertEquals(listOf("first", "second"), results)
    }

    @Test
    fun joinAttachesToActiveReadWithoutQueueingTrailingRerun() = runTest {
        val gate = CompletableDeferred<String>()
        var starts = 0
        var attempts = 0
        var finishes = 0
        val results = mutableListOf<String>()
        val slot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                onStart = { starts++ },
                onFinish = { finishes++ },
                read = {
                    attempts++
                    gate.await()
                },
                onSuccess = { results += it },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )

        slot.join()
        assertTrue(slot.running)
        runCurrent()
        slot.join()
        slot.join()

        gate.complete("only")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(1, starts)
        assertEquals(1, attempts)
        assertEquals(1, finishes)
        assertEquals(listOf("only"), results)
    }

    @Test
    fun replaceCancelsActiveAndQueuedReadWithoutTransientFinishFlicker() = runTest {
        val firstGate = CompletableDeferred<String>()
        val secondGate = CompletableDeferred<String>()
        var attempts = 0
        var finishes = 0
        val results = mutableListOf<String>()
        val slot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                onFinish = { finishes++ },
                read = {
                    attempts++
                    if (attempts == 1) firstGate.await() else secondGate.await()
                },
                onSuccess = { results += it },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )

        slot.refresh()
        runCurrent()
        slot.refresh()
        assertEquals(1, attempts)
        assertEquals(0, finishes)

        slot.replace()
        assertTrue(slot.running)
        assertEquals(0, finishes)
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(0, finishes)

        firstGate.complete("stale")
        secondGate.complete("replacement")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(2, attempts)
        assertEquals(1, finishes)
        assertEquals(listOf("replacement"), results)
    }

    @Test
    fun cancelClearsQueuedRerunAndFiresOnFinishOnce() = runTest {
        val gate = CompletableDeferred<String>()
        var attempts = 0
        var finishes = 0
        val results = mutableListOf<String>()
        val slot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                onFinish = { finishes++ },
                read = {
                    attempts++
                    gate.await()
                },
                onSuccess = { results += it },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )

        slot.refresh()
        runCurrent()
        slot.refresh()
        slot.cancel()
        slot.cancel()

        assertFalse(slot.running)
        assertEquals(1, finishes)

        gate.complete("ignored")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(1, attempts)
        assertEquals(1, finishes)
        assertTrue(results.isEmpty())

        // Wrapped cancellation thrown as a non-CancellationException never retries or fails.
        val wrappedGate = CompletableDeferred<String>()
        var wrappedRetryChecks = 0
        var wrappedFailures = 0
        var wrappedFinishes = 0
        val wrappedSlot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                retryDelay = { _, _ ->
                    wrappedRetryChecks++
                    100L
                },
                onFinish = { wrappedFinishes++ },
                read = {
                    try {
                        wrappedGate.await()
                    } catch (cancelled: CancellationException) {
                        throw IOException("Canceled", cancelled)
                    }
                },
                onSuccess = { throw AssertionError("Unexpected success") },
                onFailure = { _, _ -> wrappedFailures++ },
            )
        wrappedSlot.refresh()
        runCurrent()
        wrappedSlot.cancel()
        runCurrent()

        assertFalse(wrappedSlot.running)
        assertEquals(0, wrappedRetryChecks)
        assertEquals(0, wrappedFailures)
        assertEquals(1, wrappedFinishes)
    }

    @Test
    fun nullReadResultSkipsOnSuccessAndRunsQueuedRefresh() = runTest {
        val firstGate = CompletableDeferred<String?>()
        var attempts = 0
        var finishes = 0
        val results = mutableListOf<String>()
        val slot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                onFinish = { finishes++ },
                read = {
                    attempts++
                    if (attempts == 1) firstGate.await() else "ready"
                },
                onSuccess = { results += it },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )

        slot.refresh()
        runCurrent()
        slot.refresh()
        firstGate.complete(null)
        runCurrent()

        assertFalse(slot.running)
        assertEquals(2, attempts)
        assertEquals(1, finishes)
        assertEquals(listOf("ready"), results)
    }

    @Test
    fun retriesTransientFailuresWithConfiguredDelayAndRecovers() = runTest {
        var attempts = 0
        var finishes = 0
        val results = mutableListOf<String>()
        val failures = mutableListOf<Exception>()
        val slot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                retryDelay = { error, retries ->
                    if (error.isTransientApiFailure() && retries == 0) 250L else null
                },
                onFinish = { finishes++ },
                read = {
                    attempts++
                    if (attempts == 1) throw ApiFailure.Http(503, null, null, null)
                    "recovered"
                },
                onSuccess = { results += it },
                onFailure = { error, _ -> failures += error },
            )

        slot.refresh()
        runCurrent()
        assertEquals(1, attempts)
        assertTrue(slot.running)
        assertTrue(failures.isEmpty())

        advanceTimeBy(250L)
        runCurrent()

        assertFalse(slot.running)
        assertEquals(2, attempts)
        assertEquals(1, finishes)
        assertTrue(failures.isEmpty())
        assertEquals(listOf("recovered"), results)

        // refresh() arriving during retry backoff is satisfied by the upcoming retry attempt:
        // (a) retry recovery does not fire a duplicate trailing read.
        var backoffRecoverAttempts = 0
        var backoffRecoverFinishes = 0
        val backoffRecoverResults = mutableListOf<String>()
        val backoffRecoverSlot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                retryDelay = { error, retries ->
                    if (error.isTransientApiFailure() && retries == 0) 250L else null
                },
                onFinish = { backoffRecoverFinishes++ },
                read = {
                    backoffRecoverAttempts++
                    if (backoffRecoverAttempts == 1) throw ApiFailure.Http(503, null, null, null)
                    "fresh-retry"
                },
                onSuccess = { backoffRecoverResults += it },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )
        backoffRecoverSlot.refresh()
        runCurrent()
        assertEquals(1, backoffRecoverAttempts)
        advanceTimeBy(100L)
        backoffRecoverSlot.refresh()
        advanceTimeBy(150L)
        runCurrent()

        assertFalse(backoffRecoverSlot.running)
        assertEquals(2, backoffRecoverAttempts)
        assertEquals(1, backoffRecoverFinishes)
        assertEquals(listOf("fresh-retry"), backoffRecoverResults)

        // (b) exhausted retry after backoff-time refresh reports terminal onFailure once.
        var backoffFailAttempts = 0
        var backoffFailFinishes = 0
        val backoffFailErrors = mutableListOf<Exception>()
        val backoffFailSlot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                retryDelay = { error, retries ->
                    if (error.isTransientApiFailure() && retries == 0) 250L else null
                },
                onFinish = { backoffFailFinishes++ },
                read = {
                    backoffFailAttempts++
                    throw ApiFailure.Http(503, "RETRY-$backoffFailAttempts", null, null)
                },
                onSuccess = { throw AssertionError("Unexpected success") },
                onFailure = { error, denied ->
                    assertFalse(denied)
                    backoffFailErrors += error
                },
            )
        backoffFailSlot.refresh()
        runCurrent()
        assertEquals(1, backoffFailAttempts)
        advanceTimeBy(100L)
        backoffFailSlot.refresh()
        advanceTimeBy(150L)
        runCurrent()

        assertFalse(backoffFailSlot.running)
        assertEquals(2, backoffFailAttempts)
        assertEquals(1, backoffFailFinishes)
        assertEquals(1, backoffFailErrors.size)
        assertEquals("RETRY-2", (backoffFailErrors.single() as ApiFailure.Http).code)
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
            var attempts = 0
            var finishes = 0
            var sessionCalls = 0
            val failures = mutableListOf<Pair<Exception, Boolean>>()
            val slot =
                CoalescedRead(
                    scope = this@runTest,
                    canRead = { true },
                    isAccessDenied = customDenied,
                    retryDelay = { _, _ -> null },
                    onFinish = { finishes++ },
                    onSessionFailure = { sessionCalls++ },
                    read = {
                        attempts++
                        gate.await()
                        throw failure
                    },
                    onSuccess = { throw AssertionError("Unexpected success") },
                    onFailure = { error, denied -> failures += error to denied },
                )

            slot.refresh()
            runCurrent()
            slot.refresh()
            gate.complete(Unit)
            runCurrent()

            assertFalse(slot.running)
            assertEquals(1, attempts)
            assertEquals(1, finishes)
            assertEquals(expectedSessionCalls, sessionCalls)
            assertEquals(listOf(failure to expectedDenied), failures)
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
        var sessionFinishes = 0
        var sessionFailures = 0
        lateinit var sessionSlot: CoalescedRead<String>
        sessionSlot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                retryDelay = { _, _ -> null },
                onFinish = { sessionFinishes++ },
                onSessionFailure = { sessionSlot.cancel() },
                read = { throw ApiFailure.Http(401, null, null, null) },
                onSuccess = { throw AssertionError("Unexpected success") },
                onFailure = { _, _ -> sessionFailures++ },
            )
        sessionSlot.refresh()
        runCurrent()
        assertFalse(sessionSlot.running)
        assertEquals(1, sessionFinishes)
        assertEquals(0, sessionFailures)

        // 403 eviction inside onFailure runs post-cancel tail cleanly and fires onFinish once.
        var deniedFinishes = 0
        var postCancelTailRan = false
        lateinit var deniedSlot: CoalescedRead<String>
        deniedSlot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                retryDelay = { _, _ -> null },
                onFinish = { deniedFinishes++ },
                read = { throw ApiFailure.Http(403, null, null, null) },
                onSuccess = { throw AssertionError("Unexpected success") },
                onFailure = { _, denied ->
                    assertTrue(denied)
                    deniedSlot.cancel()
                    postCancelTailRan = true
                },
            )
        deniedSlot.refresh()
        runCurrent()
        assertFalse(deniedSlot.running)
        assertTrue(postCancelTailRan)
        assertEquals(1, deniedFinishes)
    }

    @Test
    fun transientFailureSuppressesPrematureOnFailureWhileTrailingRefreshIsQueued() = runTest {
        // Case 1: trailing refresh recovers -> zero onFailure calls and one onFinish.
        val recoverGate = CompletableDeferred<Unit>()
        var recoverAttempts = 0
        var recoverFinishes = 0
        val recoverResults = mutableListOf<String>()
        val recoverFailures = mutableListOf<Exception>()
        val recoverSlot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                retryDelay = { _, _ -> null },
                onFinish = { recoverFinishes++ },
                read = {
                    recoverAttempts++
                    if (recoverAttempts == 1) {
                        recoverGate.await()
                        throw ApiFailure.Http(500, null, null, null)
                    }
                    "ok"
                },
                onSuccess = { recoverResults += it },
                onFailure = { error, _ -> recoverFailures += error },
            )

        recoverSlot.refresh()
        runCurrent()
        recoverSlot.refresh()
        recoverGate.complete(Unit)
        runCurrent()

        assertFalse(recoverSlot.running)
        assertEquals(2, recoverAttempts)
        assertEquals(1, recoverFinishes)
        assertTrue(recoverFailures.isEmpty())
        assertEquals(listOf("ok"), recoverResults)

        // Case 2: trailing refresh also fails -> single terminal onFailure.
        val failGate = CompletableDeferred<Unit>()
        var failAttempts = 0
        var failFinishes = 0
        val failErrors = mutableListOf<Exception>()
        val failSlot =
            CoalescedRead(
                scope = this,
                canRead = { true },
                retryDelay = { _, _ -> null },
                onFinish = { failFinishes++ },
                read = {
                    failAttempts++
                    if (failAttempts == 1) failGate.await()
                    throw ApiFailure.Http(500, "E$failAttempts", null, null)
                },
                onSuccess = { throw AssertionError("Unexpected success") },
                onFailure = { error, denied ->
                    assertFalse(denied)
                    failErrors += error
                },
            )

        failSlot.refresh()
        runCurrent()
        failSlot.refresh()
        failGate.complete(Unit)
        runCurrent()

        assertFalse(failSlot.running)
        assertEquals(2, failAttempts)
        assertEquals(1, failFinishes)
        assertEquals(1, failErrors.size)
        assertEquals("E2", (failErrors.single() as ApiFailure.Http).code)
    }

    @Test
    fun reentrantRefreshInsideOnSuccessQueuesSingleTrailingReadOnQueuedAndImmediateDispatchers() =
        runTest {
            fun verify(dispatcher: TestDispatcher, preQueued: Boolean) {
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val gate = CompletableDeferred<String>()
                var attempts = 0
                var finishes = 0
                val results = mutableListOf<String>()
                lateinit var slot: CoalescedRead<String>
                slot =
                    CoalescedRead(
                        scope = scope,
                        canRead = { true },
                        onFinish = { finishes++ },
                        read = {
                            attempts++
                            if (attempts == 1) gate.await() else "second"
                        },
                        onSuccess = { value ->
                            results += value
                            if (value == "first") {
                                slot.refresh()
                                slot.refresh()
                            }
                        },
                        onFailure = { error, _ ->
                            throw AssertionError("Unexpected failure: $error")
                        },
                    )

                slot.refresh()
                testScheduler.runCurrent()
                if (preQueued) {
                    slot.refresh()
                }
                gate.complete("first")
                testScheduler.runCurrent()

                assertFalse(slot.running)
                assertEquals(2, attempts)
                assertEquals(1, finishes)
                assertEquals(listOf("first", "second"), results)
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
                var sessionAttempts = 0
                var sessionFinishes = 0
                var sessionFailures = 0
                val sessionResults = mutableListOf<String>()
                lateinit var sessionSlot: CoalescedRead<String>
                sessionSlot =
                    CoalescedRead(
                        scope = scope,
                        canRead = { true },
                        retryDelay = { _, _ -> null },
                        onFinish = { sessionFinishes++ },
                        onSessionFailure = { sessionSlot.replace() },
                        read = {
                            sessionAttempts++
                            if (sessionAttempts == 1) {
                                throw ApiFailure.Http(401, null, null, null)
                            }
                            "fresh"
                        },
                        onSuccess = { sessionResults += it },
                        onFailure = { _, _ -> sessionFailures++ },
                    )

                sessionSlot.refresh()
                testScheduler.runCurrent()
                assertFalse(sessionSlot.running)
                assertEquals(2, sessionAttempts)
                assertEquals(1, sessionFinishes)
                assertEquals(0, sessionFailures)
                assertEquals(listOf("fresh"), sessionResults)

                // Case 2: replace() inside onStart skips stale read() and runs replacement only.
                var startCalls = 0
                var readCalls = 0
                var startFinishes = 0
                val startResults = mutableListOf<String>()
                lateinit var startSlot: CoalescedRead<String>
                startSlot =
                    CoalescedRead(
                        scope = scope,
                        canRead = { true },
                        onStart = {
                            startCalls++
                            if (startCalls == 1) startSlot.replace()
                        },
                        onFinish = { startFinishes++ },
                        read = {
                            readCalls++
                            "replaced"
                        },
                        onSuccess = { startResults += it },
                        onFailure = { error, _ ->
                            throw AssertionError("Unexpected failure: $error")
                        },
                    )

                startSlot.refresh()
                testScheduler.runCurrent()
                assertFalse(startSlot.running)
                assertEquals(2, startCalls)
                assertEquals(1, readCalls)
                assertEquals(1, startFinishes)
                assertEquals(listOf("replaced"), startResults)
                scope.cancel()
            }

            verify(StandardTestDispatcher(testScheduler))
            verify(UnconfinedTestDispatcher(testScheduler))
        }

    @Test
    fun reentrantRefreshInsideOnFinishStartsCleanFollowUpBurst() = runTest {
        fun verify(dispatcher: TestDispatcher) {
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            var attempts = 0
            var finishes = 0
            val results = mutableListOf<String>()
            lateinit var slot: CoalescedRead<String>
            slot =
                CoalescedRead(
                    scope = scope,
                    canRead = { true },
                    onFinish = {
                        finishes++
                        if (finishes == 1) slot.refresh()
                    },
                    read = {
                        attempts++
                        "run-$attempts"
                    },
                    onSuccess = { results += it },
                    onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
                )

            slot.refresh()
            testScheduler.runCurrent()

            assertFalse(slot.running)
            assertEquals(2, attempts)
            assertEquals(2, finishes)
            assertEquals(listOf("run-1", "run-2"), results)
            scope.cancel()
        }

        verify(StandardTestDispatcher(testScheduler))
        verify(UnconfinedTestDispatcher(testScheduler))
    }

    @Test
    fun cancelledScopeNeverLeavesRunningTrueBeforeOrDuringExecution() = runTest {
        // Case 1: already-cancelled scope does not start.
        val deadScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        deadScope.cancel()
        var deadStarts = 0
        var deadFinishes = 0
        val deadSlot =
            CoalescedRead(
                scope = deadScope,
                canRead = { true },
                onStart = { deadStarts++ },
                onFinish = { deadFinishes++ },
                read = { "never" },
                onSuccess = { throw AssertionError("Unexpected success") },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )
        deadSlot.refresh()
        deadSlot.join()
        deadSlot.replace()
        runCurrent()
        assertFalse(deadSlot.running)
        assertEquals(0, deadStarts)
        assertEquals(0, deadFinishes)

        // Case 2: scope cancelled while launch is queued before initial dispatch.
        val queuedScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var queuedReads = 0
        var queuedFinishes = 0
        val queuedSlot =
            CoalescedRead(
                scope = queuedScope,
                canRead = { true },
                onFinish = { queuedFinishes++ },
                read = {
                    queuedReads++
                    "never"
                },
                onSuccess = { throw AssertionError("Unexpected success") },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )
        queuedSlot.refresh()
        assertTrue(queuedSlot.running)
        queuedScope.cancel()
        queuedSlot.refresh()
        runCurrent()
        assertFalse(queuedSlot.running)
        assertEquals(0, queuedReads)
        assertEquals(1, queuedFinishes)

        // Case 2b: replace() on cancelled scope with active queued job cancels synchronously.
        val replaceDeadScope =
            CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var replaceDeadReads = 0
        var replaceDeadFinishes = 0
        val replaceDeadSlot =
            CoalescedRead(
                scope = replaceDeadScope,
                canRead = { true },
                onFinish = { replaceDeadFinishes++ },
                read = {
                    replaceDeadReads++
                    "never"
                },
                onSuccess = { throw AssertionError("Unexpected success") },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )
        replaceDeadSlot.refresh()
        assertTrue(replaceDeadSlot.running)
        replaceDeadScope.cancel()
        replaceDeadSlot.replace()
        assertFalse(replaceDeadSlot.running)
        assertEquals(1, replaceDeadFinishes)
        runCurrent()
        assertFalse(replaceDeadSlot.running)
        assertEquals(0, replaceDeadReads)
        assertEquals(1, replaceDeadFinishes)

        // Case 3: scope.cancel() inside onStart skips read() and fires onFinish once.
        val startScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var startReads = 0
        var startFinishes = 0
        val startSlot =
            CoalescedRead(
                scope = startScope,
                canRead = { true },
                onStart = { startScope.cancel() },
                onFinish = { startFinishes++ },
                read = {
                    startReads++
                    "never"
                },
                onSuccess = { throw AssertionError("Unexpected success") },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )
        startSlot.refresh()
        runCurrent()
        assertFalse(startSlot.running)
        assertEquals(0, startReads)
        assertEquals(1, startFinishes)

        // Case 4: scope.cancel() inside onSessionFailure skips onFailure and fires onFinish once.
        val sessionScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var sessionFailures = 0
        var sessionFinishes = 0
        val sessionSlot =
            CoalescedRead(
                scope = sessionScope,
                canRead = { true },
                retryDelay = { _, _ -> null },
                onFinish = { sessionFinishes++ },
                onSessionFailure = { sessionScope.cancel() },
                read = { throw ApiFailure.Http(401, null, null, null) },
                onSuccess = { throw AssertionError("Unexpected success") },
                onFailure = { _, _ -> sessionFailures++ },
            )
        sessionSlot.refresh()
        runCurrent()
        assertFalse(sessionSlot.running)
        assertEquals(0, sessionFailures)
        assertEquals(1, sessionFinishes)
    }

    @Test
    fun canReadFalseGatesLaunchAndDropsInFlightResult() = runTest {
        var allowed = false
        val gate = CompletableDeferred<String>()
        var attempts = 0
        var finishes = 0
        val results = mutableListOf<String>()
        val slot =
            CoalescedRead(
                scope = this,
                canRead = { allowed },
                onFinish = { finishes++ },
                read = {
                    attempts++
                    gate.await()
                },
                onSuccess = { results += it },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )

        slot.refresh()
        slot.join()
        slot.replace()
        assertFalse(slot.running)
        assertEquals(0, attempts)
        assertEquals(0, finishes)

        allowed = true
        slot.refresh()
        runCurrent()
        assertEquals(1, attempts)
        slot.refresh()
        allowed = false
        gate.complete("dropped")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(1, attempts)
        assertEquals(1, finishes)
        assertTrue(results.isEmpty())

        // replace() while active and canRead() == false cancels immediately and drops stale result.
        val replaceGate = CompletableDeferred<String>()
        var replaceAttempts = 0
        var replaceFinishes = 0
        var replaceAllowed = true
        val replaceResults = mutableListOf<String>()
        val replaceSlot =
            CoalescedRead(
                scope = this,
                canRead = { replaceAllowed },
                onFinish = { replaceFinishes++ },
                read = {
                    replaceAttempts++
                    replaceGate.await()
                },
                onSuccess = { replaceResults += it },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )
        replaceSlot.refresh()
        runCurrent()
        replaceSlot.refresh()
        assertTrue(replaceSlot.running)
        replaceAllowed = false
        replaceSlot.replace()

        assertFalse(replaceSlot.running)
        assertEquals(1, replaceFinishes)

        replaceAllowed = true
        replaceGate.complete("stale")
        runCurrent()

        assertFalse(replaceSlot.running)
        assertEquals(1, replaceAttempts)
        assertEquals(1, replaceFinishes)
        assertTrue(replaceResults.isEmpty())
    }

    @Test
    fun cancelWithReentrantCancellationHandlersMaintainsRunningAndFinishPairing() = runTest {
        // Case 1: read() finally on immediate dispatcher calls refresh() during cancel().
        val immediateScope =
            CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val immediateGate = CompletableDeferred<String>()
        var immediateFinishes = 0
        var finishObservedRunning = false
        lateinit var immediateRefreshSlot: CoalescedRead<String>
        immediateRefreshSlot =
            CoalescedRead(
                scope = immediateScope,
                canRead = { true },
                onFinish = {
                    if (immediateRefreshSlot.running) finishObservedRunning = true
                    immediateFinishes++
                },
                read = {
                    try {
                        immediateGate.await()
                    } finally {
                        immediateRefreshSlot.refresh()
                    }
                },
                onSuccess = { throw AssertionError("Unexpected success") },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )
        immediateRefreshSlot.refresh()
        assertTrue(immediateRefreshSlot.running)
        immediateRefreshSlot.cancel()
        testScheduler.runCurrent()

        assertFalse(immediateRefreshSlot.running)
        assertFalse(finishObservedRunning)
        assertEquals(1, immediateFinishes)

        // Case 2: read() finally on immediate dispatcher calls replace() during cancel().
        var replaceCalls = 0
        var replaceFinishes = 0
        var replaceFinishObservedRunning = false
        val replaceResults = mutableListOf<String>()
        val replaceFirstGate = CompletableDeferred<String>()
        lateinit var immediateReplaceSlot: CoalescedRead<String>
        immediateReplaceSlot =
            CoalescedRead(
                scope = immediateScope,
                canRead = { true },
                onFinish = {
                    if (immediateReplaceSlot.running) replaceFinishObservedRunning = true
                    replaceFinishes++
                },
                read = {
                    replaceCalls++
                    if (replaceCalls == 1) {
                        try {
                            replaceFirstGate.await()
                        } finally {
                            immediateReplaceSlot.replace()
                        }
                    } else {
                        "restarted"
                    }
                },
                onSuccess = { replaceResults += it },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )
        immediateReplaceSlot.refresh()
        immediateReplaceSlot.cancel()
        testScheduler.runCurrent()

        assertFalse(immediateReplaceSlot.running)
        assertFalse(replaceFinishObservedRunning)
        assertEquals(2, replaceCalls)
        assertEquals(1, replaceFinishes)
        assertEquals(listOf("restarted"), replaceResults)
        immediateScope.cancel()

        // Case 3: invokeOnCancellation on queued dispatcher calls refresh() during cancel().
        val queuedScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var queuedRefreshCalls = 0
        var queuedRefreshFinishes = 0
        var queuedRefreshFinishObservedRunning = false
        lateinit var queuedRefreshSlot: CoalescedRead<String>
        queuedRefreshSlot =
            CoalescedRead(
                scope = queuedScope,
                canRead = { true },
                onFinish = {
                    if (queuedRefreshSlot.running) queuedRefreshFinishObservedRunning = true
                    queuedRefreshFinishes++
                },
                read = {
                    queuedRefreshCalls++
                    suspendCancellableCoroutine { cont ->
                        cont.invokeOnCancellation { queuedRefreshSlot.refresh() }
                    }
                },
                onSuccess = { throw AssertionError("Unexpected success") },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )
        queuedRefreshSlot.refresh()
        testScheduler.runCurrent()
        queuedRefreshSlot.cancel()
        testScheduler.runCurrent()

        assertFalse(queuedRefreshSlot.running)
        assertFalse(queuedRefreshFinishObservedRunning)
        assertEquals(1, queuedRefreshCalls)
        assertEquals(1, queuedRefreshFinishes)

        // Case 4: invokeOnCancellation on queued dispatcher calls replace() during cancel().
        val queuedSecondGate = CompletableDeferred<String>()
        var queuedCalls = 0
        var queuedFinishes = 0
        var queuedFinishObservedRunning = false
        val queuedResults = mutableListOf<String>()
        lateinit var queuedSlot: CoalescedRead<String>
        queuedSlot =
            CoalescedRead(
                scope = queuedScope,
                canRead = { true },
                onFinish = {
                    if (queuedSlot.running) queuedFinishObservedRunning = true
                    queuedFinishes++
                },
                read = {
                    queuedCalls++
                    if (queuedCalls == 1) {
                        suspendCancellableCoroutine { cont ->
                            cont.invokeOnCancellation { queuedSlot.replace() }
                        }
                    } else {
                        queuedSecondGate.await()
                    }
                },
                onSuccess = { queuedResults += it },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )
        queuedSlot.refresh()
        testScheduler.runCurrent()
        queuedSlot.cancel()

        assertTrue(queuedSlot.running)
        assertFalse(queuedFinishObservedRunning)
        assertEquals(0, queuedFinishes)

        testScheduler.runCurrent()
        queuedSecondGate.complete("after-cancel")
        testScheduler.runCurrent()

        assertFalse(queuedSlot.running)
        assertFalse(queuedFinishObservedRunning)
        assertEquals(2, queuedCalls)
        assertEquals(1, queuedFinishes)
        assertEquals(listOf("after-cancel"), queuedResults)
        queuedScope.cancel()
    }

    @Test
    fun uncaughtCallbackExceptionResetsRunningClearsPendingAndAllowsNextRead() = runTest {
        val caught = mutableListOf<Throwable>()
        var runningWhenCaught: Boolean? = null
        lateinit var slot: CoalescedRead<String>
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
        var attempts = 0
        var finishes = 0
        val results = mutableListOf<String>()
        slot =
            CoalescedRead(
                scope = scope,
                canRead = { true },
                onFinish = { finishes++ },
                read = {
                    attempts++
                    if (attempts == 1) gate.await() else "recovered"
                },
                onSuccess = { value ->
                    if (value == "boom") throw IllegalStateException("callback boom")
                    results += value
                },
                onFailure = { error, _ -> throw AssertionError("Unexpected failure: $error") },
            )

        slot.refresh()
        runCurrent()
        slot.refresh()
        gate.complete("boom")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(false, runningWhenCaught)
        assertEquals(1, caught.size)
        assertEquals("callback boom", caught.single().message)
        assertEquals(1, attempts)
        assertEquals(1, finishes)

        slot.refresh()
        runCurrent()

        assertFalse(slot.running)
        assertEquals(2, attempts)
        assertEquals(2, finishes)
        assertEquals(listOf("recovered"), results)
        scope.cancel()
    }
}
