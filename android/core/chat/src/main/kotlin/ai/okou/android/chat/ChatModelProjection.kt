package ai.okou.android.chat

import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemModelSettingsValue
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemModelSettingsValueEffort
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestCodexServiceTier

/** Apply the same model fields to a pending edit and to a write awaiting replay. */
fun ConfirmedChat.withModelEdit(request: SetThreadModelRequest): ConfirmedChat {
    val model = request.model
    val effort = request.reasoningEffort
    val tier = request.codexServiceTier
    return copy(
        selectedModel = model,
        modelSettings =
            if (model != null && effort != null)
                modelSettings.orEmpty() +
                    (model to
                        ChatArchiveChatThreadsItemModelSettingsValue(
                            ChatArchiveChatThreadsItemModelSettingsValueEffort.valueOf(
                                effort.name,
                            ),
                        ))
            else modelSettings,
        serviceTier =
            if (tier is CanonicalOptional.Present) tier.value.toChatServiceTier() else serviceTier,
    )
}

fun SetThreadModelRequestCodexServiceTier?.toChatServiceTier() =
    when (this) {
        SetThreadModelRequestCodexServiceTier.FAST -> ChatArchiveChatThreadsItemServiceTier.PRIORITY
        SetThreadModelRequestCodexServiceTier.ULTRAFAST ->
            ChatArchiveChatThreadsItemServiceTier.ULTRAFAST
        null -> null
    }

fun sameConversationModel(a: String?, b: String?): Boolean =
    a == b || isAutoDefaultModel(a) && isAutoDefaultModel(b)
