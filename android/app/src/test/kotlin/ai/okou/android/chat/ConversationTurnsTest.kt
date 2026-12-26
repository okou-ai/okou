package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ReplyPhase.*
import ai.okou.android.feature.conversation.R as ConversationR
import androidx.annotation.StringRes
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ConversationTurnsTest {
    private val runActions = ConversationTurnActions(runId = HISTORY_RUN)

    @Test
    fun consumedInputKeepsWaitingActivityUntilHistoryReplacesTheQueuedPrompt() {
        val queued = prompt(1, run = null)
        val consumed =
            listOf(preview(queued.id, "Prompt 1", ConversationLocalMessageDisposition.Pending))
        val stale = content(queued, previews = consumed)
        assertTrue(stale.waitingToStart)
        assertEquals(queued.id, stale.messages.single().key)
        assertTrue(stale.queue.isEmpty())

        val claimed = prompt(2, revoke = queued.id)
        val current = content(queued, claimed, previews = consumed)
        assertFalse(current.waitingToStart)
        assertEquals(queued.id, current.messages.single().key)
        assertEquals(claimed.id, current.messages.single().message.id)

        val settled = content(queued, claimed, done(3), previews = consumed)
        assertFalse(settled.waitingToStart)
        assertEquals(queued.id, settled.messages.single().key)
        assertEquals(queued.id, settled.completion?.anchorKey)
    }

    @Test
    fun feedbackWithoutReplyOwnsOneHeaderInItsDisplayTurn() {
        val input = prompt(1)
        val reply = row(2)
        val blank = row(2, payload = """{"content":" \n"}""")
        val steer = prompt(3)
        val legacy = errorRow(4)
        val failed = row(5, "run.failed")
        val stopped = row(6, "run.cancelled")
        fun assertHeader(expected: Pair<String, ReplyPhase>?, vararg rows: HistoryEvent) =
            assertEquals(
                listOfNotNull(expected),
                content(*rows).messages.mapNotNull { e ->
                    e.feedbackHeaderPhase?.let { e.message.id to it }
                },
            )
        assertHeader(failed.id to Failed, input, failed)
        assertHeader(failed.id to Failed, input, blank, failed)
        assertHeader(stopped.id to Stopped, input, blank, stopped)
        assertHeader(stopped.id to Stopped, input, reply, steer, stopped)
        assertHeader(failed.id to Failed, input, legacy, failed)
        assertHeader(legacy.id to Stopped, input, legacy, stopped)
        assertHeader(null, input, reply, legacy, failed)
        assertHeader(null, input, reply, stopped)
    }

    @Test
    fun retainedStreamingTextStaysAboveTheSameFailureCard() {
        val input = prompt(1)
        val legacy = errorRow(2)
        val failure = row(3, "run.failed")
        val draft = assistantMsg("streaming-reply", "Draft kept after the failure")
        val stream = liveOutput(draft)
        val expected = listOf(input.id, draft.id, legacy.id)
        assertEquals(expected, content(input, legacy, output = stream).ids())
        val after = content(input, legacy, failure, output = stream)
        assertEquals(listOf(input.id, draft.id, failure.id), after.ids())
        assertEquals(legacy.id, after.messages.last().key)
        assertEquals(Failed, after.messages[1].summary?.phase)
        assertTrue(after.messages.none { it.feedbackHeaderPhase != null })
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
    fun structuredFailureReplacesLegacyFeedbackInPlaceWithinItsTurn() {
        val input = prompt(1)
        val legacy = errorRow(2)
        val failure = row(3, "run.failed")
        val laterLegacy = errorRow(4)
        val firstCard = content(input, legacy).messages.last()
        val upgradedContent = content(input, legacy, failure)
        val upgraded = upgradedContent.messages.last()
        assertEquals(legacy.id, firstCard.key)
        assertEquals(firstCard.key, upgraded.key)
        assertEquals(failure.id, upgraded.message.id)
        assertTrue(upgraded.includes(legacy.id))
        assertTrue(upgraded.includes(failure.id))
        assertEquals(listOf(input.id, failure.id), upgradedContent.ids())

        val structuredFirst = content(input, failure, laterLegacy).messages.last()
        assertEquals(failure.id, structuredFirst.key)
        assertEquals(failure.id, structuredFirst.message.id)
        assertTrue(structuredFirst.includes(laterLegacy.id))

        val steer = prompt(5)
        val nextError = errorRow(6, "New failure")
        val expected = listOf(input.id, failure.id, steer.id, nextError.id)
        assertEquals(expected, content(input, failure, laterLegacy, steer, nextError).ids())
    }

    @Test
    fun steerSplitsTheWorkAtSubmissionBeforeAndAfterClaimWhileAutomationWaits() {
        val queued = prompt(1, run = null, time = "10:00:00")
        val delivered = prompt(2, time = "10:01:00", revoke = queued.id)
        val first = row(3, time = "10:01:20")
        val second = row(4, time = "10:01:30")
        val auto = row(5, "input.automation", run = null)
        val base = arrayOf(queued, delivered, first, second, auto)
        val payload = promptPayload("Prompt 6")
        val steer = prompt(6, payload, run = null, time = "10:01:46")
        val claimed = prompt(7, payload, time = "10:01:49", revoke = steer.id)
        val local =
            listOf(preview(steer.id, "Prompt 6", ConversationLocalMessageDisposition.Pending))
        val previewContent = content(*base, previews = local)
        val firstTurn = content(*base, steer, previews = local)
        assertEquals(listOf(delivered.id, second.id, steer.id), firstTurn.ids())
        assertEquals(previewContent.keys(), firstTurn.keys())
        assertEquals(listOf(auto.id), firstTurn.queue.map { it.message.id })
        val earlier = firstTurn.messages[1]
        assertEquals(first.id, earlier.key)
        assertEquals(listOf(first.id), earlier.workIds())
        assertEquals(Continued, earlier.summary?.phase)
        assertEquals(46_000L, earlier.summary?.elapsedMillis(0L))
        assertNull(firstTurn.messages.last().summary)

        val nextReply = row(8, time = "10:02:00")
        val current = content(*base, steer, claimed, nextReply)
        assertEquals(first.id, current.messages[1].key)
        assertEquals(earlier.summary, current.messages[1].summary)
        assertEquals(steer.id, current.messages[2].key)
        assertEquals(claimed.id, current.messages[2].message.id)
        assertTrue(current.messages[2].includes(steer.id))
        assertEquals(Replying, current.messages.last().summary?.phase)
        assertTrue(current.messages.last().work.isEmpty())
        assertEquals(listOf(auto.id), current.queue.map { it.message.id })
        val finished = content(*base, steer, claimed, nextReply, done(9, time = "10:02:05"))
        assertEquals(19_000L, finished.messages.last().summary?.elapsedMillis(0))
    }

    @Test
    fun lateSteerTakesOnlyTheFinalReplyOnSuccessfulRefresh() = runTest {
        val start = prompt(1)
        val pending = prompt(2, run = null, time = "10:00:10")
        val earlier = row(3, time = "10:00:15")
        val answer = row(4, time = "10:00:20")
        val delivered = prompt(5, promptPayload("Prompt 2"), revoke = pending.id, time = "10:00:25")
        val completed = done(6, time = "10:00:30")
        val rows = listOf(start, pending, earlier, answer)
        val cached = HistoryCheckpoint(CHAT_PERSONAL, rows, HistoryCursor(answer.id, answer.seqId))
        val service =
            object : TestChatService() {
                override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                    HistoryPage(
                        listOf(delivered, completed),
                        HistoryCursor(completed.id, completed.seqId),
                        hasMore = false,
                    )
            }
        val refreshed = ConversationHistorySync(service).synchronize(CHAT_PERSONAL, cached)
        val history = projectHistory(refreshed)
        val turns =
            conversationContent(history, RunOutputState(), CHAT_PERSONAL, emptyList(), emptySet())

        assertEquals(listOf(start.id, earlier.id, delivered.id, answer.id), turns.ids())
        assertEquals(pending.id, turns.messages[2].key)
        val reply = turns.messages.last()
        assertEquals(20_000L, reply.summary?.elapsedMillis(0))
        assertEquals(delivered.id, reply.turnActions?.reply?.promptId)
        assertEquals(answer.seqId, reply.turnActions?.reply?.forkMessage?.sourceSeqId)
        assertCompletionAnchor(turns, answer.id)
        assertEquals(delivered.id, turns.completion?.followupKey)
        assertEquals(completed.seqId, history.readBoundary?.seqId)
    }

    @Test
    fun optionsInFoldedOutputsOnlyAffectTheirOwnDisplayTurn() {
        val context = ConversationActionContext(CHAT_PERSONAL, chatFormsEnabled = true)
        val card = row(2, payload = """{"content":${JsonPrimitive(PlanOptionsFence)}}""")
        val withCard = checkNotNull(content(prompt(1), card, row(3), done(4)).completion)
        assertTrue(withCard.replies.any { it.hasOptionsCard(context) })

        // The new input starts a separate turn even though it steers the very same run.
        val steer = prompt(3)
        val plain = checkNotNull(content(prompt(1), card, steer, row(4), done(5)).completion)
        assertEquals(steer.id, plain.followupKey)
        assertFalse(plain.replies.any { it.hasOptionsCard(context) })
    }

    @Test
    fun theFollowupKeyIsTheLatestUserInputOnceItsRunCompleted() {
        val input = prompt(1, time = "10:00:00")
        val reply = row(2, time = "10:00:25")
        val base = arrayOf(input, reply, done(3, time = "10:00:46"))
        assertNull(projectEvents(input, reply).followupKey)
        val doneContent = content(*base)
        val finished = checkNotNull(doneContent.completion)
        assertEquals(reply.id, finished.anchorKey)
        assertEquals(input.id, finished.followupKey)
        val expectedToEpochMilli = java.time.Instant.parse("2026-11-24T10:00:46Z").toEpochMilli()
        assertEquals(expectedToEpochMilli, finished.completedAtMillis)
        assertEquals(46_000L, doneContent.messages.last().summary?.elapsedMillis(0))

        val newRun = prompt(4, run = "second-run", time = "10:01:00")
        assertNull(projectEvents(*base, newRun).followupKey)
        assertNull(content(*base, newRun).completion)
        assertEquals(
            newRun.id,
            content(*base, newRun, done(5, "second-run")).completion?.followupKey,
        )

        assertNull(projectEvents(*base, prompt(4, run = null)).followupKey)
        val rejected = row(4, "input.rejected", promptPayload("Rejected"), null)
        val olderCompletion = checkNotNull(content(*base, rejected).completion)
        assertEquals(reply.id, olderCompletion.anchorKey)
        assertNull(olderCompletion.followupKey)

        val local = listOf(preview("local", "Next", ConversationLocalMessageDisposition.Rejected))
        assertNull(checkNotNull(content(*base, previews = local).completion).followupKey)
    }

    @Test
    fun aConfirmedStreamingReplyDoesNotAddAnotherStep() {
        val input = prompt(1)
        val first = row(2)
        val second = row(3)
        val stream = liveOutput(assistantMsg(second.id, "Typing"))
        val streaming = content(input, first, output = stream).messages.last()
        val confirmed = content(input, first, second, output = stream).messages.last()
        assertEquals(listOf(first.id), confirmed.workIds())
        assertEquals(streaming.key, confirmed.key)
        assertEquals(streaming.message.id, confirmed.message.id)
        val stopped = row(4, "run.cancelled")
        val stopping = content(input, first, stopped, output = stream)
        assertEquals(listOf(input.id, second.id, stopped.id), stopping.ids())
        assertEquals(Stopped, stopping.messages[1].summary?.phase)
    }

    @Test
    fun aCompletedEventWithABodyIsTheLatestReplyOfItsTurn() {
        val input = prompt(1, time = "10:00:00")
        val earlier = row(2)
        val completed = done(3, payload = """{"content":"Final answer"}""", time = "10:00:46")
        val turns = content(input, earlier, completed)
        val reply = turns.messages.last()
        assertEquals(listOf(input.id, completed.id), turns.ids())
        assertEquals("Final answer", reply.message.blocks.single().text)
        assertEquals(listOf(earlier.id), reply.workIds())
        assertEquals(Completed, reply.summary?.phase)
        assertEquals(46_000L, reply.summary?.elapsedMillis(0))
        assertEquals(earlier.id, turns.completion?.anchorKey)
    }

    @Test
    fun aReplyWithoutARunHasNoWorkSummary() {
        val input = prompt(1)
        val reply = row(2)
        val delivery = row(4, run = null)
        val turns = content(input, reply, done(3), delivery)
        assertEquals(listOf(input.id, reply.id, delivery.id), turns.ids())
        assertEquals(Completed, turns.messages[1].summary?.phase)
        assertNull(turns.messages.last().summary)
        assertNull(turns.completion)
    }

    @Test
    fun earlierArtifactsFollowTheLatestReplyOnlyOnce() {
        val checklist = "/artifacts/aaaaaaaaaa.md"
        val notes = "/artifacts/bbbbbbbbbb.md"
        val first = assistantMsg("first", "[Checklist]($checklist) and [Notes]($notes)")
        val second = assistantMsg("second", "[Notes again]($notes)")
        val latest = assistantMsg("latest", "[Current checklist]($checklist)")
        val earlier = earlierReplyArtifacts(listOf(first, second), WorkspaceArtifactParser)
        assertEquals(
            ReplyArtifactGroup(
                listOf(ReplyArtifact(notes, "Notes").toConversationReplyArtifact()),
                followsCard = true,
            ),
            ReplyMarkdown(
                    latest.blocks,
                    interactiveLinks = true,
                    earlier = earlier,
                    artifactParser = WorkspaceArtifactParser,
                )
                .footer,
        )
        val recap = projectEvents(recapEvent(1)).messages.single()
        assertEquals(
            ReplyArtifactGroup(earlier, followsCard = true),
            ReplyMarkdown(
                    recap.blocks,
                    interactiveLinks = true,
                    earlier = earlier,
                    artifactParser = WorkspaceArtifactParser,
                )
                .footer,
        )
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
    fun feedbackFollowsTheLatestReplyOnceTheRunHasSavedText() {
        val prompt = prompt(1)
        val saved = row(2)
        val steer = prompt(3)
        val live = liveOutput(assistantMsg("live", "Typing", streaming = true))
        assertTrue(
            projectEvents(prompt, row(2, payload = """{"content":" "}"""), done(3))
                .responseRunIds
                .isEmpty(),
        )
        assertTrue(projectEvents(prompt, errorRow(2)).responseRunIds.isEmpty())
        assertEquals(setOf(HISTORY_RUN), projectEvents(prompt, saved).responseRunIds)
        fun target(content: ConversationContent) =
            content.messages
                .single { it.turnActions?.latestResponse == true }
                .turnActions
                ?.reply
                ?.message
                ?.id

        assertEquals("event-2", target(content(prompt, saved, steer, done(4))))
        assertEquals("live", target(content(prompt, saved, steer, output = live)))
        assertEquals("event-4", target(content(prompt, saved, steer, row(4), errorRow(5))))
    }

    @Test
    fun steeredTurnEndingWithEmptyCompletionAttachesRunActionsToFinalSteer() {
        val timeline = content(prompt(1), row(2), prompt(3), done(4))
        assertEquals(listOf("event-1", "event-2", "event-3"), timeline.keys())
        assertNull(timeline.messages[0].turnActions)
        assertEquals(HISTORY_RUN, timeline.messages[1].turnActions?.runId)
        assertEquals("event-2", timeline.messages[1].turnActions?.reply?.message?.id)
        assertEquals(runActions, timeline.messages[2].turnActions)
        assertCompletionAnchor(timeline, "event-3")
    }

    @Test
    fun promptlessEmptyCompletionCarriesTurnActionsOnCompletionRow() {
        val timeline = content(done(1))
        assertTrue(timeline.messages.isEmpty())
        assertCompletionAnchor(timeline, null, runActions)
    }

    @Test
    fun conversationTimelineKeepsUserPromptFreeOfActionsDuringAndAfterProcessing() {
        val active = content(prompt(1))
        val prompt = active.messages.single()
        assertNull(prompt.turnActions)
        val running =
            timelineOf(
                active.messages,
                ConversationR.string.conversation_processing,
                prompt,
                HISTORY_RUN,
            )
        val activityRow = running.first() as ConversationActivityRow
        assertTrue(activityRow.showHeader)
        assertEquals(runActions, activityRow.turnActions)
        assertNull((running[1] as ConversationMessage).turnActions)
        // When stop settles and clears the active activity before run.cancelled arrives, the
        // bare user prompt stays clean without an orphaned left-aligned action bar.
        assertNull((timelineOf(active.messages).single() as ConversationMessage).turnActions)
    }

    @Test
    fun sameRunTextlessSteersOmitActionsWhileEndedEmptyRunsKeepThem() {
        val liveSteers = content(prompt(1), prompt(2))
        assertEquals(listOf("event-1", "event-2"), liveSteers.keys())
        assertTrue(liveSteers.messages.all { it.turnActions == null })

        val completedSteers = content(prompt(1), prompt(2), done(3))
        assertEquals(listOf("event-1", "event-2"), completedSteers.keys())
        assertNull(completedSteers.messages[0].turnActions)
        assertEquals(runActions, completedSteers.messages[1].turnActions)
        assertCompletionAnchor(completedSteers, "event-2")

        val nextRun = "second-run"
        val midHistory =
            content(
                prompt(1),
                done(2),
                prompt(3, run = nextRun),
                row(4, run = nextRun),
                done(5, nextRun),
            )
        assertEquals(listOf("event-1", "event-3", "event-4"), midHistory.keys())
        assertEquals(runActions, midHistory.messages[0].turnActions)
        assertNull(midHistory.messages[1].turnActions)
        assertEquals(nextRun, midHistory.messages[2].turnActions?.runId)
        assertEquals("event-4", midHistory.messages[2].turnActions?.reply?.message?.id)
        assertCompletionAnchor(midHistory, "event-4")
    }

    private fun assertCompletionAnchor(
        turns: ConversationContent,
        anchorKey: String?,
        turnActions: ConversationTurnActions? = null,
    ) {
        assertEquals(anchorKey, turns.completion?.anchorKey)
        assertEquals(turnActions, turns.completion?.turnActions)
    }

    private fun timelineOf(
        messages: List<ConversationMessage>,
        @StringRes activity: Int? = null,
        activeMessage: ConversationMessage? = null,
        summarizeRun: String? = null,
    ) =
        conversationTimeline(
            messages,
            activity,
            activeMessage,
            replying = false,
            completion = null,
            summarizeRun = summarizeRun,
        )

    private fun ConversationMessage.workIds() = work.map { it.id }

    private fun ConversationContent.ids() = messages.map { it.message.id }

    private fun ConversationContent.keys() = messages.map { it.key }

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

    private fun errorRow(seq: Long, error: String = "Could not continue") =
        row(seq, "output.error", """{"error":"$error"}""")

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

class ConversationFollowupInsertionTest {
    @Test
    fun aFollowupSkipsAnIdenticalArtifactTitleAndSelectsOnlyThePlainLine() {
        val prompt = "Make a checklist"
        val artifact = ComposerMentionTarget.Artifact(CHAT_EVENT, prompt)
        val spans = listOf(ComposerInlineMention(0, prompt.length, artifact))
        val first = ComposerInlineContent(prompt, spans).insertConversationFollowup(prompt)
        assertEquals("$prompt\n$prompt", first.content.text)
        val repeated = first.content.insertConversationFollowup(prompt)
        assertEquals(spans, repeated.content.mentions)
        assertEquals(first.content, repeated.content)
        assertEquals(TextRange(prompt.length + 1, first.content.text.length), repeated.selection)
    }

    @Test
    fun aSuggestionAppendsToTheDraftAndARepeatedTapSelectsAnExactLine() {
        val first =
            ComposerInlineContent("Make a checklist with timings")
                .insertConversationFollowup("Make a checklist")
        assertEquals("Make a checklist with timings\nMake a checklist", first.content.text)
        assertEquals(TextRange(first.content.text.length), first.selection)
        val second = first.content.insertConversationFollowup("Make a checklist")
        assertEquals(first.content, second.content)
        val expected = TextRange(first.content.text.indexOf('\n') + 1, first.content.text.length)
        assertEquals(expected, second.selection)
    }

    @Test
    fun aRepeatedMultilineSuggestionSelectsTheWholeDraftRange() {
        val prompt = "Make a checklist.\nInclude the deadlines."
        val existing = "Existing notes"
        val first = ComposerInlineContent(existing).insertConversationFollowup(prompt)
        assertEquals("$existing\n$prompt", first.content.text)
        val draft = "${first.content.text}\nKeep this too."
        val repeated = ComposerInlineContent(draft).insertConversationFollowup(prompt)
        assertEquals(draft, repeated.content.text)
        assertEquals(TextRange(existing.length + 1, first.content.text.length), repeated.selection)
    }
}
