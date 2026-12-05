package ai.okou.android.chat

import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.settings.isAutoDefaultModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** A Run's captured selection; reasoning effort is not part of the history contract. */
data class HistoryModelSelection(
    val selectedModel: String?,
    val serviceTier: ChatArchiveChatThreadsItemServiceTier? = null,
)

enum class HistoryModelChangeKind {
    Model,
    Speed,
    FastMode,
}

data class HistoryModelChange(
    val kind: HistoryModelChangeKind,
    val selection: HistoryModelSelection,
)

internal fun historyModelSelection(parts: JsonArray?): HistoryModelSelection? {
    val part =
        parts?.firstNotNullOfOrNull { value ->
            (value as? JsonObject)?.takeIf { it.text("type") == "model" }
        } ?: return null
    val model = part.text("selectedModel") ?: return null
    return HistoryModelSelection(
        model,
        when (part.text("serviceTier")) {
            "priority" -> ChatArchiveChatThreadsItemServiceTier.PRIORITY
            "ultrafast" -> ChatArchiveChatThreadsItemServiceTier.ULTRAFAST
            else -> null
        },
    )
}

internal fun historyModelChange(
    previous: HistoryModelSelection?,
    next: HistoryModelSelection?,
): HistoryModelChange? {
    if (previous == null || next == null) return null
    val kind =
        when {
            previous.selectedModel != next.selectedModel &&
                !(isAutoDefaultModel(previous.selectedModel) &&
                    isAutoDefaultModel(next.selectedModel)) -> HistoryModelChangeKind.Model
            previous.serviceTier != next.serviceTier &&
                (previous.serviceTier == ChatArchiveChatThreadsItemServiceTier.ULTRAFAST ||
                    next.serviceTier == ChatArchiveChatThreadsItemServiceTier.ULTRAFAST) ->
                HistoryModelChangeKind.Speed
            previous.fast != next.fast -> HistoryModelChangeKind.FastMode
            else -> return null
        }
    return HistoryModelChange(kind, next)
}

internal val HistoryModelSelection.fast: Boolean
    get() = serviceTier == ChatArchiveChatThreadsItemServiceTier.PRIORITY

internal fun HistoryTranscript.activeModelChange(chat: ConfirmedChat): HistoryModelChange? {
    if (execution != HistoryExecution.Running && execution != HistoryExecution.Queued) return null
    val runId = activeRunId ?: return null
    val captured = messages.firstOrNull { it.runId == runId && it.isDeliveredInput() }?.runModel
    return historyModelChange(captured, HistoryModelSelection(chat.selectedModel, chat.serviceTier))
}
