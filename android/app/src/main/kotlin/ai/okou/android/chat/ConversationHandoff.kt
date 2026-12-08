package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.WalletConnectStatusRequest
import ai.okou.android.api.generated.WalletConnectStatusVariant1
import ai.okou.android.api.generated.WalletConnectStatusVariant2
import ai.okou.android.api.generated.WalletConnectStatusVariant2Status
import ai.okou.android.api.generated.WalletSpendStatusRequest
import ai.okou.android.api.generated.WalletSpendStatusStatus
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

internal class ConversationHandoffModel(
    private val scope: CoroutineScope,
    private val read: suspend (ConversationHandoff) -> HandoffResult,
    private val continuation: ChatActionContinuation,
    private val onAccepted: (String) -> Unit,
    private val onFailure: (ApiFailure) -> Unit,
    private val onPlanChanged: () -> Unit,
) {
    internal data class Entry(
        val result: HandoffResult? = null,
        val busy: Boolean = false,
        val failed: Boolean = false,
        val followupUnconfirmed: Boolean = false,
    )

    private val mutable = MutableStateFlow<Map<ConversationHandoff, Entry>>(emptyMap())
    val state = mutable.asStateFlow()
    private val refreshAgain = mutableSetOf<ConversationHandoff>()
    private val active = mutableMapOf<ConversationHandoff, Int>()

    fun activate(request: ConversationHandoff) {
        val count = active[request] ?: 0
        active[request] = count + 1
        if (count == 0) refresh(request)
    }

    fun deactivate(request: ConversationHandoff) {
        val count = active[request] ?: return
        if (count == 1) active.remove(request) else active[request] = count - 1
    }

    fun refreshWallet() {
        for (request in active.keys) {
            val entry = mutable.value[request] ?: continue
            if (
                (request is ConversationHandoff.Consent || request is ConversationHandoff.Spend) &&
                    entry.result?.status !in
                        setOf(
                            HandoffStatus.Continued,
                            HandoffStatus.Expired,
                            HandoffStatus.Failed,
                            HandoffStatus.Stopped,
                            HandoffStatus.Unavailable,
                        )
            )
                refresh(request)
        }
    }

    private fun refresh(request: ConversationHandoff) {
        if (request !in active) return
        val entry = mutable.value[request] ?: Entry()
        if (entry.result?.status == HandoffStatus.Continued) return
        if (entry.busy) {
            refreshAgain.add(request)
            return
        }
        put(request, entry.copy(busy = true, failed = false, followupUnconfirmed = false))
        scope.launch {
            try {
                val checked =
                    readWithBoundedRetry({ scope.isActive && request in active }) {
                        val result = read(request)
                        if (
                            request is ConversationHandoff.Consent &&
                                result.authorizationId?.let {
                                    continuation.isRecorded(request.threadId, it)
                                } == true
                        )
                            result.copy(status = HandoffStatus.Continued)
                        else result
                    }
                put(request, Entry(checked))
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
            }
        }
    }

    fun continueConsent(request: ConversationHandoff.Consent, prompt: String) {
        val entry = mutable.value[request] ?: return
        val id = entry.result?.authorizationId ?: return
        if (entry.busy || entry.result.status != HandoffStatus.Authorized) return
        put(request, entry.copy(busy = true, failed = false, followupUnconfirmed = false))
        scope.launch {
            try {
                val verified = readWithBoundedRetry({ scope.isActive }) { read(request) }
                if (verified.authorizationId != id || verified.status != HandoffStatus.Authorized) {
                    put(request, Entry(verified))
                } else if (continuation.send(request.threadId, id, prompt)) {
                    put(request, Entry(verified.copy(status = HandoffStatus.Continued)))
                    onAccepted(request.threadId)
                } else {
                    put(request, entry.copy(followupUnconfirmed = true))
                }
            } catch (failure: ApiFailure) {
                fail(request, entry, failure)
            } finally {
                if (refreshAgain.remove(request)) refresh(request)
            }
        }
    }

    private fun fail(request: ConversationHandoff, entry: Entry, failure: ApiFailure) {
        if (failure is ApiFailure.Http && failure.status == 403) {
            put(request, Entry(HandoffResult(HandoffStatus.Unavailable)))
        } else {
            put(request, entry.copy(busy = false, failed = true))
            if (
                failure is ApiFailure.Unauthenticated ||
                    failure is ApiFailure.UpdateRequired ||
                    failure is ApiFailure.Http && failure.status == 401
            )
                onFailure(failure)
        }
    }

    private fun put(request: ConversationHandoff, entry: Entry) {
        mutable.update { it + (request to entry) }
    }
}
