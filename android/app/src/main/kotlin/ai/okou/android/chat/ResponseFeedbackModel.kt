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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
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
    val readPhase: ChatReadPhase = ChatReadPhase.Idle,
    val pending: Pair<String, Rating>? = null,
    val draft: FeedbackDraft? = null,
    val failure: FeedbackReceipt<Int>? = null,
) {
    val canRate: Boolean
        get() = readPhase == ChatReadPhase.Ready && pending == null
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
    // Only outstanding writes outlive selection. Other chats can load independently.
    private val writes = mutableMapOf<String, Job>()

    fun historyChanged(threadId: String?, responseRunIds: Set<String>) {
        if (mutable.value.threadId != threadId) {
            read?.cancel()
            read = null
            if (threadId == null) writes[mutable.value.threadId]?.cancel()
            mutable.value = ResponseFeedbackState(threadId = threadId)
        }
        runs = responseRunIds
    }

    /** A visit reads once, after any action still settling from the preceding visit. */
    fun load(threadId: String) {
        if (mutable.value.threadId != threadId || runs.isEmpty() || read != null || !authorized())
            return
        mutable.value = mutable.value.copy(readPhase = ChatReadPhase.Loading)
        read = scope.launch {
            writes[threadId]?.join()
            try {
                val ratings = readWithBoundedRetry(authorized) { service.ratings(threadId) }
                ensureActive()
                if (authorized())
                    mutable.value =
                        mutable.value.copy(ratings = ratings, readPhase = ChatReadPhase.Ready)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!isActive || !authorized()) return@launch
                onFailure(error)
                val current =
                    if (error is ApiFailure && error.targetUnavailable())
                        ResponseFeedbackState(threadId = threadId)
                    else mutable.value
                mutable.value =
                    current.copy(
                        readPhase = ChatReadPhase.Failed,
                        failure = FeedbackReceipt(R.string.response_feedback_load_failed),
                    )
            }
        }
    }

    fun endVisit() {
        read?.cancel()
        read = null
        mutable.value = mutable.value.copy(readPhase = ChatReadPhase.Idle, failure = null)
    }

    fun rate(runId: String, rating: Rating) {
        val current = mutable.value
        if (!authorized() || runId !in runs || !current.canRate || current.draft != null) return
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
        if (!authorized() || !current.canRate) return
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
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            writes[threadId] = coroutineContext.job
            try {
                val saved =
                    if (request == null) {
                        service.remove(threadId, runId)
                        null
                    } else service.save(threadId, runId, request)
                ensureActive()
                if (!authorized() || mutable.value.threadId != threadId) return@launch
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
                if (latest.threadId != threadId) return@launch
                mutable.value =
                    latest.copy(
                        pending = null,
                        draft = latest.draft?.copy(failed = true),
                        failure =
                            if (latest.readPhase == ChatReadPhase.Ready && latest.draft == null)
                                FeedbackReceipt(R.string.response_feedback_save_failed)
                            else null,
                    )
            } finally {
                writes.remove(threadId)
            }
        }
    }

    fun dismissFailure(receipt: FeedbackReceipt<Int>) {
        if (mutable.value.failure === receipt) mutable.value = mutable.value.copy(failure = null)
    }

    fun close() {
        historyChanged(null, emptySet())
        writes.values.toList().forEach { it.cancel() }
    }
}
