package ai.okou.android.artifacts

import ai.okou.android.api.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ArtifactOperationRetryTest {
    @Test
    fun retryBoundedReadWithRemainingCountsDownAndHonorsRetryAfter() = runTest {
        val observedRemaining = mutableListOf<Int>()
        val times = mutableListOf<Long>()
        val result = async {
            retryArtifactOperation { remainingRetries ->
                observedRemaining += remainingRetries
                times += testScheduler.currentTime
                when (observedRemaining.size) {
                    1 -> throw HttpRejection(429, "1", null)
                    2 -> throw httpError(503)
                    else -> "ok"
                }
            }
        }
        runCurrent()
        assertEquals(listOf(2), observedRemaining)
        advanceTimeBy(999)
        runCurrent()
        assertEquals(listOf(2), observedRemaining)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(2, 1), observedRemaining)
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals("ok", result.await())
        assertEquals(listOf(2, 1, 0), observedRemaining)
        assertEquals(listOf(0L, 1_000L, 4_000L), times)
    }

    @Test
    fun retryArtifactOperationPreservesOriginalErrorWhenCanRetryBecomesFalse() = runTest {
        var allowRetry = true
        var attempts = 0
        val job = async {
            runCatching {
                retryArtifactOperation(canRetry = { allowRetry }) {
                    attempts++
                    throw IOException("transient")
                }
            }
        }
        runCurrent()
        assertEquals(1, attempts)
        allowRetry = false
        advanceTimeBy(3_000)
        runCurrent()
        val failure = job.await().exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("transient", failure?.message)
        assertEquals(1, attempts)
    }

    @Test
    fun retryArtifactOperationCancellationDuringBackoffPreventsRedispatch() = runTest {
        val failure = HttpRejection(503, retryAfter = "1", envelope = null)
        var attempts = 0
        val job = launch {
            retryArtifactOperation {
                attempts++
                throw failure
            }
        }
        runCurrent()
        assertEquals(1, attempts)

        job.cancel()
        advanceTimeBy(1_000)
        job.join()
        assertEquals(1, attempts)
    }
}
