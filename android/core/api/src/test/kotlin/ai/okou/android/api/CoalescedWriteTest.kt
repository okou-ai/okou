package ai.okou.android.api

import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CoalescedWriteTest {
    @Test
    fun definitivelyRejectedWriteMatchesClientAndAuthFailuresOnly() {
        assertTrue(ApiFailure.Unauthenticated().definitivelyRejectedWrite())
        assertTrue(ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")).definitivelyRejectedWrite())
        assertTrue(ApiFailure.Http(400, null, null, null).definitivelyRejectedWrite())
        assertTrue(ApiFailure.Http(403, null, null, null).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Http(408, null, null, null).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Http(409, null, null, null).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Http(429, null, null, null).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Http(503, null, null, null).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Network(ConnectException()).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Network(SocketTimeoutException()).definitivelyRejectedWrite())
    }

    @Test
    fun writeDidNotExecuteIncludesDefinitiveRejectionsAndRetryableUnexecutedFailures() {
        assertTrue(ApiFailure.Unauthenticated().writeDidNotExecute())
        assertTrue(ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")).writeDidNotExecute())
        assertTrue(ApiFailure.Http(400, null, null, null).writeDidNotExecute())
        assertTrue(ApiFailure.Http(403, null, null, null).writeDidNotExecute())
        assertTrue(ApiFailure.Http(429, null, null, null).writeDidNotExecute())
        assertTrue(ApiFailure.Network(ConnectException()).writeDidNotExecute())
        assertFalse(ApiFailure.Http(408, null, null, null).writeDidNotExecute())
        assertFalse(ApiFailure.Http(409, null, null, null).writeDidNotExecute())
        assertFalse(ApiFailure.Http(503, null, null, null).writeDidNotExecute())
        assertFalse(ApiFailure.Network(SocketTimeoutException()).writeDidNotExecute())
    }

    @Test
    fun attemptCoalescedWriteRetriesUnexecutedFailuresAndHonorsRetryAfter() = runTest {
        val times = mutableListOf<Long>()
        val started = testScheduler.currentTime
        val result =
            attemptCoalescedWrite(
                canWrite = { true },
                isSuperseded = { false },
                awaitSuperseded = { MutableStateFlow(false).first { it } },
            ) {
                times += testScheduler.currentTime - started
                when (times.size) {
                    1 -> throw ApiFailure.Http(429, null, null, 2L)
                    2 -> throw ApiFailure.Network(ConnectException("Offline"))
                    else -> "saved"
                }
            }
        assertEquals(CoalescedWriteAttempt.Confirmed("saved"), result)
        assertEquals(listOf(0L, 2_000L, 5_000L), times)
    }

    @Test
    fun attemptCoalescedWritePreemptsRetryBackoffWhenSuperseded() = runTest {
        val target = MutableStateFlow("first")
        var attempts = 0
        val errors = mutableListOf<Exception>()
        val deferred = async {
            attemptCoalescedWrite(
                canWrite = { true },
                isSuperseded = { target.value != "first" },
                awaitSuperseded = { target.first { it != "first" } },
                onError = { errors += it },
            ) {
                attempts++
                throw ApiFailure.Http(429, null, null, 10L)
            }
        }
        runCurrent()
        assertEquals(1, attempts)
        assertEquals(1, errors.size)

        advanceTimeBy(250L)
        target.value = "second"
        runCurrent()

        assertEquals(CoalescedWriteAttempt.Superseded, deferred.await())
        assertEquals(1, attempts)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(1, attempts)
    }

    @Test
    fun attemptCoalescedWriteClassifiesRejectedUnresolvedCustomRejectionAndRetirement() = runTest {
        var exhaustedAttempts = 0
        val exhausted =
            attemptCoalescedWrite(
                canWrite = { true },
                isSuperseded = { false },
                awaitSuperseded = { MutableStateFlow(false).first { it } },
            ) {
                exhaustedAttempts++
                throw ApiFailure.Network(ConnectException("Offline"))
            }
        assertTrue(exhausted is CoalescedWriteAttempt.Rejected)
        assertEquals(3, exhaustedAttempts)

        var rateLimitedAttempts = 0
        val rateLimited =
            attemptCoalescedWrite(
                canWrite = { true },
                isSuperseded = { false },
                awaitSuperseded = { MutableStateFlow(false).first { it } },
            ) {
                rateLimitedAttempts++
                throw ApiFailure.Http(429, null, null, null)
            }
        assertTrue(rateLimited is CoalescedWriteAttempt.Rejected)
        assertEquals(3, rateLimitedAttempts)

        var unresolvedAttempts = 0
        val unresolved =
            attemptCoalescedWrite(
                canWrite = { true },
                isSuperseded = { false },
                awaitSuperseded = { MutableStateFlow(false).first { it } },
            ) {
                unresolvedAttempts++
                throw ApiFailure.Network(SocketTimeoutException("Lost"))
            }
        assertTrue(unresolved is CoalescedWriteAttempt.Unresolved)
        assertEquals(1, unresolvedAttempts)

        val customRejected =
            attemptCoalescedWrite(
                canWrite = { true },
                isSuperseded = { false },
                awaitSuperseded = { MutableStateFlow(false).first { it } },
                isDefinitivelyRejected = {
                    it.definitivelyRejectedWrite() ||
                        it is ApiFailure.Http && it.status == 409 && it.code == "CONFLICT"
                },
            ) {
                throw ApiFailure.Http(409, "CONFLICT", null, null)
            }
        assertTrue(customRejected is CoalescedWriteAttempt.Rejected)

        var active = true
        val retiring = async {
            attemptCoalescedWrite(
                canWrite = { active },
                isSuperseded = { false },
                awaitSuperseded = { MutableStateFlow(false).first { it } },
            ) {
                throw ApiFailure.Http(429, null, null, 4L)
            }
        }
        runCurrent()
        active = false
        advanceTimeBy(4_000L)
        runCurrent()
        assertNull(retiring.await())
    }
}
