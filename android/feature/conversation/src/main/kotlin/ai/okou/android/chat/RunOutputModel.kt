package ai.okou.android.chat

import ai.okou.android.designsystem.foundations.OkouMotion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class RunOutputPhase {
    Waiting,
    Live,
    CatchingUp,
}

data class RunOutputState(
    val threadId: String? = null,
    val messages: List<HistoryMessage> = emptyList(),
    val phase: RunOutputPhase = RunOutputPhase.Waiting,
)

internal fun RunOutputState.runIdsFor(thread: String?): List<String> =
    if (threadId == thread) messages.mapNotNull { it.runId } else emptyList()

/** Workspace-owned optimistic text, projected for the visible conversation on Main. */
class RunOutputModel(
    private val scope: CoroutineScope,
    private val history: () -> ConversationUiState,
    private val authorized: () -> Boolean,
    private val catchUp: () -> Unit,
) {
    private class Buffer(val threadId: String, val runId: String, initial: String) {
        private val text = StringBuilder(initial)
        private var published: HistoryMessage? = null

        fun append(chunk: String) {
            if (chunk.isEmpty()) return
            text.append(chunk)
            published = null
        }

        fun snapshot(id: String): HistoryMessage {
            val current = published
            if (current != null) return current
            val message =
                HistoryMessage(
                    id,
                    runId,
                    HistoryRole.Assistant,
                    listOf(HistoryBlock(HistoryBlockKind.Text, text.toString())),
                    streaming = true,
                )
            published = message
            return message
        }
    }

    private val buffers = linkedMapOf<String, Buffer>()
    private val mutable = MutableStateFlow(RunOutputState())
    val state = mutable.asStateFlow()
    private val demand = MutableStateFlow<RunOutputTarget?>(null)
    val target = demand.asStateFlow()
    private var visible = false
    private var closed = false
    private var epoch = 0L
    private var ownerGeneration = -1L
    private var reconciledTranscript: HistoryTranscript? = null
    private var flush: Job? = null

    fun visible(value: Boolean) {
        if (closed || visible == value) return
        visible = value
        epoch++
        reconcile()
    }

    fun reconcile() {
        if (closed) return
        val current = history()
        if (current.generation != ownerGeneration || current.thread?.id != mutable.value.threadId) {
            ownerGeneration = current.generation
            epoch++
            mutable.value = RunOutputState(threadId = current.thread?.id)
        }
        val transcript = current.transcript
        val removed =
            transcript != null &&
                buffers.entries.removeAll { (id, buffer) ->
                    buffer.threadId == current.thread?.id &&
                        transcript.settlesOutput(id, buffer.runId)
                }
        if (removed) {
            mutable.value = mutable.value.copy(phase = RunOutputPhase.Waiting)
        }
        val run = activeRun(current)
        if (buffers.any { it.value.threadId == current.thread?.id && it.value.runId != run }) {
            mutable.value = mutable.value.copy(phase = RunOutputPhase.CatchingUp)
        }
        val thread = current.thread?.id
        val selected =
            if (visible && authorized() && thread != null && run != null) thread to run else null
        val previous = demand.value
        if (previous?.let { it.threadId to it.runId } != selected) epoch++
        reconciledTranscript = transcript
        demand.value = selected?.let { (threadId, runId) ->
            RunOutputTarget(threadId, runId, epoch)
        }
        publish()
    }

    fun transport(phase: RealtimePhase) {
        if (phase != RealtimePhase.Connected && mutable.value.messages.isNotEmpty()) discontinuity()
    }

    fun receive(target: RunOutputTarget, signal: RunOutputSignal) {
        val current = history()
        val transcript = current.transcript ?: return
        if (
            closed ||
                !authorized() ||
                !visible ||
                demand.value != target ||
                current.thread?.id != target.threadId
        )
            return
        // New blocks can only repeat the selected run, leaving distinct run order unchanged.
        // History publishes before reconcile, so recheck selection if the transcript has changed.
        if (transcript !== reconciledTranscript && activeRun(current) != target.runId) return
        if (signal is RunOutputSignal.Discontinuity) {
            discontinuity()
            return
        }
        val delta = (signal as RunOutputSignal.Delta).value
        if (
            delta.threadId != target.threadId ||
                delta.runId != target.runId ||
                delta.eventId in transcript.persistedIds
        )
            return
        val previous = buffers[delta.eventId]
        // Match Web: chunk zero creates a block; later arrivals append in delivery order.
        if (previous == null && delta.chunkIndex != 0L) return
        if (previous != null && (previous.runId != delta.runId || delta.chunkIndex == 0L)) return
        if (previous == null) {
            buffers[delta.eventId] = Buffer(delta.threadId, delta.runId, delta.delta)
        } else {
            previous.append(delta.delta)
        }
        mutable.value = mutable.value.copy(phase = RunOutputPhase.Live)
        publishSoon()
    }

    private fun discontinuity() {
        val changed = mutable.value.phase != RunOutputPhase.CatchingUp
        mutable.value = mutable.value.copy(phase = RunOutputPhase.CatchingUp)
        if (changed) catchUp()
    }

    private fun activeRun(current: ConversationUiState): String? {
        val transcript = current.transcript ?: return null
        // Web derives demand from persisted events followed by retained optimistic blocks.
        return transcript
            .liveRunsIncluding(
                buffers.values.filter { it.threadId == current.thread?.id }.map { it.runId },
            )
            .lastOrNull()
    }

    /** Every chunk would lay the growing reply out again, so chunks share about eight a second. */
    private fun publishSoon() {
        if (flush?.isActive == true) return
        flush = scope.launch {
            delay(OkouMotion.streamFlushMillis.toLong())
            publish()
        }
    }

    private fun publish() {
        val threadId = mutable.value.threadId
        val messages =
            if (threadId == null || buffers.isEmpty()) {
                emptyList()
            } else {
                buildList {
                    for ((id, buffer) in buffers) {
                        if (buffer.threadId == threadId) add(buffer.snapshot(id))
                    }
                }
            }
        mutable.value = mutable.value.copy(messages = messages)
    }

    fun close() {
        closed = true
        flush?.cancel()
        reconciledTranscript = null
        demand.value = null
        buffers.clear()
        mutable.value = RunOutputState()
    }
}

/** Same persisted-then-optimistic run order for streaming demand and run controls. */
fun HistoryTranscript.liveRunsIncluding(retained: Iterable<String>): List<String> =
    (liveRunIds + retained.filterNot { it in terminatedRunIds }).distinct()

private fun HistoryTranscript.settlesOutput(eventId: String, runId: String?): Boolean =
    eventId in persistedIds ||
        (runId != null &&
            runId in terminatedRunIds &&
            messages.any { it.runId == runId && it.status == "run.completed" })

/** Confirmed history wins even when Compose observes the two StateFlows in different frames. */
fun HistoryTranscript.withOutput(output: RunOutputState, threadId: String): List<HistoryMessage> {
    if (output.threadId != threadId) return messages
    val extra = output.messages.filterNot { settlesOutput(it.id, it.runId) }.groupBy { it.runId }
    if (extra.isEmpty()) return messages
    val positions = mutableMapOf<String, Int>()
    for (index in messages.indices.reversed()) {
        val message = messages[index]
        val runId = message.runId ?: continue
        if (runId !in extra) continue
        // A failure or stop belongs below retained text from the same run.
        if (message.isTerminalStatus()) positions[runId] = index
        else positions.putIfAbsent(runId, index + 1)
    }
    val insertions = extra.entries.groupBy({ positions[it.key] ?: messages.size }, { it.value })
    return buildList {
        for (index in 0..messages.size) {
            for (inserted in insertions[index].orEmpty()) addAll(inserted)
            if (index < messages.size) add(messages[index])
        }
    }
}
