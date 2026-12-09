package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestCodexServiceTier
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

    @Test
    fun activePreviewUsesOptimisticEditsAndDisappearsOnRollbackOrCompletion() {
        val history = transcript(input(1, "one", "original"))
        val chat =
            ConfirmedChat(
                CHAT_PERSONAL,
                title = "Chat",
                sortAt = CHAT_DATE,
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
                selectedModel = "original",
            )
        assertNull(history.activeModelChange(chat))
        val edit =
            ConversationModelEdit(
                SetThreadModelRequest(
                    model = "next",
                    eventId = "model-edit",
                    serviceTierEventId = "tier-edit",
                    codexServiceTier =
                        CanonicalOptional.Present(SetThreadModelRequestCodexServiceTier.FAST),
                ),
                expectedModel = null,
            )
        val effective = chat.withModelEdits(ConversationModelEdits(listOf(edit)))
        assertEquals(HistoryModelChangeKind.Model, history.activeModelChange(effective)?.kind)
        assertTrue(checkNotNull(history.activeModelChange(effective)).selection.fast)
        assertNull(history.activeModelChange(chat.withModelEdits(ConversationModelEdits())))
        for (execution in
            listOf(
                HistoryExecution.Completed,
                HistoryExecution.Cancelled,
                HistoryExecution.Failed,
            )) {
            assertNull(history.copy(execution = execution).activeModelChange(effective))
        }
    }

    @Test
    fun activeCaptureStaysWithItsFirstInputAndSpeedChangesHavePriorityOverFastMode() {
        val history =
            transcript(
                input(1, "one", "gpt-model", "ultrafast"),
                input(2, "one", "steer-model"),
            )
        val chat =
            ConfirmedChat(
                CHAT_PERSONAL,
                title = null,
                sortAt = CHAT_DATE,
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
                selectedModel = "gpt-model",
                serviceTier = ChatArchiveChatThreadsItemServiceTier.PRIORITY,
            )
        assertEquals(HistoryModelChangeKind.Speed, history.activeModelChange(chat)?.kind)
        assertTrue(checkNotNull(history.activeModelChange(chat)).selection.fast)
        assertNull(
            history.activeModelChange(
                chat.copy(serviceTier = ChatArchiveChatThreadsItemServiceTier.ULTRAFAST),
            ),
        )
        assertNull(transcript(input(1, null, "gpt-model")).activeModelChange(chat))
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
