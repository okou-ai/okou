package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ReplyPhase.*
import ai.okou.android.feature.conversation.R
import org.junit.Assert.*
import org.junit.Test

class ConversationTurnsTest {
    private val runActions = ConversationTurnActions(runId = HISTORY_RUN, usageAnchor = true)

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
        val saved = transcript.savedConversation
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
            saved.timeline
                .mapNotNull { row ->
                    saved.timeline.usageRunId(row, transcript.terminatedRunIds)?.let {
                        row.key to it
                    }
                }
                .toMap(),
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
    fun partialOutputBeforeANewerRunKeepsItsActionsAndUsageOnTheStop() {
        val earlier = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val later = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        val partial = assistantMsg("partial", "Draft", streaming = true)
        val next = partial.copy(id = "next", runId = later)
        val result =
            content(
                prompt(1, run = earlier),
                row(2, run = earlier),
                done(3, earlier),
                prompt(4),
                row(5),
                prompt(6),
                row(7, "run.cancelled"),
                prompt(8, run = later),
                output = liveOutput(partial, next),
            )
        val rows = result.messages
        assertEquals(
            listOf(
                "event-1",
                "event-2",
                "event-4",
                "event-5",
                "event-6",
                "partial",
                "event-7",
                "event-8",
                "next",
            ),
            result.ids(),
        )
        val stop = checkNotNull(rows[6].turnActions)
        assertEquals(partial, stop.reply?.message)
        assertEquals("event-6", stop.reply?.promptId)
        assertEquals(Stopped, stop.reply?.phase)
        assertTrue(stop.usageAnchor)
        assertFalse(checkNotNull(rows[3].turnActions).usageAnchor)
        assertEquals(Replying, rows.last().summary?.phase)
        assertNull(result.completion)
    }

    @Test
    fun aPendingPromptBeforeANewerRunReconcilesWithReceiptsAndTheAutomationQueue() {
        val queued = row(6, "input.automation", promptPayload("Task"), run = null)
        val later = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val transcript =
            projectEvents(
                prompt(1),
                row(2),
                done(3),
                prompt(4, run = null),
                prompt(5, run = later),
                queued,
            )
        fun display(
            disposition: ConversationLocalMessageDisposition,
            hidden: Set<String> = emptySet(),
        ) =
            conversationContent(
                transcript,
                RunOutputState(),
                CHAT_PERSONAL,
                listOf(preview("event-4", "Waiting", disposition)),
                hidden,
            )
        val pending = display(ConversationLocalMessageDisposition.Pending)
        assertEquals(listOf("event-1", "event-2", "event-4", "event-5"), pending.ids())
        assertEquals(queued.id, pending.queue.single().message.id)
        val rejected = display(ConversationLocalMessageDisposition.Rejected)
        assertTrue(rejected.messages[2].message.rejected)
        val retried = display(ConversationLocalMessageDisposition.Pending, setOf(queued.id))
        assertFalse(retried.messages[2].message.rejected)
        assertTrue(retried.queue.isEmpty())
        assertEquals(1, retried.queuedPosition)
        val revoked = display(ConversationLocalMessageDisposition.Revoked, setOf(queued.id))
        assertEquals(listOf("event-1", "event-2", "event-5"), revoked.ids())
        assertTrue(revoked.queue.isEmpty())
        assertEquals(0, revoked.queuedPosition)
        assertTrue(rejected.messages[2].message.rejected)
    }

    @Test
    fun automationOnlyQueuePlacesActivityWithoutSearchingTheTranscriptAgain() {
        val task = row(4, "input.automation", promptPayload("Task"), run = null)
        val transcript = projectEvents(prompt(1), row(2), done(3), task)
        val saved = transcript.savedConversation
        val waiting = ConversationActivityRow(R.string.conversation_run_queued, true, null)
        assertEquals(waiting, saved.timeline.first())
        assertEquals("event-2", saved.timeline[1].key)
        val hidden = saved.withChanges(emptyList(), emptyList(), setOf(task.id))
        assertTrue(hidden.queue.isEmpty())
        var reads = 0
        val messages =
            object : AbstractList<ConversationMessage>() {
                override val size = hidden.messages.size

                override fun get(index: Int): ConversationMessage {
                    reads++
                    return hidden.messages[index]
                }
            }
        val timeline =
            conversationTimeline(messages, null, hidden.queuedPosition, hidden.completion)
        assertEquals(waiting, timeline.first())
        assertEquals(0, reads)
        assertEquals(saved.timeline, timeline)
    }

    @Test
    fun hidingAnEmptyCompletionRestoresUsageToTheEarlierReplyOfThatRun() {
        val steer = HistoryMessage("steer", HISTORY_RUN, HistoryRole.User, emptyList())
        val end =
            HistoryMessage(
                "end",
                HISTORY_RUN,
                HistoryRole.Assistant,
                emptyList(),
                status = "run.completed",
            )
        val turns =
            conversationTurns(listOf(assistantMsg("reply", "Answer"), steer, end), emptySet())
        val terminated = setOf(HISTORY_RUN)
        val settled = conversationTimeline(turns.messages, null, null, turns.completion)
        val queued = conversationTimeline(turns.messages, null, 0, turns.completion)
        fun anchors(timeline: ConversationTimeline) =
            timeline.filter { timeline.usageRunId(it, terminated) != null }.map { it.key }

        assertEquals(listOf(ConversationCompletionKey), anchors(settled))
        assertEquals(listOf("reply"), anchors(queued))
    }

    @Test
    fun aLiveBlockAndLocalSendDoNotRevisitEarlierHistory() {
        val messages = buildList {
            repeat(300) { index ->
                val run = "run-$index"
                add(HistoryMessage("input-$index", run, HistoryRole.User, textBlocks("Question")))
                add(testReply("Answer", "reply-$index", run))
                add(
                    HistoryMessage(
                        "end-$index",
                        run,
                        HistoryRole.Assistant,
                        emptyList(),
                        status = "run.completed",
                    ),
                )
            }
            add(HistoryMessage("live", HISTORY_RUN, HistoryRole.User, textBlocks("Live")))
        }
        var earlierReads = 0
        val source =
            object : AbstractList<HistoryMessage>() {
                override val size = messages.size

                override fun get(index: Int): HistoryMessage {
                    if (index < messages.lastIndex) earlierReads++
                    return messages[index]
                }
            }
        val transcript = HistoryTranscript(source, HistoryExecution.Running, 0, HISTORY_RUN)
        val before = transcript.savedConversation.content
        earlierReads = 0
        val first = assistantMsg("stream", "First words", streaming = true)
        val local = preview("local", "Next", ConversationLocalMessageDisposition.Pending)
        val display =
            conversationContent(
                transcript,
                liveOutput(first),
                CHAT_PERSONAL,
                listOf(local),
                emptySet(),
            )
        assertEquals("live", before.messages.last().key)
        assertEquals(listOf("live", "stream", "local"), display.messages.takeLast(3).map { it.key })
        assertEquals("reply-0", display.messages[1].key)
        assertEquals(0, display.queuedPosition)
        assertEquals(0, earlierReads)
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
