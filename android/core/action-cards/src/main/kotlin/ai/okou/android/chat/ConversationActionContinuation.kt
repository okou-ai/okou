package ai.okou.android.chat

import kotlinx.coroutines.flow.Flow

enum class FollowupDelivery {
    Sent,
    Rejected,
    Revoked,
}

enum class FollowupState {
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

fun FollowupDelivery.toFollowupState(): FollowupState =
    when (this) {
        FollowupDelivery.Sent -> FollowupState.Sent
        FollowupDelivery.Rejected -> FollowupState.Rejected
        FollowupDelivery.Revoked -> FollowupState.Revoked
    }

/** Narrow continuation boundary shared by modularized conversation action cards. */
interface ConversationActionContinuation {
    fun recorded(threadId: String, actionId: String): FollowupDelivery?

    fun observeRecorded(threadId: String, actionId: String): Flow<FollowupDelivery?>? = null

    suspend fun send(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String = actionId,
    ): FollowupDelivery
}
