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
import kotlinx.coroutines.withTimeoutOrNull

internal enum class FollowupDelivery {
    Sent,
    Unconfirmed,
    PrerequisiteLost,
}

internal class ChatActionContinuation(private val composer: ChatComposerService) {
    suspend fun isRecorded(threadId: String, actionId: String): Boolean {
        val observation = composer.observeInput(threadId, actionId)
        if (observation.threadId != threadId || observation.eventId != actionId) {
            throw ApiFailure.IncompatibleResponse()
        }
        return observation.disposition != null
    }

    /** A receipt settles the original action even if its prerequisite has since changed. */
    suspend fun sendIfAllowed(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String = actionId,
        stillAllowed: suspend () -> Boolean,
    ): FollowupDelivery {
        if (isRecorded(threadId, actionId)) return FollowupDelivery.Sent
        if (!stillAllowed()) return FollowupDelivery.PrerequisiteLost
        currentCoroutineContext().ensureActive()
        return if (submit(threadId, actionId, prompt, sortEventId) == null) FollowupDelivery.Sent
        else FollowupDelivery.Unconfirmed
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
        var retryIndex = 0
        var verifyPrerequisite = recheck
        while (true) {
            currentCoroutineContext().ensureActive()
            if (verifyPrerequisite && key !in visible.keys) return FollowupDelivery.Unconfirmed
            val failure =
                try {
                    if (isRecorded(threadId, actionId)) return FollowupDelivery.Sent
                    if (verifyPrerequisite) {
                        if (!stillAllowed()) return FollowupDelivery.PrerequisiteLost
                        if (key !in visible.keys) return FollowupDelivery.Unconfirmed
                    }
                    submit(threadId, actionId, prompt, sortEventId) ?: return FollowupDelivery.Sent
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
        sortEventId: String = actionId,
    ): ApiFailure? {
        val failure =
            try {
                sendOnce(threadId, actionId, prompt, sortEventId)
                return null
            } catch (failure: ApiFailure) {
                if (failure is ApiFailure.UpdateRequired || failure is ApiFailure.Unauthenticated) {
                    throw failure
                }
                if (
                    failure is ApiFailure.Http &&
                        failure.status != 401 &&
                        failure.definitivelyRejectedWrite()
                )
                    return failure
                failure
            }
        // The status read can renew a credential rejected by the write.
        return failure.takeUnless { isRecorded(threadId, actionId) }
    }
}
