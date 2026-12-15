package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.HistorySnapshotVariant2
import java.util.UUID
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

internal class ConversationHistoryPaginationTest : ConversationHistoryTestFixture() {
    private val cached = checkpoint().also { it.validate() }
    private val firstRows = (38L..87L).map(::event)
    private val firstPage = HistoryPage(firstRows, firstRows.last().cursor, hasMore = true)
    private val archive = event(90)
    private val tail = event(91)

    private fun event(seq: Long) =
        row(UUID.nameUUIDFromBytes(seq.toString().toByteArray()).toString(), seq)

    private val HistoryEvent.cursor
        get() = HistoryCursor(id, seqId)

    @Test
    fun cachedCatchUpFollowsThePairedCursorAndAppendsBothPagesOnce() = runTest {
        val last = event(88)
        val service =
            Service().apply {
                rowsRead = { _, cursor ->
                    when (requested.size) {
                        1 -> firstPage
                        2 -> HistoryPage(listOf(last), last.cursor, hasMore = false)
                        else -> error("Unexpected continuation at $cursor")
                    }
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
        val service =
            Service().apply {
                rowsRead = { _, _ -> HistoryPage(listOf(next), next.cursor, hasMore = false) }
            }

        val result =
            ConversationHistorySync(service, StandardTestDispatcher(testScheduler))
                .read(CHAT_PERSONAL, cached)

        assertTrue(result.appendedInSinglePage)
    }

    @Test
    fun expirationAfterProgressReplacesTheBufferedHistoryWithArchiveAndTail() = runTest {
        val service = ExpiringService()
        val result =
            ConversationHistorySync(service, StandardTestDispatcher(testScheduler))
                .read(CHAT_PERSONAL, cached)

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
        val service = ExpiringService(expireAgain = true)
        val sync = ConversationHistorySync(service, StandardTestDispatcher(testScheduler))

        try {
            sync.read(CHAT_PERSONAL, cached)
            fail("An expired replacement cursor must fail")
        } catch (_: ApiFailure.IncompatibleResponse) {}

        assertEquals(listOf(cached.cursor, firstPage.cursor, archive.cursor), service.requested)
        assertEquals(checkpoint(), cached)
    }

    private inner class ExpiringService(private val expireAgain: Boolean = false) : Service() {
        private var rebuilt = false

        override suspend fun historySnapshot(threadId: String): HistorySnapshotVariant2 {
            check(!rebuilt) { "Unexpected second snapshot" }
            rebuilt = true
            return HistorySnapshotVariant2(
                "https://example.org/archive",
                60,
                archive.id,
                archive.seqId,
            )
        }

        override suspend fun historyArchive(url: String) = listOf(archive)

        init {
            rowsRead = { _, cursor ->
                when (requested.size) {
                    1 -> firstPage
                    2 -> throw ApiFailure.Http(410, null, null, null)
                    3 -> {
                        if (expireAgain) throw ApiFailure.Http(410, null, null, null)
                        HistoryPage(listOf(tail), tail.cursor, hasMore = false)
                    }
                    4 -> HistoryPage(emptyList(), cursor, hasMore = false)
                    else -> error("Unexpected continuation at $cursor")
                }
            }
        }
    }
}
