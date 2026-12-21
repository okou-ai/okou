package ai.okou.android.chat

enum class HistoryExecution {
    Idle,
    Queued,
    Running,
    Completed,
    Failed,
    Cancelled,
}

/** Ordered input to message projection. Receipt and read boundaries follow server sequence. */
class HistoryTimeline
internal constructor(
    val events: List<HistoryEvent>,
    val execution: HistoryExecution,
    val workSteps: Int,
    val persistedIds: Set<String>,
    val liveRunIds: List<String>,
    val terminatedRunIds: Set<String>,
    val pendingInputIds: Set<String>,
    val queuedAutomationIds: Set<String>,
    val skippableAutomationIds: Set<String>,
    val readBoundary: HistoryReadBoundary?,
    val followupKey: String?,
) {
    // The latest distinct live run can differ from the overall running indicator.
    val activeRunId: String?
        get() = liveRunIds.lastOrNull()
}

fun projectHistoryTimeline(checkpoint: HistoryCheckpoint): HistoryTimeline {
    val controls = HistoryControlFacts(checkpoint)
    val automationInputs =
        checkpoint.rows
            .asSequence()
            .filter { it.type == "input.automation" }
            .mapTo(hashSetOf()) { it.id }
    val rows = controls.rows
    val interrupted =
        rows
            .asSequence()
            .filter { it.type == "control.interrupt" }
            .mapNotNullTo(hashSetOf()) { it.runId }
    // The running indicator follows visible activity. Control evidence includes all terminals.
    val endedRuns =
        rows
            .asSequence()
            .filter { it.terminal }
            .mapNotNullTo(interrupted.toMutableSet()) { it.runId }

    // Pending manual prompts remain in place. Only automation goes to the end of the timeline.
    val (queue, visible) =
        rows
            .asSequence()
            .filter { row ->
                when (row.type) {
                    "control.revoke",
                    "input.budget",
                    "usage.recorded" -> false
                    "control.interrupt" -> row.runId != null
                    "run.cancelled" -> row.runId !in interrupted
                    "input.rejected" -> row.revokesId !in automationInputs
                    else -> true
                }
            }
            .partition { it.type == "input.automation" && it.id in controls.pendingInputIds }

    // Like Web, place late activity with the original run, retaining sequence within a run.
    val turns = visible.groupBy { row -> row.runId?.let { "run:$it" } ?: "event:${row.id}" }
    val ordered =
        buildList(visible.size + queue.size) {
            for (turn in turns.values) addAll(turn)
            addAll(queue)
        }
    val execution =
        when {
            historyIsRunning(rows, endedRuns) -> HistoryExecution.Running
            controls.pendingInputIds.isNotEmpty() -> HistoryExecution.Queued
            else ->
                when (ordered.lastOrNull { it.terminal || it.type == "control.interrupt" }?.type) {
                    "run.completed" -> HistoryExecution.Completed
                    "run.failed" -> HistoryExecution.Failed
                    "control.interrupt",
                    "run.cancelled" -> HistoryExecution.Cancelled
                    else -> HistoryExecution.Idle
                }
        }
    return HistoryTimeline(
        events = ordered,
        execution = execution,
        workSteps = rows.count { it.type == "output.message" },
        persistedIds = checkpoint.rows.mapTo(HashSet(controls.replacedIds)) { it.id },
        liveRunIds = controls.liveRunIds,
        terminatedRunIds = controls.terminatedRunIds,
        pendingInputIds = controls.pendingInputIds,
        queuedAutomationIds = queue.mapTo(mutableSetOf()) { it.id },
        skippableAutomationIds = controls.skippableAutomationIds,
        readBoundary = historyReadBoundary(checkpoint.rows),
        followupKey = latestCompletedInputId(visible, rows),
    )
}

/** The event fixes the server's sequence prefix. The watermark covers that same prefix locally. */
data class HistoryReadBoundary(val eventId: String, val seqId: Long, val watermark: String)

private fun historyReadBoundary(rows: List<HistoryEvent>): HistoryReadBoundary? {
    var terminal: HistoryEvent? = null
    var watermark: String? = null
    for (row in rows) {
        if (!row.terminal) continue
        // The history and indicator endpoints use the same fixed-width UTC timestamps.
        val at = row.terminalReadAt ?: return null
        terminal = row
        if (watermark == null || at > watermark) watermark = at
    }
    return if (terminal != null && watermark != null)
        HistoryReadBoundary(terminal.id, terminal.seqId, watermark)
    else null
}

/**
 * The follow-up key shared with Web and the server: the latest visible user input, once its run
 * completed. Queued automation has not started a turn, so it does not replace that input. A newer
 * rejected or run-less input means the latest input has no completed turn.
 */
private fun latestCompletedInputId(visible: List<HistoryEvent>, rows: List<HistoryEvent>): String? {
    val input =
        visible.lastOrNull {
            it.type == "input.prompt" ||
                it.type == "input.automation" ||
                it.type == "input.rejected"
        } ?: return null
    val runId = input.runId?.takeIf { input.type != "input.rejected" } ?: return null
    return input.id.takeIf { rows.any { it.type == "run.completed" && it.runId == runId } }
}

/** Match Web's run indicator: old activity cannot revive a newer terminal's settled state. */
private fun historyIsRunning(rows: List<HistoryEvent>, endedRuns: Set<String>): Boolean {
    val starts = mutableMapOf<String, Int>()
    var newestLiveStart: Int? = null
    for ((index, row) in rows.withIndex()) {
        if (row.type != "input.prompt" && row.type != "input.rejected") continue
        val run = row.runId ?: continue
        val start = starts.getOrPut(run) { index }
        if (run !in endedRuns) newestLiveStart = maxOf(newestLiveStart ?: start, start)
    }
    for (row in rows.asReversed()) {
        // An interrupt's raw runId is its target, not ownership of new activity.
        if (row.type == "usage.recorded" || row.type == "control.interrupt") continue
        if (row.terminal) {
            val start = starts[row.runId] ?: return false
            return newestLiveStart?.let { it > start } == true
        }
        if (row.runId != null && row.runId !in endedRuns) return true
        if (row.runId == null && (row.type == "output.message" || row.type == "output.error"))
            return false
    }
    return false
}
