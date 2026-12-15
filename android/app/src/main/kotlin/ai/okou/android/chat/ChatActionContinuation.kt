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

internal enum class FollowupDelivery {
    Sent,
    Rejected,
    Revoked,
}

internal enum class FollowupState {
    Idle,
    Sending,
    Failed,
    Sent,
    Rejected,
    Revoked;

    val isFinalReceipt: Boolean
        get() = this == Rejected || this == Revoked

    val isReceipt: Boolean
        get() = this == Sent || isFinalReceipt

    val canSend: Boolean
        get() = this == Idle || this == Failed

    fun reconcile(recorded: FollowupDelivery?): FollowupState =
        when (recorded) {
            FollowupDelivery.Rejected -> Rejected
            FollowupDelivery.Revoked -> Revoked
            FollowupDelivery.Sent -> if (isFinalReceipt) this else Sent
            null -> this
        }
}

internal fun FollowupDelivery.toFollowupState(): FollowupState =
    when (this) {
        FollowupDelivery.Sent -> FollowupState.Sent
        FollowupDelivery.Rejected -> FollowupState.Rejected
        FollowupDelivery.Revoked -> FollowupState.Revoked
    }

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
) {
    fun recorded(
        threadId: String,
        actionId: String,
        state: ConversationUiState? = history?.value,
    ): FollowupDelivery? {
        val receipts =
            state
                ?.takeIf { it.thread?.id.equals(threadId, ignoreCase = true) }
                ?.transcript
                ?.inputReceipts ?: return null
        return receipts[actionId] ?: receipts[actionId.lowercase(Locale.ROOT)]
    }

    suspend fun sendOnce(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String = actionId,
    ) {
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
    }

    suspend fun send(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String = actionId,
    ): FollowupDelivery {
        recorded(threadId, actionId)?.let {
            return it
        }
        sendOnce(threadId, actionId, prompt, sortEventId)
        return recorded(threadId, actionId) ?: FollowupDelivery.Sent
    }
}
