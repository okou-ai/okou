package ai.okou.android.chat

enum class ConversationFollowupKind {
    Talk,
    Generate,
    Workflow,
    Email,
}

/** The one follow-up suggested for a thread's latest completed user input. */
data class ConversationFollowup(val prompt: String, val kind: ConversationFollowupKind)

enum class ReplyPhase {
    Unknown,
    Continued,
    Replying,
    Completed,
    Failed,
    Stopped,
}

data class ReplySummary(
    val phase: ReplyPhase,
    val startedAtMillis: Long?,
    val endedAtMillis: Long?,
) {
    /** Without a duration or steps there is nothing to summarize. */
    fun hasContent(steps: Int): Boolean = steps > 0 || elapsedMillis(startedAtMillis ?: 0L) != null

    fun elapsedMillis(now: Long): Long? {
        val start = startedAtMillis ?: return null
        val end = endedAtMillis ?: now.takeIf { phase == ReplyPhase.Replying } ?: return null
        return (end - start).takeIf { it >= 0 }
    }
}

data class ConversationCompletion(
    val anchorKey: String?,
    val completedAtMillis: Long?,
    /** The completed user input a follow-up for this row is requested with, when one exists. */
    val followupKey: String? = null,
    /** All assistant outputs in this display turn, including folded earlier messages. */
    val replies: List<HistoryMessage> = emptyList(),
    val terminalSequence: Long? = null,
    /** Picks the finish line's phrase, so one run always reads the same way. */
    val phraseSeed: Int = 0,
    override val turnActions: ConversationTurnActions? = null,
) : ConversationTimelineRow {
    override val key = ConversationCompletionKey
}

const val ConversationCompletionKey = "conversation_completion"

data class ConversationTurns(
    val messages: List<ConversationMessage>,
    val completion: ConversationCompletion?,
)

data class ConversationTurnActions(
    val runId: String? = null,
    val reply: ConversationReplyTarget? = null,
    val latestResponse: Boolean = false,
) {
    init {
        require(runId == null || runId.isNotBlank()) { "Turn action runId must not be blank" }
        require(runId != null || reply != null) { "Turn actions require a runId or reply target" }
    }
}

data class ConversationReplyTarget(
    val results: List<HistoryMessage>,
    val promptId: String?,
    val phase: ReplyPhase,
    val forkMessage: HistoryMessage? = null,
) {
    val message = results.last()
}

data class ConversationContent(
    val messages: List<ConversationMessage>,
    val queue: List<ConversationMessage>,
    val completion: ConversationCompletion?,
    val waitingToStart: Boolean,
)

private fun ConversationTurns.content(followupKey: String?) =
    ConversationContent(
        messages,
        emptyList(),
        completion?.copy(followupKey = followupKey),
        waitingToStart = false,
    )

/** One settled transcript owns the rows and lookups derived from that exact revision. */
internal class SavedConversation(transcript: HistoryTranscript) {
    val content = conversationTurns(transcript.messages, emptySet()).content(transcript.followupKey)
    val timeline =
        conversationTimeline(
            content.messages,
            activity = null,
            activeMessage = null,
            replying = false,
            completion = content.completion,
            summarizeRun = null,
        )
    val usageAnchors =
        if (transcript.terminatedRunIds.isEmpty()) emptyMap()
        else runUsageAnchors(timeline, transcript.terminatedRunIds)
}

fun conversationContent(
    transcript: HistoryTranscript?,
    output: RunOutputState,
    threadId: String,
    previews: List<ConversationLocalMessage>,
    hiddenQueueInputs: Set<String>,
): ConversationContent {
    val confirmed = transcript?.withOutput(output, threadId).orEmpty()
    val retainedRunIds = output.runIdsFor(threadId)
    val liveRuns = transcript?.liveRunsIncluding(retainedRunIds).orEmpty().toSet()
    if (transcript?.pendingInputIds.isNullOrEmpty() && previews.isEmpty()) {
        return conversationTurns(confirmed, liveRuns).content(transcript?.followupKey)
    }
    val observed = previews.associateBy { it.eventId }
    val local = observed.filterValues {
        it.eventId !in transcript?.persistedIds.orEmpty() &&
            it.disposition != ConversationLocalMessageDisposition.Revoked
    }
    val messages = ArrayList<HistoryMessage>(confirmed.size + local.size)
    val queue = mutableListOf<ConversationMessage>()
    var automationWaiting = false
    var promptWaiting = false
    for (message in confirmed) {
        if (message.queued) {
            automationWaiting = true
            if (message.id !in hiddenQueueInputs) queue += ConversationMessage(message)
            continue
        }
        if (message.isUnclaimedPrompt()) {
            val disposition = observed[message.id]?.disposition
            if (disposition == ConversationLocalMessageDisposition.Revoked) continue
            if (disposition == ConversationLocalMessageDisposition.Rejected) {
                messages += message.copy(rejected = true)
                continue
            }
            promptWaiting = promptWaiting || disposition.keepsWaitingActivity
        }
        messages += message
    }
    for (preview in local.values) {
        val disposition = preview.disposition
        promptWaiting = promptWaiting || (disposition != null && disposition.keepsWaitingActivity)
        messages +=
            HistoryMessage(
                preview.eventId,
                null,
                HistoryRole.User,
                preview.structuredUserMessage?.let(::projectUserMessageBlocks)?.takeIf {
                    it.isNotEmpty()
                }
                    ?: buildList {
                        if (preview.text.isNotEmpty())
                            add(HistoryBlock(HistoryBlockKind.Text, preview.text))
                        preview.attachments.forEach { add(it.historyBlock()) }
                    },
                rejected = preview.disposition == ConversationLocalMessageDisposition.Rejected,
                visualization = preview.visualization,
            )
    }
    val turns = conversationTurns(messages, liveRuns, local)
    return ConversationContent(
        turns.messages,
        queue,
        turns.completion
            ?.takeIf {
                !automationWaiting &&
                    local.values.all {
                        it.disposition == ConversationLocalMessageDisposition.Rejected
                    }
            }
            ?.copy(followupKey = transcript?.followupKey?.takeIf { local.isEmpty() }),
        automationWaiting || promptWaiting,
    )
}

// The receipt can report consumption before history can place the Run's activity.
private val ConversationLocalMessageDisposition?.keepsWaitingActivity: Boolean
    get() = this == null || this == ConversationLocalMessageDisposition.Pending

fun HistoryMessage.canFork() =
    isOutputReply() &&
        !runId.isNullOrBlank() &&
        sourceSeqId != null &&
        !streaming &&
        !queued &&
        !rejected &&
        hasCopyableReplyText()

fun HistoryMessage.isOutputReply() = status == null && hasReplyBody()

internal fun HistoryMessage.isTerminalStatus() =
    status == "run.completed" || status == "run.failed" || status == "run.cancelled"

private fun HistoryMessage.isFailureFeedback() = status == "run.failed" || status == "output.error"

internal fun HistoryMessage.isTurnFeedback() = isFailureFeedback() || status == "run.cancelled"

@Volatile var entryDisplayVariant = 2

/** A steer splits the display turn even though its input and replies use the same Run ID. */
fun conversationTurns(
    messages: List<HistoryMessage>,
    liveRunIds: Set<String>,
    previews: Map<String, ConversationLocalMessage> = emptyMap(),
): ConversationTurns {
    val variant = entryDisplayVariant
    android.os.Trace.beginSection(if (messages.isEmpty()) "entry:empty-groups" else "entry:groups")
    val start = android.os.Debug.threadCpuTimeNanos()
    val value =
        if (variant == 2) currentConversationTurns(messages, liveRunIds, previews)
        else previousConversationTurns(messages, liveRunIds, previews)
    val elapsed = android.os.Debug.threadCpuTimeNanos() - start
    android.os.Trace.endSection()
    if (messages.isNotEmpty()) {
        android.os.Trace.beginSection("entry:cpu:$variant:$elapsed")
        android.os.Trace.endSection()
    }
    return value
}

private fun previousConversationTurns(
    messages: List<HistoryMessage>,
    liveRunIds: Set<String>,
    previews: Map<String, ConversationLocalMessage> = emptyMap(),
): ConversationTurns {
    val turns = mutableListOf<MutableList<HistoryMessage>>()
    for (message in messages) {
        val last = turns.lastOrNull()
        if (last != null && message.continuesDisplayTurn(last.first().runId)) {
            last.add(message)
        } else {
            turns.add(mutableListOf(message))
        }
    }

    var nextInput: HistoryMessage? = null
    var latestTurn = true
    val respondingRuns = mutableSetOf<String>()
    var completion: ConversationCompletion? = null
    val reversedMessages = buildList {
        for (turn in turns.asReversed()) {
            val runId = turn.first().runId
            val input = turn.first().takeIf { it.startsDisplayTurn() }
            val terminal = turn.lastOrNull { it.isTerminalStatus() }
            val failure = terminal?.takeIf { it.status == "run.failed" }
            val failureEvents = failure?.let { turn.filter { it.isFailureFeedback() } }.orEmpty()
            val replies = turn.filter { it.hasReplyBody() }
            val latestReply = replies.lastOrNull()
            // The final output and any saved cards form one answer, in event order.
            val (results, work) =
                if (replies.size <= 1) replies to emptyList()
                else replies.partition { it === latestReply || it.isWorkflowRecap }
            val feedbackHeader =
                if (latestReply == null) turn.firstOrNull { it.isTurnFeedback() } else null
            val phase =
                when (terminal?.status) {
                    "run.completed" -> ReplyPhase.Completed
                    "run.failed" -> ReplyPhase.Failed
                    "run.cancelled" -> ReplyPhase.Stopped
                    else ->
                        when {
                            nextInput != null -> ReplyPhase.Continued
                            runId in liveRunIds -> ReplyPhase.Replying
                            else -> ReplyPhase.Unknown
                        }
                }
            val end = terminal?.occurredAtMillis
            val nextStart = nextInput?.occurredAtMillis
            val summary =
                ReplySummary(
                    phase,
                    input?.occurredAtMillis,
                    when {
                        terminal == null -> nextStart
                        end == null -> null
                        nextStart == null -> end
                        else -> minOf(end, nextStart)
                    },
                )
            val firstRowOfTurn = size
            val displayOrder =
                if (terminal == null || failure != null) turn.withFailuresAfterReply(latestReply)
                else turn
            for (message in displayOrder.asReversed()) {
                if (!message.visibleInConversation()) continue
                if (message === latestReply) {
                    add(
                        ConversationMessage(
                            results,
                            work,
                            firstMessageId = replies.first().id,
                            replyAnchorId = replies.first().replyAnchorId,
                            summary = summary.takeIf { runId != null },
                        ),
                    )
                } else if (!message.hasReplyBody()) {
                    val display =
                        if (failure != null && message.isFailureFeedback()) {
                            if (message !== failureEvents.first()) continue
                            failure
                        } else message
                    add(
                        ConversationMessage(
                            listOf(display),
                            preview = previews[display.id],
                            feedbackHeaderPhase =
                                if (message !== feedbackHeader) null
                                else if (terminal == null) ReplyPhase.Failed else phase,
                            failureEventIds =
                                if (display === failure && failureEvents.size > 1)
                                    failureEvents.map { it.id }
                                else emptyList(),
                        ),
                    )
                }
            }
            val turnRunId = runId?.takeIf { it.isNotBlank() }
            val replyTarget = latestReply?.let {
                ConversationReplyTarget(
                    results,
                    input?.id,
                    phase,
                    if (phase == ReplyPhase.Replying || it.streaming) null
                    else replies.lastOrNull { output -> output.canFork() },
                )
            }
            val turnActions =
                if (turnRunId != null || replyTarget != null) {
                    ConversationTurnActions(
                        runId = turnRunId,
                        reply = replyTarget,
                        latestResponse =
                            turnRunId != null &&
                                replyTarget != null &&
                                respondingRuns.add(turnRunId),
                    )
                } else {
                    null
                }
            val last = getOrNull(firstRowOfTurn)
            val actionHost = last?.takeIf {
                it.message.hasReplyBody() ||
                    it.message.isTurnFeedback() ||
                    (it.message.role == HistoryRole.User && terminal?.status == "run.completed")
            }
            if (actionHost != null && turnActions != null) {
                this[firstRowOfTurn] = actionHost.copy(turnActions = turnActions)
            }
            if (latestTurn && (input != null || terminal != null || latestReply != null)) {
                if (terminal?.status == "run.completed") {
                    completion =
                        ConversationCompletion(
                            last?.key,
                            end,
                            replies = replies,
                            terminalSequence = terminal.sourceSeqId,
                            phraseSeed = terminal.id.lastOrNull()?.code ?: 0,
                            turnActions = if (actionHost == null) turnActions else null,
                        )
                }
                latestTurn = false
            }
            if (input != null) nextInput = input
        }
    }
    return ConversationTurns(reversedMessages.asReversed(), completion)
}

/** A steer splits the display turn even though its input and replies use the same Run ID. */
private fun currentConversationTurns(
    messages: List<HistoryMessage>,
    liveRunIds: Set<String>,
    previews: Map<String, ConversationLocalMessage> = emptyMap(),
): ConversationTurns {
    var nextInput: HistoryMessage? = null
    var latestTurn = true
    val respondingRuns = mutableSetOf<String>()
    var completion: ConversationCompletion? = null
    val reversedMessages = buildList {
        // Consume each turn in place, newest first. Replies within a turn stay in event order.
        var turnEnd = messages.size
        for (start in messages.indices.reversed()) {
            val first = messages[start]
            if (start > 0 && first.continuesDisplayTurn(messages[start - 1].runId)) continue
            val turn = messages.subList(start, turnEnd)
            turnEnd = start
            val runId = first.runId
            val input = first.takeIf { it.startsDisplayTurn() }
            val replies = ArrayList<HistoryMessage>(1)
            var terminal: HistoryMessage? = null
            for (index in turn.indices) {
                val message = turn[index]
                if (message.hasReplyBody()) replies.add(message)
                if (message.isTerminalStatus()) terminal = message
            }
            val failure = terminal?.takeIf { it.status == "run.failed" }
            val failureEvents = failure?.let { turn.filter { it.isFailureFeedback() } }.orEmpty()
            val latestReply = replies.lastOrNull()
            // The final output and any saved cards form one answer, in event order.
            val (results, work) =
                if (replies.size <= 1) replies to emptyList()
                else replies.partition { it === latestReply || it.isWorkflowRecap }
            val feedbackHeader =
                if (latestReply == null) turn.firstOrNull { it.isTurnFeedback() } else null
            val phase =
                when (terminal?.status) {
                    "run.completed" -> ReplyPhase.Completed
                    "run.failed" -> ReplyPhase.Failed
                    "run.cancelled" -> ReplyPhase.Stopped
                    else ->
                        when {
                            nextInput != null -> ReplyPhase.Continued
                            runId in liveRunIds -> ReplyPhase.Replying
                            else -> ReplyPhase.Unknown
                        }
                }
            val end = terminal?.occurredAtMillis
            val nextStart = nextInput?.occurredAtMillis
            val summary =
                ReplySummary(
                    phase,
                    input?.occurredAtMillis,
                    when {
                        terminal == null -> nextStart
                        end == null -> null
                        nextStart == null -> end
                        else -> minOf(end, nextStart)
                    },
                )
            val firstRowOfTurn = size
            val displayOrder =
                if (terminal == null || failure != null) turn.withFailuresAfterReply(latestReply)
                else turn
            for (index in displayOrder.indices.reversed()) {
                val message = displayOrder[index]
                if (!message.visibleInConversation()) continue
                if (message === latestReply) {
                    add(
                        ConversationMessage(
                            results,
                            work,
                            firstMessageId = replies.first().id,
                            replyAnchorId = replies.first().replyAnchorId,
                            summary = summary.takeIf { runId != null },
                        ),
                    )
                } else if (!message.hasReplyBody()) {
                    val display =
                        if (failure != null && message.isFailureFeedback()) {
                            if (message !== failureEvents.first()) continue
                            failure
                        } else message
                    add(
                        ConversationMessage(
                            listOf(display),
                            preview = previews[display.id],
                            feedbackHeaderPhase =
                                if (message !== feedbackHeader) null
                                else if (terminal == null) ReplyPhase.Failed else phase,
                            failureEventIds =
                                if (display === failure && failureEvents.size > 1)
                                    failureEvents.map { it.id }
                                else emptyList(),
                        ),
                    )
                }
            }
            val turnRunId = runId?.takeIf { it.isNotBlank() }
            val replyTarget = latestReply?.let {
                ConversationReplyTarget(
                    results,
                    input?.id,
                    phase,
                    if (phase == ReplyPhase.Replying || it.streaming) null
                    else replies.lastOrNull { output -> output.canFork() },
                )
            }
            val turnActions =
                if (turnRunId != null || replyTarget != null) {
                    ConversationTurnActions(
                        runId = turnRunId,
                        reply = replyTarget,
                        latestResponse =
                            turnRunId != null &&
                                replyTarget != null &&
                                respondingRuns.add(turnRunId),
                    )
                } else {
                    null
                }
            val last = getOrNull(firstRowOfTurn)
            val actionHost = last?.takeIf {
                it.message.hasReplyBody() ||
                    it.message.isTurnFeedback() ||
                    (it.message.role == HistoryRole.User && terminal?.status == "run.completed")
            }
            if (actionHost != null && turnActions != null) {
                this[firstRowOfTurn] = actionHost.copy(turnActions = turnActions)
            }
            if (latestTurn && (input != null || terminal != null || latestReply != null)) {
                if (terminal?.status == "run.completed") {
                    completion =
                        ConversationCompletion(
                            last?.key,
                            end,
                            replies = replies,
                            terminalSequence = terminal.sourceSeqId,
                            phraseSeed = terminal.id.lastOrNull()?.code ?: 0,
                            turnActions = if (actionHost == null) turnActions else null,
                        )
                }
                latestTurn = false
            }
            if (input != null) nextInput = input
        }
    }
    return ConversationTurns(reversedMessages.asReversed(), completion)
}

/** Retained or late reply text can follow a compatibility error in the event order. */
private fun List<HistoryMessage>.withFailuresAfterReply(
    reply: HistoryMessage?,
): List<HistoryMessage> {
    if (reply == null) return this
    val firstFailure = indexOfFirst { it.isFailureFeedback() }
    if (firstFailure < 0) return this
    val replyIndex = indexOf(reply)
    if (firstFailure >= replyIndex) return this
    val beforeFailure = subList(0, firstFailure)
    val beforeReply = subList(firstFailure, replyIndex)
    val afterReply = subList(replyIndex + 1, size)
    return buildList(size) {
        addAll(beforeFailure)
        addAll(beforeReply.filterNot { it.isFailureFeedback() })
        add(reply)
        addAll(beforeReply.filter { it.isFailureFeedback() })
        addAll(afterReply)
    }
}

data class WorkDuration(val hours: Long, val minutes: Long, val seconds: Long)

/** As iOS `ConversationWorkHeader`: seconds under a minute, then whole minutes, then hours too. */
fun workDuration(elapsedMillis: Long): WorkDuration {
    fun rounded(unit: Long) = (elapsedMillis + unit / 2) / unit
    val seconds = rounded(1_000).coerceAtLeast(1)
    if (seconds < 60) return WorkDuration(0, 0, seconds)
    val minutes = rounded(60_000)
    return WorkDuration(minutes / 60, minutes % 60, 0)
}
