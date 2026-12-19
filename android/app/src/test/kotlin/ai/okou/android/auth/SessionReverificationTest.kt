@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.api.ApiFailure
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.ui.reverification.ReverificationCancellationException
import com.clerk.ui.reverification.ReverificationResult
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
        assertEquals(
            ReverificationOutcome.Verified,
            classifyClerkReverificationResult(ClerkResult.success(ReverificationResult())),
        )
        val cancelled =
            ReverificationCancellationException::class.java.getDeclaredConstructor().newInstance()
        assertEquals(
            ReverificationOutcome.Cancelled,
            classifyClerkReverificationResult(
                ClerkResult.Failure(error = null, throwable = cancelled),
            ),
        )
        assertEquals(
            ReverificationOutcome.Unavailable,
            classifyClerkReverificationResult(
                ClerkResult.Failure(error = null, throwable = IllegalStateException("background")),
            ),
        )
        val io = IOException("offline")
        val network =
            classifyClerkReverificationResult(ClerkResult.Failure(error = null, throwable = io))
                as ReverificationOutcome.NetworkFailure
        assertSame(io, network.cause)
        val other = IllegalArgumentException("invalid")
        val failed =
            classifyClerkReverificationResult(ClerkResult.Failure(error = null, throwable = other))
                as ReverificationOutcome.Failed
        assertSame(other, failed.cause)
        assertEquals(
            ReverificationOutcome.Failed(null),
            classifyClerkReverificationResult(ClerkResult.Failure(error = null, throwable = null)),
        )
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
