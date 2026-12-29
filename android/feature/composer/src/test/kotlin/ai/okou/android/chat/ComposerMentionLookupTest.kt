package ai.okou.android.chat

import ai.okou.android.api.httpError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposerMentionLookupTest {
    @Test
    fun resumeRetainsTheWaitAndOnlySuccessCanRunTheQueuedRefreshAfterAttemptThree() = runTest {
        for (succeeds in listOf(false, true)) {
            val start = currentTime
            val times = mutableListOf<Long>()
            val last = CompletableDeferred<Unit>()
            val refreshed = CompletableDeferred<String>()
            val lookup =
                MentionLookup(this, { true }, { throw it }) {
                    times += currentTime - start
                    if (times.size == 3) last.await()
                    if (times.size < 3 || times.size == 3 && !succeeds) {
                        throw httpError(429, retryAfter = 9)
                    }
                    if (times.size == 3) "stale" else refreshed.await()
                }
            lookup.resume()
            advanceTimeBy(1_000)
            lookup.pause()
            advanceTimeBy(1_000)
            lookup.resume()
            advanceUntilIdle()
            assertEquals(listOf(0L, 9_000L, 18_000L), times)
            lookup.invalidate()
            last.complete(Unit)
            runCurrent()
            if (!succeeds) {
                assertTrue(checkNotNull(lookup.value).result.isFailure)
                assertEquals(3, times.size)
                lookup.invalidate()
                runCurrent()
            }
            assertEquals(4, times.size)
            assertNull(lookup.value)
            refreshed.complete("current")
            runCurrent()
            assertEquals("current", lookup.value?.result?.getOrThrow())
            lookup.invalidate()
            assertNull(lookup.value)
            lookup.pause()
        }
    }

    @Test
    fun anInactiveLookupCannotRetryOrDelayAnotherLookup() = runTest {
        val times = mutableListOf<Long>()
        var authorized = true
        val first =
            MentionLookup<String>(this, { authorized }, { throw it }) {
                times += currentTime
                throw httpError(429, retryAfter = 9)
            }
        first.resume()
        advanceTimeBy(1_000)
        first.pause()
        first.invalidate()
        val other = MentionLookup(this, { true }, { throw it }) { "other" }
        other.resume()
        runCurrent()
        assertEquals("other", other.value?.result?.getOrThrow())
        advanceUntilIdle()
        assertEquals(listOf(0L), times)
        first.resume()
        runCurrent()
        authorized = false
        advanceUntilIdle()
        assertEquals(listOf(0L, 9_000L), times)
        assertNull(first.value)
    }
}
