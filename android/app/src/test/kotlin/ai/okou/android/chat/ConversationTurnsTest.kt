package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.historyEventWire
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationTurnsTest {
    @Test
    fun consumedInputKeepsWaitingActivityUntilHistoryReplacesTheQueuedPrompt() {
        val queued = row(1, "input.prompt", run = null)
        val consumed =
            ComposerMessagePreview(queued.id, CHAT_PERSONAL, "Prompt 1", TextDisposition.Consumed)
        val stale = content(queued, previews = listOf(consumed))
        assertTrue(stale.waitingToStart)
        assertEquals(queued.id, stale.messages.single().key)
        assertTrue(stale.queue.isEmpty())

        val claimed = row(2, "input.prompt", revoke = queued.id)
        val current = content(queued, claimed, previews = listOf(consumed))
        assertFalse(current.waitingToStart)
        assertEquals(queued.id, current.messages.single().key)
        assertEquals(claimed.id, current.messages.single().message.id)

        val completed = row(3, "run.completed")
        val settled = content(queued, claimed, completed, previews = listOf(consumed))
        assertFalse(settled.waitingToStart)
        assertEquals(queued.id, settled.messages.single().key)
        assertEquals(queued.id, settled.completion?.anchorKey)
    }

    @Test
    fun feedbackWithoutReplyOwnsOneHeaderInItsDisplayTurn() {
        val input = row(1, "input.prompt")
        val reply = row(2)
        val blank = row(2, payload = """{"content":" \n"}""")
        val steer = row(3, "input.prompt")
        val legacy = row(4, "output.error", payload = """{"error":"Could not continue"}""")
        val failed = row(5, "run.failed")
        val stopped = row(6, "run.cancelled")
        fun headers(vararg rows: HistoryEvent) =
            content(*rows).messages.mapNotNull { entry ->
                entry.feedbackHeaderPhase?.let { entry.message.id to it }
            }

        assertEquals(listOf(failed.id to ReplyPhase.Failed), headers(input, failed))
        assertEquals(listOf(failed.id to ReplyPhase.Failed), headers(input, blank, failed))
        assertEquals(listOf(stopped.id to ReplyPhase.Stopped), headers(input, blank, stopped))
        assertEquals(
            listOf(stopped.id to ReplyPhase.Stopped),
            headers(input, reply, steer, stopped),
        )
        assertEquals(listOf(failed.id to ReplyPhase.Failed), headers(input, legacy, failed))
        assertEquals(listOf(legacy.id to ReplyPhase.Stopped), headers(input, legacy, stopped))
        assertTrue(headers(input, reply, legacy, failed).isEmpty())
        assertTrue(headers(input, reply, stopped).isEmpty())
    }

    @Test
    fun retainedStreamingTextStaysAboveTheSameFailureCard() {
        val input = row(1, "input.prompt")
        val legacy = row(2, "output.error", payload = """{"error":"Could not continue"}""")
        val failure = row(3, "run.failed")
        val preview =
            HistoryMessage(
                "streaming-reply",
                HISTORY_RUN,
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, "Draft kept after the failure")),
            )
        val stream = RunOutputState(CHAT_PERSONAL, listOf(preview), RunOutputPhase.Live)
        val before = content(input, legacy, output = stream).messages
        val after = content(input, legacy, failure, output = stream).messages
        assertEquals(listOf(input.id, preview.id, legacy.id), before.map { it.message.id })
        assertEquals(listOf(input.id, preview.id, failure.id), after.map { it.message.id })
        assertEquals(legacy.id, after.last().key)
        assertEquals(ReplyPhase.Failed, after[1].summary?.phase)
        assertTrue(after.none { it.feedbackHeaderPhase != null })
    }

    @Test
    fun confirmedCompletionShowsTheSavedReplyEvenWithAnOlderPreviewSnapshot() {
        val input = row(1, "input.prompt")
        val steer = row(2, "input.prompt")
        val saved = row(3)
        val completed = row(4, "run.completed")
        val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val nextInput = row(5, "input.prompt", run = nextRun)
        val abandoned =
            HistoryMessage(
                "abandoned",
                HISTORY_RUN,
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, "I will check the")),
                streaming = true,
            )
        val live = abandoned.copy(id = "next-preview", runId = nextRun)
        val staleOutput =
            RunOutputState(CHAT_PERSONAL, listOf(abandoned, live), RunOutputPhase.Live)

        val result = content(input, steer, saved, completed, nextInput, output = staleOutput)
        assertEquals(
            listOf(input.id, steer.id, saved.id, nextInput.id, live.id),
            result.messages.map { it.message.id },
        )
        assertEquals(ReplyPhase.Completed, result.messages[2].summary?.phase)
    }

    @Test
    fun structuredFailureReplacesLegacyFeedbackInPlaceWithinItsTurn() {
        val input = row(1, "input.prompt")
        val legacy = row(2, "output.error", payload = """{"error":"Could not continue"}""")
        val failure = row(3, "run.failed")
        val laterLegacy = row(4, "output.error", payload = """{"error":"Could not continue"}""")
        val firstCard = content(input, legacy).messages.last()
        val upgraded = content(input, legacy, failure).messages.last()
        assertEquals(legacy.id, firstCard.key)
        assertEquals(firstCard.key, upgraded.key)
        assertEquals(failure.id, upgraded.message.id)
        assertTrue(upgraded.includes(legacy.id))
        assertTrue(upgraded.includes(failure.id))
        assertEquals(
            listOf(input.id, failure.id),
            content(input, legacy, failure).messages.map { it.message.id },
        )

        val structuredFirst = content(input, failure, laterLegacy).messages.last()
        assertEquals(failure.id, structuredFirst.key)
        assertEquals(failure.id, structuredFirst.message.id)
        assertTrue(structuredFirst.includes(laterLegacy.id))

        val steer = row(5, "input.prompt")
        val nextError = row(6, "output.error", payload = """{"error":"New failure"}""")
        assertEquals(
            listOf(input.id, failure.id, steer.id, nextError.id),
            content(input, failure, laterLegacy, steer, nextError).messages.map { it.message.id },
        )
    }

    @Test
    fun steerSplitsTheWorkAtSubmissionBeforeAndAfterClaimWhileAutomationWaits() {
        val queued = row(1, "input.prompt", run = null, time = "10:00:00")
        val delivered = row(2, "input.prompt", time = "10:01:00", revoke = queued.id)
        val first = row(3, time = "10:01:20")
        val second = row(4, time = "10:01:30")
        val automation = row(5, "input.automation", run = null)
        val payload =
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Prompt 6"}]}}"""
        val steer = row(6, "input.prompt", payload, run = null, time = "10:01:46")
        val claimed = row(7, "input.prompt", payload, time = "10:01:49", revoke = steer.id)
        val local =
            ComposerMessagePreview(steer.id, CHAT_PERSONAL, "Prompt 6", TextDisposition.Queued)
        val preview =
            content(queued, delivered, first, second, automation, previews = listOf(local))
        val firstTurn =
            content(queued, delivered, first, second, automation, steer, previews = listOf(local))
        assertEquals(
            listOf(delivered.id, second.id, steer.id),
            firstTurn.messages.map { it.message.id },
        )
        assertEquals(preview.messages.map { it.key }, firstTurn.messages.map { it.key })
        assertEquals(listOf(automation.id), firstTurn.queue.map { it.message.id })
        val earlier = firstTurn.messages[1]
        assertEquals(first.id, earlier.key)
        assertEquals(listOf(first.id), earlier.earlier.map { it.id })
        assertEquals(ReplyPhase.Continued, earlier.summary?.phase)
        assertEquals(46_000L, earlier.summary?.elapsedMillis(0L))
        assertNull(firstTurn.messages.last().summary)

        val nextReply = row(8, time = "10:02:00")
        val completed = row(9, "run.completed", time = "10:02:05")
        val current =
            content(queued, delivered, first, second, automation, steer, claimed, nextReply)
        assertEquals(first.id, current.messages[1].key)
        assertEquals(earlier.summary, current.messages[1].summary)
        assertEquals(steer.id, current.messages[2].key)
        assertEquals(claimed.id, current.messages[2].message.id)
        assertTrue(current.messages[2].includes(steer.id))
        assertEquals(ReplyPhase.Replying, current.messages.last().summary?.phase)
        assertTrue(current.messages.last().earlier.isEmpty())
        assertEquals(listOf(automation.id), current.queue.map { it.message.id })
        val finished =
            content(
                queued,
                delivered,
                first,
                second,
                automation,
                steer,
                claimed,
                nextReply,
                completed,
            )
        assertEquals(19_000L, finished.messages.last().summary?.elapsedMillis(0))
    }

    @Test
    fun theFollowupKeyIsTheLatestUserInputOnceItsRunCompleted() {
        val input = row(1, "input.prompt", time = "10:00:00")
        val reply = row(2, time = "10:00:25")
        val completed = row(3, "run.completed", time = "10:00:46")
        assertNull(transcript(input, reply).followupKey)
        val finished = checkNotNull(content(input, reply, completed).completion)
        assertEquals(reply.id, finished.anchorKey)
        assertEquals(input.id, finished.followupKey)
        assertEquals(
            java.time.Instant.parse("2026-11-24T10:00:46Z").toEpochMilli(),
            finished.completedAtMillis,
        )
        assertEquals(
            46_000L,
            content(input, reply, completed).messages.last().summary?.elapsedMillis(0),
        )

        val newRun = row(4, "input.prompt", run = "second-run", time = "10:01:00")
        assertNull(transcript(input, reply, completed, newRun).followupKey)
        assertNull(content(input, reply, completed, newRun).completion)
        val newRunCompleted = row(5, "run.completed", run = "second-run")
        assertEquals(
            newRun.id,
            content(input, reply, completed, newRun, newRunCompleted).completion?.followupKey,
        )

        val pending = row(4, "input.prompt", run = null)
        assertNull(transcript(input, reply, completed, pending).followupKey)
        val rejected =
            row(
                4,
                "input.rejected",
                run = null,
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Rejected"}]}}""",
            )
        val olderCompletion = checkNotNull(content(input, reply, completed, rejected).completion)
        assertEquals(reply.id, olderCompletion.anchorKey)
        assertNull(olderCompletion.followupKey)

        val local = ComposerMessagePreview("local", CHAT_PERSONAL, "Next", TextDisposition.Rejected)
        val localCompletion =
            checkNotNull(content(input, reply, completed, previews = listOf(local)).completion)
        assertNull(localCompletion.followupKey)
    }

    @Test
    fun aConfirmedStreamingReplyDoesNotAddAnotherStep() {
        val input = row(1, "input.prompt")
        val first = row(2)
        val second = row(3)
        val preview =
            HistoryMessage(
                second.id,
                HISTORY_RUN,
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, "Typing")),
            )
        val stream = RunOutputState(CHAT_PERSONAL, listOf(preview), RunOutputPhase.Live)
        val streaming = content(input, first, output = stream).messages.last()
        val confirmed = content(input, first, second, output = stream).messages.last()
        assertEquals(listOf(first.id), confirmed.earlier.map { it.id })
        assertEquals(streaming.key, confirmed.key)
        assertEquals(streaming.message.id, confirmed.message.id)
        val stopped = row(4, "run.cancelled")
        val stopping = content(input, first, stopped, output = stream).messages
        assertEquals(listOf(input.id, second.id, stopped.id), stopping.map { it.message.id })
        assertEquals(ReplyPhase.Stopped, stopping[1].summary?.phase)
    }

    @Test
    fun aCompletedEventWithABodyIsTheLatestReplyOfItsTurn() {
        val input = row(1, "input.prompt", time = "10:00:00")
        val earlier = row(2)
        val completed =
            row(3, "run.completed", payload = """{"content":"Final answer"}""", time = "10:00:46")

        val turns = content(input, earlier, completed)
        val reply = turns.messages.last()
        assertEquals(listOf(input.id, completed.id), turns.messages.map { it.message.id })
        assertEquals("Final answer", reply.message.blocks.single().text)
        assertEquals(listOf(earlier.id), reply.earlier.map { it.id })
        assertEquals(ReplyPhase.Completed, reply.summary?.phase)
        assertEquals(46_000L, reply.summary?.elapsedMillis(0))
        assertEquals(earlier.id, turns.completion?.anchorKey)
    }

    @Test
    fun aReplyWithoutARunHasNoWorkSummary() {
        val input = row(1, "input.prompt")
        val reply = row(2)
        val completed = row(3, "run.completed")
        val delivery = row(4, run = null)
        val turns = content(input, reply, completed, delivery)

        assertEquals(listOf(input.id, reply.id, delivery.id), turns.messages.map { it.message.id })
        assertEquals(ReplyPhase.Completed, turns.messages[1].summary?.phase)
        assertNull(turns.messages.last().summary)
        assertNull(turns.completion)
    }

    @Test
    fun earlierArtifactsFollowTheLatestReplyOnlyOnce() {
        val checklist = "/artifacts/aaaaaaaaaa.md"
        val notes = "/artifacts/bbbbbbbbbb.md"
        fun message(id: String, body: String) =
            HistoryMessage(
                id,
                HISTORY_RUN,
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, body)),
            )
        val first = message("first", "[Checklist]($checklist) and [Notes]($notes)")
        val second = message("second", "[Notes again]($notes)")
        val latest = message("latest", "[Current checklist]($checklist)")
        assertEquals(
            ReplyArtifactGroup(listOf(ReplyArtifact(notes, "Notes")), followsCard = true),
            ReplyMarkdown(
                    latest.blocks,
                    interactiveLinks = true,
                    earlier = earlierReplyArtifacts(listOf(first, second)),
                )
                .footer,
        )
    }

    @Test
    fun workDurationCarriesSecondsAndMinutesAtRoundedBoundaries() {
        assertEquals(WorkDuration(0, 0, 46), workDuration(46_000))
        assertEquals(WorkDuration(0, 1, 0), workDuration(59_500))
        assertEquals(WorkDuration(0, 1, 24), workDuration(84_000))
        assertEquals(WorkDuration(1, 0, 0), workDuration(3_599_500))
        assertEquals(WorkDuration(2, 0, 0), workDuration(7_170_000))
        assertEquals(WorkDuration(2, 5, 0), workDuration(7_490_000))
    }

    @Test
    fun aSuggestionAppendsToTheDraftAndARepeatedTapSelectsAnExactLine() {
        val first = insertConversationFollowup("Make a checklist with timings", "Make a checklist")
        assertEquals("Make a checklist with timings\nMake a checklist", first.text)
        assertEquals(TextRange(first.text.length), first.selection)
        val second = insertConversationFollowup(first.text, "Make a checklist")
        assertEquals(first.text, second.text)
        assertEquals(TextRange(first.text.indexOf('\n') + 1, first.text.length), second.selection)
    }

    @Test
    fun aRepeatedMultilineSuggestionSelectsTheWholeDraftRange() {
        val prompt = "Make a checklist.\nInclude the deadlines."
        val existing = "Existing notes"
        val first = insertConversationFollowup(existing, prompt)
        assertEquals("$existing\n$prompt", first.text)

        val draft = "${first.text}\nKeep this too."
        val repeated = insertConversationFollowup(draft, prompt)
        assertEquals(draft, repeated.text)
        assertEquals(TextRange(existing.length + 1, first.text.length), repeated.selection)
    }

    @Test
    fun branchUsesLastSavedOutputInEachSteeredTurnAndNeverTheStatus() {
        val timeline =
            content(
                row(1, "input.prompt"),
                row(2),
                row(3),
                row(4, "input.prompt"),
                row(5),
                row(6, "run.failed"),
            )
        val forks = timeline.messages.mapNotNull { it.turnActions?.reply?.forkMessage }
        assertEquals(setOf("event-3", "event-5"), forks.map { it.id }.toSet())
        val reply = forks.first()
        assertFalse(reply.copy(streaming = true).canFork())
        assertFalse(reply.copy(sourceSeqId = null).canFork())
        assertFalse(reply.copy(runId = null).canFork())
        assertFalse(reply.copy(status = "run.completed").canFork())
    }

    @Test
    fun textlessCompletedTurnAttachesRunActionsToEndedUserPrompt() {
        val timeline = content(row(1, "input.prompt"), row(2, "run.completed"))
        val prompt = timeline.messages.single()
        assertEquals("event-1", prompt.key)
        assertEquals(ConversationTurnActions(runId = HISTORY_RUN), prompt.turnActions)
        assertEquals("event-1", timeline.completion?.anchorKey)
        assertNull(timeline.completion?.turnActions)
    }

    @Test
    fun steeredTurnEndingWithEmptyCompletionAttachesRunActionsToFinalSteer() {
        val timeline =
            content(
                row(1, "input.prompt"),
                row(2, "output.message"),
                row(3, "input.prompt"),
                row(4, "run.completed"),
            )
        assertEquals(listOf("event-1", "event-2", "event-3"), timeline.messages.map { it.key })
        assertNull(timeline.messages[0].turnActions)
        assertEquals(HISTORY_RUN, timeline.messages[1].turnActions?.runId)
        assertEquals("event-2", timeline.messages[1].turnActions?.reply?.message?.id)
        assertEquals(ConversationTurnActions(runId = HISTORY_RUN), timeline.messages[2].turnActions)
        assertEquals("event-3", timeline.completion?.anchorKey)
        assertNull(timeline.completion?.turnActions)
    }

    @Test
    fun promptlessEmptyCompletionCarriesTurnActionsOnCompletionRow() {
        val timeline = content(row(1, "run.completed"))
        assertTrue(timeline.messages.isEmpty())
        assertNull(timeline.completion?.anchorKey)
        assertEquals(ConversationTurnActions(runId = HISTORY_RUN), timeline.completion?.turnActions)
    }

    @Test
    fun conversationTimelineKeepsUserPromptFreeOfActionsDuringAndAfterProcessing() {
        val active = content(row(1, "input.prompt"))
        val prompt = active.messages.single()
        assertNull(prompt.turnActions)

        val running =
            conversationTimeline(
                content = active.messages,
                activity = ai.okou.android.R.string.conversation_processing,
                activeMessage = prompt,
                replying = false,
                completion = null,
                summarizeRun = HISTORY_RUN,
                nextModelNotice = null,
            )
        val activityRow = running.first() as ConversationActivityRow
        val promptRow = running[1] as ConversationMessage
        assertTrue(activityRow.showHeader)
        assertEquals(ConversationTurnActions(runId = HISTORY_RUN), activityRow.turnActions)
        assertNull(promptRow.turnActions)

        // When stop settles and clears the active activity before run.cancelled arrives, the
        // bare user prompt stays clean without an orphaned left-aligned action bar.
        val settled =
            conversationTimeline(
                content = active.messages,
                activity = null,
                activeMessage = null,
                replying = false,
                completion = null,
                summarizeRun = null,
                nextModelNotice = null,
            )
        assertNull((settled.single() as ConversationMessage).turnActions)
    }

    @Test
    fun sameRunTextlessSteersOmitActionsWhileEndedEmptyRunsKeepThem() {
        val liveSteers = content(row(1, "input.prompt"), row(2, "input.prompt"))
        assertEquals(listOf("event-1", "event-2"), liveSteers.messages.map { it.key })
        assertTrue(liveSteers.messages.all { it.turnActions == null })

        val completedSteers =
            content(row(1, "input.prompt"), row(2, "input.prompt"), row(3, "run.completed"))
        assertEquals(listOf("event-1", "event-2"), completedSteers.messages.map { it.key })
        assertNull(completedSteers.messages[0].turnActions)
        assertEquals(
            ConversationTurnActions(runId = HISTORY_RUN),
            completedSteers.messages[1].turnActions,
        )
        assertEquals("event-2", completedSteers.completion?.anchorKey)
        assertNull(completedSteers.completion?.turnActions)

        val nextRun = "second-run"
        val midHistory =
            content(
                row(1, "input.prompt", run = HISTORY_RUN),
                row(2, "run.completed", run = HISTORY_RUN),
                row(3, "input.prompt", run = nextRun),
                row(4, "output.message", run = nextRun),
                row(5, "run.completed", run = nextRun),
            )
        assertEquals(listOf("event-1", "event-3", "event-4"), midHistory.messages.map { it.key })
        assertEquals(
            ConversationTurnActions(runId = HISTORY_RUN),
            midHistory.messages[0].turnActions,
        )
        assertNull(midHistory.messages[1].turnActions)
        assertEquals(nextRun, midHistory.messages[2].turnActions?.runId)
        assertEquals("event-4", midHistory.messages[2].turnActions?.reply?.message?.id)
        assertEquals("event-4", midHistory.completion?.anchorKey)
        assertNull(midHistory.completion?.turnActions)
    }

    private fun row(
        sequence: Long,
        type: String = "output.message",
        payload: String =
            when (type) {
                "input.prompt" ->
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Prompt $sequence"}]}}"""
                "output.message" -> """{"content":"Reply $sequence"}"""
                else -> "null"
            },
        run: String? = HISTORY_RUN,
        revoke: String? = null,
        time: String = "10:00:00",
    ) =
        HistoryEvent.decode(
            historyEventWire(
                "event-$sequence",
                sequence,
                type = type,
                payload = payload,
                run = run,
                revoke = revoke,
                createdAt = "2026-11-24T${time}Z",
            ),
        )

    private fun transcript(vararg rows: HistoryEvent): HistoryTranscript {
        val last = rows.last()
        return projectHistory(
            HistoryCheckpoint(CHAT_PERSONAL, rows.toList(), HistoryCursor(last.id, last.seqId)),
        )
    }

    private fun content(
        vararg rows: HistoryEvent,
        output: RunOutputState = RunOutputState(),
        previews: List<ComposerMessagePreview> = emptyList(),
    ): ConversationContent =
        conversationContent(transcript(*rows), output, CHAT_PERSONAL, previews, emptySet())
}
