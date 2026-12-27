package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.select

enum class GmailAction {
    Read,
    Send,
    Trash,
}

data class GmailAnswer(val requestId: String, val choice: String)

data class GmailChoice(val value: String, val label: String)

sealed interface GmailSendResult {
    data class Updated(val draft: MailDraft) : GmailSendResult

    data object Declined : GmailSendResult

    data class Approval(
        val requestId: String,
        val message: String,
        val title: String?,
        val description: String?,
        val allow: GmailChoice,
        val deny: GmailChoice,
        val persistent: List<GmailChoice>,
    ) : GmailSendResult
}

internal class GmailBatchSelection(val batchId: String, val ids: Set<String>) {
    private val saved = TimeSource.Monotonic.markNow()
    val valid: Boolean
        get() = saved.elapsedNow() < 10.minutes
}

internal data class GmailReview(
    val id: String,
    val batchId: String?,
    val draft: MailDraft,
    val approval: GmailSendResult.Approval,
    val submitting: GmailChoice? = null,
)

/** Each action owns its answers. Only the server can restore an earlier challenge. */
internal class GmailReviewedSend(
    private val read: suspend (String) -> MailDraft,
    private val submit: suspend (String, String, GmailAnswer?, GmailAction) -> GmailSendResult,
) {
    private class Operation(val batchId: String?) {
        var closed = false
        val changes = Channel<Unit>(Channel.CONFLATED)
        var answer = CompletableDeferred<GmailAnswer?>()
    }

    private val operations = mutableMapOf<String, Operation>()
    private val visible = MutableStateFlow<Map<String, GmailReview>>(emptyMap())
    val reviews = visible.asStateFlow()

    fun changed(changes: ChatChanges) {
        for ((id, op) in operations.toList()) {
            if (
                changes.resync ||
                    id in changes.mailDraftIds ||
                    "gmail" in changes.mailConnectorSlugs
            ) {
                op.changes.trySend(Unit)
            }
        }
    }

    fun stop() {
        closeMatching { _, _ -> true }
    }

    fun close(id: String? = null, batchId: String? = null) {
        closeMatching { key, op -> op.batchId == batchId && (id == null || id == key) }
    }

    fun closeBatchExcept(batchId: String, availableIds: Set<String>) {
        closeMatching { key, op -> op.batchId == batchId && key !in availableIds }
    }

    private fun closeMatching(predicate: (String, Operation) -> Boolean) {
        val matched = mutableListOf<Operation>()
        val removedKeys = mutableSetOf<String>()
        for ((key, op) in operations.toList()) {
            if (predicate(key, op)) {
                op.closed = true
                operations.remove(key, op)
                removedKeys += key
                matched += op
            }
        }
        if (removedKeys.isNotEmpty()) {
            visible.update { it - removedKeys }
        }
        for (op in matched) op.answer.complete(null)
    }

    fun choose(review: GmailReview, choice: GmailChoice) {
        val op = operations[review.id] ?: return
        if (op.closed || visible.value[review.id] !== review || review.submitting != null) return
        val approval = review.approval
        if (choice != approval.deny && choice != approval.allow && choice !in approval.persistent)
            return
        visible.update { it + (review.id to review.copy(submitting = choice)) }
        op.answer.complete(GmailAnswer(approval.requestId, choice.value))
    }

    suspend fun review(
        id: String,
        draft: MailDraft,
        batchId: String?,
        action: GmailAction,
    ): MailDraft? {
        val messageId =
            draft.gmailMessageId?.takeIf { it.isNotBlank() }
                ?: throw ApiFailure.IncompatibleResponse()
        val op = Operation(batchId)
        check(id !in operations)
        operations[id] = op
        try {
            var answer: GmailAnswer? = null
            while (!op.closed) {
                currentCoroutineContext().ensureActive()
                when (val result = submit(id, messageId, answer, action)) {
                    is GmailSendResult.Updated -> return result.draft.withReviewedParts(draft)
                    GmailSendResult.Declined -> return null
                    is GmailSendResult.Approval -> {
                        if (op.closed) return null
                        op.answer = CompletableDeferred()
                        visible.update { it + (id to GmailReview(id, batchId, draft, result)) }
                        // Realtime can finish an approval on another device. Never replay a POST.
                        while (
                            !op.closed &&
                                select {
                                    op.answer.onAwait { false }
                                    op.changes.onReceive { true }
                                }
                        ) {
                            if (op.closed) return null
                            val fresh = read(id)
                            if (op.closed) return null
                            if (fresh.status == MailDraftStatus.SENT)
                                return fresh.withReviewedParts(draft)
                            if (fresh != draft) return fresh
                        }
                        answer = op.answer.await() ?: return null
                    }
                }
            }
            return null
        } finally {
            if (operations.remove(id, op)) {
                visible.update { it - id }
            }
            op.changes.close()
            op.answer.cancel()
        }
    }

    private fun MailDraft.withReviewedParts(reviewed: MailDraft): MailDraft =
        if (gmailReview != null || reviewed.gmailReview != null) this
        else copy(attachments = reviewed.attachments, inlineImages = reviewed.inlineImages)
}
