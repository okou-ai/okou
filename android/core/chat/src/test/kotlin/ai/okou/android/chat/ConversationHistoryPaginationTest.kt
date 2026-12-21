package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatReplayFixture.uuid
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.HistorySnapshotVariant2
import ai.okou.android.historyEventWire
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

internal class ConversationHistoryPaginationTest {
    private val cached = checkpoint().also { it.validate() }
    private val firstRows = (38L..87L).map(::event)
    private val firstPage = HistoryPage(firstRows, firstRows.last().cursor, hasMore = true)
    private val archive = event(90)
    private val tail = event(91)

    private fun checkpoint(): HistoryCheckpoint {
        val row = HistoryEvent.decode(historyEventWire())
        return HistoryCheckpoint(CHAT_PERSONAL, listOf(row), row.cursor)
    }

    private fun event(seq: Long) = HistoryEvent.decode(historyEventWire(uuid(seq.toInt()), seq))

    private val HistoryEvent.cursor
        get() = HistoryCursor(id, seqId)

    @Test
    fun cachedCatchUpFollowsThePairedCursorAndAppendsBothPagesOnce() = runTest {
        val last = event(88)
        val service = Reader { cursor ->
            when (cursor) {
                cached.cursor -> firstPage
                firstPage.cursor -> HistoryPage(listOf(last), last.cursor, hasMore = false)
                else -> error("Unexpected continuation at $cursor")
            }
        }

        val result =
            ConversationHistorySync(service, StandardTestDispatcher(testScheduler))
                .read(CHAT_PERSONAL, cached)

        assertEquals(listOf(cached.cursor, firstPage.cursor), service.requested)
        assertEquals(checkpoint(), cached)
        assertEquals(
            HistoryCheckpoint(CHAT_PERSONAL, cached.rows + firstRows + last, last.cursor),
            result.checkpoint,
        )
        assertFalse(result.appendedInSinglePage)
    }

    @Test
    fun singlePageCachedAppendRemainsEligibleForLiveArrivals() = runTest {
        val next = event(38)
        val service = Reader { HistoryPage(listOf(next), next.cursor, hasMore = false) }

        val result =
            ConversationHistorySync(service, StandardTestDispatcher(testScheduler))
                .read(CHAT_PERSONAL, cached)

        assertTrue(result.appendedInSinglePage)
    }

    @Test
    fun expirationAfterProgressReplacesTheBufferedHistoryWithArchiveAndTail() = runTest {
        val service = expiringReader()
        val starts = mutableListOf<String>()
        val result =
            ConversationHistorySync(service, StandardTestDispatcher(testScheduler)).read(
                CHAT_PERSONAL,
                cached,
            ) {
                starts += if (it) "snapshot" else "page"
            }

        assertEquals(listOf("page", "page", "snapshot", "page", "page"), starts)
        assertEquals(
            listOf(cached.cursor, firstPage.cursor, archive.cursor, tail.cursor),
            service.requested,
        )
        assertEquals(
            HistoryCheckpoint(CHAT_PERSONAL, listOf(archive, tail), tail.cursor, replaced = true),
            result.checkpoint,
        )
        assertFalse(result.appendedInSinglePage)
        assertEquals(checkpoint(), cached)
    }

    @Test
    fun expirationOfTheRebuiltCursorFailsWithoutAnotherSnapshot() = runTest {
        val service = expiringReader(expireAgain = true)
        val sync = ConversationHistorySync(service, StandardTestDispatcher(testScheduler))

        try {
            sync.read(CHAT_PERSONAL, cached)
            fail("An expired replacement cursor must fail")
        } catch (_: ApiFailure.IncompatibleResponse) {}

        assertEquals(listOf(cached.cursor, firstPage.cursor, archive.cursor), service.requested)
        assertEquals(checkpoint(), cached)
    }

    @Test
    fun unchangedTailKeepsTheCachedCheckpointWithoutLiveArrivals() = runTest {
        val service = Reader { HistoryPage(emptyList(), it, false) }
        val result =
            ConversationHistorySync(service, StandardTestDispatcher(testScheduler))
                .read(CHAT_PERSONAL, cached)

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
        val sync = ConversationHistorySync(service, StandardTestDispatcher(testScheduler))
        try {
            sync.read(CHAT_PERSONAL, cached)
            fail("A sequence number alone cannot confirm the last event")
        } catch (_: ApiFailure.IncompatibleResponse) {}

        assertEquals(listOf(cached.cursor, firstPage.cursor), service.requested)
        assertEquals(checkpoint(), cached)
    }

    private fun expiringReader(expireAgain: Boolean = false) =
        Reader(archive) { cursor ->
            when (cursor) {
                cached.cursor -> firstPage
                firstPage.cursor -> throw ApiFailure.Http(410, null, null, null)
                archive.cursor -> {
                    if (expireAgain) throw ApiFailure.Http(410, null, null, null)
                    HistoryPage(listOf(tail), tail.cursor, hasMore = false)
                }
                tail.cursor -> HistoryPage(emptyList(), cursor, hasMore = false)
                else -> error("Unexpected continuation at $cursor")
            }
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
