package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort

@ConsistentCopyVisibility
data class ConversationModelEdits
internal constructor(
    internal val pending: List<ConversationModelEdit> = emptyList(),
    internal val failures: List<FeedbackReceipt<Int>> = emptyList(),
    internal val headReplayed: Boolean = false,
) {
    // The HTTP call still owns the queue head, but replay has settled its optimistic change.
    internal val optimistic = if (headReplayed) pending.drop(1) else pending

    val hasPendingModelSwitch: Boolean
        get() = optimistic.any { it.isModelSwitch }

    val hasFailures: Boolean
        get() = failures.isNotEmpty()
}

internal data class ConversationModelEdit(
    val request: SetThreadModelRequest,
    val expectedModel: String?,
    val deferredEfforts: Map<String, SetThreadModelRequestReasoningEffort> = emptyMap(),
    // While queued, this is the preceding write's effort, eligible only if it never executed.
    val retryEffort: SetThreadModelRequestReasoningEffort? = null,
) {
    fun appliesTo(chat: ConfirmedChat): Boolean =
        expectedModel == null ||
            chat.selectedModel == expectedModel ||
            chat.selectedModel == request.model

    val isModelSwitch: Boolean
        get() = expectedModel == null

    private val isEffortEdit: Boolean
        get() = expectedModel != null && request.reasoningEffort != null

    private val isTierEdit: Boolean
        get() =
            expectedModel != null &&
                request.reasoningEffort == null &&
                request.codexServiceTier is CanonicalOptional.Present

    fun replacesEffortOf(queued: ConversationModelEdit): Boolean =
        isEffortEdit &&
            queued.request.reasoningEffort != null &&
            sameConversationModel(request.model, queued.request.model)

    fun setsTierFor(model: String?): Boolean =
        request.codexServiceTier is CanonicalOptional.Present &&
            sameConversationModel(request.model, model)

    fun replacesTierOf(queued: ConversationModelEdit): Boolean =
        queued.isTierEdit && setsTierFor(queued.request.model)

    fun withEffortFrom(next: ConversationModelEdit): ConversationModelEdit =
        copy(
            request =
                if (next.request.codexServiceTier is CanonicalOptional.Present) next.request
                else next.request.copy(codexServiceTier = request.codexServiceTier),
        )

    fun isSupersededBy(tail: List<ConversationModelEdit>): Boolean = tail.any {
        it.isModelSwitch || it.replacesEffortOf(this) || it.replacesTierOf(this)
    }

    fun matchesConfirmed(chat: ConfirmedChat): Boolean {
        if (!sameConversationModel(request.model, chat.selectedModel)) return false
        val effort = request.reasoningEffort
        if (effort != null && chat.modelSettings?.get(request.model)?.effort?.name != effort.name) {
            return false
        }
        val tier = request.codexServiceTier
        if (
            tier is CanonicalOptional.Present && tier.value.toChatServiceTier() != chat.serviceTier
        ) {
            return false
        }
        return true
    }
}

fun ConfirmedChat.withModelEdits(edits: ConversationModelEdits?): ConfirmedChat =
    edits?.optimistic.orEmpty().fold(this) { chat, edit ->
        if (edit.appliesTo(chat)) chat.withModelEdit(edit.request) else chat
    }

internal fun ConversationModelEdits.enqueue(
    edit: ConversationModelEdit,
    supportedEfforts: List<SetThreadModelRequestReasoningEffort>,
): List<ConversationModelEdit> {
    if (pending.isEmpty()) return listOf(edit)
    val head = pending.first()
    val tail = pending.drop(1)
    if (edit.isModelSwitch) {
        // Carry unsent efforts until the latest switch settles. Never carry a speed change.
        val inFlight = head.takeUnless { headReplayed }
        val switch = tail.firstOrNull { it.isModelSwitch }
        val efforts = (switch ?: inFlight)?.deferredEfforts.orEmpty().toMutableMap()
        for (queued in tail) {
            val effort = queued.request.reasoningEffort ?: continue
            efforts[checkNotNull(queued.request.model)] = effort
        }
        // A newer choice or a change in catalog support also supersedes a potential retry.
        val sourceModel = inFlight?.request?.model
        val retry = if (switch == null) inFlight?.request?.reasoningEffort else switch.retryEffort
        val retryEffort = retry?.takeIf {
            sourceModel !in efforts && (sourceModel != edit.request.model || it in supportedEfforts)
        }
        val effort = efforts.remove(edit.request.model)?.takeIf { it in supportedEfforts }
        val request = edit.request.copy(reasoningEffort = effort)
        return listOf(
            head,
            edit.copy(request = request, deferredEfforts = efforts, retryEffort = retryEffort),
        )
    }
    // Replace effort in place, including on a return switch. A later speed choice still wins
    // unless the new effort explicitly resets it because the route no longer offers Fast.
    val previous = tail.firstOrNull { edit.replacesEffortOf(it) }
    return buildList(pending.size + 1) {
        add(head)
        for (queued in tail) {
            if (edit.replacesTierOf(queued)) continue
            add(if (queued === previous) queued.withEffortFrom(edit) else queued)
        }
        if (previous == null) add(edit)
    }
}

internal fun List<ConversationModelEdit>.coalesceSupersededInFlight(
    edit: ConversationModelEdit,
): List<ConversationModelEdit> {
    val tail = drop(1)
    val switch = tail.firstOrNull { it.isModelSwitch }
    val replacement = tail.firstOrNull { it.replacesEffortOf(edit) }
    if (switch != null) {
        // Superseded means the service never ran the attempt. Keep the new switch's event IDs
        // and Standard speed, and defer the effort if the user is still on another model.
        val effort = switch.retryEffort ?: return tail
        if (replacement != null) return tail
        val model = checkNotNull(edit.request.model)
        val next =
            if (switch.request.model == model) {
                switch.copy(request = switch.request.copy(reasoningEffort = effort))
            } else {
                switch.copy(deferredEfforts = switch.deferredEfforts + (model to effort))
            }
        return tail.map { if (it === switch) next else it }
    }
    if (replacement == null) return tail
    // A return switch must still select the model before any dependent speed change.
    // An ordinary effort edit can leave a newer speed choice in place.
    if (!edit.isModelSwitch && tail.any { it.setsTierFor(edit.request.model) }) return tail
    return listOf(edit.withEffortFrom(replacement)) + (tail - replacement)
}

internal fun List<ConversationModelEdit>.rebaseOn(
    confirmed: ConfirmedChat,
): List<ConversationModelEdit> {
    var chat = confirmed
    return filter { edit ->
        val applies = edit.appliesTo(chat)
        if (applies) chat = chat.withModelEdit(edit.request)
        applies
    }
}
