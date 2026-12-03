package ai.okou.android.artifacts

import ai.okou.android.api.HttpRejection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ArtifactRetryTest {
    @Test
    fun transportRetryAfterUsesTheSharedBudget() = runTest {
        val failure = HttpRejection(503, retryAfter = "1", envelope = null)
        val remainingByAttempt = mutableListOf<Int>()
        val result = launch {
            val error = runCatching {
                retryArtifactOperation { remaining ->
                    remainingByAttempt += remaining
                    throw failure
                }
            }
                .exceptionOrNull()
            assertSame(failure, error)
        }
        runCurrent()
        assertEquals(listOf(2), remainingByAttempt)

        repeat(2) { retries ->
            advanceTimeBy(999)
            assertEquals(1 + retries, remainingByAttempt.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2 + retries, remainingByAttempt.size)
        }
        result.join()
        assertEquals(listOf(2, 1, 0), remainingByAttempt)
    }

    @Test
    fun invalidationDuringBackoffPreventsRedispatch() = runTest {
        val failure = HttpRejection(503, retryAfter = "1", envelope = null)
        var current = true
        var attempts = 0
        val result = launch {
            val error = runCatching {
                retryArtifactOperation(canRetry = { current }) {
                    attempts++
                    throw failure
                }
            }
                .exceptionOrNull()
            assertSame(failure, error)
        }
        runCurrent()
        assertEquals(1, attempts)

        advanceTimeBy(500)
        current = false
        result.join()
        assertEquals(1, attempts)
    }

    @Test
    fun cancellationDuringBackoffPreventsRedispatch() = runTest {
        val failure = HttpRejection(503, retryAfter = "1", envelope = null)
        var attempts = 0
        val result = launch {
            retryArtifactOperation {
                attempts++
                throw failure
            }
        }
        runCurrent()
        assertEquals(1, attempts)

        result.cancel()
        advanceTimeBy(1000)
        result.join()
        assertEquals(1, attempts)
    }
}
