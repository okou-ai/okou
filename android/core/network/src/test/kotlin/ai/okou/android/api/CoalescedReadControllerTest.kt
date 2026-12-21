package ai.okou.android.api

import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CoalescedReadControllerTest {
    @Test
    fun isAuthorizationLostFailureMatchesSessionAndAccessDenialsOnly() {
        assertTrue(ApiFailure.Unauthenticated().isAuthorizationLostFailure())
        assertTrue(ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")).isAuthorizationLostFailure())
        assertTrue(ApiFailure.Http(401, null, null, null).isAuthorizationLostFailure())
        assertTrue(ApiFailure.Http(403, null, null, null).isAuthorizationLostFailure())
        assertFalse(ApiFailure.Http(400, null, null, null).isAuthorizationLostFailure())
        assertFalse(ApiFailure.Http(404, null, null, null).isAuthorizationLostFailure())
        assertFalse(ApiFailure.Http(500, null, null, null).isAuthorizationLostFailure())
        assertFalse(ApiFailure.Network(ConnectException()).isAuthorizationLostFailure())
    }

    @Test
    fun invalidateCoalescesMultipleOverlappingRequestsIntoSingleTrailingRead() = runTest {
        val gate = CompletableDeferred<String>()
        val results = mutableListOf<String>()
        var finishes = 0
        var calls = 0
        val controller = CoalescedReadController(this, { true }, onFinish = { finishes++ })

        fun load(tag: String) {
            controller.start(
                read = {
                    val attempt = ++calls
                    if (attempt == 1) gate.await() else "$tag-$attempt"
                },
                onSuccess = { results += it },
            )
        }

        controller.invalidate { load("first") }
        runCurrent()
        assertTrue(controller.running)
        assertEquals(1, calls)

        controller.invalidate { load("dropped") }
        controller.invalidate { load("latest") }
        runCurrent()
        assertEquals(1, calls)

        gate.complete("first-1")
        runCurrent()
        assertFalse(controller.running)
        assertEquals(2, calls)
        assertEquals(listOf("first-1", "latest-2"), results)
        assertEquals(2, finishes)
    }

    @Test
    fun accessDenialAndForbiddenAndNotFoundClearQueuedRerun() = runTest {
        // Default 403 -> onFailure(denied = true) clears pending rerun.
        run {
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            val failures = mutableListOf<Boolean>()
            val controller = CoalescedReadController(this, { true })

            fun load() {
                controller.start(
                    read = {
                        calls++
                        gate.await()
                        throw ApiFailure.Http(403, null, null, null)
                    },
                    onSuccess = { error("unexpected success") },
                    onFailure = { _, denied -> failures += denied },
                )
            }

            controller.invalidate(::load)
            runCurrent()
            controller.invalidate(::load)
            gate.complete(Unit)
            runCurrent()

            assertEquals(1, calls)
            assertEquals(listOf(true), failures)
            assertFalse(controller.running)
        }

        // Dedicated onForbidden and onNotFound callbacks skip onSessionFailure and clear pending.
        for (status in listOf(403, 404)) {
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            var sessionFailures = 0
            var handled = 0
            val controller =
                CoalescedReadController(this, { true }, onSessionFailure = { sessionFailures++ })

            fun load() {
                controller.start(
                    read = {
                        calls++
                        gate.await()
                        throw ApiFailure.Http(status, null, null, null)
                    },
                    onSuccess = { error("unexpected success") },
                    onForbidden = if (status == 403) ({ handled++ }) else null,
                    onNotFound = if (status == 404) ({ handled++ }) else null,
                )
            }

            controller.invalidate(::load)
            runCurrent()
            controller.invalidate(::load)
            gate.complete(Unit)
            runCurrent()

            assertEquals(1, calls)
            assertEquals(1, handled)
            assertEquals(0, sessionFailures)
        }
    }

    @Test
    fun sessionFailureRetiringCanReadFencesOnFailureAndQueuedRerun() = runTest {
        val gate = CompletableDeferred<Unit>()
        var authorized = true
        var calls = 0
        var failures = 0
        var finishes = 0
        var observedCallerWasCurrent = false
        var observedCaller: Job? = null
        lateinit var controller: CoalescedReadController
        controller =
            CoalescedReadController(
                scope = this,
                canRead = { authorized },
                onSessionFailure = { _, callerJob ->
                    observedCaller = callerJob
                    observedCallerWasCurrent = controller.isCurrent(callerJob)
                    authorized = false
                },
                onFinish = { finishes++ },
            )

        fun load() {
            controller.start(
                read = {
                    calls++
                    gate.await()
                    throw ApiFailure.Http(401, null, null, null)
                },
                onSuccess = { error("unexpected success") },
                onFailure = { _, _ -> failures++ },
            )
        }

        controller.invalidate(::load)
        runCurrent()
        controller.invalidate(::load)
        gate.complete(Unit)
        runCurrent()

        assertNotNull(observedCaller)
        assertTrue(observedCallerWasCurrent)
        assertEquals(1, calls)
        assertEquals(0, failures)
        assertEquals(1, finishes)
        assertFalse(controller.running)
    }

    @Test
    fun supersedeReplacesInFlightReadWithoutTransientOnFinishFlicker() = runTest {
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<String>()
        val results = mutableListOf<String>()
        var failures = 0
        var finishes = 0
        val controller = CoalescedReadController(this, { true }, onFinish = { finishes++ })

        controller.start<String>(
            read = {
                withContext(NonCancellable) { firstGate.await() }
                throw ApiFailure.Http(403, null, null, null)
            },
            onSuccess = { results += it },
            onFailure = { _, _ -> failures++ },
        )
        runCurrent()
        assertTrue(controller.running)
        assertEquals(0, finishes)

        controller.start(
            read = { secondGate.await() },
            onSuccess = { results += it },
            onFailure = { _, _ -> failures++ },
            supersede = true,
        )
        assertTrue(controller.running)
        assertEquals(0, finishes)

        firstGate.complete(Unit)
        runCurrent()
        assertEquals(0, failures)
        assertEquals(0, finishes)

        secondGate.complete("replacement")
        runCurrent()
        assertFalse(controller.running)
        assertEquals(listOf("replacement"), results)
        assertEquals(0, failures)
        assertEquals(1, finishes)
    }

    @Test
    fun cancelUnlessKeepsMatchingCallerActiveWhileClearingPendingAndCancelsOther() = runTest {
        val gate = CompletableDeferred<String>()
        val results = mutableListOf<String>()
        var calls = 0
        var finishes = 0
        var activeCaller: Job? = null
        lateinit var controller: CoalescedReadController
        controller =
            CoalescedReadController(
                scope = this,
                canRead = { true },
                onSessionFailure = { _, _ -> },
                onFinish = { finishes++ },
            )

        fun load() {
            controller.start(
                read = {
                    val attempt = ++calls
                    activeCaller = kotlin.coroutines.coroutineContext[Job]
                    if (attempt == 1) gate.await() else "second"
                },
                onSuccess = { results += it },
            )
        }

        controller.invalidate(::load)
        runCurrent()
        controller.invalidate(::load)
        assertTrue(controller.isCurrent(activeCaller))

        // cancelUnless(activeCaller) clears pending without cancelling the active read.
        controller.cancelUnless(activeCaller)
        assertTrue(controller.running)
        assertEquals(0, finishes)

        gate.complete("first")
        runCurrent()
        assertEquals(1, calls)
        assertEquals(listOf("first"), results)
        assertEquals(1, finishes)

        // cancelUnless(null) cancels an active read and invokes onFinish synchronously.
        val secondGate = CompletableDeferred<String>()
        controller.start(read = { secondGate.await() }, onSuccess = { results += it })
        runCurrent()
        assertTrue(controller.running)
        controller.cancelUnless(null)
        assertFalse(controller.running)
        assertEquals(2, finishes)
        secondGate.complete("late")
        runCurrent()
        assertEquals(listOf("first"), results)
    }
}
