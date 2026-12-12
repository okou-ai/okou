package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.ApplyBrowserAuthorizationRequest
import ai.okou.android.api.generated.BrowserAuthorizationRequest
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import ai.okou.android.api.generated.ResetSubscriptionResultOutcome
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.settings.availableResetCredits
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal sealed interface ConversationWorkspaceRequest {
    data class Browser(val token: String, val threadId: String, val prompt: String?) :
        ConversationWorkspaceRequest

    data class Reset(val accountId: String, val idempotencyKey: String) :
        ConversationWorkspaceRequest
}

class WorkspaceConversationActionService internal constructor(private val api: ApiClient) {
    internal suspend fun handoff(request: ConversationHandoff) = api.readHandoff(request)

    internal suspend fun browserRequest(token: String): BrowserAuthorizationRequest = api.read {
        browserAuthorizationRequest(it, token)
    }

    internal suspend fun allowBrowser(token: String) {
        api.write { applyBrowserAuthorizationRequest(it, token, ApplyBrowserAuthorizationRequest) }
    }

    internal suspend fun subscription(accountId: String) = api.read {
        personalSubscription(it, accountId)
    }

    internal suspend fun resetSubscription(accountId: String, idempotencyKey: String) =
        api.resetSubscription(accountId, idempotencyKey)
}

class WorkspaceConversationActionModel
internal constructor(
    private val service: WorkspaceConversationActionService,
    composer: ChatComposerService,
    private val onAccepted: (String) -> Unit,
    private val onFailure: (ApiFailure) -> Unit,
    recovered: Recovery = Recovery(),
    invalidations: Flow<ChatChanges> = emptyFlow(),
    onPlanChanged: () -> Unit = {},
    resetInvalidations: Flow<Unit> = emptyFlow(),
    history: StateFlow<ConversationUiState>? = null,
) : ViewModel() {
    internal enum class Phase {
        Reading,
        Ready,
        ReadFailed,
        CheckingReset,
        Applying,
        CheckingBrowserApproval,
        BrowserApprovalUnconfirmed,
        RetryApply,
        Sending,
        FollowupUnconfirmed,
        Authorized,
        FollowupRefused,
        FollowupRejected,
        FollowupRevoked,
        Sent,
        ResetDone,
        Canceled,
        Unavailable,
    }

    internal data class Entry(
        val phase: Phase,
        val browserId: String? = null,
        val browserCompleted: Boolean = false,
        val account: RecoverySubscriptionsSubscriptionsItem? = null,
        val outcome: ResetSubscriptionResultOutcome? = null,
    )

    internal data class Recovery(
        val cards: Map<ConversationWorkspaceRequest, Entry> = emptyMap(),
        val handoffs: Map<ConversationHandoff, ConversationHandoffModel.Entry> = emptyMap(),
    )

    private val continuation = ChatActionContinuation(composer, history)
    internal val handoffs =
        ConversationHandoffModel(
            viewModelScope,
            service::handoff,
            continuation,
            onAccepted,
            onFailure,
            onPlanChanged,
            recovered.handoffs,
        )

    private val browserInFlight = mutableMapOf<String, ConversationWorkspaceRequest.Browser>()
    private val mutable = MutableStateFlow(recovered.cards)
    private val visibleBrowsers = VisibleConversationCards<ConversationWorkspaceRequest.Browser>()
    private val refreshBrowserAgain = mutableSetOf<ConversationWorkspaceRequest.Browser>()
    private val visibleResets = VisibleConversationCards<ConversationWorkspaceRequest.Reset>()
    private val refreshResetAgain = mutableSetOf<ConversationWorkspaceRequest.Reset>()
    private val refreshingCompletedResets = mutableSetOf<ConversationWorkspaceRequest.Reset>()
    private val recent = RecentConversationEntries<ConversationWorkspaceRequest>()
    internal val state = mutable.asStateFlow()

    init {
        for (request in recovered.cards.keys) pruneInactive(request)
        viewModelScope.launch {
            invalidations.collect { change ->
                if (change.resync || change.wallet) handoffs.refreshWallet()
                if (change.resync || change.billing) handoffs.refreshPlans()
                if (change.resync) {
                    for (request in visibleBrowsers.keys) refreshBrowser(request)
                }
            }
        }
        viewModelScope.launch {
            resetInvalidations.collect {
                for (request in visibleResets.keys) refreshReset(request)
            }
        }
    }

    internal fun recover(): Recovery = Recovery(recoverCards(), handoffs.recoveryEntries())

    private fun recoverCards(): Map<ConversationWorkspaceRequest, Entry> = buildMap {
        for ((request, entry) in mutable.value) {
            val phase =
                when (entry.phase) {
                    Phase.Applying ->
                        if (request is ConversationWorkspaceRequest.Browser)
                            Phase.BrowserApprovalUnconfirmed
                        else Phase.RetryApply
                    Phase.CheckingBrowserApproval -> Phase.BrowserApprovalUnconfirmed
                    Phase.Sending -> Phase.FollowupUnconfirmed
                    Phase.BrowserApprovalUnconfirmed,
                    Phase.RetryApply,
                    Phase.FollowupUnconfirmed,
                    Phase.Authorized,
                    Phase.FollowupRefused,
                    Phase.FollowupRejected,
                    Phase.FollowupRevoked,
                    Phase.Sent,
                    Phase.ResetDone,
                    Phase.Canceled -> entry.phase
                    else -> continue
                }
            put(request, entry.copy(phase = phase))
        }
    }

    internal fun activate(request: ConversationWorkspaceRequest) {
        when (request) {
            is ConversationWorkspaceRequest.Browser ->
                if (visibleBrowsers.enter(request)) {
                    recent.remove(request)
                    refreshBrowser(request)
                }
            is ConversationWorkspaceRequest.Reset ->
                if (visibleResets.enter(request)) {
                    recent.remove(request)
                    refreshReset(request)
                }
        }
    }

    internal fun deactivate(request: ConversationWorkspaceRequest) {
        when (request) {
            is ConversationWorkspaceRequest.Browser -> visibleBrowsers.leave(request)
            is ConversationWorkspaceRequest.Reset -> visibleResets.leave(request)
        }
        pruneInactive(request)
    }

    private fun refreshReset(request: ConversationWorkspaceRequest.Reset) {
        if (request in refreshingCompletedResets) {
            refreshResetAgain.add(request)
            return
        }
        when (mutable.value[request]?.phase) {
            Phase.Reading,
            Phase.CheckingReset,
            Phase.Applying -> refreshResetAgain.add(request)
            Phase.ResetDone -> refreshCompletedReset(request, mutable.value.getValue(request))
            else -> read(request)
        }
    }

    private fun read(request: ConversationWorkspaceRequest) {
        val previous = mutable.value[request]
        val checkingOriginalApproval = previous?.phase == Phase.BrowserApprovalUnconfirmed
        if (
            previous != null &&
                previous.phase !in setOf(Phase.Ready, Phase.ReadFailed) &&
                !checkingOriginalApproval &&
                !(request is ConversationWorkspaceRequest.Browser &&
                    previous.phase == Phase.RetryApply)
        )
            return
        val reading = if (checkingOriginalApproval) Phase.CheckingBrowserApproval else Phase.Reading
        put(request, (previous ?: Entry(reading)).copy(phase = reading))
        viewModelScope.launch {
            try {
                val entry =
                    readWithBoundedRetry({ viewModelScope.isActive }) {
                        when (request) {
                            is ConversationWorkspaceRequest.Browser ->
                                readBrowserEntry(request, previous)
                            is ConversationWorkspaceRequest.Reset ->
                                resetAccount(request)?.let { Entry(Phase.Ready, account = it) }
                        }
                    }
                put(request, entry ?: Entry(Phase.Unavailable))
                if (
                    request is ConversationWorkspaceRequest.Browser &&
                        request in visibleBrowsers.keys &&
                        entry?.phase == Phase.FollowupUnconfirmed
                )
                    resumeFollowup(request, entry)
            } catch (error: ApiFailure) {
                val failed =
                    if (checkingOriginalApproval) Phase.BrowserApprovalUnconfirmed
                    else Phase.ReadFailed
                fail(request, previous ?: Entry(reading), error, failed)
            } finally {
                when (request) {
                    is ConversationWorkspaceRequest.Reset -> drainResetRefresh(request)
                    is ConversationWorkspaceRequest.Browser -> drainBrowserRefresh(request)
                }
            }
        }
    }

    private fun drainResetRefresh(request: ConversationWorkspaceRequest.Reset) {
        if (refreshResetAgain.remove(request) && request in visibleResets.keys)
            refreshReset(request)
        pruneInactive(request)
    }

    private fun refreshCompletedReset(request: ConversationWorkspaceRequest.Reset, entry: Entry) {
        refreshingCompletedResets.add(request)
        recent.remove(request)
        viewModelScope.launch {
            try {
                val account =
                    readWithBoundedRetry({ viewModelScope.isActive }) {
                        resetAccount(request)
                    }
                put(request, entry.copy(account = account))
            } catch (error: ApiFailure) {
                if (error.targetUnavailable()) put(request, entry.copy(account = null))
                if (error.isWorkspaceSessionFailure()) onFailure(error)
            } finally {
                refreshingCompletedResets.remove(request)
                drainResetRefresh(request)
            }
        }
    }

    internal fun cancel(request: ConversationWorkspaceRequest.Browser) {
        val entry = mutable.value[request] ?: return
        if (entry.phase == Phase.Ready && !entry.browserCompleted) {
            put(request, entry.copy(phase = Phase.Canceled))
            pruneInactive(request)
        }
    }

    internal fun checkBrowserApproval(request: ConversationWorkspaceRequest.Browser) {
        if (mutable.value[request]?.phase == Phase.BrowserApprovalUnconfirmed) read(request)
    }

    private fun refreshBrowser(request: ConversationWorkspaceRequest.Browser) {
        val entry = mutable.value[request]
        when (entry?.phase) {
            Phase.Reading,
            Phase.Applying,
            Phase.CheckingBrowserApproval,
            Phase.Sending -> refreshBrowserAgain.add(request)
            Phase.FollowupUnconfirmed -> resumeFollowup(request, entry)
            else -> read(request)
        }
    }

    private fun drainBrowserRefresh(request: ConversationWorkspaceRequest.Browser) {
        if (refreshBrowserAgain.remove(request) && request in visibleBrowsers.keys) {
            refreshBrowser(request)
        }
        pruneInactive(request)
    }

    internal fun allow(request: ConversationWorkspaceRequest.Browser) {
        val entry = mutable.value[request] ?: return
        val id = entry.browserId ?: return
        if (entry.phase !in setOf(Phase.Ready, Phase.RetryApply)) return
        if (browserInFlight.putIfAbsent(request.token, request) != null) return
        put(request, entry.copy(phase = Phase.Applying))
        viewModelScope.launch {
            try {
                val before =
                    try {
                        readBrowser(request, id)
                    } catch (error: ApiFailure) {
                        fail(request, entry, error, Phase.ReadFailed)
                        return@launch
                    }
                if (
                    before == null ||
                        before.completedAt == null && entry.browserCompleted ||
                        before.completedAt != null && !before.cloudBrowserEnabled
                ) {
                    put(request, entry.copy(phase = Phase.Unavailable))
                    return@launch
                }
                if (before.completedAt == null) {
                    try {
                        service.allowBrowser(request.token)
                    } catch (error: ApiFailure) {
                        if (error.definitivelyRejectedWrite() || error.canRetryUnexecutedWrite())
                            throw error
                        val after =
                            try {
                                readBrowser(request, id)
                            } catch (readError: ApiFailure) {
                                fail(request, entry, readError, Phase.BrowserApprovalUnconfirmed)
                                return@launch
                            }
                        if (
                            after == null || after.completedAt != null && !after.cloudBrowserEnabled
                        ) {
                            put(request, entry.copy(phase = Phase.Unavailable))
                            return@launch
                        }
                        if (after.completedAt == null) throw error
                    }
                }
                val prompt = request.prompt
                val confirmed = entry.copy(browserCompleted = true)
                if (prompt == null) {
                    put(request, confirmed.copy(phase = Phase.Authorized))
                } else {
                    put(request, confirmed.copy(phase = Phase.Sending))
                    sendFollowup(request, confirmed, id, prompt, recheck = false)
                }
            } catch (error: ApiFailure) {
                fail(request, entry, error, Phase.RetryApply)
            } finally {
                browserInFlight.remove(request.token)
                drainBrowserRefresh(request)
            }
        }
    }

    private fun resumeFollowup(request: ConversationWorkspaceRequest.Browser, entry: Entry) {
        val id = entry.browserId ?: return
        val prompt = request.prompt ?: return
        if (browserInFlight.putIfAbsent(request.token, request) != null) return
        put(request, entry.copy(phase = Phase.Sending))
        viewModelScope.launch {
            try {
                sendFollowup(request, entry, id, prompt, recheck = true)
            } finally {
                browserInFlight.remove(request.token)
                drainBrowserRefresh(request)
            }
        }
    }

    private suspend fun sendFollowup(
        request: ConversationWorkspaceRequest.Browser,
        entry: Entry,
        id: String,
        prompt: String,
        recheck: Boolean,
    ) {
        try {
            val delivery =
                continuation.sendAutomatically(
                    request.threadId,
                    id,
                    prompt,
                    visibleBrowsers,
                    request,
                    recheck,
                ) {
                    readBrowser(request, id)?.let {
                        it.completedAt != null && it.cloudBrowserEnabled
                    } == true
                }
            put(request, entry.copy(phase = delivery.phase()))
            if (delivery == FollowupDelivery.Sent) onAccepted(request.threadId)
        } catch (error: ApiFailure) {
            fail(request, entry, error, Phase.FollowupUnconfirmed)
        }
    }

    internal fun reset(
        request: ConversationWorkspaceRequest.Reset,
        reviewed: RecoverySubscriptionsSubscriptionsItem,
    ) {
        val entry = mutable.value[request] ?: return
        if (
            entry.phase != Phase.Ready ||
                entry.account?.canReset() != true ||
                entry.account.label() != reviewed.label()
        )
            return
        submitReset(request, entry, reviewed)
    }

    internal fun retryReset(request: ConversationWorkspaceRequest.Reset) {
        val entry = mutable.value[request] ?: return
        if (entry.phase == Phase.RetryApply) submitReset(request, entry, reviewed = null)
    }

    private fun submitReset(
        request: ConversationWorkspaceRequest.Reset,
        entry: Entry,
        reviewed: RecoverySubscriptionsSubscriptionsItem?,
    ) {
        val initial =
            entry.copy(phase = if (reviewed == null) Phase.Applying else Phase.CheckingReset)
        put(request, initial)
        viewModelScope.launch {
            var submission = initial
            try {
                if (reviewed != null) {
                    val fresh =
                        try {
                            resetAccount(request)
                        } catch (error: ApiFailure) {
                            fail(request, entry, error, Phase.ReadFailed)
                            return@launch
                        }
                    if (fresh?.canReset() != true || fresh.label() != reviewed.label()) {
                        put(
                            request,
                            Entry(
                                if (fresh == null) Phase.Unavailable else Phase.Ready,
                                account = fresh,
                            ),
                        )
                        return@launch
                    }
                    submission = initial.copy(phase = Phase.Applying, account = fresh)
                    put(request, submission)
                }
                val receipt = service.resetSubscription(request.accountId, request.idempotencyKey)
                put(request, submission.copy(phase = Phase.ResetDone, outcome = receipt.outcome))
            } catch (error: ApiFailure) {
                fail(request, submission, error, Phase.RetryApply)
            } finally {
                if (mutable.value[request]?.phase == Phase.ResetDone) {
                    refreshResetAgain.remove(request)
                    refreshReset(request)
                } else {
                    drainResetRefresh(request)
                }
            }
        }
    }

    private suspend fun readBrowser(
        request: ConversationWorkspaceRequest.Browser,
        expected: String?,
    ) =
        service.browserRequest(request.token).takeIf {
            it.chatThreadId.equals(request.threadId, ignoreCase = true) &&
                (expected == null || it.id == expected)
        }

    private fun FollowupDelivery.phase() =
        when (this) {
            FollowupDelivery.Sent -> Phase.Sent
            FollowupDelivery.Refused -> Phase.FollowupRefused
            FollowupDelivery.Rejected -> Phase.FollowupRejected
            FollowupDelivery.Revoked -> Phase.FollowupRevoked
            FollowupDelivery.Unconfirmed -> Phase.FollowupUnconfirmed
            FollowupDelivery.PrerequisiteLost -> Phase.Unavailable
        }

    private suspend fun readBrowserEntry(
        request: ConversationWorkspaceRequest.Browser,
        previous: Entry?,
    ): Entry? {
        val current = readBrowser(request, previous?.browserId) ?: return null
        val done = current.completedAt != null
        val receipt =
            if (done && request.prompt != null) continuation.receipt(request.threadId, current.id)
            else null
        val phase =
            when {
                !done -> Phase.Ready
                receipt != null -> receipt.phase()
                !current.cloudBrowserEnabled -> return null
                request.prompt == null -> Phase.Authorized
                previous?.phase == Phase.BrowserApprovalUnconfirmed -> Phase.FollowupUnconfirmed
                else -> Phase.Ready
            }
        return Entry(phase, current.id, browserCompleted = done)
    }

    private suspend fun resetAccount(request: ConversationWorkspaceRequest.Reset) =
        service.subscription(request.accountId).takeIf { it.id == request.accountId }

    private fun fail(
        request: ConversationWorkspaceRequest,
        entry: Entry,
        error: ApiFailure,
        fallback: Phase,
    ) {
        put(
            request,
            entry.copy(phase = if (error.targetUnavailable()) Phase.Unavailable else fallback),
        )
        if (error.isWorkspaceSessionFailure()) onFailure(error)
    }

    private fun ApiFailure.targetUnavailable() =
        this is ApiFailure.Http && status in setOf(403, 404, 410)

    private fun put(request: ConversationWorkspaceRequest, entry: Entry) {
        recent.remove(request)
        mutable.update { it + (request to entry) }
    }

    private fun pruneInactive(request: ConversationWorkspaceRequest) {
        val entries = mutable.value
        val entry = entries[request] ?: return
        val active =
            when (request) {
                is ConversationWorkspaceRequest.Browser ->
                    request in visibleBrowsers.keys ||
                        request in refreshBrowserAgain ||
                        browserInFlight[request.token] == request
                is ConversationWorkspaceRequest.Reset ->
                    request in visibleResets.keys ||
                        request in refreshResetAgain ||
                        request in refreshingCompletedResets
            }
        if (active) return
        val retain =
            when (entry.phase) {
                Phase.Reading,
                Phase.CheckingReset,
                Phase.Applying,
                Phase.CheckingBrowserApproval,
                Phase.BrowserApprovalUnconfirmed,
                Phase.RetryApply,
                Phase.Sending,
                Phase.FollowupUnconfirmed -> return
                Phase.Authorized,
                Phase.FollowupRefused,
                Phase.FollowupRejected,
                Phase.FollowupRevoked,
                Phase.Sent,
                Phase.ResetDone,
                Phase.Canceled,
                Phase.Unavailable -> true
                // Reentry needs the confirmed account for refresh and the browser ID for readback.
                Phase.Ready,
                Phase.ReadFailed -> entry.account != null || entry.browserId != null
            }
        val evicted = recent.keyToEvict(request, retain) ?: return
        mutable.value = entries - evicted
    }
}

internal fun RecoverySubscriptionsSubscriptionsItem.canReset(): Boolean =
    isCodex && availableResetCredits() != null

internal val RecoverySubscriptionsSubscriptionsItem.isCodex: Boolean
    get() = type == RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN

internal fun RecoverySubscriptionsSubscriptionsItem.label(): String =
    accountEmail ?: workspaceName ?: id
