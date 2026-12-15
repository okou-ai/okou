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
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal sealed interface ConversationHandoff {
    val url: String

    data class Plan(override val url: String) : ConversationHandoff

    data class Consent(override val url: String, val threadId: String, val oauthState: String) :
        ConversationHandoff

    data class Spend(override val url: String, val threadId: String) : ConversationHandoff

    data class Hosted(override val url: String) : ConversationHandoff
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

internal suspend fun ApiClient.readHandoff(request: ConversationHandoff): HandoffResult =
    when (request) {
        is ConversationHandoff.Plan -> {
            val billing = recoveryBilling()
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
        is ConversationHandoff.Hosted -> HandoffResult(HandoffStatus.Open)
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
        val pendingPrompt: String? = null,
        // Expired consent omits the ID, but a follow-up can still be recorded under it.
        val consentId: String? = result?.authorizationId,
    ) {
        val isSettled: Boolean
            get() = followup.isSettled || result?.status == HandoffStatus.Continued

        val followupUnconfirmed: Boolean
            get() = followup == FollowupState.Unconfirmed
    }

    private val continuation = ChatActionContinuation(composer, history)
    private val mutable = MutableStateFlow<Map<ConversationHandoff, Entry>>(emptyMap())
    internal val state = mutable.asStateFlow()
    private val cards = ConversationCardTracker<ConversationHandoff>(scope)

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
        if (cards.deactivate(request)) pruneInactive(request)
    }

    internal fun refreshWallet() {
        for (request in cards.visibleKeys) {
            val entry = mutable.value[request] ?: continue
            if (request !is ConversationHandoff.Consent && request !is ConversationHandoff.Spend)
                continue
            if (entry.isSettled) continue
            when (entry.result?.status) {
                HandoffStatus.Expired,
                HandoffStatus.Failed,
                HandoffStatus.Stopped,
                HandoffStatus.Unavailable -> if (entry.followupUnconfirmed) refresh(request)
                else -> refresh(request)
            }
        }
    }

    internal fun refreshPlans() {
        for (request in cards.visibleKeys) if (request is ConversationHandoff.Plan) refresh(request)
    }

    private fun refresh(request: ConversationHandoff) {
        if (!scope.isActive || !cards.isVisible(request)) return
        val entry = mutable.value[request] ?: Entry()
        if (entry.isSettled) return
        if (entry.busy) {
            cards.requestPending(request)
            return
        }
        put(request, entry.copy(busy = true, failed = false))
        scope.launch {
            try {
                val next =
                    readWithBoundedRetry({ scope.isActive && cards.isVisible(request) }) {
                        readEntry(request, entry)
                    }
                put(request, next)
                if (
                    request is ConversationHandoff.Consent &&
                        entry.followupUnconfirmed &&
                        next.followup == FollowupState.Sent
                )
                    onAccepted(request.threadId)
                if (
                    request is ConversationHandoff.Plan &&
                        entry.result != null &&
                        entry.result != next.result
                )
                    onPlanChanged()
            } catch (cancelled: CancellationException) {
                put(request, entry)
                throw cancelled
            } catch (failure: ApiFailure) {
                fail(request, entry, failure)
            } finally {
                if (cards.takePending(request)) refresh(request)
                pruneInactive(request)
            }
        }
    }

    private suspend fun readEntry(request: ConversationHandoff, entry: Entry): Entry {
        if (request !is ConversationHandoff.Consent) return Entry(read(request))
        val consentId = entry.consentId
        if (consentId != null) {
            continuation.receipt(request.threadId, consentId)?.toFollowupState()?.let {
                val result =
                    entry.result
                        ?: HandoffResult(HandoffStatus.Authorized, authorizationId = consentId)
                return Entry(result, followup = it, consentId = consentId)
            }
        }
        val result = read(request)
        val id = result.authorizationId
        val followup =
            if (id != null && id != consentId) {
                continuation.receipt(request.threadId, id)?.toFollowupState()
            } else null
        return entry.withStatus(result, followup)
    }

    internal fun continueConsent(request: ConversationHandoff.Consent, prompt: String) {
        val entry = mutable.value[request] ?: return
        val authorized = entry.result ?: return
        val id = authorized.authorizationId ?: return
        if (
            !scope.isActive ||
                entry.busy ||
                entry.isSettled ||
                authorized.status != HandoffStatus.Authorized
        )
            return
        val followupPrompt = entry.pendingPrompt ?: prompt
        put(request, entry.copy(busy = true, failed = false))
        scope.launch {
            var pendingSubmission: Entry? = null
            try {
                val delivery =
                    continuation.sendIfAllowed(request.threadId, id, followupPrompt) {
                        val verified = readWithBoundedRetry({ scope.isActive }) { read(request) }
                        val allowed =
                            verified.authorizationId == id &&
                                verified.status == HandoffStatus.Authorized
                        if (allowed) {
                            val pending =
                                Entry(
                                    verified,
                                    followup = FollowupState.Unconfirmed,
                                    pendingPrompt = followupPrompt,
                                    consentId = id,
                                )
                            pendingSubmission = pending
                            put(request, pending.copy(busy = true))
                        } else {
                            put(request, entry.withStatus(verified))
                        }
                        allowed
                    }
                if (delivery == FollowupDelivery.Unconfirmed) {
                    put(request, checkNotNull(pendingSubmission))
                } else if (delivery != FollowupDelivery.PrerequisiteLost) {
                    put(
                        request,
                        Entry(authorized, followup = delivery.toFollowupState(), consentId = id),
                    )
                    if (delivery == FollowupDelivery.Sent) onAccepted(request.threadId)
                }
            } catch (cancelled: CancellationException) {
                put(request, pendingSubmission ?: entry)
                throw cancelled
            } catch (failure: ApiFailure) {
                val pending = pendingSubmission
                if (pending == null) {
                    fail(request, entry, failure)
                } else {
                    put(request, pending)
                    if (failure.isWorkspaceSessionFailure()) onFailure(failure)
                }
            } finally {
                if (cards.takePending(request)) refresh(request)
                pruneInactive(request)
            }
        }
    }

    private fun reconcile(
        request: ConversationHandoff,
        entry: Entry,
        ui: ConversationUiState?,
    ): Entry {
        if (request !is ConversationHandoff.Consent) return entry
        val id = entry.consentId ?: return entry
        val next = entry.followup.reconcile(continuation.recorded(request.threadId, id, ui))
        return if (next == entry.followup) entry
        else
            entry.copy(
                followup = next,
                pendingPrompt = entry.pendingPrompt.takeUnless { next.isSettled },
            )
    }

    private fun Entry.withStatus(result: HandoffResult, followup: FollowupState? = null): Entry {
        val id = result.authorizationId ?: consentId
        val nextFollowup =
            followup ?: this.followup.takeIf { id == consentId } ?: FollowupState.Idle
        return Entry(
            result,
            followup = nextFollowup,
            pendingPrompt = pendingPrompt.takeIf { id == consentId && !nextFollowup.isSettled },
            consentId = id,
        )
    }

    private fun fail(request: ConversationHandoff, entry: Entry, failure: ApiFailure) {
        if (failure is ApiFailure.Http && failure.status == 403) {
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
                cards.hasPending(request) ||
                entry.busy ||
                entry.followup.isPending
        )
            return
        val retain =
            entry.followup.isSettled ||
                request is ConversationHandoff.Plan && entry.result != null ||
                request is ConversationHandoff.Consent && entry.consentId != null ||
                when (entry.result?.status) {
                    HandoffStatus.Continued,
                    HandoffStatus.Expired,
                    HandoffStatus.Failed,
                    HandoffStatus.Stopped,
                    HandoffStatus.Unavailable -> true
                    else -> false
                }
        val evicted = cards.keyToEvict(request, retain) ?: return
        mutable.value = entries - evicted
    }
}
