package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.continuousRetryDelayMillis
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1Type
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.nextContinuousRetryIndex
import ai.okou.android.api.retryAfterSeconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull

internal enum class FollowupDelivery {
    Sent,
    // A refused POST stops retries but does not prove an input was recorded.
    Refused,
    Rejected,
    Revoked,
    Unconfirmed,
    PrerequisiteLost,
}

internal class ChatActionContinuation(
    private val composer: ChatComposerService,
    private val history: StateFlow<ConversationUiState>? = null,
) {
    private sealed interface Submission {
        data class Settled(val delivery: FollowupDelivery) : Submission

        data class Failed(val failure: ApiFailure) : Submission
    }

    private fun transcript(threadId: String) =
        history?.value?.takeIf { it.thread?.id == threadId }?.transcript

    fun recorded(threadId: String, actionId: String): FollowupDelivery? =
        transcript(threadId)?.inputReceipts?.get(actionId)

    suspend fun receipt(threadId: String, actionId: String): FollowupDelivery? {
        // Only a queued input can still acquire a different disposition.
        val transcript = transcript(threadId)
        val known = transcript?.inputReceipts?.get(actionId)
        if (known != null && transcript.hasSettledInput(actionId)) return known
        val observation =
            try {
                composer.observeInput(threadId, actionId)
            } catch (error: ApiFailure) {
                if (!error.isTransientApiFailure()) throw error
                return recorded(threadId, actionId) ?: known ?: throw error
            }
        if (observation.threadId != threadId || observation.eventId != actionId) {
            throw ApiFailure.IncompatibleResponse()
        }
        return when (observation.disposition) {
            TextDisposition.Rejected -> FollowupDelivery.Rejected
            TextDisposition.Revoked -> FollowupDelivery.Revoked
            else ->
                recorded(threadId, actionId)
                    ?: known
                    ?: observation.disposition?.let { FollowupDelivery.Sent }
        }
    }

    /** A receipt settles the original action even if its prerequisite has since changed. */
    suspend fun sendIfAllowed(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String = actionId,
        stillAllowed: suspend () -> Boolean,
    ): FollowupDelivery {
        receipt(threadId, actionId)?.let {
            return it
        }
        if (!stillAllowed()) return FollowupDelivery.PrerequisiteLost
        val submission =
            submit(threadId, actionId, prompt, sortEventId) {
                if (stillAllowed()) null else FollowupDelivery.PrerequisiteLost
            }
        return when (submission) {
            is Submission.Settled -> submission.delivery
            is Submission.Failed -> FollowupDelivery.Unconfirmed
        }
    }

    /** Resend only the original input, after verifying its receipt and prerequisite. */
    suspend fun <K> sendAutomatically(
        threadId: String,
        actionId: String,
        prompt: String,
        visible: VisibleConversationCards<K>,
        key: K,
        recheck: Boolean,
        sortEventId: String = actionId,
        stillAllowed: suspend () -> Boolean,
    ): FollowupDelivery {
        suspend fun retryBlocker(): FollowupDelivery? {
            if (!stillAllowed()) return FollowupDelivery.PrerequisiteLost
            return FollowupDelivery.Unconfirmed.takeIf { key !in visible.keys }
        }

        var retryIndex = 0
        var verifyPrerequisite = recheck
        while (true) {
            currentCoroutineContext().ensureActive()
            if (verifyPrerequisite && key !in visible.keys) return FollowupDelivery.Unconfirmed
            val failure =
                try {
                    receipt(threadId, actionId)?.let {
                        return it
                    }
                    if (verifyPrerequisite) {
                        retryBlocker()?.let {
                            return it
                        }
                    }
                    when (
                        val submission =
                            submit(threadId, actionId, prompt, sortEventId, ::retryBlocker)
                    ) {
                        is Submission.Settled -> return submission.delivery
                        is Submission.Failed -> submission.failure
                    }
                } catch (error: ApiFailure) {
                    if (!error.isTransientApiFailure()) throw error
                    error
                }
            if (!failure.isTransientApiFailure()) return FollowupDelivery.Unconfirmed
            val retryAfter = failure.retryAfterSeconds()
            val wait = continuousRetryDelayMillis(retryIndex, retryAfter)
            val hidden =
                withTimeoutOrNull(wait) {
                    visible.awaitHidden(key)
                    true
                }
            if (hidden == true && key !in visible.keys) return FollowupDelivery.Unconfirmed
            retryIndex = nextContinuousRetryIndex(retryIndex, retryAfter)
            verifyPrerequisite = true
        }
    }

    /** Send one response and let the caller own uncertain-write reconciliation. */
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

    private suspend fun submit(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String,
        retryBlocker: suspend () -> FollowupDelivery?,
    ): Submission {
        var retriedUnauthorized = false
        while (true) {
            currentCoroutineContext().ensureActive()
            // A receipt can land during prerequisite verification or credential renewal.
            recorded(threadId, actionId)?.let {
                return Submission.Settled(it)
            }
            val failure =
                try {
                    sendOnce(threadId, actionId, prompt, sortEventId)
                    return Submission.Settled(FollowupDelivery.Sent)
                } catch (failure: ApiFailure) {
                    if (
                        failure is ApiFailure.UpdateRequired ||
                            failure is ApiFailure.Unauthenticated
                    ) {
                        throw failure
                    }
                    failure
                }
            val unauthorized = failure is ApiFailure.Http && failure.status == 401
            if (!unauthorized && failure.definitivelyRejectedWrite()) {
                return if (failure.isTransientApiFailure()) Submission.Failed(failure)
                else Submission.Settled(FollowupDelivery.Refused)
            }
            // The status read can renew a credential rejected by the write.
            receipt(threadId, actionId)?.let {
                return Submission.Settled(it)
            }
            if (!unauthorized || retriedUnauthorized) return Submission.Failed(failure)

            retryBlocker()?.let {
                return Submission.Settled(it)
            }
            retriedUnauthorized = true
        }
    }
}
