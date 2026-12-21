package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ConversationMotionTest {
    @Test
    fun liveSequenceBoundaryKeepsHistoricalRowsDirect() {
        val previous = frame()
        val older = reply("older", sequence = 2)
        val newest = reply("newest", sequence = 3)
        val read = frame(listOf(newest, older), liveAfter = 2)

        assertNull(read.copy(liveHistoryAfter = null).arrivalsAfter(previous, emptySet()))
        val arrivals = checkNotNull(read.arrivalsAfter(previous, emptySet()))
        assertEquals(setOf(newest.key), arrivals.rows.keys)
        assertEquals(ConversationEntrance.Row, arrivals.rows[newest.key]?.entrance)
    }

    @Test
    fun firstReplyKeepsTheActivityHeaderAndTheNextStepFadesOnlyItsBody() {
        val activity =
            ConversationActivityRow(0, showHeader = true, runId = "run", modelNotice = null)
        val first = reply("first", sequence = 1)
        val working = frame(listOf(activity))
        val replying = frame(listOf(activity.copy(showHeader = false), first), liveAfter = 0)
        assertEquals(
            ConversationEntrance.ReplyBelowHeader,
            replying.arrivalsAfter(working, emptySet())?.rows?.get(first.key)?.entrance,
        )

        val second =
            conversationTurns(
                    listOf(first.message, reply("second", sequence = 2).message),
                    emptySet(),
                )
                .messages
                .single()
        val next = frame(listOf(activity.copy(showHeader = false), second), liveAfter = 1)
        val arrival = checkNotNull(next.arrivalsAfter(replying, emptySet()))
        assertEquals(first.key, second.key)
        assertEquals(ConversationEntrance.LatestBody, arrival.rows[first.key]?.entrance)
        assertFalse(arrival.movesRows)
    }

    @Test
    fun onlyTheFirstStreamingChunkEntersEvenIfReconciliationRendersInTwoFrames() {
        val presented = PresentedConversation()
        val first = reply("stream", streaming = true)
        val starts =
            frame(
                listOf(first),
                output = RunOutputState(CHAT_PERSONAL, listOf(first.message), RunOutputPhase.Live),
            )
        presented.record(frame())
        assertEquals(
            ConversationEntrance.Row,
            presented.arrivals(starts)?.rows?.get(first.key)?.entrance,
        )
        presented.record(starts)

        val longer = ConversationMessage(first.message.copy(blocks = text("More content")))
        val growing =
            starts.copy(
                timeline = listOf(longer),
                output = starts.output.copy(messages = listOf(longer.message)),
            )
        assertNull(presented.arrivals(growing))
        presented.record(growing)

        val noStream = frame()
        presented.record(noStream)
        val confirmed = ConversationMessage(first.message.copy(streaming = false, sourceSeqId = 2))
        assertNull(presented.arrivals(frame(listOf(confirmed), liveAfter = 1)))
    }

    @Test
    fun acceptingAnOptimisticSendKeepsItsDisplayedEntranceIdentity() {
        val presented = PresentedConversation()
        presented.record(frame())
        val input = HistoryMessage("preview", "run", HistoryRole.User, text("Hello"))
        val preview =
            ConversationMessage(
                listOf(input),
                preview = ComposerMessagePreview(input.id, CHAT_PERSONAL, "Hello"),
            )
        val sent = frame(listOf(preview), preview = input.id)
        assertEquals(
            ConversationEntrance.Row,
            presented.arrivals(sent)?.rows?.get(preview.key)?.entrance,
        )
        presented.record(sent)
        presented.record(frame())

        val accepted =
            ConversationMessage(
                input.copy(id = "accepted", sourceSeqId = 2, inputOriginId = input.id),
            )
        assertEquals(preview.key, accepted.key)
        assertNull(presented.arrivals(frame(listOf(accepted), liveAfter = 1)))
    }

    @Test
    fun completionAndLateFollowupAnimateOnTheirOwnArrivals() {
        val reply = reply("reply", sequence = 1)
        val first = frame(listOf(reply))
        val completion =
            ConversationCompletion(reply.key, 123, followupKey = "input", terminalSequence = 2)
        val completed = frame(listOf(completion, reply), liveAfter = 1).copy(followupKey = "input")
        val finish = checkNotNull(completed.arrivalsAfter(first, emptySet()))
        assertEquals(setOf(completion.key), finish.rows.keys)
        assertNull(finish.followupKey)

        val offered = completed.copy(hasFollowup = true)
        assertEquals("input", offered.arrivalsAfter(completed, emptySet())?.followupKey)
        assertNull(offered.arrivalsAfter(offered, emptySet()))
        assertNull(offered.arrivalsAfter(first, emptySet())?.followupKey)
    }

    private fun frame(
        rows: List<ConversationTimelineRow> = emptyList(),
        liveAfter: Long? = null,
        output: RunOutputState = RunOutputState(),
        preview: String? = null,
    ): ConversationMotionFrame {
        val confirmed =
            rows
                .filterIsInstance<ConversationMessage>()
                .map { it.message }
                .filter { it.sourceSeqId != null }
        return ConversationMotionFrame(
            rows,
            HistoryTranscript(
                confirmed,
                HistoryExecution.Idle,
                0,
                persistedIds = confirmed.mapTo(hashSetOf()) { it.id },
            ),
            liveAfter,
            output,
            preview,
            followupKey = null,
            hasFollowup = false,
        )
    }

    private fun reply(id: String, sequence: Long? = null, streaming: Boolean = false) =
        ConversationMessage(
            HistoryMessage(
                id,
                "run",
                HistoryRole.Assistant,
                text(id),
                sourceSeqId = sequence,
                streaming = streaming,
            ),
        )

    private fun text(content: String) = listOf(HistoryBlock(HistoryBlockKind.Text, content))
}
