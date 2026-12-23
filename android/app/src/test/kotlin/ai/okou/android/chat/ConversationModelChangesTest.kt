package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.historyEventWire
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ConversationModelChangesTest {
    @Test
    fun modelAndSpeedChangesBelongToDistinctRunsRatherThanSteersOrQueuedInputs() {
        val history =
            transcript(
                input(1, "one", "auto"),
                input(2, "two", "okou-1.0"),
                input(3, "two", "steer-must-not-replace-capture"),
                input(4, null, "unclaimed"),
                input(5, "three", "gpt-model", "priority"),
                input(6, "four", "gpt-model", "ultrafast"),
                input(7, "five", "gpt-model", "priority"),
                input(8, "six", "gpt-model"),
            )
        assertEquals(
            listOf(
                null,
                null,
                null,
                null,
                HistoryModelChangeKind.Model,
                HistoryModelChangeKind.Speed,
                HistoryModelChangeKind.Speed,
                HistoryModelChangeKind.FastMode,
            ),
            history.messages.map { it.modelChange?.kind },
        )
        assertEquals("gpt-model", history.messages[4].modelChange?.selection?.selectedModel)
        assertTrue(checkNotNull(history.messages[4].modelChange).selection.fast)
        assertFalse(checkNotNull(history.messages.last().modelChange).selection.fast)
        assertNull(history.messages[3].runModel)
    }

    @Test
    fun missingHistoricalAnnotationBreaksComparisonAndRejectedInputsDoNotChangeIt() {
        val history =
            transcript(
                input(1, "one", "original"),
                input(2, "two", null),
                input(3, "three", "next"),
                input(4, "rejected", "rejected", type = "input.rejected"),
                input(5, "four", "next", "priority", type = "input.automation"),
            )
        assertEquals(
            listOf(
                null,
                null,
                null,
                null,
                HistoryModelChange(
                    HistoryModelChangeKind.FastMode,
                    HistoryModelSelection("next", ChatArchiveChatThreadsItemServiceTier.PRIORITY),
                ),
            ),
            history.messages.map { it.modelChange },
        )
        assertNull(history.messages[3].runModel)
        assertEquals(listOf("Input 5"), history.messages.last().blocks.map { it.text })
    }

    @Test
    fun claimedReplacementAddsOnlyTheConfirmedNotice() {
        val queued = input(2, null, null)
        val first = input(1, "one", "original")
        assertTrue(transcript(first, queued).messages.all { it.modelChange == null })
        val claimed =
            HistoryEvent.decode(
                historyEventWire(
                    "event-3",
                    3,
                    type = "input.prompt",
                    run = "two",
                    revoke = queued.id,
                    payload = payload(3, "confirmed", null),
                ),
            )
        val history = transcript(first, queued, claimed)
        assertEquals(listOf(first.id, claimed.id), history.messages.map { it.id })
        assertEquals("confirmed", history.messages.last().modelChange?.selection?.selectedModel)
        assertEquals("confirmed", history.messages.last().runModel?.selectedModel)
    }

    private fun input(
        seq: Long,
        run: String?,
        model: String?,
        tier: String? = null,
        type: String = "input.prompt",
    ) =
        HistoryEvent.decode(
            historyEventWire(
                "event-$seq",
                seq,
                type = type,
                run = run,
                payload = payload(seq, model, tier),
            ),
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

    private fun transcript(vararg rows: HistoryEvent): HistoryTranscript =
        projectHistory(
            HistoryCheckpoint(
                CHAT_PERSONAL,
                rows.toList(),
                HistoryCursor(rows.last().id, rows.last().seqId),
            ),
        )
}
