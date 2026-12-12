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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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

/** A final disposition survives older queued evidence. A local refusal is not a receipt. */
internal fun <T> T.reconcileFollowup(recorded: T?, rejected: T, revoked: T): T =
    if (this == rejected || this == revoked) this else recorded ?: this

internal class ChatActionContinuation(
    private val composer: ChatComposerService,
    private val history: StateFlow<ConversationUiState>? = null,
) {
    private sealed interface Submission {
        data class Settled(val delivery: FollowupDelivery) : Submission

        data class Failed(val failure: ApiFailure) : Submission
    }

    private fun ConversationUiState?.transcriptFor(threadId: String) =
        this?.takeIf { it.thread?.id == threadId }?.transcript

    fun recorded(threadId: String, actionId: String): FollowupDelivery? =
        history?.value.transcriptFor(threadId)?.inputReceipts?.get(actionId)

    suspend fun receipt(threadId: String, actionId: String): FollowupDelivery? {
        // Only a queued input can still acquire a different disposition.
        val transcript = history?.value.transcriptFor(threadId)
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
        val observed =
            when (observation.disposition) {
                TextDisposition.Rejected -> FollowupDelivery.Rejected
                TextDisposition.Revoked -> FollowupDelivery.Revoked
                null -> null
                else -> FollowupDelivery.Sent
            }
        return observed.reconcileFollowup(
            recorded(threadId, actionId) ?: known,
            FollowupDelivery.Rejected,
            FollowupDelivery.Revoked,
        )
    }

    /** A receipt settles the original action even if its prerequisite has since changed. */
    suspend fun sendIfAllowed(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String = actionId,
        stillAllowed: suspend () -> Boolean,
    ): FollowupDelivery {
        val submission =
            submit(threadId, actionId, prompt, sortEventId, recheck = true, stillAllowed)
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
        var retryIndex = 0
        var verifyPrerequisite = recheck
        while (true) {
            currentCoroutineContext().ensureActive()
            val failure =
                try {
                    when (
                        val submission =
                            submit(
                                threadId,
                                actionId,
                                prompt,
                                sortEventId,
                                verifyPrerequisite,
                                stillAllowed,
                            ) {
                                key in visible.keys
                            }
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
            // Only interrupt the delay. A queued row must not cancel an in-flight status read.
            val stop =
                withTimeoutOrNull(wait) {
                    combine(history ?: flowOf(null), visible.visibility(key)) { state, shown ->
                            state.transcriptFor(threadId)?.inputReceipts?.get(actionId)
                                ?: FollowupDelivery.Unconfirmed.takeUnless { shown }
                        }
                        .filterNotNull()
                        .first()
                }
            if (stop != null && (stop != FollowupDelivery.Unconfirmed || key !in visible.keys)) {
                return stop.reconcileFollowup(
                    recorded(threadId, actionId),
                    FollowupDelivery.Rejected,
                    FollowupDelivery.Revoked,
                )
            }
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
        recheck: Boolean,
        stillAllowed: suspend () -> Boolean,
        visible: () -> Boolean = { true },
    ): Submission {
        if (recheck && !visible()) {
            return Submission.Settled(recorded(threadId, actionId) ?: FollowupDelivery.Unconfirmed)
        }
        receipt(threadId, actionId)?.let {
            return Submission.Settled(it)
        }

        var retriedUnauthorized = false
        while (true) {
            currentCoroutineContext().ensureActive()
            val verify = recheck || retriedUnauthorized
            val allowed =
                try {
                    !verify || stillAllowed()
                } catch (error: ApiFailure) {
                    if (!error.isTransientApiFailure()) throw error
                    recorded(threadId, actionId)?.let {
                        return Submission.Settled(it)
                    }
                    throw error
                }
            currentCoroutineContext().ensureActive()
            recorded(threadId, actionId)?.let {
                return Submission.Settled(it)
            }
            if (!allowed) return Submission.Settled(FollowupDelivery.PrerequisiteLost)
            if (verify && !visible()) return Submission.Settled(FollowupDelivery.Unconfirmed)
            val failure =
                try {
                    sendOnce(threadId, actionId, prompt, sortEventId)
                    null
                } catch (failure: ApiFailure) {
                    if (
                        failure is ApiFailure.UpdateRequired ||
                            failure is ApiFailure.Unauthenticated
                    ) {
                        throw failure
                    }
                    failure
                }
            currentCoroutineContext().ensureActive()
            // A local POST result describes this attempt. The receipt describes the input,
            // including a competing client that completed it while this write was in flight.
            val unauthorized = failure is ApiFailure.Http && failure.status == 401
            if (failure == null || !unauthorized && failure.definitivelyRejectedWrite()) {
                recorded(threadId, actionId)?.let {
                    return Submission.Settled(it)
                }
                if (failure == null) return Submission.Settled(FollowupDelivery.Sent)
                return if (failure.isTransientApiFailure()) Submission.Failed(failure)
                else Submission.Settled(FollowupDelivery.Refused)
            }
            // The status read can renew a credential rejected by the write.
            receipt(threadId, actionId)?.let {
                return Submission.Settled(it)
            }
            if (!unauthorized || retriedUnauthorized) return Submission.Failed(failure)

            retriedUnauthorized = true
        }
    }
}
