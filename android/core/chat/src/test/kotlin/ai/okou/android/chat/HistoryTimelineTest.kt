package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.RunControlEvidence as Evidence
import org.junit.Assert.*
import org.junit.Test

class HistoryTimelineTest {
    @Test
    fun anUnknownMessageVersionSuppliesNeitherOriginNorWorkflows() {
        val payload =
            """{"userMessage":{"version":2,"parts":[
                {"type":"source","kind":"slack"},
                {"type":"automation","workflowId":"$CHAT_IN_PROJECT"}
            ]}}"""
        val launch = event(HISTORY_RUN, 1, "input.automation", payload = payload)
        assertEquals(ChatResourceReferences(null, emptySet()), timeline(launch).resources)
    }

    @Test
    fun completionMovesTheReplyOnlyPastSteersSubmittedBeforeIt() {
        val rows =
            arrayOf(
                input("start", 1),
                input("pending", 2, null),
                event("reply", 3, "output.message"),
                event("delivered", 4, "input.prompt", revoke = "pending"),
                input("later", 5),
            )
        assertEquals(
            listOf("start", "delivered", "reply", "later", "done"),
            timeline(*rows, event("done", 6, "run.completed")).events.map { it.id },
        )
        for (terminal in listOf("run.failed", "run.cancelled")) {
            val expected = listOf("start", "reply", "delivered", "later", "end")
            assertEquals(expected, timeline(*rows, event("end", 6, terminal)).events.map { it.id })
        }
    }

    @Test
    fun aReplacementIsQueuedButOnlyTheOriginalAutomationCanBeSkipped() {
        val checkpoint =
            checkpoint(
                event("old", 1, "input.automation", null),
                event("replacement", 2, "input.automation", null, revoke = "old"),
                event("manual", 3, "input.prompt", null),
                event("other", 4, "input.automation", null),
            )
        val timeline = projectHistoryTimeline(checkpoint)
        assertEquals(listOf("manual", "replacement", "other"), timeline.events.map { it.id })
        assertEquals(setOf("replacement", "other"), timeline.queuedAutomationIds)
        assertEquals(setOf("other"), timeline.skippableAutomationIds)
        val controls = RunControlObservation(checkpoint)
        fun skip(id: String) =
            controls.evidence(RunControlIntent("skip", CHAT_PERSONAL, RunControlKind.Revoke, id))
        assertEquals(Evidence.TargetSettled, skip("old"))
        assertEquals(Evidence.Unknown, skip("replacement"))
        assertEquals(Evidence.Unknown, skip("manual"))
        assertEquals(Evidence.Eligible, skip("other"))
    }

    private fun input(id: String, seq: Long, run: String? = HISTORY_RUN) =
        event(id, seq, "input.prompt", run)

    private fun message(vararg parts: String) =
        """{"userMessage":{"version":1,"parts":[${parts.joinToString(",")}]}}"""

    private fun event(
        id: String,
        seq: Long,
        type: String,
        run: String? = HISTORY_RUN,
        revoke: String? = null,
        at: String = CHAT_DATE,
        payload: String = "null",
    ) =
        testHistoryEvent(
            id,
            seq,
            type = type,
            run = run,
            payload = payload,
            revoke = revoke,
            createdAt = at,
        )

    private fun checkpoint(vararg rows: HistoryEvent) =
        HistoryCheckpoint(
            CHAT_PERSONAL,
            rows.toList(),
            HistoryCursor(rows.last().id, rows.last().seqId),
        )

    private fun timeline(vararg rows: HistoryEvent) = projectHistoryTimeline(checkpoint(*rows))
}
