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

    fun mergeWith(next: ConversationModelEdit): ConversationModelEdit? {
        if (next.expectedModel == null) return next
        if (!sameConversationModel(request.model, next.request.model)) return null
        return ConversationModelEdit(
            request =
                SetThreadModelRequest(
                    model = next.request.model,
                    reasoningEffort = next.request.reasoningEffort ?: request.reasoningEffort,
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

    fun isSupersededBy(tail: List<ConversationModelEdit>): Boolean {
        val next = tail.firstOrNull() ?: return false
        return next.expectedModel == null ||
            sameConversationModel(request.model, next.request.model)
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
    val tail = drop(1)
    if (edit.expectedModel == null) return listOf(inFlight, edit)
    val last = tail.lastOrNull() ?: return listOf(inFlight, edit)
    val merged = last.mergeWith(edit)
    return if (merged != null) listOf(inFlight) + tail.dropLast(1) + merged else this + edit
}

internal fun List<ConversationModelEdit>.coalesceSupersededInFlight(
    edit: ConversationModelEdit,
): List<ConversationModelEdit> {
    val tail = drop(1)
    val next = tail.firstOrNull() ?: return emptyList()
    val merged = edit.mergeWith(next) ?: return tail
    return listOf(merged) + tail.drop(1)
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
