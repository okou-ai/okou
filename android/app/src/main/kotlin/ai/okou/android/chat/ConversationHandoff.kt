package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.WalletConnectStatusRequest
import ai.okou.android.api.generated.WalletConnectStatusVariant1
import ai.okou.android.api.generated.WalletConnectStatusVariant2
import ai.okou.android.api.generated.WalletConnectStatusVariant2Status
import ai.okou.android.api.generated.WalletSpendStatusRequest
import ai.okou.android.api.generated.WalletSpendStatusStatus
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.settings.WorkspaceBillingSummary
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

internal sealed interface ConversationHandoff {
    val url: String

    data class Plan(override val url: String) : ConversationHandoff

    data class Consent(override val url: String, val threadId: String, val oauthState: String) :
        ConversationHandoff

    data class Spend(override val url: String, val threadId: String) : ConversationHandoff

    data class Hosted(override val url: String) : ConversationHandoff

    data class MemberConfirmation(override val url: String) : ConversationHandoff
}

internal enum class HandoffStatus {
    Open,
    Pending,
    Authorized,
    Approved,
    Continued,
    Expired,
    Failed,
    Stopped,
    Unavailable,
}

internal data class HandoffResult(
    val status: HandoffStatus,
    val authorizationId: String? = null,
    val tier: String? = null,
    val planKey: String? = null,
    val restrictedModels: Boolean? = null,
)

internal suspend fun ApiClient.readHandoff(
    request: ConversationHandoff,
    readBilling: suspend () -> WorkspaceBillingSummary,
): HandoffResult =
    when (request) {
        is ConversationHandoff.Plan -> {
            val billing = readBilling()
            HandoffResult(
                if (billing.tier == "limited-free-1") HandoffStatus.Unavailable
                else HandoffStatus.Open,
                tier = billing.tier,
                planKey = billing.planKey,
                restrictedModels = billing.restrictedBuiltInModels,
            )
        }
        is ConversationHandoff.Consent -> {
            when (
                val response = read {
                    walletConnectStatus(it, WalletConnectStatusRequest(request.oauthState))
                }
            ) {
                is WalletConnectStatusVariant1 ->
                    HandoffResult(
                        HandoffStatus.Authorized,
                        authorizationId = response.authorizationId.lowercase(Locale.ROOT),
                    )
                is WalletConnectStatusVariant2 ->
                    HandoffResult(
                        when (response.status) {
                            WalletConnectStatusVariant2Status.PENDING -> HandoffStatus.Pending
                            WalletConnectStatusVariant2Status.EXPIRED -> HandoffStatus.Expired
                            WalletConnectStatusVariant2Status.FAILED -> HandoffStatus.Failed
                            WalletConnectStatusVariant2Status.UNAVAILABLE ->
                                HandoffStatus.Unavailable
                        },
                    )
            }
        }
        is ConversationHandoff.Spend -> {
            val response = read {
                walletSpendStatus(it, WalletSpendStatusRequest(request.threadId, request.url))
            }
            HandoffResult(
                when (response.status) {
                    WalletSpendStatusStatus.PENDING -> HandoffStatus.Pending
                    WalletSpendStatusStatus.APPROVED -> HandoffStatus.Approved
                    WalletSpendStatusStatus.CONTINUED -> HandoffStatus.Continued
                    WalletSpendStatusStatus.STOPPED -> HandoffStatus.Stopped
                    WalletSpendStatusStatus.UNAVAILABLE -> HandoffStatus.Unavailable
                },
            )
        }
        is ConversationHandoff.Hosted,
        is ConversationHandoff.MemberConfirmation -> HandoffResult(HandoffStatus.Open)
    }

class ConversationHandoffModel
internal constructor(
    private val read: suspend (ConversationHandoff) -> HandoffResult,
    composer: ChatComposerService,
    private val onAccepted: (String) -> Unit,
    private val onFailure: (ApiFailure) -> Unit,
    private val onPlanChanged: () -> Unit = {},
    private val scope: CoroutineScope,
    private val history: StateFlow<ConversationUiState>? = null,
) {
    internal data class Entry(
        val result: HandoffResult? = null,
        val busy: Boolean = false,
        val failed: Boolean = false,
        val followup: FollowupState = FollowupState.Idle,
    ) {
        val isSettled: Boolean
            get() = followup.isReceipt || result?.status == HandoffStatus.Continued
    }

    private val continuation = ChatActionContinuation(composer, history)
    private val mutable = MutableStateFlow<Map<ConversationHandoff, Entry>>(emptyMap())
    internal val state = mutable.asStateFlow()
    private val cards = ConversationCardTracker<ConversationHandoff>(scope)
    private val preReadEntry = mutableMapOf<ConversationHandoff, Entry>()

    internal fun onChatChanges(changes: ChatChanges) {
        if (changes.resync || changes.wallet) refreshWallet()
        if (changes.resync || changes.billing) refreshPlans()
    }

    internal fun currentEntry(request: ConversationHandoff): Entry =
        reconcile(request, mutable.value[request] ?: Entry(busy = true), history?.value)

    internal fun observe(request: ConversationHandoff): Flow<Entry> =
        mutable.observeEntry(request, Entry(busy = true), history) { entry, ui ->
            reconcile(request, entry, ui)
        }

    internal fun activate(request: ConversationHandoff) {
        if (!cards.activate(request)) return
        refresh(request)
    }

    internal fun deactivate(request: ConversationHandoff) {
        if (!cards.deactivate(request)) return
        cancelRead(request)
        pruneInactive(request)
    }

    private fun cancelRead(request: ConversationHandoff) {
        val current = mutable.value[request]
        if (current?.busy != true || current.followup == FollowupState.Sending) return
        cards.cancel(request)
        restoreInterruptedRead(request)
    }

    private fun restoreInterruptedRead(request: ConversationHandoff) {
        val previous = preReadEntry.remove(request) ?: return
        mutable.update { current ->
            val entry = current[request] ?: return@update current
            if (!entry.busy || entry.followup == FollowupState.Sending) current
            else current + (request to previous)
        }
    }

    internal fun refreshWallet() {
        for (request in cards.visibleKeys) {
            val raw = mutable.value[request] ?: continue
            if (request !is ConversationHandoff.Consent && request !is ConversationHandoff.Spend) {
                continue
            }
            val entry = syncEntry(request, raw)
            if (entry.isSettled) continue
            when (entry.result?.status) {
                HandoffStatus.Expired,
                HandoffStatus.Failed,
                HandoffStatus.Stopped,
                HandoffStatus.Unavailable -> Unit
                else -> refresh(request)
            }
        }
    }

    internal fun refreshPlans() {
        for (request in cards.visibleKeys) if (request is ConversationHandoff.Plan) refresh(request)
    }

    private fun refresh(request: ConversationHandoff) {
        if (!scope.isActive || !cards.isVisible(request)) return
        val raw = mutable.value[request]
        if (raw?.busy == true || cards.hasJob(request)) {
            cards.requestPending(request)
            return
        }
        val entry = raw?.let { syncEntry(request, it) } ?: Entry()
        if (entry.isSettled) return
        cards.launchExclusive(
            key = request,
            onStarted = {
                preReadEntry[request] = entry
                put(request, entry.copy(busy = true))
            },
            onFinally = {
                restoreInterruptedRead(request)
                if (cards.takePending(request)) refresh(request)
                pruneInactive(request)
            },
        ) {
            try {
                val next =
                    readWithBoundedRetry({ scope.isActive && cards.isVisible(request) }) {
                        readEntry(request, entry)
                    }
                ensureActive()
                preReadEntry.remove(request)
                put(request, next)
                if (
                    request is ConversationHandoff.Plan &&
                        entry.result != null &&
                        entry.result != next.result
                ) {
                    onPlanChanged()
                }
            } catch (failure: ApiFailure) {
                ensureActive()
                preReadEntry.remove(request)
                fail(request, entry, failure)
            }
        }
    }

    private suspend fun readEntry(request: ConversationHandoff, entry: Entry): Entry {
        val result = read(request)
        if (request !is ConversationHandoff.Consent) return Entry(result)
        val id = result.authorizationId ?: entry.result?.authorizationId
        val recorded = id?.let { continuation.recorded(request.threadId, it)?.toFollowupState() }
        return entry.withStatus(result, recorded)
    }

    internal fun continueConsent(request: ConversationHandoff.Consent, prompt: String) {
        val raw = mutable.value[request] ?: return
        val entry = syncEntry(request, raw)
        val authorized = entry.result ?: return
        val id = authorized.authorizationId ?: return
        if (
            !scope.isActive ||
                entry.busy ||
                entry.isSettled ||
                authorized.status != HandoffStatus.Authorized
        ) {
            return
        }
        cards.launchExclusive(
            key = request,
            onStarted = {
                put(
                    request,
                    entry.copy(busy = true, failed = false, followup = FollowupState.Sending),
                )
            },
            onFinally = {
                if (cards.takePending(request)) refresh(request)
                pruneInactive(request)
            },
        ) {
            try {
                val delivery = continuation.send(request.threadId, id, prompt)
                put(request, Entry(authorized, followup = delivery.toFollowupState()))
                if (delivery == FollowupDelivery.Sent) onAccepted(request.threadId)
            } catch (failure: ApiFailure) {
                put(
                    request,
                    reconcile(
                        request,
                        Entry(authorized, followup = FollowupState.Failed),
                        history?.value,
                    ),
                )
                if (failure.isWorkspaceSessionFailure()) onFailure(failure)
            }
        }
    }

    private fun syncEntry(request: ConversationHandoff, raw: Entry): Entry {
        val entry = reconcile(request, raw, history?.value)
        if (entry != raw && !raw.busy) put(request, entry)
        return entry
    }

    private fun reconcile(
        request: ConversationHandoff,
        entry: Entry,
        ui: ConversationUiState?,
    ): Entry {
        if (request !is ConversationHandoff.Consent) return entry
        val id = entry.result?.authorizationId ?: return entry
        val next = entry.followup.reconcile(continuation.recorded(request.threadId, id, ui))
        return if (next == entry.followup) entry else entry.copy(followup = next)
    }

    private fun Entry.withStatus(result: HandoffResult, followup: FollowupState? = null): Entry {
        val sameAuthorization =
            result.authorizationId != null && result.authorizationId == this.result?.authorizationId
        val nextFollowup =
            followup ?: this.followup.takeIf { sameAuthorization } ?: FollowupState.Idle
        return Entry(result, followup = nextFollowup)
    }

    private fun fail(request: ConversationHandoff, entry: Entry, failure: ApiFailure) {
        val settled = reconcile(request, entry, history?.value)
        if (settled.isSettled) {
            put(request, settled.copy(busy = false, failed = false))
            if (failure.isWorkspaceSessionFailure()) onFailure(failure)
        } else if (failure is ApiFailure.Http && failure.status == 403) {
            put(request, entry.withStatus(HandoffResult(HandoffStatus.Unavailable)))
        } else {
            put(request, entry.copy(busy = false, failed = true))
            if (failure.isWorkspaceSessionFailure()) onFailure(failure)
        }
    }

    private fun put(request: ConversationHandoff, entry: Entry) {
        cards.markActive(request)
        mutable.update { it + (request to entry) }
    }

    private fun pruneInactive(request: ConversationHandoff) {
        val entries = mutable.value
        val entry = entries[request] ?: return
        if (
            cards.isVisible(request) ||
                cards.hasJob(request) ||
                cards.hasPending(request) ||
                entry.busy
        ) {
            return
        }
        val retain =
            entry.followup.isReceipt ||
                entry.failed &&
                    (request is ConversationHandoff.Consent ||
                        request is ConversationHandoff.Spend) ||
                request is ConversationHandoff.Plan && entry.result != null ||
                request is ConversationHandoff.Consent && entry.result?.authorizationId != null ||
                when (entry.result?.status) {
                    HandoffStatus.Continued,
                    HandoffStatus.Expired,
                    HandoffStatus.Failed,
                    HandoffStatus.Stopped,
                    HandoffStatus.Unavailable -> true
                    else -> false
                }
        val evicted = cards.keyToEvict(request, retain) ?: return
        mutable.update { it - evicted }
    }
}
