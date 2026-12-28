package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.expectFailure
import ai.okou.android.testHistoryEvent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryEventPageTest : ChatCacheStoreFixture() {
    private fun checkpoint(rows: List<HistoryEvent>): HistoryCheckpoint {
        val last = rows.last()
        return HistoryCheckpoint(last.threadId, rows, HistoryCursor(last.id, last.seqId))
    }

    @Test
    fun reopenedHistoryPreservesSequenceGapsAndIsolatesWorkspacesAndThreads() = runTest {
        val store = cache()
        val other = identity.copy(workspaceId = "org-b")
        val page = (1L..128L).map { testHistoryEvent("event-$it", it * 10) }
        val history = checkpoint(page + testHistoryEvent("next", page.last().seqId + 1))
        val fullPage = checkpoint(page.dropLast(1) + testHistoryEvent("end", Long.MAX_VALUE))
        val project = checkpoint(listOf(testHistoryEvent("project", 10, CHAT_IN_PROJECT)))

        store.withLease {
            it.saveHistory(history, 1_000)
            it.saveHistory(project, 1_000)
        }
        store.withLeaseAndCloseStore(other) { it.saveHistory(fullPage, 1_000) }

        store.withLease {
            assertEquals(history, it.loadHistory(CHAT_PERSONAL)?.checkpoint)
            assertEquals(project, it.loadHistory(CHAT_IN_PROJECT)?.checkpoint)
        }
        store.withLease(other) {
            assertEquals(fullPage, it.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }

    @Test
    fun damagedHistoryRowsAreRejectedAndRebuiltAtTheSameCursor() = runTest {
        assertRejectedRow<ApiFailure.IncompatibleResponse>("id = 'wrong'")
        assertRejectedRow<ApiFailure.IncompatibleResponse>("seqId = 11")
        assertRejectedRow<SerializationException>("payload = '{'")
    }

    private suspend inline fun <reified T : Throwable> assertRejectedRow(change: String) {
        val root = temporary.newFolder()
        val store = cache(root)
        val original =
            checkpoint(listOf(testHistoryEvent("first", 10), testHistoryEvent("last", 20)))
        store.withLeaseAndCloseStore { it.saveHistory(original, 1_000) }
        execSql(root, "UPDATE history_events SET $change WHERE id = 'first'")

        store.withLease { lease ->
            expectFailure<T>(change) { lease.loadHistory(CHAT_PERSONAL) }
            lease.saveHistory(original, 2_000)
            assertEquals(original, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }
}
