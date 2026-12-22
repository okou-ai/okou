package ai.okou.android.chat

import ai.okou.android.api.readWithBoundedRetry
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

/** A follow-up request's outcome for its key; null when none is available for that key. */
internal data class ConversationFollowupResult(val key: String, val followup: ConversationFollowup?)

internal class AutomaticReadQueue(val job: Job) {
    var submission: Job? = null
    var active: DisplayedRead? = null
    var next: DisplayedRead? = null

    fun stop() {
        active?.let {
            it.stopped = true
            it.discardProjection?.invoke()
        }
        discardNext()
    }

    fun observeHistory(boundary: HistoryReadBoundary?) {
        if (boundary == null) return
        active?.observeBoundary(boundary)
        next?.observeBoundary(boundary)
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
    val precedingWrite: Job?,
    val discardProjection: (() -> Unit)?,
) {
    var stopped = false

    fun observeBoundary(latest: HistoryReadBoundary) {
        val displayed = checkNotNull(confirmation.readBoundary)
        if (latest.seqId <= displayed.seqId) return
        stopped = true
        // The indicator timestamp can also include a later terminal that is still unseen.
        if (latest.watermark <= displayed.watermark) discardProjection?.invoke()
    }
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
    private val cachedFollowup: (String) -> ConversationFollowupResult? = { null },
    private val rememberFollowup: (ConversationFollowupResult) -> Unit = {},
    private val currentCachedConfirmation: () -> HistoryConfirmation? = { null },
    private val responseFeedback: ResponseFeedbackModel? = null,
) : AutoCloseable {
    private val scope =
        CoroutineScope(workspaceScope.coroutineContext + Job(workspaceScope.coroutineContext[Job]))
    private val mutable = MutableStateFlow(HistoryReadState.Idle)
    val readState = mutable.asStateFlow()
    private val activity = MutableStateFlow<RunActivityText?>(null)
    internal val activityText = activity.asStateFlow()
    private var activityRunId: String? = null
    private var activityRequest: Job? = null
    private val followupResult = MutableStateFlow<ConversationFollowupResult?>(null)
    internal val followup = followupResult.asStateFlow()
    private var followupKey: String? = null
    private var followupRequest: Job? = null
    private var closed = false
    private var automaticRead = true
    private var attempted: HistoryConfirmation? = null
    private var lastMarked: HistoryReadBoundary? = null
    // Explicit unread waits for a submission already in flight. A retry delay must leave it free.
    internal val pendingAutomaticRead: Job?
        get() = readQueues[threadId]?.submission

    private fun current() = !closed && authorizedSelection()

    private suspend fun requireCurrent() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("Conversation visit ended")
    }

    fun confirmDisplayed(confirmation: HistoryConfirmation) {
        val boundary = confirmation.readBoundary ?: return
        val network = currentConfirmation()
        val admissible =
            confirmation == network ||
                (network == null && confirmation == currentCachedConfirmation())
        if (
            !current() ||
                !automaticRead ||
                !admissible ||
                lastMarked == boundary ||
                attempted == confirmation
        )
            return
        val queue = readQueues[threadId]
        val outstanding = queue?.next ?: queue?.active
        // An unchanged terminal in this visit keeps its current projection and retry budget.
        if (
            outstanding != null &&
                !outstanding.stopped &&
                outstanding.visit === this &&
                outstanding.confirmation.readBoundary == boundary
        )
            return
        attempted = confirmation
        enqueueRead(confirmation)
    }

    internal fun stopAutomaticRead() {
        automaticRead = false
        readQueues[threadId]?.stop()
    }

    internal fun showResponseFeedback() {
        if (current()) responseFeedback?.load(threadId)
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

    /**
     * Reuses the workspace owner's suggestion for this chat and key. A null key leaves the visit's
     * latest request and result in place. The view shows a result only for its current key.
     */
    internal fun showFollowup(key: String?) {
        if (!current() || key == null || key == followupKey) return
        followupKey = key
        followupRequest?.cancel()
        val cached = cachedFollowup(key)
        followupResult.value = cached
        if (cached != null) return
        followupRequest = scope.launch {
            requireCurrent()
            val suggestion =
                try {
                    readWithBoundedRetry({ current() && followupKey == key }) {
                        service.suggestFollowup(threadId, key)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    requireCurrent()
                    onFailure(error)
                    null
                }
            requireCurrent()
            val result = ConversationFollowupResult(key, suggestion)
            if (suggestion != null) rememberFollowup(result)
            followupResult.value = result
        }
    }

    internal fun clearFollowup() {
        followupRequest?.cancel()
        followupKey = null
        followupResult.value = null
    }

    private fun enqueueRead(confirmation: HistoryConfirmation) {
        val queue = readQueues[threadId] ?: createReadQueue()
        // Project the latest displayed history immediately while submissions stay ordered.
        val previous = queue.next
        queue.next =
            DisplayedRead(this, confirmation, precedingReadWrite(), projectRead(confirmation))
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
        val boundary = checkNotNull(confirmation.readBoundary)
        if (lastMarked == boundary) {
            publishReadState(confirmation, HistoryReadState.Confirmed)
            return
        }
        try {
            displayed.precedingWrite?.join()
            val marked =
                ChatWriteRetries().run {
                    currentCoroutineContext().ensureActive()
                    if (
                        displayed.stopped ||
                            queue.next != null ||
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
            if (marked) lastMarked = boundary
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
        if (closed) return
        closed = true
        scope.cancel()
        responseFeedback?.endVisit()
    }
}
