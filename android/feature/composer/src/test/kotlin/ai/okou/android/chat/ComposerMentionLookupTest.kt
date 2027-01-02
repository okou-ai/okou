package ai.okou.android.chat

import ai.okou.android.api.httpError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposerMentionLookupTest {
    @Test
    fun resumeRetainsTheWaitAndOnlySuccessCanRunTheQueuedRefreshAfterAttemptThree() = runTest {
        val changes = MutableSharedFlow<Unit>()
        for (succeeds in listOf(false, true)) {
            val start = currentTime
            val times = mutableListOf<Long>()
            val last = CompletableDeferred<Unit>()
            var refreshed = CompletableDeferred<String>()
            val lookup =
                MentionLookup(this, { true }, { throw it }) {
                    times += currentTime - start
                    if (times.size == 3) last.await()
                    if (times.size < 3 || times.size == 3 && !succeeds) {
                        throw httpError(429, retryAfter = 9)
                    }
                    if (times.size == 3) "stale" else refreshed.await()
                }
            lookup.resume(changes)
            advanceTimeBy(10_000)
            lookup.pause()
            advanceTimeBy(10_000)
            lookup.resume(changes)
            advanceUntilIdle()
            assertEquals(listOf(0L, 9_000L, 20_000L), times)
            changes.emit(Unit)
            last.complete(Unit)
            runCurrent()
            if (!succeeds) {
                assertTrue(checkNotNull(lookup.value).result.isFailure)
                assertEquals(3, times.size)
                changes.emit(Unit)
                runCurrent()
            }
            assertEquals(4, times.size)
            assertNull(lookup.value)
            refreshed.complete("current")
            runCurrent()
            assertEquals("current", lookup.value?.result?.getOrThrow())
            refreshed = CompletableDeferred()
            changes.emit(Unit)
            runCurrent()
            assertNull(lookup.value)
            lookup.pause()
        }
    }

    @Test
    fun deviceChangeDuringTheFirstReadAfterResumeReplacesTheStaleResult() = runTest {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val response = CompletableDeferred<Unit>()
        var device = "before"
        val lookup =
            MentionLookup(this, { true }, { throw it }) {
                val result = device
                if (result == "old") {
                    device = "current"
                    changes.emit(Unit)
                    response.await()
                }
                result
            }
        lookup.resume(changes)
        runCurrent()
        assertEquals("before", lookup.value?.result?.getOrThrow())
        lookup.pause()
        assertNull(lookup.value)
        device = "old"
        lookup.resume(changes)
        runCurrent()
        response.complete(Unit)
        runCurrent()
        assertEquals("current", lookup.value?.result?.getOrThrow())
        lookup.pause()
    }

    @Test
    fun sourceChangesKeepTheLastChoicesUntilTheLatestReadFinishes() = runTest {
        val sources = MutableStateFlow(MentionRead { listOf("B", "C") })
        val revisions = MutableSharedFlow<Unit>()
        val lookup = MentionLookup(this, { true }, { throw it }, sources)
        val pending = CompletableDeferred<List<String>>()
        var latest = CompletableDeferred<List<String>>()
        lookup.resume(revisions)
        try {
            runCurrent()
            val original = checkNotNull(lookup.value)
            sources.value = MentionRead { pending.await() }
            runCurrent()
            assertSame(original, lookup.value)
            sources.value = MentionRead { latest.await() }
            runCurrent()
            pending.complete(listOf("B", "C", "obsolete"))
            runCurrent()
            assertSame(original, lookup.value)
            latest.complete(listOf("B", "C", "D"))
            runCurrent()
            assertEquals(listOf("B", "C", "D"), lookup.value?.result?.getOrThrow())

            // A new artifact revision retires all rows immediately.
            latest = CompletableDeferred()
            revisions.emit(Unit)
            runCurrent()
            assertNull(lookup.value)
            latest.complete(listOf("D"))
            runCurrent()
            assertEquals(listOf("D"), lookup.value?.result?.getOrThrow())
        } finally {
            lookup.pause()
        }
    }

    @Test
    fun replacingAPausedQueryStartsWithAFreshBudget() = runTest {
        val times = mutableListOf<Long>()
        fun query(scope: CoroutineScope) =
            MentionLookup<String>(scope, { true }, { throw it }) {
                times += currentTime
                throw httpError(429, retryAfter = 9)
            }

        val previous = query(backgroundScope)
        previous.resume(emptyFlow())
        advanceTimeBy(1_000)
        previous.pause()
        backgroundScope.cancel()
        val next = query(this)
        next.resume(emptyFlow())
        advanceUntilIdle()
        assertEquals(listOf(0L, 1_000L, 10_000L, 19_000L), times)
        assertNull(previous.value)
        assertTrue(checkNotNull(next.value).result.isFailure)
        next.pause()
    }

    @Test
    fun anInactiveLookupCannotRetryOrDelayAnotherLookup() = runTest {
        val changes = MutableSharedFlow<Unit>()
        val times = mutableListOf<Long>()
        var authorized = true
        val first =
            MentionLookup<String>(this, { authorized }, { throw it }) {
                times += currentTime
                throw httpError(429, retryAfter = 9)
            }
        first.resume(changes)
        advanceTimeBy(1_000)
        first.pause()
        changes.emit(Unit)
        val other = MentionLookup(this, { true }, { throw it }) { "other" }
        other.resume(emptyFlow())
        runCurrent()
        assertEquals("other", other.value?.result?.getOrThrow())
        advanceUntilIdle()
        assertEquals(listOf(0L), times)
        first.resume(changes)
        runCurrent()
        authorized = false
        advanceUntilIdle()
        assertEquals(listOf(0L, 9_000L), times)
        assertNull(first.value)
        first.pause()
    }
}
