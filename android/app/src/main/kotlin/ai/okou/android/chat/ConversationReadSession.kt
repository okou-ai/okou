package ai.okou.android.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class HistoryReadState {
    Idle,
    Pending,
    Confirmed,
    Failed,
}

internal data class RunActivityText(val runId: String, val text: String)

internal class AutomaticReadQueue(val job: Job) {
    var submission: Job? = null
    var active: DisplayedRead? = null
    var next: DisplayedRead? = null

    fun stop() {
        active?.stopped = true
        next?.stopped = true
    }

    fun observeHistory(terminalAt: String?) {
        active?.takeUnless { it.confirmation.covers(terminalAt) }?.stopped = true
        next?.takeUnless { it.confirmation.covers(terminalAt) }?.stopped = true
    }

    fun discardNext() {
        val displayed = next
        next = null
        displayed?.discardProjection?.invoke()
    }
}

internal class DisplayedRead(
    val visit: ConversationReadSession,
    val confirmation: HistoryConfirmation,
    val discardProjection: (() -> Unit)?,
) {
    var stopped = false
}

/** One visible visit, not a workspace cache or a second history synchronizer. */
class ConversationReadSession
internal constructor(
    private val threadId: String,
    private val service: ConversationHistoryService,
    private val workspaceScope: CoroutineScope,
    private val authorizedSelection: () -> Boolean,
    private val currentConfirmation: () -> HistoryConfirmation?,
    private val onFailure: (Exception) -> Unit,
    private val onRead: () -> Unit,
    private val precedingReadWrite: () -> Job?,
    private val markRead: suspend (String, HistoryConfirmation) -> Boolean,
    private val projectRead: (HistoryConfirmation) -> (() -> Unit)? = { null },
    private val readQueues: MutableMap<String, AutomaticReadQueue> = mutableMapOf(),
) : AutoCloseable {
    private val scope =
        CoroutineScope(workspaceScope.coroutineContext + Job(workspaceScope.coroutineContext[Job]))
    private val mutable = MutableStateFlow(HistoryReadState.Idle)
    val readState = mutable.asStateFlow()
    private val activity = MutableStateFlow<RunActivityText?>(null)
    internal val activityText = activity.asStateFlow()
    private var activityRunId: String? = null
    private var activityRequest: Job? = null
    private var closed = false
    private var automaticRead = true
    private var displayed: HistoryConfirmation? = null
    private var attempted: HistoryConfirmation? = null
    private var lastMarked: HistoryCursor? = null
    private var admission: Job? = null
    // Explicit unread waits for a submission already in flight. A retry delay must leave it free.
    internal val pendingAutomaticRead: Job?
        get() = readQueues[threadId]?.submission

    private fun current() = !closed && authorizedSelection()

    private suspend fun requireCurrent() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("Conversation visit ended")
    }

    fun confirmDisplayed(confirmation: HistoryConfirmation) {
        if (!current() || confirmation != currentConfirmation()) return
        displayed = confirmation
        markDisplayedRead()
    }

    internal fun stopAutomaticRead() {
        automaticRead = false
        readQueues[threadId]?.stop()
    }

    internal fun showRunActivity(runId: String?) {
        if (!current() || runId == activityRunId) return
        activityRunId = runId
        activityRequest?.cancel()
        activity.value = null
        activityRequest = runId?.let { target ->
            scope.launch {
                while (true) {
                    requireCurrent()
                    val text =
                        try {
                            service.summarizeRunActivity(threadId, target)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            requireCurrent()
                            onFailure(error)
                            null
                        }
                    requireCurrent()
                    activity.value = text?.let { RunActivityText(target, it) }
                    delay(15_000L)
                }
            }
        }
    }

    private fun markDisplayedRead() {
        val confirmation = displayed ?: return
        if (
            !current() ||
                !automaticRead ||
                confirmation != currentConfirmation() ||
                admission?.isActive == true ||
                lastMarked == confirmation.cursor ||
                attempted == confirmation
        )
            return
        attempted = confirmation
        // An explicit action already in progress takes precedence over the display.
        val preceding = precedingReadWrite()?.takeIf { it.isActive }
        if (preceding == null) {
            enqueueRead(confirmation)
            return
        }
        val next =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    preceding.join()
                    requireCurrent()
                    if (
                        confirmation != currentConfirmation() ||
                            !automaticRead ||
                            precedingReadWrite()?.isActive == true
                    )
                        return@launch
                    enqueueRead(confirmation)
                } finally {
                    if (current() && admission === currentCoroutineContext()[Job]) {
                        admission = null
                        markDisplayedRead()
                    }
                }
            }
        admission = next
        next.start()
    }

    private fun enqueueRead(confirmation: HistoryConfirmation) {
        val queue = readQueues[threadId] ?: createReadQueue()
        // Project the latest displayed history immediately while submissions stay ordered.
        val previous = queue.next
        queue.next = DisplayedRead(this, confirmation, projectRead(confirmation))
        previous?.discardProjection?.invoke()
        queue.job.start()
    }

    private fun createReadQueue(): AutomaticReadQueue {
        val job =
            workspaceScope.launch(start = CoroutineStart.LAZY) {
                val queue = readQueues.getValue(threadId)
                try {
                    while (true) {
                        val displayed = queue.next ?: break
                        queue.next = null
                        queue.active = displayed
                        try {
                            displayed.visit.submitRead(queue, displayed)
                        } finally {
                            queue.active = null
                            displayed.discardProjection?.invoke()
                        }
                    }
                } finally {
                    readQueues.remove(threadId)
                    queue.discardNext()
                }
            }
        return AutomaticReadQueue(job).also { readQueues[threadId] = it }
    }

    private suspend fun submitRead(queue: AutomaticReadQueue, displayed: DisplayedRead) {
        val confirmation = displayed.confirmation
        if (lastMarked == confirmation.cursor) {
            publishReadState(confirmation, HistoryReadState.Confirmed)
            return
        }
        try {
            val marked =
                ChatWriteRetries().run {
                    currentCoroutineContext().ensureActive()
                    if (
                        displayed.stopped ||
                            queue.next != null ||
                            current() && confirmation != currentConfirmation() ||
                            precedingReadWrite()?.isActive == true
                    )
                        return@run false
                    publishReadState(confirmation, HistoryReadState.Pending)
                    val submission = CompletableDeferred<Unit>()
                    queue.submission = submission
                    try {
                        markRead(threadId, confirmation)
                    } finally {
                        queue.submission = null
                        submission.complete(Unit)
                    }
                }
            currentCoroutineContext().ensureActive()
            if (marked) lastMarked = confirmation.cursor
            publishReadState(
                confirmation,
                if (marked) HistoryReadState.Confirmed else HistoryReadState.Idle,
            )
            if (marked) onRead()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            onFailure(error)
            publishReadState(confirmation, HistoryReadState.Failed)
        }
    }

    private fun publishReadState(confirmation: HistoryConfirmation, state: HistoryReadState) {
        if (current() && attempted == confirmation) mutable.value = state
    }

    override fun close() {
        closed = true
        displayed = null
        scope.cancel()
    }
}
