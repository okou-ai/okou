package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.retryUnexecutedWrite
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ChatWriteRetriesUnitTest {
    private fun tooMany(retryAfter: Long? = null) = ApiFailure.Http(429, null, null, retryAfter)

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
        assertNoRetry(ApiFailure.Http(500, null, null, 1L)) { it is ApiFailure.Http }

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
        advanceTimeBy(40_000)
        runCurrent()
        assertEquals(1, scopeAttempts)
    }

    @Test
    fun chatWriteRetriesSharesTwoRetryBudgetAcrossMultiStepWrites() = runTest {
        val retries = ChatWriteRetries()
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
