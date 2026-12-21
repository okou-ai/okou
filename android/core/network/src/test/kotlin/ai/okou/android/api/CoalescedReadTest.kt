package ai.okou.android.api

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CoalescedReadTest {
    @Test
    fun refreshCoalescesMultipleOverlappingRequestsIntoOneTrailingRead() = runTest {
        val first = CompletableDeferred<String>()
        var attempts = 0
        var finishes = 0
        val results = mutableListOf<String>()
        val slot =
            CoalescedRead(
                scope = backgroundScope,
                canRead = { true },
                read = { if (++attempts == 1) first.await() else "second" },
                onSuccess = { results += it },
                onFinish = { finishes++ },
            )

        slot.refresh()
        runCurrent()
        assertTrue(slot.running)
        assertEquals(1, attempts)

        slot.refresh()
        slot.refresh()
        runCurrent()
        assertEquals(1, attempts)

        first.complete("first")
        runCurrent()
        assertFalse(slot.running)
        assertEquals(2, attempts)
        assertEquals(2, finishes)
        assertEquals(listOf("first", "second"), results)
    }

    @Test
    fun joinAttachesToInFlightReadWithoutQueueingDuplicateRequest() = runTest {
        val gate = CompletableDeferred<String>()
        var attempts = 0
        val results = mutableListOf<String>()
        val slot =
            CoalescedRead(
                scope = backgroundScope,
                canRead = { true },
                read = {
                    attempts++
                    gate.await()
                },
                onSuccess = { results += it },
            )

        slot.join()
        runCurrent()
        slot.join()
        slot.join()
        runCurrent()
        assertEquals(1, attempts)

        gate.complete("only")
        runCurrent()
        assertFalse(slot.running)
        assertEquals(1, attempts)
        assertEquals(listOf("only"), results)
    }

    @Test
    fun replaceSupersedesActiveReadWithoutIntermediateFinishFlicker() = runTest {
        val first = CompletableDeferred<String>()
        val second = CompletableDeferred<String>()
        var starts = 0
        var finishes = 0
        var attempts = 0
        val results = mutableListOf<String>()
        val slot =
            CoalescedRead(
                scope = backgroundScope,
                canRead = { true },
                onStart = { starts++ },
                read = { if (++attempts == 1) first.await() else second.await() },
                onSuccess = { results += it },
                onFinish = { finishes++ },
            )

        slot.refresh()
        runCurrent()
        assertEquals(1, starts)
        assertEquals(0, finishes)

        // Queue a trailing read and supersede it; the retiring run must neither finish nor rerun.
        slot.refresh()
        slot.replace()
        runCurrent()
        assertEquals(2, starts)
        assertEquals(0, finishes)
        assertTrue(slot.running)

        first.complete("stale")
        runCurrent()
        assertTrue(results.isEmpty())
        assertEquals(0, finishes)

        second.complete("fresh")
        runCurrent()
        assertFalse(slot.running)
        assertEquals(1, finishes)
        assertEquals(listOf("fresh"), results)
    }

    @Test
    fun accessDeniedAndSessionFailuresStopQueuedReruns() = runTest {
        for (failure in
            listOf<Exception>(
                ApiFailure.Http(403, "FORBIDDEN", "Denied", null),
                ApiFailure.Http(401, "UNAUTHORIZED", "Expired", null),
                ApiFailure.UpdateRequired(RequiredUpdate("1.0.0")),
            )) {
            val gate = CompletableDeferred<Unit>()
            var attempts = 0
            val failures = mutableListOf<Pair<Exception, Boolean>>()
            val sessionFailures = mutableListOf<Exception>()
            val slot =
                CoalescedRead<String>(
                    scope = backgroundScope,
                    canRead = { true },
                    read = {
                        attempts++
                        gate.await()
                        throw failure
                    },
                    onSuccess = {},
                    onFailure = { error, denied -> failures += error to denied },
                    onSessionFailure = { sessionFailures += it },
                )

            slot.refresh()
            runCurrent()
            slot.refresh()
            gate.complete(Unit)
            runCurrent()

            assertEquals(1, attempts)
            assertEquals(1, failures.size)
            assertEquals(if (failure.isWorkspaceSessionFailure()) 1 else 0, sessionFailures.size)
            assertFalse(slot.running)
        }
    }

    @Test
    fun settlesOwnershipBeforeSessionFailureSoEvictionCancelsAllSlotsWithoutJobPlumbing() =
        runTest {
            var authorized = true
            val gate = CompletableDeferred<Unit>()
            var attempts = 0
            var finishes = 0
            var onFailureCalled = false
            val events = mutableListOf<String>()
            lateinit var slot: CoalescedRead<String>
            slot =
                CoalescedRead(
                    scope = backgroundScope,
                    canRead = { authorized },
                    read = {
                        attempts++
                        gate.await()
                        throw ApiFailure.Http(401, "UNAUTHORIZED", "Expired", null)
                    },
                    onSuccess = {},
                    onFailure = { _, _ -> onFailureCalled = true },
                    onSessionFailure = {
                        events += "session(running=${slot.running})"
                        // Eviction can call cancel() on every slot uniformly with no double finish.
                        slot.cancel()
                        authorized = false
                    },
                    onFinish = {
                        finishes++
                        events += "finish"
                    },
                )

            slot.refresh()
            runCurrent()
            slot.refresh()
            gate.complete(Unit)
            runCurrent()

            assertEquals(1, attempts)
            assertEquals(1, finishes)
            assertEquals(listOf("session(running=false)", "finish"), events)
            assertFalse(onFailureCalled)
            assertFalse(slot.running)
        }

    @Test
    fun cancelClearsQueuedRerunAndFiresFinishOnce() = runTest {
        val gate = CompletableDeferred<String>()
        var attempts = 0
        var finishes = 0
        val results = mutableListOf<String>()
        val slot =
            CoalescedRead(
                scope = backgroundScope,
                canRead = { true },
                read = {
                    attempts++
                    gate.await()
                },
                onSuccess = { results += it },
                onFinish = { finishes++ },
            )

        slot.refresh()
        runCurrent()
        slot.refresh()
        slot.cancel()
        gate.complete("ignored")
        runCurrent()

        assertFalse(slot.running)
        assertEquals(1, attempts)
        assertEquals(1, finishes)
        assertTrue(results.isEmpty())
    }

    @Test
    fun nullReadResultSkipsSuccessAndRunsQueuedRefresh() = runTest {
        val first = CompletableDeferred<String?>()
        var attempts = 0
        val results = mutableListOf<String>()
        val slot =
            CoalescedRead(
                scope = backgroundScope,
                canRead = { true },
                read = { if (++attempts == 1) first.await() else "confirmed" },
                onSuccess = { results += it },
            )

        slot.refresh()
        runCurrent()
        slot.refresh()
        first.complete(null)
        runCurrent()

        assertEquals(2, attempts)
        assertEquals(listOf("confirmed"), results)
    }

    @Test
    fun authorizationLostPredicateCoversSessionAndAccessDenialFailuresOnly() {
        assertTrue(ApiFailure.Unauthenticated().isAuthorizationLostFailure())
        assertTrue(ApiFailure.Http(401, null, null, null).isAuthorizationLostFailure())
        assertTrue(ApiFailure.Http(403, null, null, null).isAuthorizationLostFailure())
        assertTrue(ApiFailure.UpdateRequired(RequiredUpdate("1.0.0")).isAuthorizationLostFailure())
        assertFalse(ApiFailure.Http(404, null, null, null).isAuthorizationLostFailure())
        assertFalse(ApiFailure.Http(500, null, null, null).isAuthorizationLostFailure())
    }

    @Test
    fun reentrantRefreshInOnSuccessPreservesReplacementReadQueuedRerun() = runTest {
        val second = CompletableDeferred<String>()
        var attempts = 0
        val results = mutableListOf<String>()
        lateinit var slot: CoalescedRead<String>
        slot =
            CoalescedRead(
                scope = backgroundScope,
                canRead = { true },
                read = {
                    when (++attempts) {
                        1 -> "first"
                        2 -> second.await()
                        else -> "third"
                    }
                },
                onSuccess = { value ->
                    results += value
                    if (value == "first") {
                        // Start a replacement read synchronously and queue a trailing refresh on
                        // it.
                        slot.refresh()
                        slot.refresh()
                    }
                },
            )

        slot.refresh()
        runCurrent()
        assertEquals(2, attempts)
        assertTrue(slot.running)

        second.complete("second")
        runCurrent()
        assertFalse(slot.running)
        assertEquals(3, attempts)
        assertEquals(listOf("first", "second", "third"), results)
    }

    @Test
    fun overlappingRefreshPlusSingleReentrantRefreshDoesNotLeakPendingIntoThirdRead() = runTest {
        val first = CompletableDeferred<String>()
        val second = CompletableDeferred<String>()
        var attempts = 0
        val results = mutableListOf<String>()
        lateinit var slot: CoalescedRead<String>
        slot =
            CoalescedRead(
                scope = backgroundScope,
                canRead = { true },
                read = {
                    when (++attempts) {
                        1 -> first.await()
                        2 -> second.await()
                        else -> "spurious"
                    }
                },
                onSuccess = { value ->
                    results += value
                    if (value == "first") slot.refresh()
                },
            )

        slot.refresh()
        runCurrent()
        // Queue pending=true on Read #1, then trigger a single re-entrant refresh inside onSuccess.
        slot.refresh()
        first.complete("first")
        runCurrent()
        assertEquals(2, attempts)
        assertTrue(slot.running)

        second.complete("second")
        runCurrent()
        assertFalse(slot.running)
        assertEquals(2, attempts)
        assertEquals(listOf("first", "second"), results)
    }

    @Test
    fun refreshStartedInsideOnFinishDoesNotDoubleLaunchOrClobberQueuedRerun() = runTest {
        val first = CompletableDeferred<String>()
        val second = CompletableDeferred<String>()
        var attempts = 0
        var activeCount = 0
        var maxConcurrent = 0
        val results = mutableListOf<String>()
        lateinit var slot: CoalescedRead<String>
        slot =
            CoalescedRead(
                scope = backgroundScope,
                canRead = { true },
                read = {
                    val attempt = ++attempts
                    activeCount++
                    if (activeCount > maxConcurrent) maxConcurrent = activeCount
                    try {
                        when (attempt) {
                            1 -> first.await()
                            2 -> second.await()
                            else -> "third"
                        }
                    } finally {
                        activeCount--
                    }
                },
                onSuccess = { results += it },
                onFinish = {
                    if (attempts == 1) {
                        slot.refresh()
                        slot.refresh()
                    }
                },
            )

        slot.refresh()
        runCurrent()
        slot.refresh()
        first.complete("first")
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(1, maxConcurrent)
        assertTrue(slot.running)

        second.complete("second")
        runCurrent()
        assertFalse(slot.running)
        assertEquals(3, attempts)
        assertEquals(1, maxConcurrent)
        assertEquals(listOf("first", "second", "third"), results)
    }

    @Test
    fun synchronousReentrantCompletionOnImmediateDispatcherDoesNotDoubleFireFinish() = runTest {
        val immediateScope =
            CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            var attempts = 0
            var finishes = 0
            val results = mutableListOf<String>()
            lateinit var slot: CoalescedRead<String>
            slot =
                CoalescedRead(
                    scope = immediateScope,
                    canRead = { true },
                    read = { if (++attempts == 1) "first" else null },
                    onSuccess = { value ->
                        results += value
                        if (value == "first") slot.refresh()
                    },
                    onFinish = { finishes++ },
                )

            slot.refresh()
            assertFalse(slot.running)
            assertEquals(2, attempts)
            assertEquals(1, finishes)
            assertEquals(listOf("first"), results)
        } finally {
            immediateScope.cancel()
        }
    }

    @Test
    fun cancelledScopeDoesNotLeaveSlotRunning() = runTest {
        val cancelledScope =
            CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        cancelledScope.cancel()
        var attempts = 0
        val slot =
            CoalescedRead(
                scope = cancelledScope,
                canRead = { true },
                read = {
                    attempts++
                    "never"
                },
                onSuccess = {},
            )

        slot.refresh()
        assertFalse(slot.running)
        assertEquals(0, attempts)
    }

    @Test
    fun reentrantRefreshInsideOnSessionFailureSuppressesStaleOnFailure() = runTest {
        val second = CompletableDeferred<String>()
        var attempts = 0
        var finishes = 0
        val failures = mutableListOf<Exception>()
        val results = mutableListOf<String>()
        lateinit var slot: CoalescedRead<String>
        slot =
            CoalescedRead(
                scope = backgroundScope,
                canRead = { true },
                read = {
                    if (++attempts == 1) {
                        throw ApiFailure.Http(401, "UNAUTHORIZED", "Expired", null)
                    } else {
                        second.await()
                    }
                },
                onSuccess = { results += it },
                onFailure = { error, _ -> failures += error },
                onSessionFailure = { slot.refresh() },
                onFinish = { finishes++ },
            )

        slot.refresh()
        runCurrent()
        assertEquals(2, attempts)
        assertTrue(slot.running)
        assertTrue(failures.isEmpty())
        assertEquals(0, finishes)

        second.complete("recovered")
        runCurrent()
        assertFalse(slot.running)
        assertTrue(failures.isEmpty())
        assertEquals(1, finishes)
        assertEquals(listOf("recovered"), results)
    }

    @Test
    fun scopeCancelledInOnStartOrOnSessionFailureSkipsReadAndOnFailure() = runTest {
        val startScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        var startReads = 0
        var startFinishes = 0
        val startSlot =
            CoalescedRead<String>(
                scope = startScope,
                canRead = { true },
                onStart = { startScope.cancel() },
                read = {
                    startReads++
                    "never"
                },
                onSuccess = {},
                onFinish = { startFinishes++ },
            )
        startSlot.refresh()
        assertFalse(startSlot.running)
        assertEquals(0, startReads)
        assertEquals(1, startFinishes)

        val sessionScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        var sessionFailures = 0
        var sessionFinishes = 0
        val sessionSlot =
            CoalescedRead<String>(
                scope = sessionScope,
                canRead = { true },
                read = { throw ApiFailure.Http(401, "UNAUTHORIZED", "Expired", null) },
                onSuccess = {},
                onFailure = { _, _ -> sessionFailures++ },
                onSessionFailure = { sessionScope.cancel() },
                onFinish = { sessionFinishes++ },
            )
        sessionSlot.refresh()
        assertFalse(sessionSlot.running)
        assertEquals(0, sessionFailures)
        assertEquals(1, sessionFinishes)
    }

    @Test
    fun transientFailureWithQueuedRefreshSuppressesPrematureOnFailure() = runTest {
        val recoveredGate = CompletableDeferred<Unit>()
        var recoveredAttempts = 0
        val recoveredFailures = mutableListOf<Exception>()
        val recoveredResults = mutableListOf<String>()
        val recoveredSlot =
            CoalescedRead(
                scope = backgroundScope,
                canRead = { true },
                read = {
                    if (++recoveredAttempts == 1) {
                        recoveredGate.await()
                        throw ApiFailure.Http(400, "BAD_REQUEST", "Transient", null)
                    } else {
                        "recovered"
                    }
                },
                onSuccess = { recoveredResults += it },
                onFailure = { error, _ -> recoveredFailures += error },
            )

        recoveredSlot.refresh()
        runCurrent()
        recoveredSlot.refresh()
        recoveredGate.complete(Unit)
        runCurrent()
        assertEquals(2, recoveredAttempts)
        assertTrue(recoveredFailures.isEmpty())
        assertEquals(listOf("recovered"), recoveredResults)

        val terminalGate = CompletableDeferred<Unit>()
        var terminalAttempts = 0
        val terminalFailures = mutableListOf<String>()
        val terminalSlot =
            CoalescedRead<String>(
                scope = backgroundScope,
                canRead = { true },
                read = {
                    if (++terminalAttempts == 1) {
                        terminalGate.await()
                        throw ApiFailure.Http(400, "FIRST", "First failure", null)
                    } else {
                        throw ApiFailure.Http(400, "SECOND", "Terminal failure", null)
                    }
                },
                onSuccess = {},
                onFailure = { error, _ -> terminalFailures += (error as ApiFailure.Http).code!! },
            )

        terminalSlot.refresh()
        runCurrent()
        terminalSlot.refresh()
        terminalGate.complete(Unit)
        runCurrent()
        assertEquals(2, terminalAttempts)
        assertEquals(listOf("SECOND"), terminalFailures)
        assertFalse(terminalSlot.running)
    }
}
