package ai.okou.android.chat

import ai.okou.android.api.readWithBoundedRetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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

data class RunActivityText(val runId: String, val text: String)

/** A follow-up request's outcome for its key; null when none is available for that key. */
data class ConversationFollowupResult(val key: String, val followup: ConversationFollowup?)

/** One visible visit, not a workspace cache or a second history synchronizer. */
class ConversationReadSession(
    private val threadId: String,
    private val service: ConversationHistoryService,
    workspaceScope: CoroutineScope,
    private val authorizedSelection: () -> Boolean,
    private val currentConfirmation: () -> HistoryConfirmation?,
    private val onFailure: (Exception) -> Unit,
    private val onRead: () -> Unit,
    readCoordinator: ChatReadCoordinator,
    private val markRead: suspend (String, HistoryConfirmation) -> Boolean,
    private val projectRead: (HistoryConfirmation) -> (() -> Unit)? = { null },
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
    val activityText = activity.asStateFlow()
    private var activityRunId: String? = null
    private var activityRequest: Job? = null
    private val followupResult = MutableStateFlow<ConversationFollowupResult?>(null)
    val followup = followupResult.asStateFlow()
    private var followupKey: String? = null
    private var followupRequest: Job? = null
    private var closed = false
    private val reads = readCoordinator.beginVisit(threadId, workspaceScope)
    private var attempted: HistoryConfirmation? = null
    private var lastMarked: HistoryReadBoundary? = null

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
        if (!current() || !admissible || lastMarked == boundary || attempted == confirmation) return
        reads.display(
            boundary,
            onAdmitted = {
                attempted = confirmation
                projectRead(confirmation)
            },
            write = {
                publishReadState(confirmation, HistoryReadState.Pending)
                markRead(threadId, confirmation)
            },
            onResult = { marked ->
                if (marked) lastMarked = boundary
                publishReadState(
                    confirmation,
                    if (marked) HistoryReadState.Confirmed else HistoryReadState.Idle,
                )
                if (marked) onRead()
            },
            onFailure = { error ->
                onFailure(error)
                publishReadState(confirmation, HistoryReadState.Failed)
            },
        )
    }

    internal fun showResponseFeedback() {
        if (current()) responseFeedback?.load(threadId)
    }

    fun showRunActivity(runId: String?) {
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
    fun showFollowup(key: String?) {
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

    private fun publishReadState(confirmation: HistoryConfirmation, state: HistoryReadState) {
        if (current() && attempted == confirmation) mutable.value = state
    }

    override fun close() {
        if (closed) return
        closed = true
        reads.close()
        scope.cancel()
        responseFeedback?.endVisit()
    }
}
