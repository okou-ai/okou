package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemModelSettingsValue
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemModelSettingsValueEffort
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.CreateThreadRequestReasoningEffort
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestCodexServiceTier
import ai.okou.android.settings.isAutoDefaultModel

@ConsistentCopyVisibility
data class ConversationModelEdits
internal constructor(
    internal val pending: List<ConversationModelEdit> = emptyList(),
    internal val failures: List<FeedbackReceipt<Int>> = emptyList(),
)

internal fun sameConversationModel(a: String?, b: String?): Boolean =
    a == b || isAutoDefaultModel(a) && isAutoDefaultModel(b)

internal data class ConversationModelEdit(
    val request: SetThreadModelRequest,
    val expectedModel: String?,
) {
    // The tier event follows the model event in the same committed write.
    val lastEventId: String
        get() = checkNotNull(request.serviceTierEventId)

    fun appliesTo(chat: ConfirmedChat): Boolean =
        expectedModel == null ||
            chat.selectedModel == expectedModel ||
            chat.selectedModel == request.model

    fun applyTo(chat: ConfirmedChat): ConfirmedChat {
        val model = request.model
        val effort = request.reasoningEffort
        val tier = request.codexServiceTier
        return chat.copy(
            selectedModel = model,
            modelSettings =
                if (model != null && effort != null)
                    chat.modelSettings.orEmpty() +
                        (model to
                            ChatArchiveChatThreadsItemModelSettingsValue(
                                ChatArchiveChatThreadsItemModelSettingsValueEffort.valueOf(
                                    effort.name,
                                ),
                            ))
                else chat.modelSettings,
            serviceTier =
                if (tier is CanonicalOptional.Present) tier.value.toChatServiceTier()
                else chat.serviceTier,
        )
    }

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

internal data class ConversationModelControls(
    val chats: ChatListModel,
    val confirmed: ConfirmedChat,
    val edits: ConversationModelEdits?,
)

internal fun ConfirmedChat.withModelEdits(edits: ConversationModelEdits?): ConfirmedChat =
    edits?.pending.orEmpty().fold(this) { chat, edit ->
        if (edit.appliesTo(chat)) edit.applyTo(chat) else chat
    }

internal fun List<ConversationModelEdit>.enqueue(
    edit: ConversationModelEdit,
): List<ConversationModelEdit> {
    if (isEmpty()) return listOf(edit)
    val inFlight = first()
    if (edit.isModelSwitch) return listOf(inFlight, edit)
    val tail = drop(1)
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
        if (applies) chat = edit.applyTo(chat)
        applies
    }
}

private fun SetThreadModelRequestCodexServiceTier?.toChatServiceTier() =
    when (this) {
        SetThreadModelRequestCodexServiceTier.FAST -> ChatArchiveChatThreadsItemServiceTier.PRIORITY
        SetThreadModelRequestCodexServiceTier.ULTRAFAST ->
            ChatArchiveChatThreadsItemServiceTier.ULTRAFAST
        null -> null
    }

internal fun ConfirmedChat.modelSelection() =
    DraftModelSelection(
        selectedModel.takeUnless(::isAutoDefaultModel),
        modelSettings
            .orEmpty()
            .mapNotNull { (id, settings) ->
                settings.effort?.let { id to CreateThreadRequestReasoningEffort.valueOf(it.name) }
            }
            .toMap(),
        fast = serviceTier == ChatArchiveChatThreadsItemServiceTier.PRIORITY,
    )
