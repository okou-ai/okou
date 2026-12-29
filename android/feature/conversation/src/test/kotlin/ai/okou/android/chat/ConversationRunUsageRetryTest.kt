package ai.okou.android.chat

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
