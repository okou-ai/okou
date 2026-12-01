package ai.okou.android.chat

import ai.okou.android.historyEventWire
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationFindTest {
    @Test
    fun largeMatchesRetainOnlyExcerptsAndPreserveMarkdownTargets() = runTest {
        val older = HistoryEvent.decode(historyEventWire(seq = 1))
        val newer =
            HistoryEvent.decode(
                historyEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 2),
            )
        val reply = "intro\n\n" + "filler ".repeat(22_000) + "**chosen phrase**"
        val messages =
            listOf(
                HistoryMessage(
                    older.id,
                    older.runId,
                    HistoryRole.User,
                    listOf(HistoryBlock(HistoryBlockKind.Text, reply)),
                ),
                HistoryMessage(
                    newer.id,
                    newer.runId,
                    HistoryRole.Assistant,
                    listOf(HistoryBlock(HistoryBlockKind.Text, reply)),
                ),
            )
        val rows = listOf(older, newer)
        val results =
            conversationFindResults(
                messages,
                rows,
                emptySet(),
                false,
                emptyMap(),
                "chosen phrase",
            )

        assertEquals(listOf(newer.id, older.id), results.map { it.id })
        val replyHit = results.first()
        assertEquals(1, replyHit.passage?.index)
        assertEquals("chosen phrase", replyHit.text.substring(replyHit.match, replyHit.matchEnd))
        assertTrue(replyHit.text.length < 200)
        assertFalse(replyHit.text.contains("**"))
        val longQuery = "filler ".repeat(300).trim()
        val longMatch =
            conversationFindResults(messages, rows, emptySet(), false, emptyMap(), longQuery)
                .first()
        assertTrue(longMatch.text.length <= 538)
        assertEquals(512, longMatch.matchEnd - longMatch.match)
        val prompt =
            conversationFindResults(messages, rows, emptySet(), false, emptyMap(), "").single()
        assertEquals(older.id, prompt.id)
        assertTrue(prompt.text.length <= 513)
    }
}
