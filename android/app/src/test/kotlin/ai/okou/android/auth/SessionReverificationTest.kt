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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionReverificationTest {
    private val session = NativeSession("user-a", "session-a", "org-a", active = true)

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
    fun verifySharesActiveChallengeAcrossConcurrentCallers() = runTest {
        val auth = TestAuthentication()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var attempts = 0
        auth.reverifyAction = { expected ->
            assertEquals(session, expected)
            attempts++
            if (attempts == 1) {
                started.complete(Unit)
                gate.await()
            }
        }
        val reverification = SessionReverification(backgroundScope)

        val first = async { reverification.verify(auth, session) }
        val second = async { reverification.verify(auth, session) }
        runCurrent()
        started.await()
        assertEquals(1, attempts)

        gate.complete(Unit)
        first.await()
        second.await()
        assertEquals(1, attempts)

        reverification.verify(auth, session)
        assertEquals(2, attempts)
    }

    @Test
    fun cancellingOneWaiterLeavesSharedChallengeRunningForSibling() = runTest {
        val auth = TestAuthentication()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var cancelledUnderlying = false
        auth.reverifyAction = {
            started.complete(Unit)
            try {
                gate.await()
            } catch (cancelled: CancellationException) {
                cancelledUnderlying = true
                throw cancelled
            }
        }
        val reverification = SessionReverification(backgroundScope)

        val first = async { reverification.verify(auth, session) }
        val second = async { reverification.verify(auth, session) }
        runCurrent()
        started.await()

        first.cancelAndJoin()
        runCurrent()
        assertFalse(cancelledUnderlying)
        assertFalse(second.isCompleted)

        gate.complete(Unit)
        second.await()
        assertFalse(cancelledUnderlying)
    }

    @Test
    fun cancellingAllWaitersCancelsUnderlyingReverification() = runTest {
        val auth = TestAuthentication()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var cancelledUnderlying = false
        var attempts = 0
        auth.reverifyAction = {
            attempts++
            if (attempts == 1) {
                started.complete(Unit)
                try {
                    gate.await()
                } catch (cancelled: CancellationException) {
                    cancelledUnderlying = true
                    throw cancelled
                }
            }
        }
        val reverification = SessionReverification(backgroundScope)

        val first = async { reverification.verify(auth, session) }
        val second = async { reverification.verify(auth, session) }
        runCurrent()
        started.await()

        first.cancelAndJoin()
        second.cancelAndJoin()
        runCurrent()
        assertTrue(cancelledUnderlying)

        reverification.verify(auth, session)
        assertEquals(2, attempts)
    }

    @Test
    fun cancelledReverificationPropagatesCancellationToAllWaitersAndAllowsRetry() = runTest {
        val auth = TestAuthentication()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var attempts = 0
        auth.reverifyAction = {
            attempts++
            if (attempts == 1) {
                started.complete(Unit)
                gate.await()
                throw CancellationException("Session reverification cancelled")
            }
        }
        val reverification = SessionReverification(backgroundScope)

        val first = async {
            runCatching { reverification.verify(auth, session) }.exceptionOrNull()
        }
        val second = async {
            runCatching { reverification.verify(auth, session) }.exceptionOrNull()
        }
        runCurrent()
        started.await()

        gate.complete(Unit)
        assertTrue(first.await() is CancellationException)
        assertTrue(second.await() is CancellationException)

        reverification.verify(auth, session)
        assertEquals(2, attempts)
    }

    @Test
    fun failedReverificationPropagatesFailureToAllWaitersWithoutCancellingScope() = runTest {
        val auth = TestAuthentication()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val failure = ApiFailure.Network(IOException("offline"))
        var attempts = 0
        auth.reverifyAction = {
            attempts++
            if (attempts == 1) {
                started.complete(Unit)
                gate.await()
                throw failure
            }
        }
        val coordinatorScope =
            CoroutineScope(
                Job(backgroundScope.coroutineContext.job) + StandardTestDispatcher(testScheduler),
            )
        val reverification = SessionReverification(coordinatorScope)

        val first = async {
            runCatching { reverification.verify(auth, session) }.exceptionOrNull()
        }
        val second = async {
            runCatching { reverification.verify(auth, session) }.exceptionOrNull()
        }
        runCurrent()
        started.await()

        gate.complete(Unit)
        assertSame(failure, first.await())
        assertSame(failure, second.await())
        assertTrue(coordinatorScope.isActive)

        reverification.verify(auth, session)
        assertEquals(2, attempts)
    }
}
