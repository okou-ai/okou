@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.api.ApiFailure
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.ui.reverification.ReverificationCancellationException
import com.clerk.ui.reverification.ReverificationResult
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class SessionReverificationTest {
    private val session = NativeSession("user-a", "session-a", "org-a", active = true)

    private inner class ReverifyHarness(
        val auth: TestAuthentication,
        val started: CompletableDeferred<Unit>,
        val gate: CompletableDeferred<Unit>,
        val reverification: SessionReverification,
        val scope: CoroutineScope,
    ) {
        var attempts = 0
        var cancelledUnderlying = false

        suspend fun verify() = reverification.verify(auth, session)
    }

    private fun reverifyTest(
        coordinatorScope: (TestScope.() -> CoroutineScope)? = null,
        afterGate: suspend () -> Unit = {},
        block: suspend TestScope.(ReverifyHarness) -> Unit,
    ) = runTest {
        val auth = TestAuthentication()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val scope = coordinatorScope?.invoke(this) ?: backgroundScope
        val harness = ReverifyHarness(auth, started, gate, SessionReverification(scope), scope)
        auth.reverifyAction = { expected ->
            assertEquals(session, expected)
            harness.attempts++
            if (harness.attempts == 1) {
                started.complete(Unit)
                try {
                    gate.await()
                } catch (cancelled: CancellationException) {
                    harness.cancelledUnderlying = true
                    throw cancelled
                }
                afterGate()
            }
        }
        block(harness)
    }

    private suspend fun <T> TestScope.startPair(
        harness: ReverifyHarness,
        action: suspend ReverifyHarness.() -> T,
    ): Pair<Deferred<T>, Deferred<T>> {
        val first = async { harness.action() }
        val second = async { harness.action() }
        runCurrent()
        harness.started.await()
        return first to second
    }

    @Test
    fun classifyClerkReverificationResultMapsOutcomes() {
        val actual = classifyClerkReverificationResult(ClerkResult.success(ReverificationResult()))
        assertEquals(ReverificationOutcome.Verified, actual)
        val cancelled =
            ReverificationCancellationException::class.java.getDeclaredConstructor().newInstance()
        fun failure(cause: Throwable?) =
            classifyClerkReverificationResult(ClerkResult.Failure(error = null, throwable = cause))

        assertEquals(ReverificationOutcome.Cancelled, failure(cancelled))
        val background = IllegalStateException("background")
        assertEquals(ReverificationOutcome.Unavailable, failure(background))
        val io = IOException("offline")
        assertSame(io, (failure(io) as ReverificationOutcome.NetworkFailure).cause)
        val other = IllegalArgumentException("invalid")
        assertSame(other, (failure(other) as ReverificationOutcome.Failed).cause)
        assertEquals(ReverificationOutcome.Failed(null), failure(null))
    }

    @Test
    fun verifySharesActiveChallengeAcrossConcurrentCallers() = reverifyTest { h ->
        val (first, second) = startPair(h) { verify() }
        assertEquals(1, h.attempts)

        h.gate.complete(Unit)
        first.await()
        second.await()
        assertEquals(1, h.attempts)

        h.verify()
        assertEquals(2, h.attempts)
    }

    @Test
    fun cancellingOneWaiterLeavesSharedChallengeRunningForSibling() = reverifyTest { h ->
        val (first, second) = startPair(h) { verify() }

        first.cancelAndJoin()
        runCurrent()
        assertFalse(h.cancelledUnderlying)
        assertFalse(second.isCompleted)

        h.gate.complete(Unit)
        second.await()
        assertFalse(h.cancelledUnderlying)
    }

    @Test
    fun cancellingAllWaitersCancelsUnderlyingReverification() = reverifyTest { h ->
        val (first, second) = startPair(h) { verify() }

        first.cancelAndJoin()
        second.cancelAndJoin()
        runCurrent()
        assertTrue(h.cancelledUnderlying)

        h.verify()
        assertEquals(2, h.attempts)
    }

    @Test
    fun cancelledReverificationPropagatesCancellationToAllWaitersAndAllowsRetry() =
        reverifyTest(
            afterGate = { throw CancellationException("Session reverification cancelled") },
        ) { h ->
            val (first, second) = startPair(h) { runCatching { verify() }.exceptionOrNull() }

            h.gate.complete(Unit)
            assertTrue(first.await() is CancellationException)
            assertTrue(second.await() is CancellationException)

            h.verify()
            assertEquals(2, h.attempts)
        }

    @Test
    fun failedReverificationPropagatesFailureToAllWaitersWithoutCancellingScope() {
        val failure = ApiFailure.Network(IOException("offline"))
        reverifyTest(
            coordinatorScope = {
                CoroutineScope(
                    Job(backgroundScope.coroutineContext.job) +
                        StandardTestDispatcher(testScheduler),
                )
            },
            afterGate = { throw failure },
        ) { h ->
            val (first, second) = startPair(h) { runCatching { verify() }.exceptionOrNull() }

            h.gate.complete(Unit)
            assertSame(failure, first.await())
            assertSame(failure, second.await())
            assertTrue(h.scope.isActive)

            h.verify()
            assertEquals(2, h.attempts)
        }
    }
}
