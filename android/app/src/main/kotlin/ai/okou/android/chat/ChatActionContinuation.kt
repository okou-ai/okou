package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1Type
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal fun <K, E> StateFlow<Map<K, E>>.observeEntry(
    key: K,
    default: E,
    history: StateFlow<ConversationUiState>? = null,
    reconcile: (E, ConversationUiState?) -> E = { entry, _ -> entry },
): Flow<E> {
    val base = map { it[key] ?: default }.distinctUntilChanged()
    return history?.let { combine(base, it, reconcile).distinctUntilChanged() } ?: base
}

internal class ChatActionContinuation(
    private val composer: ChatComposerService,
    private val history: StateFlow<ConversationUiState>? = null,
) : ConversationActionContinuation {
    override fun recorded(threadId: String, actionId: String): FollowupDelivery? =
        recorded(threadId, actionId, history?.value)

    fun recorded(
        threadId: String,
        actionId: String,
        state: ConversationUiState?,
    ): FollowupDelivery? {
        val receipts =
            state
                ?.takeIf { it.thread?.id.equals(threadId, ignoreCase = true) }
                ?.transcript
                ?.inputReceipts ?: return null
        return receipts[actionId] ?: receipts[actionId.lowercase(Locale.ROOT)]
    }

    override fun observeRecorded(threadId: String, actionId: String): Flow<FollowupDelivery?>? =
        history?.map { recorded(threadId, actionId, it) }?.distinctUntilChanged()

    override suspend fun send(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String,
    ): FollowupDelivery {
        recorded(threadId, actionId)?.let {
            return it
        }
        val message =
            SendRequestVariant1UserMessage(
                CanonicalInteger1,
                listOf(
                    SendRequestVariant1UserMessagePartsItemVariant1(
                        SendRequestVariant1UserMessagePartsItemVariant1Type.TEXT,
                        prompt,
                    ),
                ),
            )
        val receipt =
            composer.sendInput(
                SendRequestVariant1(
                    threadId = threadId,
                    prompt = prompt,
                    clientEventId = actionId,
                    chatThreadSortEventId = sortEventId,
                    hasTextContent = true,
                    userMessage = message,
                ),
            )
        if (receipt.threadId != threadId) throw ApiFailure.IncompatibleResponse()
        return recorded(threadId, actionId) ?: FollowupDelivery.Sent
    }
}
