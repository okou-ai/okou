package ai.okou.android.api

import ai.okou.android.advanceAndRun
import ai.okou.android.artifacts.retryArtifactOperation
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BoundedReadRetryTest {
    private suspend fun <T> retryForeground(
        foreground: MutableStateFlow<Boolean>,
        read: suspend () -> T,
    ): T? =
        retryContinuousForegroundRead(
            canRead = { true },
            foreground = foreground,
            onFailure = { _, retryable -> retryable },
            read = read,
        )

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
        advanceAndRun(999)
        assertEquals(listOf(2), observedRemaining)
        advanceAndRun(1)
        assertEquals(listOf(2, 1), observedRemaining)
        advanceAndRun(3_000)
        assertEquals("ok", result.await())
        assertEquals(listOf(2, 1, 0), observedRemaining)
        assertEquals(listOf(0L, 1_000L, 4_000L), times)
    }

    @Test
    fun interruptibleRetryWaitAdvancesImmediatelyWithoutWaitingForTimeout() = runTest {
        val wait = InterruptibleRetryWait()
        var waiting = false
        val job = async {
            wait.await(10_000L) { waiting = true }
            testScheduler.currentTime
        }
        runCurrent()
        assertTrue(waiting)
        advanceTimeBy(500)
        assertTrue(wait.advance())
        assertFalse(wait.advance())
        assertEquals(500L, job.await())
    }

    @Test
    fun retryContinuousForegroundReadUsesThreeToFortyEightSecondBackoffAndPreservesStepAfterRetryAfter() =
        runTest {
            val foreground = MutableStateFlow(true)
            val times = mutableListOf<Long>()
            val result = async {
                retryForeground(foreground) {
                    times += testScheduler.currentTime
                    when (times.size) {
                        1 -> throw httpError(429, retryAfter = 1)
                        in 2..8 -> throw httpError(503)
                        else -> "ready"
                    }
                }
            }
            runCurrent()
            // 1s (Retry-After, does not advance backoff), then 3, 3, 6, 12, 24, 48, 48s.
            val expectedWaits =
                listOf(1_000L, 3_000L, 3_000L, 6_000L, 12_000L, 24_000L, 48_000L, 48_000L)
            var elapsed = 0L
            for ((index, wait) in expectedWaits.withIndex()) {
                advanceAndRun(wait - 1)
                assertEquals(index + 1, times.size)
                advanceAndRun(1)
                elapsed += wait
                assertEquals(index + 2, times.size)
                assertEquals(elapsed, times.last())
            }
            assertEquals("ready", result.await())
        }

    @Test
    fun retryContinuousForegroundReadHonorsRetryAfterAcrossBackgroundTransitionAndResetsBackoff() =
        runTest {
            val foreground = MutableStateFlow(true)
            val times = mutableListOf<Long>()
            val result = async {
                retryForeground(foreground) {
                    times += testScheduler.currentTime
                    when (times.size) {
                        1,
                        2 -> throw httpError(503)
                        3 -> throw httpError(429, retryAfter = 5)
                        4 -> throw httpError(503)
                        else -> "done"
                    }
                }
            }
            runCurrent()
            // Advance exponential backoff past 3s, 3s so the next normal wait would be 6s.
            advanceAndRun(6_000)
            assertEquals(listOf(0L, 3_000L, 6_000L), times)

            // Background during the 5s Retry-After, then return before 5s elapses:
            // Retry-After is still honored until t=11_000ms, and backoff resets to 3s afterward.
            advanceTimeBy(1_000)
            foreground.value = false
            runCurrent()
            advanceTimeBy(1_000)
            foreground.value = true
            runCurrent()
            assertEquals(3, times.size)

            advanceAndRun(2_999)
            assertEquals(3, times.size)
            advanceAndRun(1)
            assertEquals(listOf(0L, 3_000L, 6_000L, 11_000L), times)

            // Backoff was reset to 3s (not 6s).
            advanceAndRun(3_000)
            assertEquals("done", result.await())
            assertEquals(listOf(0L, 3_000L, 6_000L, 11_000L, 14_000L), times)
        }

    @Test
    fun retryContinuousForegroundReadStopsOnNonRetryableErrorAndWaitsWhenBackgroundedPastRetryAfter() =
        runTest {
            val foreground = MutableStateFlow(true)
            var attempts = 0
            val stopped =
                retryForeground(foreground) {
                    attempts++
                    throw httpError(400)
                }
            assertNull(stopped)
            assertEquals(1, attempts)

            var bgAttempts = 0
            val resumed = async {
                retryForeground(foreground) {
                    if (++bgAttempts == 1) throw httpError(429, retryAfter = 2)
                    "resumed"
                }
            }
            runCurrent()
            assertEquals(1, bgAttempts)
            foreground.value = false
            runCurrent()
            advanceAndRun(10_000)
            assertEquals(1, bgAttempts)
            foreground.value = true
            runCurrent()
            assertEquals("resumed", resumed.await())
            assertEquals(2, bgAttempts)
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
        advanceAndRun(3_000)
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

    @Test
    fun boundedTransportRetryDelayMillisRejectsPermanentAndSizeErrorsAndFallsBackOnInvalidHeader() {
        assertNull(HttpRejection(400, null, null).boundedTransportRetryDelayMillis(0))
        assertNull(ResponseLimitExceeded().boundedTransportRetryDelayMillis(0))
        assertEquals(1_000L, HttpRejection(429, "1", null).boundedTransportRetryDelayMillis(0))
        assertEquals(3_000L, HttpRejection(503, "-1", null).boundedTransportRetryDelayMillis(1))
        assertEquals(3_000L, IOException("timeout").boundedTransportRetryDelayMillis(0))
        assertNull(IOException("timeout").boundedTransportRetryDelayMillis(2))
    }

    @Test
    fun readWithBoundedRetryHonorsRetryAfterAndCancelsWhenCanReadBecomesFalse() = runTest {
        val attempts = mutableListOf<Long>()
        var canRead = true
        val job = async {
            runCatching {
                readWithBoundedRetry({ canRead }) {
                    attempts += testScheduler.currentTime
                    throw httpError(429, retryAfter = 1)
                }
            }
        }
        runCurrent()
        assertEquals(listOf(0L), attempts)
        advanceAndRun(999)
        assertEquals(listOf(0L), attempts)
        advanceAndRun(1)
        assertEquals(listOf(0L, 1_000L), attempts)

        canRead = false
        advanceAndRun(1_000)
        assertEquals(listOf(0L, 1_000L), attempts)
        assertTrue(job.await().exceptionOrNull() is CancellationException)
    }

    @Test
    fun authAndAccessDeniedPredicatesDistinguish401403AndSessionErrors() {
        val cases =
            listOf(
                Triple(ApiFailure.Unauthenticated(), Triple(true, true, true), "unauthenticated"),
                Triple(httpError(401), Triple(true, true, true), "401"),
                Triple(httpError(403), Triple(false, true, false), "403"),
                Triple(
                    ApiFailure.UpdateRequired(RequiredUpdate("2.0.0")),
                    Triple(false, false, true),
                    "426",
                ),
                Triple(httpError(404), Triple(false, false, false), "404"),
                Triple(httpError(503), Triple(false, false, false), "503"),
                Triple(
                    ApiFailure.Network(IOException("offline")),
                    Triple(false, false, false),
                    "network",
                ),
                Triple(IOException("timeout"), Triple(false, false, false), "io"),
            )
        for ((error, expected, label) in cases) {
            val (unauth, denied, session) = expected
            assertEquals(label, unauth, error.isUnauthenticatedFailure())
            assertEquals(label, denied, error.isAccessDeniedFailure())
            assertEquals(label, session, error.isWorkspaceSessionFailure())
        }
    }
}
