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
