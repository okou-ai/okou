package ai.okou.android.chat

import ai.okou.android.LocalActivityDates
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

@Composable
internal fun rememberConversationContent(
    transcript: HistoryTranscript?,
    output: RunOutputState,
    threadId: String,
    previews: List<ComposerMessagePreview> = emptyList(),
    hiddenQueueInputs: Set<String> = emptySet(),
): ConversationContent {
    val blocks =
        remember(output, threadId) {
            if (output.threadId == threadId) {
                output.messages.map { LiveBlock(it.id, it.runId, it.hasReplyBody()) }
            } else emptyList()
        }
    val projection =
        remember(transcript, threadId, previews, hiddenQueueInputs, blocks) {
            val content =
                conversationContent(transcript, output, threadId, previews, hiddenQueueInputs)
            StreamingConversation(content, blocks.isNotEmpty())
        }
    return remember(projection, output) { projection.contentFor(output) }
}

@Composable
internal fun rememberConversationDayLabels(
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
    return remember(rows, dates) { conversationDayLabels(rows, dates) }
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
    private val indices: IntArray,
    private val updates: List<ConversationMessage>,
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
