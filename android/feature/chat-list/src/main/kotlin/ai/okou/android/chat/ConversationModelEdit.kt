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
) {
    val hasPendingModelSwitch: Boolean
        get() = pending.any { it.isModelSwitch }

    val hasFailures: Boolean
        get() = failures.isNotEmpty()
}

internal data class ConversationModelEdit(
    val request: SetThreadModelRequest,
    val expectedModel: String?,
    val deferredEfforts: Map<String, SetThreadModelRequestReasoningEffort> = emptyMap(),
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

    fun sameDimensionAs(other: ConversationModelEdit): Boolean =
        when {
            isModelSwitch -> other.isModelSwitch
            !sameConversationModel(request.model, other.request.model) -> false
            isEffortEdit -> other.isEffortEdit
            isTierEdit -> other.isTierEdit
            else -> false
        }

    fun mergeSameDimension(next: ConversationModelEdit): ConversationModelEdit? {
        if (!sameDimensionAs(next)) return null
        if (next.isModelSwitch || next.isTierEdit) return next
        return ConversationModelEdit(
            request =
                SetThreadModelRequest(
                    model = next.request.model,
                    reasoningEffort = next.request.reasoningEffort,
                    codexServiceTier =
                        if (next.request.codexServiceTier is CanonicalOptional.Present) {
                            next.request.codexServiceTier
                        } else request.codexServiceTier,
                    eventId = next.request.eventId,
                    serviceTierEventId = next.request.serviceTierEventId,
                ),
            expectedModel = expectedModel,
        )
    }

    fun isSupersededBy(tail: List<ConversationModelEdit>): Boolean = tail.any {
        it.isModelSwitch || sameDimensionAs(it)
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
    edits?.pending.orEmpty().fold(this) { chat, edit ->
        if (edit.appliesTo(chat)) chat.withModelEdit(edit.request) else chat
    }

internal fun List<ConversationModelEdit>.enqueue(
    edit: ConversationModelEdit,
    supportedEfforts: List<SetThreadModelRequestReasoningEffort>,
): List<ConversationModelEdit> {
    if (isEmpty()) return listOf(edit)
    val inFlight = first()
    val tail = drop(1)
    val switch = tail.firstOrNull { it.isModelSwitch }
    if (edit.isModelSwitch) {
        // Carry only unsent efforts until the latest switch settles. Never carry a speed change
        // or replay the in-flight request, whose outcome is still unknown.
        val efforts = (switch ?: inFlight).deferredEfforts.toMutableMap()
        for (queued in tail) {
            val effort = queued.request.reasoningEffort ?: continue
            efforts[checkNotNull(queued.request.model)] = effort
        }
        // The catalog can change while saving. An unsupported effort rejects the whole switch.
        val effort = efforts.remove(edit.request.model)?.takeIf { it in supportedEfforts }
        val request = edit.request.copy(reasoningEffort = effort)
        return listOf(inFlight, edit.copy(request = request, deferredEfforts = efforts))
    }
    // Replace a restored effort before dispatch instead of sending two choices for the same model.
    if (
        switch?.request?.reasoningEffort != null &&
            edit.request.reasoningEffort != null &&
            switch.request.model == edit.request.model
    ) {
        val request = switch.request.copy(reasoningEffort = edit.request.reasoningEffort)
        return map { if (it === switch) switch.copy(request = request) else it }
    }
    val existingIndex = tail.indexOfLast { it.sameDimensionAs(edit) }
    if (existingIndex < 0) return this + edit
    val merged = checkNotNull(tail[existingIndex].mergeSameDimension(edit))
    return buildList(size) {
        add(inFlight)
        tail.forEachIndexed { index, queued -> if (index != existingIndex) add(queued) }
        add(merged)
    }
}

internal fun List<ConversationModelEdit>.coalesceSupersededInFlight(
    edit: ConversationModelEdit,
): List<ConversationModelEdit> {
    val tail = drop(1)
    if (tail.any { it.isModelSwitch }) return tail
    val replacementIndex = tail.indexOfFirst { edit.sameDimensionAs(it) }
    if (replacementIndex < 0) return tail
    val merged = checkNotNull(edit.mergeSameDimension(tail[replacementIndex]))
    return tail.mapIndexed { index, queued -> if (index == replacementIndex) merged else queued }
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
