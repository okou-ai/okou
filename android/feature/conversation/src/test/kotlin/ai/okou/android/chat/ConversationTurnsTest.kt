package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ReplyPhase.*
import org.junit.Assert.*
import org.junit.Test

class ConversationTurnsTest {
    private val runActions = ConversationTurnActions(runId = HISTORY_RUN)

    @Test
    fun savedTimelineAnchorsUsageToTheLatestSteerFailureAndAnEmptyCompletion() {
        val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val transcript =
            projectEvents(
                prompt(1),
                row(2),
                prompt(3),
                row(4),
                row(5, "run.failed"),
                done(6, nextRun),
            )
        val saved = checkNotNull(transcript.savedConversation)
        assertEquals(
            listOf(
                ConversationCompletionKey,
                "event-5",
                "event-4",
                "event-3",
                "event-2",
                "event-1",
            ),
            saved.timeline.map { it.key },
        )
        assertEquals(
            mapOf(ConversationCompletionKey to nextRun, "event-5" to HISTORY_RUN),
            saved.usageAnchors,
        )
        val failed = checkNotNull(saved.timeline[1].turnActions?.reply)
        assertEquals(Failed, failed.phase)
        assertEquals("event-3", failed.promptId)
        assertEquals("event-4", failed.message.id)
        assertEquals("event-1", saved.timeline[4].turnActions?.reply?.promptId)
    }

    @Test
    fun confirmedCompletionShowsTheSavedReplyEvenWithAnOlderPreviewSnapshot() {
        val input = prompt(1)
        val steer = prompt(2)
        val saved = row(3)
        val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val nextInput = prompt(5, run = nextRun)
        val abandoned = assistantMsg("abandoned", "I will check the", streaming = true)
        val live = abandoned.copy(id = "next-preview", runId = nextRun)
        val result =
            content(input, steer, saved, done(4), nextInput, output = liveOutput(abandoned, live))
        assertEquals(listOf(input.id, steer.id, saved.id, nextInput.id, live.id), result.ids())
        assertEquals(Completed, result.messages[2].summary?.phase)
    }

    @Test
    fun adjacentRepliesWithoutARunStaySeparateAndHaveNoWorkSummary() {
        val input = prompt(1)
        val reply = row(2)
        val delivery = row(4, run = null)
        val next = row(5, run = null)
        val turns = content(input, reply, done(3), delivery, next)
        assertEquals(listOf(input.id, reply.id, delivery.id, next.id), turns.ids())
        assertEquals(Completed, turns.messages[1].summary?.phase)
        assertNull(turns.messages[2].summary)
        assertNull(turns.messages.last().summary)
        assertNull(turns.completion)
    }

    @Test
    fun workDurationCountsSecondsUnderAMinuteThenWholeMinutes() {
        assertEquals(WorkDuration(0, 0, 1), workDuration(200))
        assertEquals(WorkDuration(0, 0, 46), workDuration(46_000))
        assertEquals(WorkDuration(0, 1, 0), workDuration(59_500))
        assertEquals(WorkDuration(0, 1, 0), workDuration(84_000))
        assertEquals(WorkDuration(0, 2, 0), workDuration(90_000))
        assertEquals(WorkDuration(1, 0, 0), workDuration(3_599_500))
        assertEquals(WorkDuration(2, 0, 0), workDuration(7_170_000))
        assertEquals(WorkDuration(2, 5, 0), workDuration(7_490_000))
    }

    @Test
    fun branchUsesLastSavedOutputInEachSteeredTurnAndNeverTheStatus() {
        val timeline = content(prompt(1), row(2), row(3), prompt(4), row(5), row(6, "run.failed"))
        val forks = timeline.messages.mapNotNull { it.turnActions?.reply?.forkMessage }
        assertEquals(setOf("event-3", "event-5"), forks.map { it.id }.toSet())
        val reply = forks.first()
        assertFalse(reply.copy(streaming = true).canFork())
        assertFalse(reply.copy(sourceSeqId = null).canFork())
        assertFalse(reply.copy(runId = null).canFork())
        assertFalse(reply.copy(status = "run.completed").canFork())
    }

    @Test
    fun promptlessEmptyCompletionCarriesTurnActionsOnCompletionRow() {
        val timeline = content(done(1))
        assertTrue(timeline.messages.isEmpty())
        assertCompletionAnchor(timeline, null, runActions)
    }

    private fun assertCompletionAnchor(
        turns: ConversationContent,
        anchorKey: String?,
        turnActions: ConversationTurnActions? = null,
    ) {
        assertEquals(anchorKey, turns.completion?.anchorKey)
        assertEquals(turnActions, turns.completion?.turnActions)
    }

    private fun ConversationContent.ids() = messages.map { it.message.id }

    private fun promptPayload(text: String) =
        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}"""

    private fun preview(
        id: String,
        text: String,
        disposition: ConversationLocalMessageDisposition,
    ) = ConversationLocalMessage(id, text, disposition)

    private fun assistantMsg(id: String, text: String, streaming: Boolean = false) =
        testReply(text, id = id, runId = HISTORY_RUN, streaming = streaming)

    private fun liveOutput(vararg messages: HistoryMessage) =
        RunOutputState(CHAT_PERSONAL, messages.toList(), RunOutputPhase.Live)

    private fun prompt(
        seq: Long,
        payload: String = promptPayload("Prompt $seq"),
        run: String? = HISTORY_RUN,
        revoke: String? = null,
        time: String = "10:00:00",
    ) = row(seq, "input.prompt", payload, run, revoke, time)

    private fun done(
        seq: Long,
        run: String? = HISTORY_RUN,
        payload: String = "null",
        time: String = "10:00:00",
    ) = row(seq, "run.completed", payload, run, time = time)

    private fun row(
        seq: Long,
        type: String = "output.message",
        payload: String = if (type == "output.message") """{"content":"Reply $seq"}""" else "null",
        run: String? = HISTORY_RUN,
        revoke: String? = null,
        time: String = "10:00:00",
    ) =
        testHistoryEvent(
            "event-$seq",
            seq,
            type = type,
            payload = payload,
            run = run,
            revoke = revoke,
            createdAt = "2026-11-24T${time}Z",
        )

    private fun content(
        vararg rows: HistoryEvent,
        output: RunOutputState = RunOutputState(),
        previews: List<ConversationLocalMessage> = emptyList(),
    ) = conversationContent(projectEvents(*rows), output, CHAT_PERSONAL, previews, emptySet())
}
