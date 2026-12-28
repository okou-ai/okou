package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort
import ai.okou.android.feature.chatlist.R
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
        val edit = ConversationModelEdit(model, expected, effort, fast)
        mutable.value = state.withModelEdits(threadId, edits.enqueue(edit, switchEfforts.orEmpty()))
        if (edits.inFlight == null) scope.launch { saveConversationModelEdits(threadId) }
    }

    private class StaleConversationModelEdit : Exception()

    private suspend fun saveConversationModelEdits(threadId: String) {
        // A later success may omit effort or speed. After an uncertain write, send the
        // remaining choices in this queue even when they match the local snapshot.
        var hasUnresolvedWrite = false
        while (true) {
            requireCurrent()
            val flight = mutable.value.conversationModelEdits[threadId]?.sending ?: return
            val confirmed = confirmedChat(threadId)
            if (
                !hasUnresolvedWrite &&
                    confirmed != null &&
                    flight.request.matchesConfirmed(confirmed)
            ) {
                if (!finish(threadId)) return
                continue
            }
            val hasMore =
                projection.beginModelWrite(threadId, flight.request).use { write ->
                    val failure =
                        when (sendConversationModelEdit(threadId, flight)) {
                            is CoalescedWriteAttempt.Confirmed -> null
                            CoalescedWriteAttempt.Superseded ->
                                return@use finish(threadId, recoverUnsent = true)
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
                    finish(threadId, failure, rowsChanged = failure == null && write.acknowledge())
                }
            if (!hasMore) return
        }
    }

    private fun SetThreadModelRequest.matchesConfirmed(chat: ConfirmedChat): Boolean {
        if (!sameConversationModel(model, chat.selectedModel)) return false
        val effort = reasoningEffort
        if (effort != null && chat.modelSettings?.get(model)?.effort?.name != effort.name) {
            return false
        }
        val tier = codexServiceTier
        return tier !is CanonicalOptional.Present ||
            tier.value.toChatServiceTier() == chat.serviceTier
    }

    private suspend fun sendConversationModelEdit(
        threadId: String,
        flight: ModelSubmission.Sending,
    ): CoalescedWriteAttempt<Unit>? {
        val edit = flight.edit
        fun isSupersededIn(state: ChatListUiState): Boolean {
            val edits = state.conversationModelEdits[threadId] ?: return true
            return edits.sending?.request?.eventId != flight.request.eventId ||
                edit.isSupersededBy(edits.pending)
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
            val chat = confirmedChat(threadId)
            if (!remoteAccessVerified() || chat == null || !edit.appliesTo(chat.selectedModel)) {
                throw StaleConversationModelEdit()
            }
            service.setThreadModel(threadId, flight.request)
        }
    }

    fun afterReplay(
        queues: Map<String, ConversationModelEdits>,
        changes: ChatListProjection.Reconciliation,
    ): Map<String, ConversationModelEdits> {
        if (queues.isEmpty()) return queues
        return queues.mapValues { (threadId, edits) ->
            val sending = edits.sending
            val receipt = sending?.request?.serviceTierEventId
            val received = receipt in changes.replayedModelEvents
            // A local switch establishes its own model. An effort or speed edit follows
            // the list's selections even while the request is still awaiting its receipt.
            val switchReceipt = receipt.takeIf { sending?.edit?.isModelSwitch == true }
            if (!received && (edits.pending.isEmpty() || switchReceipt != null))
                return@mapValues edits

            var pending = edits.pending
            if (pending.firstOrNull()?.isModelSwitch == false) {
                changes.forEachModelSelection(threadId, switchReceipt) {
                    pending = pending.rebaseOn(it)
                }
            }
            if (sending != null && !received) edits.copy(pending = pending)
            else edits.settle(pending.rebaseOnThread(threadId), waitingForHttp = true)
        }
    }

    private fun confirmedChat(threadId: String) =
        projection.confirmedRows.threads.firstOrNull { it.id == threadId && it.hidden != true }

    private fun List<ConversationModelEdit>.rebaseOnThread(
        threadId: String,
    ): List<ConversationModelEdit> {
        if (isEmpty()) return this
        val row = confirmedChat(threadId) ?: return emptyList()
        return rebaseOn(row.selectedModel)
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

    private fun finish(
        threadId: String,
        failure: Int? = null,
        rowsChanged: Boolean = false,
        recoverUnsent: Boolean = false,
    ): Boolean {
        val state = mutable.value
        val edits = checkNotNull(state.conversationModelEdits[threadId])
        val next = if (recoverUnsent) edits.recoverUnsent() else edits
        val failures =
            if (failure == null || edits.failures.firstOrNull()?.value == failure) edits.failures
            else listOf(FeedbackReceipt(failure))
        val remaining =
            next.settle(
                next.pending.rebaseOnThread(threadId),
                waitingForHttp = false,
                failures = failures,
            )
        val settled = state.withModelEdits(threadId, remaining)
        if (rowsChanged) publishRows(settled) else mutable.value = settled
        return remaining.inFlight != null
    }

    private fun ChatListUiState.withModelEdits(
        threadId: String,
        edits: ConversationModelEdits,
    ): ChatListUiState {
        val updates =
            if (edits.inFlight == null && edits.pending.isEmpty() && edits.failures.isEmpty())
                conversationModelEdits - threadId
            else conversationModelEdits + (threadId to edits)
        return copy(conversationModelEdits = updates)
    }
}
