package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConversationFindSpoolTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun adjacentRecordsKeepTextAndPassageTargetsAcrossReads() {
        val folder = files.newFolder()
        val reply =
            FindText(
                "😀 photo",
                listOf(FindPassage(1, 0, 2, 0, null), FindPassage(3, 3, 8, 2, "图/\u0000/😀")),
            )
        val empty = FindText("", emptyList())
        ConversationFindSpool.open(folder).use { spool ->
            spool.write("reply", reply)
            spool.write("empty", empty)
            assertTrue(folder.listFiles()!!.isEmpty())
            assertEquals(reply, spool.read("reply"))
            assertEquals(empty, spool.read("empty"))
            assertEquals(reply, spool.read("reply"))
        }
    }

    @Test
    fun oversizedRecordIsSkippedWithoutLosingOtherEntries() {
        val headerBytes = 3 * Int.SIZE_BYTES // Record size, text size and passage count.
        val text = "x".repeat((2 * 1024 * 1024 - headerBytes) / Char.SIZE_BYTES)
        val atLimit = FindText(text, emptyList())
        val next = FindText("next", emptyList())
        ConversationFindSpool.open(files.newFolder()).use { spool ->
            spool.write("limit", atLimit)
            spool.write("oversized", FindText(text + "x", emptyList()))
            spool.write("next", next)
            assertNull(spool.read("oversized"))
            assertEquals(atLimit, spool.read("limit"))
            assertEquals(next, spool.read("next"))
        }
    }

    @Test
    fun unavailableDirectoryLeavesOverflowSearchable() {
        val text = FindText("😀".repeat(40_000), emptyList())
        ConversationFindTextCache(files.newFile()).use { cache ->
            repeat(2) { assertEquals(text, cache.text("reply") { text }) }
        }
    }
}
