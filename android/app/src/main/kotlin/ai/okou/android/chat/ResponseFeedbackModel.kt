package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.R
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
import kotlinx.serialization.Serializable

@Serializable
enum class ResponseRating {
    UP,
    DOWN,
}

enum class ResponseReason {
    INACCURATE,
    INSTRUCTIONS,
    INCOMPLETE,
    FORMATTING,
    SLOW,
    OTHER,
}

data class ResponseFeedback(
    val rating: ResponseRating,
    val reasons: List<ResponseReason> = emptyList(),
    val comment: String = "",
)

interface ResponseFeedbackService {
    suspend fun ratings(threadId: String): Map<String, ResponseRating>

    suspend fun update(threadId: String, runId: String, feedback: ResponseFeedback?)
}

internal const val FeedbackCommentLimit = 2000

internal data class FeedbackDraft(
    val runId: String,
    val reasons: Set<ResponseReason> = emptySet(),
    val comment: TextFieldState = TextFieldState(),
    val failed: Boolean = false,
)

internal data class ResponseFeedbackState(
    val threadId: String? = null,
    val ratings: Map<String, ResponseRating> = emptyMap(),
    val readPhase: ChatReadPhase = ChatReadPhase.Idle,
    val pending: Pair<String, ResponseRating>? = null,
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
                val ratings = service.ratings(threadId)
                ensureActive()
                if (authorized())
                    mutable.value =
                        mutable.value.copy(ratings = ratings, readPhase = ChatReadPhase.Ready)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!isActive || !authorized()) return@launch
                mutable.value =
                    mutable.value.copy(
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

    fun rate(runId: String, rating: ResponseRating) {
        val current = mutable.value
        if (!authorized() || runId !in runs || !current.canRate || current.draft != null) return
        when {
            current.ratings[runId] == rating -> save(runId, rating, null)
            rating == ResponseRating.DOWN ->
                mutable.value = current.copy(draft = FeedbackDraft(runId))
            else -> save(runId, rating, ResponseFeedback(rating))
        }
    }

    fun toggle(reason: ResponseReason) {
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
            ResponseRating.DOWN,
            ResponseFeedback(
                ResponseRating.DOWN,
                draft.reasons.toList(),
                draft.comment.text.toString(),
            ),
        )
    }

    private fun save(runId: String, rating: ResponseRating, feedback: ResponseFeedback?) {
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
                service.update(threadId, runId, feedback)
                val saved = feedback?.rating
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
            } catch (_: Exception) {
                if (!isActive || !authorized()) return@launch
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
