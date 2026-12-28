package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestCodexServiceTier
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort
import ai.okou.android.feature.chatlist.R
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Owns the per-chat edit queues and settles them against the workspace list projection. */
internal class ChatModelEditOwner(
    private val service: ChatListService,
    private val projection: ChatListProjection,
    private val mutable: MutableStateFlow<ChatListUiState>,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val requireCurrent: suspend () -> Unit,
    private val remoteAccessVerified: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val publishRows: (ChatListUiState) -> Unit,
) {
    fun save(
        threadId: String,
        model: String?,
        effort: SetThreadModelRequestReasoningEffort?,
        fast: Boolean?,
        switchEfforts: List<SetThreadModelRequestReasoningEffort>? = null,
    ) {
        if (!current() || !remoteAccessVerified()) return
        val state = mutable.value
        val chat =
            state.confirmedThreads.firstOrNull { it.id == threadId && it.hidden != true } ?: return
        val edits = state.conversationModelEdits[threadId] ?: ConversationModelEdits()
        val expected =
            if (switchEfforts != null) null else chat.withModelEdits(edits).selectedModel ?: return
        val request =
            SetThreadModelRequest(
                model = model,
                reasoningEffort = effort,
                codexServiceTier =
                    if (fast == null) CanonicalOptional.Absent
                    else
                        CanonicalOptional.Present(
                            SetThreadModelRequestCodexServiceTier.FAST.takeIf { fast },
                        ),
                eventId = UUID.randomUUID().toString(),
                serviceTierEventId = UUID.randomUUID().toString(),
            )
        val edit = ConversationModelEdit(request, expected)
        val pending = edits.enqueue(edit, switchEfforts.orEmpty())
        mutable.value = state.withModelEdits(threadId, edits.copy(pending = pending))
        if (edits.pending.isEmpty()) scope.launch { saveConversationModelEdits(threadId) }
    }

    private class StaleConversationModelEdit : Exception()

    private suspend fun saveConversationModelEdits(threadId: String) {
        // A later success may omit effort or speed. After an uncertain write, send the
        // remaining choices in this queue even when they match the local snapshot.
        var hasUnresolvedWrite = false
        while (true) {
            requireCurrent()
            val edit =
                mutable.value.conversationModelEdits[threadId]?.pending?.firstOrNull() ?: return
            val confirmed =
                mutable.value.confirmedThreads.firstOrNull {
                    it.id == threadId && it.hidden != true
                }
            if (
                confirmed != null &&
                    !hasUnresolvedWrite &&
                    edit.appliesTo(confirmed) &&
                    edit.matchesConfirmed(confirmed)
            ) {
                if (!dropSupersededConversationModelEdit(threadId, edit, coalesceTail = false))
                    return
                continue
            }
            val hasMore =
                projection.beginModelWrite(threadId, edit.request).use { write ->
                    val failure =
                        when (sendConversationModelEdit(threadId, edit)) {
                            is CoalescedWriteAttempt.Confirmed -> null
                            CoalescedWriteAttempt.Superseded ->
                                return@use dropSupersededConversationModelEdit(
                                    threadId,
                                    edit,
                                    coalesceTail = true,
                                )
                            is CoalescedWriteAttempt.Unresolved ->
                                if (write.awaitingEvent) {
                                    hasUnresolvedWrite = true
                                    R.string.chat_model_save_unconfirmed
                                } else null
                            is CoalescedWriteAttempt.Rejected ->
                                if (hasUnresolvedWrite) R.string.chat_model_save_unconfirmed
                                else R.string.chat_model_save_failed
                            null -> return
                        }
                    finishConversationModelWrite(threadId, write, failure)
                }
            if (!hasMore) return
        }
    }

    private suspend fun sendConversationModelEdit(
        threadId: String,
        edit: ConversationModelEdit,
    ): CoalescedWriteAttempt<Unit>? {
        fun isSupersededIn(state: ChatListUiState): Boolean {
            val pending = state.conversationModelEdits[threadId]?.pending ?: return true
            return pending.firstOrNull() !== edit || edit.isSupersededBy(pending.drop(1))
        }
        return attemptCoalescedWrite(
            canWrite = current,
            isSuperseded = { isSupersededIn(mutable.value) },
            awaitSuperseded = { mutable.first(::isSupersededIn) },
            onError = { error -> if (error !is StaleConversationModelEdit) onFailure(error) },
            isDefinitivelyRejected = {
                it is StaleConversationModelEdit || it.definitivelyRejectedWrite()
            },
        ) {
            if (
                !remoteAccessVerified() ||
                    mutable.value.confirmedThreads.none {
                        it.id == threadId && it.hidden != true && edit.appliesTo(it)
                    }
            ) {
                throw StaleConversationModelEdit()
            }
            service.setThreadModel(threadId, edit.request)
        }
    }

    fun afterReplay(
        queues: Map<String, ConversationModelEdits>,
        eventIds: Set<String>,
    ): Map<String, ConversationModelEdits> {
        if (eventIds.isEmpty() && queues.values.none { it.headReplayed }) return queues
        return queues.mapValues { (threadId, edits) ->
            val head = edits.pending.firstOrNull() ?: return@mapValues edits
            // Later reads can invalidate dependent edits while the confirmed head waits for HTTP.
            if (!edits.headReplayed && head.request.serviceTierEventId !in eventIds)
                return@mapValues edits
            val remaining = edits.pending.drop(1).rebaseOnThread(threadId)
            edits.copy(pending = listOf(head) + remaining, headReplayed = true)
        }
    }

    private fun List<ConversationModelEdit>.rebaseOnThread(
        threadId: String,
    ): List<ConversationModelEdit> {
        if (isEmpty()) return this
        val chat =
            projection.confirmedRows.threads.firstOrNull { it.id == threadId && it.hidden != true }
        return chat?.let { rebaseOn(it) }.orEmpty()
    }

    private fun dropSupersededConversationModelEdit(
        threadId: String,
        edit: ConversationModelEdit,
        coalesceTail: Boolean,
    ): Boolean {
        val state = mutable.value
        val edits = state.conversationModelEdits[threadId] ?: return false
        if (edits.pending.firstOrNull() !== edit) return edits.pending.isNotEmpty()
        val nextPending =
            if (coalesceTail) edits.pending.coalesceSupersededInFlight(edit)
            else edits.pending.drop(1)
        val remaining = nextPending.rebaseOnThread(threadId)
        mutable.value =
            state.withModelEdits(threadId, ConversationModelEdits(remaining, edits.failures))
        return remaining.isNotEmpty()
    }

    fun dismissFailure(threadId: String, receipt: FeedbackReceipt<Int>) {
        if (!current()) return
        val state = mutable.value
        val edits = state.conversationModelEdits[threadId] ?: return
        if (receipt in edits.failures) {
            mutable.value =
                state.withModelEdits(threadId, edits.copy(failures = edits.failures - receipt))
        }
    }

    private fun finishConversationModelWrite(
        threadId: String,
        write: ChatListProjection.ModelWrite,
        failure: Int?,
    ): Boolean {
        val state = mutable.value
        val edits = checkNotNull(state.conversationModelEdits[threadId])
        val rowsChanged = failure == null && write.acknowledge()
        val remaining = edits.pending.drop(1).rebaseOnThread(threadId)
        val failures =
            if (failure == null || edits.failures.firstOrNull()?.value == failure) edits.failures
            else listOf(FeedbackReceipt(failure))
        val settled = state.withModelEdits(threadId, ConversationModelEdits(remaining, failures))
        if (rowsChanged) publishRows(settled) else mutable.value = settled
        return remaining.isNotEmpty()
    }

    private fun ChatListUiState.withModelEdits(
        threadId: String,
        edits: ConversationModelEdits,
    ): ChatListUiState {
        val updates =
            if (edits.pending.isEmpty() && edits.failures.isEmpty())
                conversationModelEdits - threadId
            else conversationModelEdits + (threadId to edits)
        return copy(conversationModelEdits = updates)
    }
}
