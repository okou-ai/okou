package ai.okou.android.api

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BoundedReadRetryTest {
    private suspend fun <T> TestScope.retryForeground(
        foreground: MutableStateFlow<Boolean>,
        clock: TimeSource = testScheduler.timeSource,
        retryWait: InterruptibleRetryWait? = null,
        read: suspend () -> T,
    ): T? =
        retryContinuousForegroundRead(
            canRead = { true },
            foreground = foreground,
            clock = clock,
            onFailure = { _, retryable -> retryable },
            retryWait = retryWait,
            read = read,
        )

    private fun TestScope.advanceAndRun(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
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
    fun retryContinuousForegroundReadAdvancesBackoffManuallyAndStillHonorsRetryAfter() = runTest {
        val foreground = MutableStateFlow(true)
        val wait = InterruptibleRetryWait()
        val times = mutableListOf<Long>()
        val result = async {
            retryForeground(foreground, retryWait = wait) {
                times += testScheduler.currentTime
                when (times.size) {
                    1,
                    2,
                    3 -> throw httpError(503)
                    4 -> throw httpError(503)
                    5 -> throw httpError(429, retryAfter = 5)
                    else -> "ready"
                }
            }
        }
        runCurrent()
        // Advance past 3s + 3s so the 3rd failure enters a 6s backoff wait.
        advanceAndRun(6_000)
        assertEquals(listOf(0L, 3_000L, 6_000L), times)

        // Manual retry wakes the 6s wait at +1s and resets backoff to 3s.
        advanceAndRun(1_000)
        assertTrue(wait.advance())
        runCurrent()
        assertEquals(listOf(0L, 3_000L, 6_000L, 7_000L), times)

        // Next failure waits the reset 3s (not 12s), then hits Retry-After 5s.
        advanceAndRun(2_999)
        assertEquals(4, times.size)
        advanceAndRun(1)
        assertEquals(listOf(0L, 3_000L, 6_000L, 7_000L, 10_000L), times)

        // Manual advance does not bypass server Retry-After.
        advanceAndRun(1_000)
        assertFalse(wait.advance())
        runCurrent()
        assertEquals(5, times.size)
        advanceAndRun(4_000)
        assertEquals("ready", result.await())
        assertEquals(listOf(0L, 3_000L, 6_000L, 7_000L, 10_000L, 15_000L), times)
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
            assertTrue(resumed.isCompleted)
            assertEquals("resumed", resumed.await())
            assertEquals(2, bgAttempts)
        }

    @Test
    fun retryAfterCountsDeviceSleepAcrossForegroundReturns() = runTest {
        val foreground = MutableStateFlow(true)
        val elapsed = TestTimeSource()
        var attempts = 0
        val result = async {
            retryForeground(foreground, elapsed) {
                if (++attempts == 1) throw httpError(429, retryAfter = 9)
                "ready"
            }
        }
        runCurrent()
        // Only elapsed time advances during sleep. The dispatcher clock stands still.
        fun sleepAndReturn(duration: Duration) {
            foreground.value = false
            runCurrent()
            elapsed += duration
            foreground.value = true
            runCurrent()
        }
        sleepAndReturn(5.seconds)
        assertEquals(1, attempts)
        sleepAndReturn(7.seconds)
        assertTrue(result.isCompleted)
        assertEquals("ready", result.await())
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

    private fun tooMany(retryAfter: Long? = null) = httpError(429, retryAfter = retryAfter)

    private fun offline() = ApiFailure.Network(ConnectException("Offline"))

    @Test
    fun retryUnexecutedWriteHonorsRetryAfterAndStopsOnAmbiguousOrRetiredScope() = runTest {
        val times = mutableListOf<Long>()
        val started = testScheduler.currentTime
        val succeeded = retryUnexecutedWrite { retrying ->
            times += testScheduler.currentTime - started
            when (times.size) {
                1 -> {
                    assertFalse(retrying)
                    throw tooMany(2L)
                }
                2 -> {
                    assertTrue(retrying)
                    throw offline()
                }
                else -> {
                    assertTrue(retrying)
                    "ok"
                }
            }
        }
        assertEquals("ok", succeeded)
        assertEquals(listOf(0L, 2_000L, 5_000L), times)

        suspend fun assertNoRetry(error: Throwable, check: (Throwable?) -> Boolean) {
            var attempts = 0
            val err = runCatching {
                retryUnexecutedWrite {
                    attempts++
                    throw error
                }
            }
                .exceptionOrNull()
            assertTrue(check(err))
            assertEquals(1, attempts)
        }
        assertNoRetry(ApiFailure.Network(SocketTimeoutException("Response lost"))) {
            it is ApiFailure.Network
        }
        assertNoRetry(httpError(500, retryAfter = 1L)) { it is ApiFailure.Http }

        val active = MutableStateFlow(true)
        var scopeAttempts = 0
        val startedAt = testScheduler.currentTime
        val deferred = async {
            runCatching {
                retryUnexecutedWrite(
                    canWrite = { active.value },
                    awaitRetired = { active.first { !it } },
                ) {
                    scopeAttempts++
                    throw tooMany(40L)
                }
            }
        }
        runCurrent()
        assertEquals(1, scopeAttempts)
        active.value = false
        runCurrent()
        assertEquals(0L, testScheduler.currentTime - startedAt)
        assertTrue(deferred.await().exceptionOrNull() is CancellationException)
        advanceAndRun(40_000)
        assertEquals(1, scopeAttempts)
    }

    @Test
    fun unexecutedWriteRetryBudgetSharesTwoRetryBudgetAcrossMultiStepWrites() = runTest {
        val retries = UnexecutedWriteRetryBudget()
        val first = mutableListOf<Long>()
        val started = testScheduler.currentTime
        retries.run {
            first += testScheduler.currentTime - started
            if (first.size == 1) throw tooMany(1L)
        }
        assertEquals(listOf(0L, 1_000L), first)

        val second = mutableListOf<Long>()
        val failed = runCatching {
            retries.run {
                second += testScheduler.currentTime - started
                if (second.size == 1) throw tooMany() else throw offline()
            }
        }
        assertTrue(failed.exceptionOrNull() is ApiFailure.Network)
        assertEquals(listOf(1_000L, 4_000L), second)
    }
}
