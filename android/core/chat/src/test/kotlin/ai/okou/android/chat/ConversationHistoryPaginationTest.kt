package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.uuid
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.HistorySnapshotVariant2
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class ConversationHistoryPaginationTest {
    private val cached = checkpoint().also { it.validate() }
    private val firstRows = (38L..87L).map(::event)
    private val firstPage = HistoryPage(firstRows, firstRows.last().cursor, hasMore = true)
    private val archive = event(90)

    private fun checkpoint(): HistoryCheckpoint {
        val row = testHistoryEvent()
        return HistoryCheckpoint(CHAT_PERSONAL, listOf(row), row.cursor)
    }

    private fun event(seq: Long) = testHistoryEvent(uuid(seq.toInt()), seq)

    private val HistoryEvent.cursor
        get() = HistoryCursor(id, seqId)

    private suspend fun TestScope.readCached(service: Reader, onRequest: (Boolean) -> Unit = {}) =
        ConversationHistorySync(service, StandardTestDispatcher(testScheduler))
            .read(CHAT_PERSONAL, cached, onRequest)

    private suspend fun TestScope.assertRejected(service: Reader, message: String) {
        try {
            readCached(service)
            fail(message)
        } catch (_: ApiFailure.IncompatibleResponse) {}
    }

    @Test
    fun singlePageCachedAppendRemainsEligibleForLiveArrivals() = runTest {
        val next = event(38)
        val service = Reader { HistoryPage(listOf(next), next.cursor, hasMore = false) }

        val result = readCached(service)

        assertTrue(result.appendedInSinglePage)
    }

    @Test
    fun unchangedTailKeepsTheCachedCheckpointWithoutLiveArrivals() = runTest {
        val service = Reader { HistoryPage(emptyList(), it, false) }
        val result = readCached(service)

        assertSame(cached, result.checkpoint)
        assertFalse(result.appendedInSinglePage)
    }

    @Test
    fun wrongEventIdOnTheFinalPageRejectsTheWholeAppend() = runTest {
        val last = event(88)
        val service = Reader { cursor ->
            when (cursor) {
                cached.cursor -> firstPage
                firstPage.cursor ->
                    HistoryPage(listOf(last), HistoryCursor(archive.id, last.seqId), false)
                else -> error("Unexpected continuation at $cursor")
            }
        }
        assertRejected(service, "A sequence number alone cannot confirm the last event")

        assertEquals(listOf(cached.cursor, firstPage.cursor), service.requested)
        assertEquals(checkpoint(), cached)
    }

    private class Reader(
        private val archive: HistoryEvent? = null,
        private val readPage: (HistoryCursor) -> HistoryPage,
    ) : ConversationHistoryReader {
        val requested = mutableListOf<HistoryCursor>()
        private var rebuilt = false

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            check(threadId == CHAT_PERSONAL)
            requested += cursor
            return readPage(cursor)
        }

        override suspend fun historySnapshot(threadId: String): HistorySnapshotVariant2 {
            val row = checkNotNull(archive) { "Unexpected snapshot for $threadId" }
            check(!rebuilt) { "Unexpected second snapshot" }
            rebuilt = true
            return HistorySnapshotVariant2("https://example.org/archive", 60, row.id, row.seqId)
        }

        override suspend fun historyArchive(url: String) = listOf(checkNotNull(archive))
    }
}
