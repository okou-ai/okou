package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ConversationModelChangesTest {
    @Test
    fun missingHistoricalAnnotationBreaksComparisonAndRejectedInputsDoNotChangeIt() {
        val history =
            projectEvents(
                input(1, "one", "original"),
                input(2, "two", null),
                input(3, "three", "next"),
                input(4, "rejected", "rejected", type = "input.rejected"),
                input(5, "four", "next", "priority", type = "input.automation"),
            )
        val expected =
            listOf(
                null,
                null,
                null,
                null,
                HistoryModelChange(
                    HistoryModelChangeKind.FastMode,
                    HistoryModelSelection("next", ChatArchiveChatThreadsItemServiceTier.PRIORITY),
                ),
            )
        assertEquals(expected, history.messages.map { it.modelChange })
        assertNull(history.messages[3].runModel)
        assertEquals(listOf("Input 5"), history.messages.last().blocks.map { it.text })
    }

    @Test
    fun claimedReplacementAddsOnlyTheConfirmedNotice() {
        val queued = input(2, null, null)
        val first = input(1, "one", "original")
        assertTrue(projectEvents(first, queued).messages.all { it.modelChange == null })
        val claimed =
            testHistoryEvent(
                "event-3",
                3,
                type = "input.prompt",
                run = "two",
                revoke = queued.id,
                payload = payload(3, "confirmed", null),
            )
        val history = projectEvents(first, queued, claimed)
        assertEquals(listOf(first.id, claimed.id), history.messages.map { it.id })
        assertEquals("confirmed", history.messages.last().modelChange?.selection?.selectedModel)
        assertEquals("confirmed", history.messages.last().runModel?.selectedModel)
    }

    @Test
    fun projectionPreservesStructuredUnknownsRejectionsAndRevocation() {
        val input =
            testHistoryEvent(
                "input",
                2,
                type = "input.prompt",
                payload =
                    promptPartsPayload(
                        """{"type":"text","text":"hello"},{"type":"future","data":[null,7]}""",
                    ),
            )
        val rejected =
            testHistoryEvent(
                "rejected",
                7,
                type = "input.rejected",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"rejected content"}]},"error":"Not admitted"}""",
                revoke = "input",
            )
        val jsonText = """{"error":"Stopped by user"}"""
        val stopped = testHistoryEvent(seq = 17, type = "run.cancelled", payload = jsonText)
        val result = projectEvents(input, rejected, stopped)
        assertEquals(listOf("rejected", HISTORY_LAST_EVENT), result.messages.map { it.id })
        assertTrue(result.messages.first().rejected)
        val expected = listOf(HistoryBlock(HistoryBlockKind.Text, "rejected content"))
        assertEquals(expected, result.messages.first().blocks)
        assertEquals(HistoryExecution.Cancelled, result.execution)
        assertEquals("run.cancelled", result.messages.last().status)
        val raw = projectEvents(input)
        assertEquals(HistoryBlockKind.Unsupported, raw.messages.single().blocks.last().kind)
        assertTrue(raw.messages.single().blocks.last().text.contains("future"))
        val source = """{"content":"Final answer"}"""
        val terminal = testHistoryEvent(seq = 17, type = "run.completed", payload = source)
        val body =
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"More budget"}]}}"""
        val budget = testHistoryEvent("budget", 7, type = "input.budget", payload = body)
        val content = projectEvents(budget, terminal)
        assertEquals(listOf("Final answer"), content.messages.flatMap { it.blocks }.map { it.text })
        val usage =
            testHistoryEvent(type = "usage.recorded", payload = """{"usage":{"futureMetric":5}}""")
        val usageOnly = projectEvents(usage)
        assertTrue(usageOnly.messages.isEmpty())
        assertEquals(setOf(usage.id), usageOnly.persistedIds)
        assertTrue(usage.archiveJson().contains("\"futureMetric\":5"))
    }

    @Test
    fun replyCopyPreservesTableCellAndRowBoundaries() {
        val table =
            "Outside\ttable\n\n| Evidence | Status |\n| --- | --- |\n" +
                "| `First\tsecond` | Checked |\n| Here&#13;&#10;there | |"
        val expectedText = "Outside\ttable\n\nEvidence\tStatus\nFirst second\tChecked\nHere there\t"
        assertEquals(expectedText, conversationMarkdownForCopy(table, "Image"))
        val actual = conversationMarkdownForCopy("| Status |\n| --- |\n| |\n| |", "Image")
        assertEquals("Status\n\n", actual)
    }

    private fun input(
        seq: Long,
        run: String?,
        model: String?,
        tier: String? = null,
        type: String = "input.prompt",
    ) =
        testHistoryEvent(
            "event-$seq",
            seq,
            type = type,
            run = run,
            payload = payload(seq, model, tier),
        )

    private fun payload(seq: Long, model: String?, tier: String?): String {
        val annotation =
            if (model == null) ""
            else
                ",{\"type\":\"model\",\"selectedModel\":${JsonPrimitive(model)}" +
                    (tier?.let { ",\"serviceTier\":${JsonPrimitive(it)}" } ?: "") +
                    "}"
        return """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Input $seq"}$annotation]}}"""
    }
}
