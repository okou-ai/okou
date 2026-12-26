package ai.okou.android.chat

import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.api.httpError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationRunUsageRetryTest {
    @Test
    fun chatChangeDuringBackoffIsSatisfiedByTheScheduledRetry() =
        checkRetry(changedThread = "chat", retryAfter = null, expectedTime = 3_000L)

    @Test
    fun resyncDuringBackoffIsSatisfiedByTheRetryAfterTheServerDelay() =
        checkRetry(changedThread = null, retryAfter = 5L, expectedTime = 5_000L)

    private fun checkRetry(changedThread: String?, retryAfter: Long?, expectedTime: Long) =
        runTest {
            val reads = mutableListOf<Long>()
            val usage = SettledRunUsage(CanonicalInteger1, 17L, "settled", emptyList())
            val store = showRun { _, _ ->
                reads += currentTime
                if (reads.size != 2) throw httpError(503, retryAfter = retryAfter)
                mapOf("run" to usage)
            }

            advanceTimeBy(1_000L)
            store.invalidate(changedThread)
            advanceUntilIdle()

            assertEquals(usage, store.state.value.results.getValue("run").usage)
            assertEquals(listOf(0L, expectedTime), reads)
            store.close()
        }

    @Test
    fun changeDuringBackoffDoesNotResetTheRetryBudgetOnFailure() = runTest {
        val reads = mutableListOf<Long>()
        val store = showRun { _, _ ->
            reads += currentTime
            throw httpError(503)
        }

        advanceTimeBy(4_000L)
        store.invalidate("chat")
        advanceUntilIdle()

        assertEquals(listOf(0L, 3_000L, 6_000L), reads)
        assertEquals(RunUsageResult(1L, null), store.state.value.results["run"])
        store.close()
    }

    private fun TestScope.showRun(service: ConversationRunUsageService) =
        ConversationRunUsageStore(
                service = service,
                scope = this,
                authorized = { true },
                onFailure = {},
                onDenied = { _, error -> throw error },
            )
            .apply {
                historyChanged("chat", setOf("run"))
                show("chat", Any(), listOf("run"))
            }
}
