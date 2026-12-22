package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.historyEventWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistoryTimelineTest {
    private val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

    @Test
    fun activeOutputTargetUsesNewestLiveRunLikeWeb() {
        val old = input("older", 1)
        val next = input("newer", 2, nextRun)
        val lateOld = event("older-late", 3, "output.message")
        assertEquals(nextRun, timeline(old, next, lateOld).activeRunId)
        val terminal = event("newer-terminal", 4, "run.completed", nextRun)
        assertEquals(
            HISTORY_RUN,
            timeline(old, next, lateOld, terminal, event("still-older-late", 5, "output.message"))
                .activeRunId,
        )
        assertNull(
            timeline(old, next, terminal, event("older-terminal", 5, "run.completed")).activeRunId,
        )
        assertEquals(
            nextRun,
            timeline(old, event("new-output", 2, "output.message", nextRun)).activeRunId,
        )
        assertNull(timeline(input("queued", 1, null)).activeRunId)
    }

    @Test
    fun aLiveOlderRunCanBeStoppedWithoutOverridingTheNewestOutcome() {
        val old = input("older", 1)
        val next = input("newer", 2, nextRun)
        val checkpoint =
            checkpoint(old, next, event("completed-newer", 3, "run.completed", nextRun))
        val timeline = projectHistoryTimeline(checkpoint)
        assertEquals(HistoryExecution.Completed, timeline.execution)
        assertEquals(HISTORY_RUN, timeline.activeRunId)
        val controls = RunControlObservation(checkpoint)
        val stop = RunControlIntent("stop", CHAT_PERSONAL, RunControlKind.Interrupt, HISTORY_RUN)
        assertEquals(RunControlEvidence.Eligible, controls.evidence(stop))
        assertEquals(
            RunControlEvidence.TargetSettled,
            controls.evidence(stop.copy(targetId = nextRun)),
        )
        assertEquals(
            HistoryExecution.Running,
            timeline(old, next, event("completed-older", 3, "run.completed")).execution,
        )
    }

    @Test
    fun lateActivityMovesWithItsRunButReadAndFollowupUseServerOrder() {
        val later = "2026-11-13T00:00:05.000Z"
        val timeline =
            timeline(
                input("older", 1),
                input("newer", 2, nextRun),
                event("newer-done", 3, "run.completed", nextRun, at = later),
                event("queued", 4, "input.automation", null),
                input("steer", 5),
                event("older-done", 6, "run.completed"),
            )
        assertEquals(
            listOf("older", "steer", "older-done", "newer", "newer-done", "queued"),
            timeline.events.map { it.id },
        )
        assertEquals(HistoryReadBoundary("older-done", 6, later), timeline.readBoundary)
        assertEquals("steer", timeline.followupKey)
        assertEquals(HistoryExecution.Queued, timeline.execution)
    }

    @Test
    fun onlyTheFirstRunLaunchCanSupplyAValidForkOrigin() {
        val fork =
            """{"type":"chat_fork","threadId":"$CHAT_IN_PROJECT","runId":"$nextRun","eventId":"$HISTORY_LAST_EVENT"}"""
        val invalid = fork.replace(HISTORY_LAST_EVENT, "invalid")
        val launch = event(HISTORY_RUN, 1, "input.prompt", payload = message(invalid, fork))
        assertEquals(
            ChatResourceOrigin.Forwarded(CHAT_IN_PROJECT, nextRun, HISTORY_LAST_EVENT),
            timeline(launch).resources.origin,
        )
        val steer = event("steer", 2, "input.prompt", payload = message(fork))
        val later = event(nextRun, 3, "input.prompt", nextRun, payload = message(fork))
        // A partial history can start with a run that has no visible launch.
        val usage = event("usage", 1, "usage.recorded")
        assertNull(timeline(usage, later).resources.origin)
        assertNull(timeline(steer, later).resources.origin)
    }

    @Test
    fun workflowIdsFollowServerOrderAcrossRunsAndIgnoreQueuedOrInvalidParts() {
        fun workflow(id: String) = """{"type":"automation","workflowId":"$id"}"""
        val first = message(workflow("invalid"), workflow(CHAT_IN_PROJECT))
        val late = message(workflow(CHAT_PERSONAL), workflow(CHAT_IN_PROJECT))
        val queued = message(workflow(HISTORY_LAST_EVENT))
        val timeline =
            timeline(
                input(HISTORY_RUN, 1),
                event(nextRun, 2, "input.automation", nextRun, payload = first),
                event("late", 3, "input.automation", payload = late),
                event("queued", 4, "input.automation", null, payload = queued),
            )
        assertEquals(listOf(HISTORY_RUN, "late", nextRun, "queued"), timeline.events.map { it.id })
        assertEquals(
            listOf(CHAT_IN_PROJECT, CHAT_PERSONAL),
            timeline.resources.workflowIds.toList(),
        )
    }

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
            assertEquals(
                listOf("start", "reply", "delivered", "later", "end"),
                timeline(*rows, event("end", 6, terminal)).events.map { it.id },
            )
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
        assertEquals(RunControlEvidence.TargetSettled, skip("old"))
        assertEquals(RunControlEvidence.Unknown, skip("replacement"))
        assertEquals(RunControlEvidence.Unknown, skip("manual"))
        assertEquals(RunControlEvidence.Eligible, skip("other"))
    }

    @Test
    fun recordedControlMustMatchThreadKindAndOriginalTarget() {
        val checkpoint =
            checkpoint(
                input("user", 1),
                event("stop", 2, "control.interrupt"),
                event("cancelled", 3, "run.cancelled"),
                event("skip", 4, "control.revoke", null, revoke = "scheduled"),
            )
        val timeline = projectHistoryTimeline(checkpoint)
        assertEquals(listOf("user", "stop"), timeline.events.map { it.id })
        assertEquals(HistoryExecution.Cancelled, timeline.execution)
        assertEquals(HistoryReadBoundary("cancelled", 3, CHAT_DATE), timeline.readBoundary)
        val controls = RunControlObservation(checkpoint)
        val stop = RunControlIntent("stop", CHAT_PERSONAL, RunControlKind.Interrupt, HISTORY_RUN)
        val skip = RunControlIntent("skip", CHAT_PERSONAL, RunControlKind.Revoke, "scheduled")
        assertEquals(RunControlEvidence.Recorded, controls.evidence(stop))
        assertEquals(RunControlEvidence.Recorded, controls.evidence(skip))
        assertEquals(
            RunControlEvidence.Invalid,
            controls.evidence(skip.copy(threadId = CHAT_IN_PROJECT)),
        )
        assertEquals(
            RunControlEvidence.Invalid,
            controls.evidence(stop.copy(kind = RunControlKind.Revoke)),
        )
        assertEquals(RunControlEvidence.Invalid, controls.evidence(stop.copy(targetId = nextRun)))
        assertEquals(RunControlEvidence.TargetSettled, controls.evidence(skip.copy(id = "peer")))
        assertEquals(
            RunControlEvidence.Unknown,
            controls.evidence(stop.copy(id = "unseen", targetId = nextRun)),
        )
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
        HistoryEvent.decode(
            historyEventWire(
                id,
                seq,
                type = type,
                run = run,
                payload = payload,
                revoke = revoke,
                createdAt = at,
            ),
        )

    private fun checkpoint(vararg rows: HistoryEvent) =
        HistoryCheckpoint(
            CHAT_PERSONAL,
            rows.toList(),
            HistoryCursor(rows.last().id, rows.last().seqId),
        )

    private fun timeline(vararg rows: HistoryEvent) = projectHistoryTimeline(checkpoint(*rows))
}
