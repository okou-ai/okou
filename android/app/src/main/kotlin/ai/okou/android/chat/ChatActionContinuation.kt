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
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.nextContinuousRetryIndex
import ai.okou.android.api.retryAfterSeconds
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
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

internal enum class FollowupState {
    Idle,
    Checking,
    CheckFailed,
    Ready,
    Sending,
    Unconfirmed,
    Sent,
    Refused,
    Rejected,
    Revoked;

    val isFinalReceipt: Boolean
        get() = this == Rejected || this == Revoked

    val isReceipt: Boolean
        get() = this == Sent || isFinalReceipt

    val isSettled: Boolean
        get() = isReceipt || this == Refused

    val isInFlight: Boolean
        get() = this == Checking || this == Sending

    val isPending: Boolean
        get() = isInFlight || this == Unconfirmed

    val canCheckReceipt: Boolean
        get() = this == Idle || this == Ready || this == CheckFailed

    fun reconcile(recorded: FollowupDelivery?): FollowupState {
        val mapped =
            when (recorded) {
                FollowupDelivery.Sent -> Sent
                FollowupDelivery.Rejected -> Rejected
                FollowupDelivery.Revoked -> Revoked
                else -> null
            }
        return reconcileFollowup(mapped, Rejected, Revoked)
    }
}

internal fun FollowupDelivery.toFollowupState(): FollowupState =
    when (this) {
        FollowupDelivery.Sent -> FollowupState.Sent
        FollowupDelivery.Refused -> FollowupState.Refused
        FollowupDelivery.Rejected -> FollowupState.Rejected
        FollowupDelivery.Revoked -> FollowupState.Revoked
        FollowupDelivery.Unconfirmed -> FollowupState.Unconfirmed
        FollowupDelivery.PrerequisiteLost -> FollowupState.Ready
    }

/** A final disposition survives older queued evidence. A local refusal is not a receipt. */
internal fun <T> T.reconcileFollowup(recorded: T?, rejected: T, revoked: T): T =
    if (this == rejected || this == revoked) this else recorded ?: this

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
    private sealed interface Submission {
        data class Settled(val delivery: FollowupDelivery) : Submission

        data class Failed(val failure: ApiFailure) : Submission
    }

    private fun ConversationUiState?.transcriptFor(threadId: String) =
        this?.takeIf { it.thread?.id.equals(threadId, ignoreCase = true) }?.transcript

    private fun HistoryTranscript.receiptFor(actionId: String): FollowupDelivery? =
        inputReceipts[actionId] ?: inputReceipts[actionId.lowercase(Locale.ROOT)]

    fun recorded(
        threadId: String,
        actionId: String,
        state: ConversationUiState? = history?.value,
    ): FollowupDelivery? = state.transcriptFor(threadId)?.receiptFor(actionId)

    // The visible conversation can change before a write returns. Keep only the matching
    // receipt for the lifetime of this delivery, including credential recovery and backoff.
    inner class Input(val threadId: String, val actionId: String) {
        private val captured = MutableStateFlow<FollowupDelivery?>(null)
        val receipts: StateFlow<FollowupDelivery?> = captured

        suspend fun receipt() = readReceipt()

        fun capture(state: ConversationUiState? = history?.value): FollowupDelivery? {
            val receipt =
                state.transcriptFor(threadId)?.receiptFor(actionId) ?: return captured.value
            return captured.updateAndGet {
                it.reconcileFollowup(receipt, FollowupDelivery.Rejected, FollowupDelivery.Revoked)
            }
        }
    }

    private suspend fun <T> track(
        threadId: String,
        actionId: String,
        action: suspend Input.() -> T,
    ): T = coroutineScope {
        val input = Input(threadId, actionId)
        val observer = history?.let {
            launch(start = CoroutineStart.UNDISPATCHED) {
                it.collect { state -> input.capture(state) }
            }
        }
        try {
            input.action()
        } finally {
            observer?.cancel()
        }
    }

    /** Grant checks can span several reads or writes before the follow-up starts. */
    fun launchWithReceipt(
        scope: CoroutineScope,
        threadId: String,
        actionId: String?,
        action: suspend (Input?) -> Unit,
    ) {
        scope.launch {
            if (actionId == null) action(null) else track(threadId, actionId) { action(this) }
        }
    }

    suspend fun receipt(threadId: String, actionId: String): FollowupDelivery? =
        track(threadId, actionId) { readReceipt() }

    private suspend fun Input.readReceipt(): FollowupDelivery? {
        // Only a queued input can still acquire a different disposition.
        val state = history?.value
        val known = capture(state)
        if (
            known != null &&
                (known != FollowupDelivery.Sent ||
                    state.transcriptFor(threadId)?.hasSettledInput(actionId) == true)
        )
            return known
        val observation =
            try {
                composer.observeInput(threadId, actionId)
            } catch (error: ApiFailure) {
                if (!error.isTransientApiFailure()) throw error
                return capture() ?: throw error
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
            capture(),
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
    ): FollowupDelivery =
        track(threadId, actionId) {
            when (val submission = submit(prompt, sortEventId, recheck = true, stillAllowed)) {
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
        isStale: () -> Boolean = { false },
        stillAllowed: suspend () -> Boolean,
    ): FollowupDelivery =
        track(threadId, actionId) {
            retry(visible, key, recheck) { verify ->
                submit(prompt, sortEventId, verify, stillAllowed, isStale) { key in visible.keys }
            }
        }

    private suspend fun <K> Input.retry(
        visible: VisibleConversationCards<K>,
        key: K,
        recheck: Boolean,
        attempt: suspend (Boolean) -> Submission,
    ): FollowupDelivery {
        var retryIndex = 0
        var verifyPrerequisite = recheck
        while (true) {
            currentCoroutineContext().ensureActive()
            val failure =
                try {
                    when (val submission = attempt(verifyPrerequisite)) {
                        is Submission.Settled -> return submission.delivery
                        is Submission.Failed -> submission.failure
                    }
                } catch (error: ApiFailure) {
                    // A receipt can settle this input even if its prerequisite is now gone.
                    if (error.isWorkspaceSessionFailure()) throw error
                    if (!error.isTransientApiFailure()) return capture() ?: throw error
                    error
                }
            if (!failure.isTransientApiFailure()) return FollowupDelivery.Unconfirmed
            val retryAfter = failure.retryAfterSeconds()
            val wait = continuousRetryDelayMillis(retryIndex, retryAfter)
            // Only interrupt the delay. A queued row must not cancel an in-flight status read.
            withTimeoutOrNull(wait) {
                combine(receipts, visible.visibility(key)) { receipt, shown ->
                        receipt != null || !shown
                    }
                    .first { it }
            }
            capture()?.let {
                return it
            }
            if (key !in visible.keys) return FollowupDelivery.Unconfirmed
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

    private suspend fun Input.submit(
        prompt: String,
        sortEventId: String,
        recheck: Boolean,
        stillAllowed: suspend () -> Boolean,
        isStale: () -> Boolean = { false },
        visible: () -> Boolean = { true },
    ): Submission {
        if (recheck && !visible()) {
            return Submission.Settled(capture() ?: FollowupDelivery.Unconfirmed)
        }
        readReceipt()?.let {
            return Submission.Settled(it)
        }

        var retriedUnauthorized = false
        while (true) {
            currentCoroutineContext().ensureActive()
            // A timed grant can expire while the input receipt is being read.
            val verify = recheck || retriedUnauthorized || isStale()
            val allowed =
                try {
                    !verify || stillAllowed()
                } catch (error: ApiFailure) {
                    if (!error.isTransientApiFailure()) throw error
                    capture()?.let {
                        return Submission.Settled(it)
                    }
                    throw error
                }
            currentCoroutineContext().ensureActive()
            capture()?.let {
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
                capture()?.let {
                    return Submission.Settled(it)
                }
                if (failure == null) return Submission.Settled(FollowupDelivery.Sent)
                return if (failure.isTransientApiFailure()) Submission.Failed(failure)
                else Submission.Settled(FollowupDelivery.Refused)
            }
            // The status read can renew a credential rejected by the write.
            readReceipt()?.let {
                return Submission.Settled(it)
            }
            if (!unauthorized || retriedUnauthorized) return Submission.Failed(failure)

            retriedUnauthorized = true
        }
    }
}
