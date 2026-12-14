package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem as SubscriptionItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import ai.okou.android.api.generated.ResetSubscriptionResult
import ai.okou.android.api.generated.ResetSubscriptionResultOutcome
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConversationWorkspaceRequest.Reset as ResetRequest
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

interface CodexResetService {
    suspend fun subscription(accountId: String): SubscriptionItem

    suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): ResetSubscriptionResult
}

class CodexResetModel
internal constructor(
    private val service: CodexResetService,
    private val onFailure: (ApiFailure) -> Unit,
    recovered: Map<ResetRequest, Entry> = emptyMap(),
    invalidations: Flow<Unit> = emptyFlow(),
) : ViewModel() {
    internal enum class Phase {
        Reading,
        Ready,
        ReadFailed,
        CheckingReset,
        Applying,
        RetryApply,
        ResetDone,
        Unavailable,
    }

    internal data class Entry(
        val phase: Phase = Phase.Reading,
        val account: SubscriptionItem? = null,
        val outcome: ResetSubscriptionResultOutcome? = null,
    )

    private val mutable = MutableStateFlow(recovered)
    private val visible = VisibleConversationCards<ResetRequest>()
    private val refreshAgain = mutableSetOf<ResetRequest>()
    private val refreshingCompleted = mutableSetOf<ResetRequest>()
    private val recent = RecentConversationEntries<ResetRequest>()
    internal val state = mutable.asStateFlow()

    init {
        for (request in recovered.keys) pruneInactive(request)
        viewModelScope.launch {
            invalidations.collect { for (request in visible.keys) refresh(request) }
        }
    }

    internal fun currentEntry(request: ResetRequest): Entry = mutable.value[request] ?: Entry()

    internal fun observe(request: ResetRequest): Flow<Entry> =
        mutable.observeEntry(request, Entry())

    internal fun recoveryEntries(): Map<ResetRequest, Entry> = buildMap {
        for ((request, entry) in mutable.value) {
            val phase =
                when (entry.phase) {
                    Phase.Applying -> Phase.RetryApply
                    Phase.RetryApply,
                    Phase.ResetDone -> entry.phase
                    else -> continue
                }
            put(request, entry.copy(phase = phase))
        }
    }

    internal fun activate(request: ResetRequest) {
        if (!visible.enter(request)) return
        recent.remove(request)
        refresh(request)
    }

    internal fun deactivate(request: ResetRequest) {
        visible.leave(request)
        pruneInactive(request)
    }

    internal fun reset(request: ResetRequest, reviewed: SubscriptionItem) {
        val entry = mutable.value[request] ?: return
        if (
            entry.phase != Phase.Ready ||
                entry.account?.canReset() != true ||
                entry.account.label() != reviewed.label()
        )
            return
        submitReset(request, entry, reviewed)
    }

    internal fun retryReset(request: ResetRequest) {
        val entry = mutable.value[request] ?: return
        if (entry.phase == Phase.RetryApply) submitReset(request, entry, reviewed = null)
    }

    private fun refresh(request: ResetRequest) {
        if (request in refreshingCompleted) {
            refreshAgain.add(request)
            return
        }
        when (mutable.value[request]?.phase) {
            Phase.Reading,
            Phase.CheckingReset,
            Phase.Applying -> refreshAgain.add(request)
            Phase.ResetDone -> refreshCompleted(request, mutable.value.getValue(request))
            else -> read(request)
        }
    }

    private fun read(request: ResetRequest) {
        val previous = mutable.value[request]
        if (previous != null && previous.phase !in setOf(Phase.Ready, Phase.ReadFailed)) return
        put(request, (previous ?: Entry(Phase.Reading)).copy(phase = Phase.Reading))
        viewModelScope.launch {
            try {
                val entry =
                    readWithBoundedRetry({ viewModelScope.isActive }) {
                        resetAccount(request)?.let { Entry(Phase.Ready, account = it) }
                    }
                put(request, entry ?: Entry(Phase.Unavailable))
            } catch (error: ApiFailure) {
                fail(request, previous ?: Entry(Phase.Reading), error, Phase.ReadFailed)
            } finally {
                drainRefresh(request)
            }
        }
    }

    private fun refreshCompleted(request: ResetRequest, entry: Entry) {
        refreshingCompleted.add(request)
        recent.remove(request)
        viewModelScope.launch {
            try {
                val account =
                    readWithBoundedRetry({ viewModelScope.isActive }) { resetAccount(request) }
                put(request, entry.copy(account = account))
            } catch (error: ApiFailure) {
                if (error.targetUnavailable()) put(request, entry.copy(account = null))
                if (error.isWorkspaceSessionFailure()) onFailure(error)
            } finally {
                refreshingCompleted.remove(request)
                drainRefresh(request)
            }
        }
    }

    private fun submitReset(request: ResetRequest, entry: Entry, reviewed: SubscriptionItem?) {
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
                        val phase = if (fresh == null) Phase.Unavailable else Phase.Ready
                        put(request, Entry(phase, account = fresh))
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
                    refreshAgain.remove(request)
                    refresh(request)
                } else {
                    drainRefresh(request)
                }
            }
        }
    }

    private fun drainRefresh(request: ResetRequest) {
        if (refreshAgain.remove(request) && request in visible.keys) refresh(request)
        pruneInactive(request)
    }

    private suspend fun resetAccount(request: ResetRequest) =
        service.subscription(request.accountId).takeIf { it.id == request.accountId }

    private fun fail(request: ResetRequest, entry: Entry, error: ApiFailure, fallback: Phase) {
        put(
            request,
            entry.copy(phase = if (error.targetUnavailable()) Phase.Unavailable else fallback),
        )
        if (error.isWorkspaceSessionFailure()) onFailure(error)
    }

    private fun put(request: ResetRequest, entry: Entry) {
        recent.remove(request)
        mutable.update { it + (request to entry) }
    }

    private fun pruneInactive(request: ResetRequest) {
        val entries = mutable.value
        val entry = entries[request] ?: return
        if (request in visible.keys || request in refreshAgain || request in refreshingCompleted)
            return
        val retain =
            when (entry.phase) {
                Phase.ResetDone,
                Phase.Unavailable -> true
                // Reentry needs the confirmed account for refresh.
                Phase.Ready,
                Phase.ReadFailed -> entry.account != null
                else -> return
            }
        val evicted = recent.keyToEvict(request, retain) ?: return
        mutable.value = entries - evicted
    }
}

internal fun SubscriptionItem.canReset(): Boolean = isCodex && availableResetCredits() != null

internal val SubscriptionItem.isCodex: Boolean
    get() = type == RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN

internal fun SubscriptionItem.label(): String = accountEmail ?: workspaceName ?: id
