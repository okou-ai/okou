package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.R
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatResponseFeedbackRating as Rating
import ai.okou.android.api.generated.ChatResponseFeedbackRequest
import ai.okou.android.api.generated.ChatResponseFeedbackRequestRating as RequestRating
import ai.okou.android.api.generated.ChatResponseFeedbackRequestReasonsItem as Reason
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.targetUnavailable
import androidx.compose.foundation.text.input.TextFieldState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

interface ResponseFeedbackService {
    suspend fun ratings(threadId: String): Map<String, Rating>

    suspend fun save(threadId: String, runId: String, request: ChatResponseFeedbackRequest): Rating

    suspend fun remove(threadId: String, runId: String)
}

internal class CanonicalResponseFeedbackService(private val api: ApiClient) :
    ResponseFeedbackService {
    override suspend fun ratings(threadId: String) =
        api.chatResponseFeedback(threadId).feedback.associate { it.runId to it.rating }

    override suspend fun save(
        threadId: String,
        runId: String,
        request: ChatResponseFeedbackRequest,
    ): Rating {
        val receipt = api.saveChatResponseFeedback(threadId, runId, request)
        check(receipt.runId == runId)
        return receipt.rating
    }

    override suspend fun remove(threadId: String, runId: String) =
        api.removeChatResponseFeedback(threadId, runId)
}

internal const val FeedbackCommentLimit = 2000

internal data class FeedbackDraft(
    val runId: String,
    val reasons: Set<Reason> = emptySet(),
    val comment: TextFieldState = TextFieldState(),
    val failed: Boolean = false,
)

internal data class ResponseFeedbackState(
    val threadId: String? = null,
    val ratings: Map<String, Rating> = emptyMap(),
    val loaded: Boolean = false,
    val initialRuns: Set<String>? = null,
    val pending: Pair<String, Rating>? = null,
    val draft: FeedbackDraft? = null,
    val failure: FeedbackReceipt<Int>? = null,
) {
    fun canRate(runId: String) =
        pending == null && (loaded || initialRuns?.contains(runId) == false)
}

/** Selected history owns feedback. Lazy rows and display turns can change under an open editor. */
internal class ResponseFeedbackModel(
    private val service: ResponseFeedbackService,
    private val scope: CoroutineScope,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
) {
    private val mutable = MutableStateFlow(ResponseFeedbackState())
    val state = mutable.asStateFlow()
    private var runs = emptySet<String>()
    private var read: Job? = null
    private var write: Job? = null
    private val changedDuringRead = mutableSetOf<String>()
    var localInputIds: ((String) -> Set<String>)? = null
    private val initialInputs = mutableSetOf<String>()

    fun historyChanged(history: ConversationUiState, rows: List<HistoryEvent> = emptyList()) {
        val thread = history.thread?.id?.takeUnless { history.phase == HistoryPhase.Missing }
        if (mutable.value.threadId != thread) {
            close()
            mutable.value = ResponseFeedbackState(threadId = thread)
        }
        if (thread == null) return
        val transcript = history.transcript ?: return
        runs = transcript.responseRunIds
        val current = mutable.value
        if (current.initialRuns != null) return
        // The composer reconciles pending messages and receipts as soon as we publish history,
        // including cached pages. Only the first server catch-up establishes the baseline.
        initialInputs.addAll(localInputIds?.invoke(thread).orEmpty())
        if (history.confirmation == null) return
        mutable.value = current.copy(initialRuns = historicalRuns(rows))
        initialInputs.clear()
    }

    private fun historicalRuns(rows: List<HistoryEvent>): Set<String> {
        if (initialInputs.isEmpty() || runs.isEmpty()) return runs
        val answered = mutableSetOf<String>()
        val local = mutableSetOf<String>()
        for (row in rows) {
            val run = row.runId ?: continue
            // A local steer after a saved reply must not unlock an unknown rating.
            if (run in answered) continue
            when (row.type) {
                "output.message" -> if (!row.content.isNullOrBlank()) answered.add(run)
                "input.prompt" ->
                    if (row.id in initialInputs || row.revokesId in initialInputs) local.add(run)
            }
        }
        return runs - local
    }

    fun load(threadId: String) {
        if (mutable.value.threadId != threadId || read?.isActive == true || !authorized()) return
        changedDuringRead.clear()
        read = scope.launch {
            try {
                val ratings = readWithBoundedRetry(authorized) { service.ratings(threadId) }
                ensureActive()
                if (!authorized()) return@launch
                val current = mutable.value
                // A removal during the read must win just as a new rating does.
                val merged = ratings.toMutableMap()
                for (id in changedDuringRead) {
                    val rating = current.ratings[id]
                    if (rating == null) merged.remove(id) else merged[id] = rating
                }
                // The read may predate a failed action on a new reply.
                mutable.value =
                    current.copy(
                        ratings = merged,
                        loaded = true,
                        failure =
                            current.failure?.takeUnless {
                                it.value == R.string.response_feedback_load_failed
                            },
                    )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!isActive || !authorized()) return@launch
                onFailure(error)
                val failure = FeedbackReceipt(R.string.response_feedback_load_failed)
                if (error is ApiFailure && error.targetUnavailable()) {
                    write?.cancel()
                    mutable.value = ResponseFeedbackState(threadId = threadId, failure = failure)
                } else {
                    val current = mutable.value
                    if (current.failure == null) mutable.value = current.copy(failure = failure)
                }
            }
        }
    }

    fun rate(runId: String, rating: Rating) {
        val current = mutable.value
        if (!authorized() || runId !in runs || !current.canRate(runId) || current.draft != null)
            return
        when {
            current.ratings[runId] == rating -> save(runId, rating, null)
            rating == Rating.DOWN -> mutable.value = current.copy(draft = FeedbackDraft(runId))
            else ->
                save(runId, rating, ChatResponseFeedbackRequest(RequestRating.UP, emptyList(), ""))
        }
    }

    fun toggle(reason: Reason) {
        val current = mutable.value
        val draft = current.draft ?: return
        if (current.pending != null) return
        val reasons = draft.reasons
        mutable.value =
            current.copy(
                draft =
                    draft.copy(
                        reasons = if (reason in reasons) reasons - reason else reasons + reason,
                    ),
            )
    }

    fun dismiss() {
        val current = mutable.value
        if (current.pending == null) mutable.value = current.copy(draft = null)
    }

    fun submit() {
        val current = mutable.value
        val draft = current.draft ?: return
        if (!authorized() || !current.canRate(draft.runId)) return
        save(
            draft.runId,
            Rating.DOWN,
            ChatResponseFeedbackRequest(
                RequestRating.DOWN,
                draft.reasons.toList(),
                draft.comment.text.toString(),
            ),
        )
    }

    private fun save(runId: String, rating: Rating, request: ChatResponseFeedbackRequest?) {
        val current = mutable.value
        val threadId = current.threadId ?: return
        mutable.value =
            current.copy(
                pending = runId to rating,
                failure = null,
                draft = current.draft?.copy(failed = false),
            )
        write = scope.launch {
            try {
                val saved =
                    if (request == null) {
                        service.remove(threadId, runId)
                        null
                    } else service.save(threadId, runId, request)
                ensureActive()
                if (!authorized()) return@launch
                if (read?.isActive == true) changedDuringRead.add(runId)
                val latest = mutable.value
                mutable.value =
                    latest.copy(
                        pending = null,
                        draft = null,
                        ratings =
                            if (saved == null) latest.ratings - runId
                            else latest.ratings + (runId to saved),
                    )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!isActive || !authorized()) return@launch
                onFailure(error)
                val latest = mutable.value
                mutable.value =
                    latest.copy(
                        pending = null,
                        draft = latest.draft?.copy(failed = true),
                        failure =
                            if (latest.draft == null)
                                FeedbackReceipt(R.string.response_feedback_save_failed)
                            else null,
                    )
            }
        }
    }

    fun dismissFailure(receipt: FeedbackReceipt<Int>) {
        if (mutable.value.failure === receipt) mutable.value = mutable.value.copy(failure = null)
    }

    fun close() {
        read?.cancel()
        write?.cancel()
        runs = emptySet()
        initialInputs.clear()
        changedDuringRead.clear()
        mutable.value = ResponseFeedbackState()
    }
}
