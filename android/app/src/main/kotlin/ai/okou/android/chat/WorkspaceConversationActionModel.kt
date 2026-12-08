package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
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
    recovered: Map<ConversationWorkspaceRequest, Entry> = emptyMap(),
    walletInvalidations: Flow<Unit> = emptyFlow(),
    onPlanChanged: () -> Unit = {},
    resetInvalidations: Flow<Unit> = emptyFlow(),
) : ViewModel() {
    internal enum class Phase {
        Reading,
        Ready,
        ReadFailed,
        CheckingReset,
        Applying,
        RetryApply,
        Sending,
        RetryFollowup,
        Authorized,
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

    private val continuation = ChatActionContinuation(composer)
    internal val handoffs =
        ConversationHandoffModel(
            viewModelScope,
            service::handoff,
            continuation,
            onAccepted,
            onFailure,
            onPlanChanged,
        )

    private val browserInFlight = mutableSetOf<String>()
    private val mutable = MutableStateFlow(recovered)
    private val visibleResets = VisibleConversationCards<ConversationWorkspaceRequest.Reset>()
    private val refreshResetAgain = mutableSetOf<ConversationWorkspaceRequest.Reset>()
    internal val state = mutable.asStateFlow()

    init {
        viewModelScope.launch { walletInvalidations.collect { handoffs.refreshWallet() } }
        viewModelScope.launch {
            resetInvalidations.collect {
                for (request in visibleResets.keys) refreshReset(request)
            }
        }
    }

    internal fun recover(): Map<ConversationWorkspaceRequest, Entry> = buildMap {
        for ((request, entry) in mutable.value) {
            val phase =
                when (entry.phase) {
                    Phase.Applying -> Phase.RetryApply
                    Phase.Sending -> Phase.RetryFollowup
                    Phase.RetryApply,
                    Phase.RetryFollowup,
                    Phase.Authorized,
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
            is ConversationWorkspaceRequest.Browser -> read(request)
            is ConversationWorkspaceRequest.Reset ->
                if (visibleResets.enter(request)) refreshReset(request)
        }
    }

    internal fun deactivate(request: ConversationWorkspaceRequest) {
        if (request is ConversationWorkspaceRequest.Reset) visibleResets.leave(request)
    }

    private fun refreshReset(request: ConversationWorkspaceRequest.Reset) {
        when (mutable.value[request]?.phase) {
            Phase.Reading,
            Phase.CheckingReset -> refreshResetAgain.add(request)
            else -> read(request)
        }
    }

    internal fun read(request: ConversationWorkspaceRequest) {
        val previous = mutable.value[request]
        if (previous != null && previous.phase !in setOf(Phase.Ready, Phase.ReadFailed)) return
        put(request, (previous ?: Entry(Phase.Reading)).copy(phase = Phase.Reading))
        viewModelScope.launch {
            try {
                val entry =
                    readWithBoundedRetry({ viewModelScope.isActive }) {
                        when (request) {
                            is ConversationWorkspaceRequest.Browser ->
                                readBrowserEntry(request, previous?.browserId)
                            is ConversationWorkspaceRequest.Reset ->
                                resetAccount(request)?.let { Entry(Phase.Ready, account = it) }
                        }
                    }
                put(request, entry ?: Entry(Phase.Unavailable))
            } catch (error: ApiFailure) {
                fail(request, previous ?: Entry(Phase.Reading), error, Phase.ReadFailed)
            } finally {
                if (request is ConversationWorkspaceRequest.Reset) drainResetRefresh(request)
            }
        }
    }

    private fun drainResetRefresh(request: ConversationWorkspaceRequest.Reset) {
        if (refreshResetAgain.remove(request) && request in visibleResets.keys) read(request)
    }

    internal fun cancel(request: ConversationWorkspaceRequest.Browser) {
        val entry = mutable.value[request] ?: return
        if (entry.phase == Phase.Ready) put(request, entry.copy(phase = Phase.Canceled))
    }

    internal fun allow(request: ConversationWorkspaceRequest.Browser) {
        val entry = mutable.value[request] ?: return
        val id = entry.browserId ?: return
        if (entry.phase !in setOf(Phase.Ready, Phase.RetryApply, Phase.RetryFollowup)) return
        if (!browserInFlight.add(request.token)) return
        val mayApply = entry.phase != Phase.RetryFollowup && !entry.browserCompleted
        put(request, entry.copy(phase = if (mayApply) Phase.Applying else Phase.Sending))
        viewModelScope.launch {
            var completed = !mayApply
            try {
                if (
                    completed &&
                        request.prompt != null &&
                        continuation.isRecorded(request.threadId, id)
                ) {
                    put(request, entry.copy(phase = Phase.Sent))
                    onAccepted(request.threadId)
                    return@launch
                }
                val before = readBrowser(request, id)
                if (
                    before == null ||
                        before.completedAt == null && !mayApply ||
                        before.completedAt != null && !before.cloudBrowserEnabled
                ) {
                    put(request, entry.copy(phase = Phase.Unavailable))
                    return@launch
                }
                if (before.completedAt == null) {
                    try {
                        service.allowBrowser(request.token)
                    } catch (error: ApiFailure) {
                        if (
                            error is ApiFailure.Unauthenticated ||
                                error is ApiFailure.UpdateRequired
                        )
                            throw error
                        val after = readBrowser(request, id)
                        if (after?.completedAt == null || !after.cloudBrowserEnabled) throw error
                    }
                }
                completed = true
                val confirmed = entry.copy(browserCompleted = true)
                val prompt = request.prompt
                if (prompt == null) {
                    put(request, confirmed.copy(phase = Phase.Authorized))
                    return@launch
                }
                put(request, confirmed.copy(phase = Phase.Sending))
                val sent = continuation.send(request.threadId, id, prompt)
                put(request, confirmed.copy(phase = if (sent) Phase.Sent else Phase.RetryFollowup))
                if (sent) onAccepted(request.threadId)
            } catch (error: ApiFailure) {
                val fallback = if (completed) Phase.RetryFollowup else Phase.RetryApply
                fail(request, entry.copy(browserCompleted = completed), error, fallback)
            } finally {
                browserInFlight.remove(request.token)
            }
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
                drainResetRefresh(request)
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

    private suspend fun readBrowserEntry(
        request: ConversationWorkspaceRequest.Browser,
        expected: String?,
    ): Entry? {
        val current = readBrowser(request, expected) ?: return null
        val done = current.completedAt != null
        if (done && request.prompt != null && continuation.isRecorded(request.threadId, current.id))
            return Entry(Phase.Sent, current.id, browserCompleted = true)
        if (done && !current.cloudBrowserEnabled) return null
        return Entry(
            if (done && request.prompt == null) Phase.Authorized else Phase.Ready,
            current.id,
            browserCompleted = done,
        )
    }

    private suspend fun resetAccount(request: ConversationWorkspaceRequest.Reset) =
        service.subscription(request.accountId).takeIf {
            it.id == request.accountId &&
                it.type == RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN
        }

    private fun fail(
        request: ConversationWorkspaceRequest,
        entry: Entry,
        error: ApiFailure,
        fallback: Phase,
    ) {
        val unavailable = error is ApiFailure.Http && error.status in setOf(403, 404, 410)
        put(request, entry.copy(phase = if (unavailable) Phase.Unavailable else fallback))
        if (error.isWorkspaceSessionFailure()) onFailure(error)
    }

    private fun put(request: ConversationWorkspaceRequest, entry: Entry) = mutable.update {
        it + (request to entry)
    }
}

internal fun RecoverySubscriptionsSubscriptionsItem.canReset(): Boolean =
    availableResetCredits() != null

internal fun RecoverySubscriptionsSubscriptionsItem.label(): String =
    accountEmail ?: workspaceName ?: id
