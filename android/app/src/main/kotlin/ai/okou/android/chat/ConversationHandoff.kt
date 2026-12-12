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
import kotlinx.coroutines.flow.MutableStateFlow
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
    FollowupRefused,
    FollowupRejected,
    FollowupRevoked,
    Continued,
    Expired,
    Failed,
    Stopped,
    Unavailable;

    val settled
        get() =
            this == Continued ||
                this == FollowupRefused ||
                this == FollowupRejected ||
                this == FollowupRevoked
}

private fun FollowupDelivery.consentStatus() =
    when (this) {
        FollowupDelivery.Sent -> HandoffStatus.Continued
        FollowupDelivery.Refused -> HandoffStatus.FollowupRefused
        FollowupDelivery.Rejected -> HandoffStatus.FollowupRejected
        FollowupDelivery.Revoked -> HandoffStatus.FollowupRevoked
        FollowupDelivery.Unconfirmed,
        FollowupDelivery.PrerequisiteLost -> null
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

internal class ConversationHandoffModel(
    private val scope: CoroutineScope,
    private val read: suspend (ConversationHandoff) -> HandoffResult,
    private val continuation: ChatActionContinuation,
    private val onAccepted: (String) -> Unit,
    private val onFailure: (ApiFailure) -> Unit,
    private val onPlanChanged: () -> Unit,
    recovered: Map<ConversationHandoff, Entry> = emptyMap(),
) {
    internal data class Entry(
        val result: HandoffResult? = null,
        val busy: Boolean = false,
        val failed: Boolean = false,
        val pendingPrompt: String? = null,
        // Expired consent omits the ID, but a follow-up can still be recorded under it.
        val consentId: String? = result?.authorizationId,
    ) {
        val followupUnconfirmed: Boolean
            get() = pendingPrompt != null
    }

    private val mutable = MutableStateFlow(recovered)
    val state = mutable.asStateFlow()
    private val refreshAgain = mutableSetOf<ConversationHandoff>()
    private val active = mutableMapOf<ConversationHandoff, Int>()
    private val recent = RecentConversationEntries<ConversationHandoff>()

    init {
        for (request in recovered.keys) pruneInactive(request)
    }

    internal fun recoveryEntries(): Map<ConversationHandoff, Entry> = buildMap {
        for ((request, entry) in mutable.value) {
            if (request is ConversationHandoff.Consent && entry.consentId != null) {
                put(request, entry.copy(busy = false, failed = false))
            }
        }
    }

    fun activate(request: ConversationHandoff) {
        val count = active[request] ?: 0
        active[request] = count + 1
        if (count == 0) {
            recent.remove(request)
            refresh(request)
        }
    }

    fun deactivate(request: ConversationHandoff) {
        val count = active[request] ?: return
        if (count == 1) {
            active.remove(request)
            pruneInactive(request)
        } else active[request] = count - 1
    }

    fun refreshWallet() {
        for (request in active.keys) {
            val entry = mutable.value[request] ?: continue
            if (request !is ConversationHandoff.Consent && request !is ConversationHandoff.Spend)
                continue
            when (entry.result?.status) {
                HandoffStatus.Continued -> Unit
                HandoffStatus.Expired,
                HandoffStatus.Failed,
                HandoffStatus.Stopped,
                HandoffStatus.Unavailable -> if (entry.followupUnconfirmed) refresh(request)
                else -> refresh(request)
            }
        }
    }

    fun refreshPlans() {
        for (request in active.keys) {
            if (request is ConversationHandoff.Plan) refresh(request)
        }
    }

    private fun refresh(request: ConversationHandoff) {
        if (!scope.isActive || request !in active) return
        val entry = mutable.value[request] ?: Entry()
        if (entry.result?.status?.settled == true) return
        if (entry.busy) {
            refreshAgain.add(request)
            return
        }
        put(request, entry.copy(busy = true, failed = false))
        scope.launch {
            try {
                val checked =
                    readWithBoundedRetry({ scope.isActive && request in active }) {
                        readStatus(request, entry.consentId)
                    }
                put(request, entry.withStatus(checked))
                if (
                    request is ConversationHandoff.Consent &&
                        entry.followupUnconfirmed &&
                        checked.status == HandoffStatus.Continued
                )
                    onAccepted(request.threadId)
                if (
                    request is ConversationHandoff.Plan &&
                        entry.result != null &&
                        entry.result != checked
                )
                    onPlanChanged()
            } catch (cancelled: CancellationException) {
                put(request, entry)
                throw cancelled
            } catch (failure: ApiFailure) {
                fail(request, entry, failure)
            } finally {
                if (refreshAgain.remove(request)) refresh(request)
                pruneInactive(request)
            }
        }
    }

    private suspend fun readStatus(
        request: ConversationHandoff,
        consentId: String?,
    ): HandoffResult {
        if (request !is ConversationHandoff.Consent) return read(request)
        if (consentId != null) {
            continuation.receipt(request.threadId, consentId)?.consentStatus()?.let {
                return HandoffResult(it, authorizationId = consentId)
            }
        }
        val result = read(request)
        val id = result.authorizationId ?: return result
        if (id == consentId) return result
        val status = continuation.receipt(request.threadId, id)?.consentStatus() ?: return result
        return result.copy(status = status)
    }

    fun continueConsent(request: ConversationHandoff.Consent, prompt: String) {
        val entry = mutable.value[request] ?: return
        val authorized = entry.result ?: return
        val id = authorized.authorizationId ?: return
        if (!scope.isActive || entry.busy || authorized.status != HandoffStatus.Authorized) return
        val followup = entry.pendingPrompt ?: prompt
        put(request, entry.copy(busy = true, failed = false))
        scope.launch {
            var pendingSubmission: Entry? = null
            try {
                val delivery =
                    continuation.sendIfAllowed(request.threadId, id, followup) {
                        val verified = readWithBoundedRetry({ scope.isActive }) { read(request) }
                        val allowed =
                            verified.authorizationId == id &&
                                verified.status == HandoffStatus.Authorized
                        if (allowed) {
                            val pending = Entry(verified, pendingPrompt = followup)
                            pendingSubmission = pending
                            put(request, pending.copy(busy = true))
                        } else {
                            put(request, entry.withStatus(verified))
                        }
                        allowed
                    }
                val status = delivery.consentStatus()
                if (status != null) {
                    put(request, Entry(authorized.copy(status = status)))
                    if (delivery == FollowupDelivery.Sent) onAccepted(request.threadId)
                } else if (delivery == FollowupDelivery.Unconfirmed) {
                    put(request, checkNotNull(pendingSubmission))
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
                if (refreshAgain.remove(request)) refresh(request)
                pruneInactive(request)
            }
        }
    }

    private fun Entry.withStatus(result: HandoffResult): Entry {
        val id = result.authorizationId ?: consentId
        return Entry(
            result,
            pendingPrompt =
                pendingPrompt.takeIf {
                    id == consentId && !result.status.settled
                },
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
        recent.remove(request)
        mutable.update { it + (request to entry) }
    }

    private fun pruneInactive(request: ConversationHandoff) {
        val entries = mutable.value
        val entry = entries[request] ?: return
        if (request in active || request in refreshAgain || entry.busy || entry.followupUnconfirmed)
            return
        val retain =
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
        val evicted = recent.keyToEvict(request, retain) ?: return
        mutable.value = entries - evicted
    }
}
