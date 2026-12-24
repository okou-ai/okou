package ai.okou.android.chat

import ai.okou.android.ChatReplayFixture.chatRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatDraftMarkersTest {
    @Test
    fun orderAdvancesMonotonicallyAcrossNextAndCurrent() {
        val before = ChatDraftOrder.current()
        val first = ChatDraftOrder.next()
        val second = ChatDraftOrder.next()
        assertTrue(first > before)
        assertTrue(second > first)
        assertEquals(second, ChatDraftOrder.current())
    }

    @Test
    fun staleListReadStartedBeforeSendOrClearCannotResurrectDraft() {
        val staleListRead = ChatDraftOrder.current()
        val clearedAfterStart = ConfirmedDraftMarker(hasContent = false)
        assertTrue(
            resolveDraftThreadIds(
                    confirmedIds = setOf("chat-1"),
                    confirmedDrafts = mapOf("chat-1" to clearedAfterStart),
                    listReadOrder = staleListRead,
                )
                .isEmpty(),
        )
    }

    @Test
    fun newerListReadRevealsAnotherDevicesDraftEvenAfterAnEarlierClear() {
        val earlierClear = ConfirmedDraftMarker(hasContent = false)
        val newerListRead = ChatDraftOrder.current()
        assertEquals(
            setOf("chat-1"),
            resolveDraftThreadIds(
                confirmedIds = setOf("chat-1"),
                confirmedDrafts = mapOf("chat-1" to earlierClear),
                listReadOrder = newerListRead,
            ),
        )
    }

    @Test
    fun newerConfirmedDraftOverridesOlderListReadAndYieldsToNewerListRead() {
        val oldListRead = ChatDraftOrder.current()
        val replacement = ConfirmedDraftMarker(hasContent = true)
        assertEquals(
            setOf("chat-1"),
            resolveDraftThreadIds(
                confirmedIds = emptySet(),
                confirmedDrafts = mapOf("chat-1" to replacement),
                listReadOrder = oldListRead,
            ),
        )
        val laterListRead = ChatDraftOrder.current()
        assertTrue(
            resolveDraftThreadIds(
                    confirmedIds = emptySet(),
                    confirmedDrafts = mapOf("chat-1" to replacement),
                    listReadOrder = laterListRead,
                )
                .isEmpty(),
        )
    }

    @Test
    fun localOverridesTakePrecedenceAndConfirmedDraftIdsFiltersHasDraftRows() {
        val first = chatRow("chat-1", title = "One").copy(hasDraft = true)
        val second = chatRow("chat-2", title = "Two").copy(hasDraft = false)
        val third = chatRow("chat-3", title = "Three").copy(hasDraft = null)
        val confirmed = listOf(first, second, third).confirmedDraftIds()
        assertEquals(setOf("chat-1"), confirmed)

        val readOrder = ChatDraftOrder.current()
        val cleared = ConfirmedDraftMarker(hasContent = false)
        val resolved =
            resolveDraftThreadIds(
                confirmedIds = confirmed,
                confirmedDrafts = mapOf("chat-1" to cleared),
                localOverrides = mapOf("chat-1" to true, "chat-2" to true, "chat-3" to false),
                listReadOrder = readOrder,
            )
        assertEquals(setOf("chat-1", "chat-2"), resolved)
    }
}
