package ai.okou.android.chat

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
    val saved = transcript?.savedConversation
    if (saved != null && blocks.isEmpty() && previews.isEmpty() && hiddenQueueInputs.isEmpty()) {
        return saved.content
    }
    val projection =
        remember(saved, threadId, previews, hiddenQueueInputs, blocks) {
            val content =
                conversationContent(transcript, output, threadId, previews, hiddenQueueInputs)
            StreamingConversation(
                content,
                blocks.isNotEmpty() && content.messages !== saved?.content?.messages,
            )
        }
    return remember(projection, output) { projection.contentFor(output) }
}

fun List<ConversationMessage>.structuralMessages(): List<ConversationMessage> =
    if (this is StreamingRows) base else this

internal fun List<ConversationTimelineRow>.structuralTimeline(): List<ConversationTimelineRow> =
    (this as? ConversationTimeline)?.base ?: this

@Composable
internal fun rememberConversationTimeline(
    presentation: ConversationContent?,
    summarizeRun: String?,
    saved: SavedConversation?,
): ConversationTimeline {
    val content = presentation?.messages.orEmpty()
    // Hiding an automation changes the queue alone. A confirmed stop can change the run.
    if (saved != null && content === saved.content.messages && summarizeRun == saved.summarizeRun)
        return saved.timeline
    val rows = content.structuralMessages()
    val queuedPosition = presentation?.queuedPosition
    val completion = presentation?.completion
    val layout =
        remember(rows, summarizeRun, queuedPosition, completion) {
            conversationTimeline(rows, summarizeRun, queuedPosition, completion)
        }
    if (content !is StreamingRows) return layout
    return remember(layout, content) { layout.withText(content) }
}

// RunOutputModel publishes ordered assistant text blocks. The first nonblank chunk changes
// grouping, but further text changes only affect the rows and actions that reference the block.
private data class LiveBlock(val id: String, val runId: String?, val visible: Boolean)

private class StreamingConversation(private val base: ConversationContent, hasOutput: Boolean) {
    private val start = (base.messages as? ConversationRows)?.start ?: 0
    private val indices =
        if (!hasOutput) intArrayOf()
        else
            (start until base.messages.size)
                .mapNotNull { index ->
                    val row = base.messages[index]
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
