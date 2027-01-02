package ai.okou.android.chat

import ai.okou.android.LocalActivityDates
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

@Composable
fun rememberConversationContent(
    transcript: HistoryTranscript?,
    output: RunOutputState,
    threadId: String,
    previews: List<ConversationLocalMessage> = emptyList(),
    hiddenQueueInputs: Set<String> = emptySet(),
): ConversationContent {
    val blocks =
        remember(output, threadId) {
            if (output.threadId == threadId) {
                output.messages.map { LiveBlock(it.id, it.runId, it.hasReplyBody()) }
            } else emptyList()
        }
    if (blocks.isEmpty() && previews.isEmpty()) {
        transcript?.savedConversation?.let {
            return it.content
        }
    }
    val projection =
        remember(transcript, threadId, previews, hiddenQueueInputs, blocks) {
            val content =
                conversationContent(transcript, output, threadId, previews, hiddenQueueInputs)
            StreamingConversation(content, blocks.isNotEmpty())
        }
    return remember(projection, output) { projection.contentFor(output) }
}

fun List<ConversationMessage>.structuralMessages(): List<ConversationMessage> =
    if (this is StreamingRows) base else this

internal fun List<ConversationTimelineRow>.structuralTimeline(): List<ConversationTimelineRow> =
    if (this is StreamingTimeline) base else this

@Composable
fun rememberConversationTimeline(
    content: List<ConversationMessage>,
    @StringRes activity: Int?,
    activeMessage: ConversationMessage?,
    replying: Boolean,
    completion: ConversationCompletion?,
    summarizeRun: String?,
): List<ConversationTimelineRow> {
    val activeKey = activeMessage?.key
    if (content !is StreamingRows) {
        return remember(content, activity, activeKey, replying, completion, summarizeRun) {
            conversationTimelineLayout(
                    content = content,
                    activity = activity,
                    activeMessageKey = activeKey,
                    replying = replying,
                    completion = completion,
                    summarizeRun = summarizeRun,
                )
                .rows
        }
    }
    val projection =
        remember(
            content.base,
            content.indices,
            activity,
            activeKey,
            replying,
            completion,
            summarizeRun,
        ) {
            StreamingTimelineProjection.create(
                base = content.base,
                indices = content.indices,
                activity = activity,
                activeMessageKey = activeKey,
                replying = replying,
                completion = completion,
                summarizeRun = summarizeRun,
            )
        }
    return remember(projection, content.updates) { projection.timelineFor(content.updates) }
}

@Composable
internal fun rememberRunUsageAnchors(
    visibleTimeline: List<ConversationTimelineRow>,
    terminatedRuns: Set<String>,
    shareSelectionActive: Boolean,
    saved: SavedConversation?,
): Map<Any, String> {
    if (terminatedRuns.isEmpty() || shareSelectionActive) return emptyMap()
    // A drag can hold the previous timeline while the transcript advances.
    if (saved != null && visibleTimeline === saved.timeline) return saved.usageAnchors
    val rows = visibleTimeline.structuralTimeline()
    return remember(rows, terminatedRuns) { runUsageAnchors(rows, terminatedRuns) }
}

@Composable
fun rememberConversationDayLabels(
    messages: List<ConversationMessage>,
    incomingTimeline: List<ConversationTimelineRow>,
    visibleTimeline: List<ConversationTimelineRow>,
    dates: LocalActivityDates,
): Map<String, String> {
    // Text overlays leave day boundaries intact. A shared or held timeline has its own rows.
    val rows =
        if (visibleTimeline === incomingTimeline && messages is StreamingRows) {
            remember(messages.base) { messages.base.asReversed() }
        } else visibleTimeline
    return remember(rows, dates) { dayProbe("eager") { conversationDayLabels(rows, dates) } }
}

// RunOutputModel publishes ordered assistant text blocks. The first nonblank chunk changes
// grouping, but further text changes only affect the rows and actions that reference the block.
private data class LiveBlock(val id: String, val runId: String?, val visible: Boolean)

private class StreamingConversation(private val base: ConversationContent, hasOutput: Boolean) {
    private val indices =
        if (!hasOutput) intArrayOf()
        else
            base.messages
                .mapIndexedNotNull { index, row ->
                    if (
                        row.message.streaming ||
                            row.work.any { it.streaming } ||
                            row.turnActions?.reply?.message?.streaming == true
                    )
                        index
                    else null
                }
                .toIntArray()

    fun contentFor(output: RunOutputState): ConversationContent {
        if (indices.isEmpty()) return base
        val current = output.messages.associateBy { it.id }
        fun refresh(message: HistoryMessage) =
            if (message.streaming) current.getValue(message.id) else message

        val updates = indices.map { index ->
            val row = base.messages[index]
            // A failure or stop can host the actions for a different row's reply.
            val actions = row.turnActions
            val reply = actions?.reply
            val results = if (row.message.streaming) row.results.map(::refresh) else row.results
            row.copy(
                results = results,
                work = row.work.map(::refresh),
                turnActions =
                    if (reply?.message?.streaming == true) {
                        val updated =
                            if (reply.results === row.results) results
                            else reply.results.map(::refresh)
                        actions.copy(reply = reply.copy(results = updated))
                    } else actions,
            )
        }
        return base.copy(messages = StreamingRows(base.messages, indices, updates))
    }
}

/** Each snapshot overlays the original rows, never the previous chunk's snapshot. */
private class StreamingRows(
    val base: List<ConversationMessage>,
    val indices: IntArray,
    val updates: List<ConversationMessage>,
) : AbstractList<ConversationMessage>(), RandomAccess {
    override val size
        get() = base.size

    override fun get(index: Int): ConversationMessage {
        val slot = indices.binarySearch(index)
        return if (slot < 0) base[index] else updates[slot]
    }

    // Compose uses list equality for remember keys. Skip the shared rows there too.
    override fun equals(other: Any?): Boolean =
        if (other is StreamingRows && base === other.base && indices === other.indices)
            updates == other.updates
        else super.equals(other)

    override fun hashCode() = super.hashCode()
}

private class StreamingTimelineProjection
private constructor(
    private val base: List<ConversationTimelineRow>,
    private val indices: IntArray,
) {
    fun timelineFor(updates: List<ConversationMessage>): List<ConversationTimelineRow> =
        StreamingTimeline(base, indices, updates)

    companion object {
        fun create(
            base: List<ConversationMessage>,
            indices: IntArray,
            @StringRes activity: Int?,
            activeMessageKey: String?,
            replying: Boolean,
            completion: ConversationCompletion?,
            summarizeRun: String?,
        ): StreamingTimelineProjection {
            val layout =
                conversationTimelineLayout(
                    content = base,
                    activity = activity,
                    activeMessageKey = activeMessageKey,
                    replying = replying,
                    completion = completion,
                    summarizeRun = summarizeRun,
                )
            val timelineIndices =
                IntArray(indices.size) { slot ->
                    val contentIndex = indices[indices.lastIndex - slot]
                    var index = base.size - 1 - contentIndex
                    if (layout.completionIndex >= 0 && index >= layout.completionIndex) index++
                    if (layout.activityIndex >= 0 && index >= layout.activityIndex) index++
                    index
                }
            return StreamingTimelineProjection(layout.rows, timelineIndices)
        }
    }
}

/** Each snapshot overlays the structural timeline, keeping earlier snapshots immutable. */
private class StreamingTimeline(
    val base: List<ConversationTimelineRow>,
    private val indices: IntArray,
    private val updates: List<ConversationMessage>,
) : AbstractList<ConversationTimelineRow>(), RandomAccess {
    override val size
        get() = base.size

    override fun get(index: Int): ConversationTimelineRow {
        val slot = indices.binarySearch(index)
        return if (slot < 0) base[index] else updates[updates.lastIndex - slot]
    }

    // Compose uses list equality for remember keys. Skip the shared rows there too.
    override fun equals(other: Any?): Boolean =
        if (other is StreamingTimeline && base === other.base && indices === other.indices)
            updates == other.updates
        else super.equals(other)

    override fun hashCode() = super.hashCode()
}
