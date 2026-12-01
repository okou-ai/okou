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

internal class AutomaticReadAttempt(val job: Job) {
    var submission: Job? = null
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
    private val readAttempts: MutableMap<String, AutomaticReadAttempt> = mutableMapOf(),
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
    private var request: Job? = null
    // Explicit unread waits for a submission already in flight. A retry delay must leave it free.
    internal val pendingAutomaticRead: Job?
        get() = readAttempts[threadId]?.submission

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
        readAttempts[threadId]?.stopped = true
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
                request?.isActive == true ||
                lastMarked == confirmation.cursor ||
                attempted == confirmation
        )
            return
        attempted = confirmation
        // Join a write that was already pending when this display was confirmed.
        val preceding = precedingReadWrite() ?: readAttempts[threadId]?.job
        // Register ownership before even an immediately completing service can run its finalizer.
        // A submitted write settles in the workspace even if the reader closes in the meantime.
        val next =
            workspaceScope.launch(start = CoroutineStart.LAZY) {
                val job = checkNotNull(currentCoroutineContext()[Job])
                var discardProjection: (() -> Unit)? = null
                try {
                    preceding?.join()
                    currentCoroutineContext().ensureActive()
                    if (
                        !current() ||
                            confirmation != currentConfirmation() ||
                            !automaticRead ||
                            threadId in readAttempts ||
                            precedingReadWrite()?.isActive == true
                    )
                        return@launch
                    val read = AutomaticReadAttempt(job)
                    readAttempts[threadId] = read
                    discardProjection = projectRead(confirmation)
                    mutable.value = HistoryReadState.Pending
                    val marked =
                        ChatWriteRetries().run {
                            currentCoroutineContext().ensureActive()
                            if (
                                read.stopped ||
                                    current() && confirmation != currentConfirmation() ||
                                    precedingReadWrite()?.isActive == true
                            )
                                return@run false
                            val submission = CompletableDeferred<Unit>()
                            read.submission = submission
                            try {
                                markRead(threadId, confirmation)
                            } finally {
                                read.submission = null
                                submission.complete(Unit)
                            }
                        }
                    currentCoroutineContext().ensureActive()
                    if (current()) {
                        if (marked) lastMarked = confirmation.cursor
                        mutable.value =
                            if (marked) HistoryReadState.Confirmed else HistoryReadState.Idle
                    }
                    if (marked) onRead()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    onFailure(error)
                    if (current()) mutable.value = HistoryReadState.Failed
                } finally {
                    discardProjection?.invoke()
                    if (readAttempts[threadId]?.job === job) readAttempts.remove(threadId)
                    if (current() && request === job) {
                        request = null
                        // A newer displayed revision waits behind the request. An identical failed
                        // attempt cannot hot-loop. A new history confirmation can try again.
                        markDisplayedRead()
                    }
                }
            }
        request = next
        next.start()
    }

    override fun close() {
        closed = true
        displayed = null
        request?.takeUnless { readAttempts[threadId]?.job === it }?.cancel()
        scope.cancel()
    }
}
