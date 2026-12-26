package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.targetUnavailable
import ai.okou.android.chat.ConversationWorkspaceRequest.Reset as ResetRequest
import ai.okou.android.settings.ModelAccountSubscription as SubscriptionItem
import ai.okou.android.settings.ModelAccountType
import ai.okou.android.settings.SubscriptionResetOutcome
import ai.okou.android.settings.SubscriptionResetResult
import ai.okou.android.settings.availableResetCredits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

interface CodexResetService {
    suspend fun subscription(accountId: String): SubscriptionItem

    suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): SubscriptionResetResult
}

class CodexResetModel
internal constructor(
    private val service: CodexResetService,
    private val onFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
) {
    internal enum class Phase {
        Reading,
        Ready,
        ReadFailed,
        Applying,
        RetryApply,
        ResetDone,
        Unavailable,
    }

    internal data class Entry(
        val phase: Phase = Phase.Reading,
        val account: SubscriptionItem? = null,
        val outcome: SubscriptionResetOutcome? = null,
        val retryingApply: Boolean = false,
        val removed: Boolean = false,
    )

    private val mutable = MutableStateFlow<Map<ResetRequest, Entry>>(emptyMap())
    private val cards = ConversationCardTracker<ResetRequest>(scope)
    internal val state = mutable.asStateFlow()

    internal fun onChatChanges(changes: ChatChanges) {
        if (changes.resync || changes.runModels) {
            for (request in cards.visibleKeys) refresh(request)
        }
    }

    internal fun currentEntry(request: ResetRequest): Entry = mutable.value[request] ?: Entry()

    internal fun observe(request: ResetRequest): Flow<Entry> =
        mutable.observeEntry(request, Entry())

    internal fun activate(request: ResetRequest) {
        if (!cards.activate(request)) return
        refresh(request)
    }

    internal fun deactivate(request: ResetRequest) {
        if (!cards.deactivate(request)) return
        val current = mutable.value[request]
        if (current != null && current.phase != Phase.Applying) {
            cards.cancel(request)
            if (current.phase == Phase.Reading) {
                mutable.update { entries ->
                    val latest = entries[request] ?: return@update entries
                    if (latest.phase != Phase.Reading) entries
                    else if (latest.account != null) {
                        entries + (request to latest.copy(phase = Phase.Ready))
                    } else entries - request
                }
            }
        }
        pruneInactive(request)
    }

    internal fun reset(request: ResetRequest, reviewed: SubscriptionItem) {
        val entry = mutable.value[request] ?: return
        if (
            entry.phase != Phase.Ready ||
                entry.account?.canReset() != true ||
                !entry.account.matchesReviewedAccount(reviewed)
        )
            return
        submitReset(request, entry, retrying = false)
    }

    internal fun retryReset(request: ResetRequest) {
        val entry = mutable.value[request] ?: return
        if (entry.phase == Phase.RetryApply) submitReset(request, entry, retrying = true)
    }

    private fun refresh(request: ResetRequest) {
        if (cards.hasJob(request)) {
            cards.requestPending(request)
            return
        }
        val current = mutable.value[request]
        when (current?.phase) {
            Phase.Reading,
            Phase.Applying -> cards.requestPending(request)
            Phase.ResetDone -> if (!current.removed) refreshCompleted(request, current)
            else -> read(request)
        }
    }

    private fun read(request: ResetRequest) {
        val previous = mutable.value[request]
        val canRead =
            previous == null ||
                previous.phase == Phase.Ready ||
                previous.phase == Phase.ReadFailed ||
                previous.phase == Phase.Unavailable && !previous.removed
        if (!canRead) return
        val restoringAccess = previous?.phase == Phase.Unavailable
        cards.launchExclusive(
            key = request,
            onStarted = {
                if (restoringAccess) cards.markActive(request)
                else put(request, (previous ?: Entry(Phase.Reading)).copy(phase = Phase.Reading))
            },
            onFinally = {
                mutable.update { entries ->
                    val latest = entries[request] ?: return@update entries
                    if (latest.phase != Phase.Reading) entries
                    else if (latest.account != null) {
                        entries + (request to latest.copy(phase = Phase.Ready))
                    } else entries - request
                }
                drainRefresh(request)
            },
        ) {
            try {
                val account =
                    readWithBoundedRetry({ scope.isActive && cards.isVisible(request) }) {
                        resetAccount(request)
                    }
                ensureActive()
                if (account == null) {
                    cards.clearPending(request)
                    put(request, Entry(Phase.Unavailable, removed = true))
                } else {
                    put(request, Entry(Phase.Ready, account = account))
                }
            } catch (error: ApiFailure) {
                ensureActive()
                failRead(request, previous ?: Entry(Phase.Reading), error)
            }
        }
    }

    private fun refreshCompleted(request: ResetRequest, entry: Entry) {
        if (entry.removed) return
        cards.launchExclusive(
            key = request,
            onStarted = { cards.markActive(request) },
            onFinally = { drainRefresh(request) },
        ) {
            try {
                val account =
                    readWithBoundedRetry({ scope.isActive && cards.isVisible(request) }) {
                        resetAccount(request)
                    }
                ensureActive()
                if (account == null) {
                    cards.clearPending(request)
                    put(request, entry.copy(account = null, removed = true))
                } else {
                    put(request, entry.copy(account = account, removed = false))
                }
            } catch (error: ApiFailure) {
                ensureActive()
                if (error.losesAccountAccess()) {
                    cards.clearPending(request)
                    put(request, entry.copy(account = null, removed = error.isConfirmedRemoval()))
                }
                if (error.isWorkspaceSessionFailure()) onFailure(error)
            }
        }
    }

    private fun submitReset(request: ResetRequest, entry: Entry, retrying: Boolean) {
        val submission = entry.copy(phase = Phase.Applying, retryingApply = retrying)
        cards.launchExclusive(
            key = request,
            onStarted = { put(request, submission) },
            onFinally = {
                if (mutable.value[request]?.phase == Phase.ResetDone) {
                    cards.clearPending(request)
                    refresh(request)
                } else {
                    drainRefresh(request)
                }
            },
        ) {
            try {
                val receipt = service.resetSubscription(request.accountId, request.idempotencyKey)
                ensureActive()
                put(
                    request,
                    submission.copy(
                        phase = Phase.ResetDone,
                        outcome = receipt.outcome,
                        retryingApply = false,
                    ),
                )
            } catch (error: ApiFailure) {
                ensureActive()
                val rejectedWrite = !retrying && error.targetUnavailable()
                put(
                    request,
                    submission.copy(
                        phase = if (rejectedWrite) Phase.ReadFailed else Phase.RetryApply,
                        retryingApply = false,
                    ),
                )
                if (error.isWorkspaceSessionFailure()) {
                    cards.clearPending(request)
                    onFailure(error)
                }
            }
        }
    }

    private fun drainRefresh(request: ResetRequest) {
        if (cards.takePending(request) && cards.isVisible(request)) refresh(request)
        pruneInactive(request)
    }

    private suspend fun resetAccount(request: ResetRequest) =
        service.subscription(request.accountId).takeIf { it.id == request.accountId }

    private fun failRead(request: ResetRequest, previous: Entry, error: ApiFailure) {
        if (error.losesAccountAccess()) {
            cards.clearPending(request)
            put(request, Entry(Phase.Unavailable, removed = error.isConfirmedRemoval()))
        } else if (previous.phase == Phase.Unavailable) {
            put(request, Entry(Phase.Unavailable, removed = previous.removed))
        } else {
            put(request, previous.copy(phase = Phase.ReadFailed))
        }
        if (error.isWorkspaceSessionFailure()) onFailure(error)
    }

    private fun put(request: ResetRequest, entry: Entry) {
        cards.markActive(request)
        mutable.update { it + (request to entry) }
    }

    private fun pruneInactive(request: ResetRequest) {
        val entries = mutable.value
        val entry = entries[request] ?: return
        if (cards.isVisible(request) || cards.hasPending(request) || cards.hasJob(request)) return
        val retain =
            when (entry.phase) {
                Phase.ResetDone,
                Phase.Unavailable -> true
                // Reentry needs the confirmed account for refresh.
                Phase.Ready,
                Phase.ReadFailed -> entry.account != null
                Phase.Reading -> false
                Phase.Applying,
                Phase.RetryApply -> return
            }
        val evicted = cards.keyToEvict(request, retain) ?: return
        mutable.update { it - evicted }
    }
}

internal fun SubscriptionItem.canReset(): Boolean = isCodex && availableResetCredits() != null

internal val SubscriptionItem.isCodex: Boolean
    get() = type == ModelAccountType.CODEX_OAUTH_TOKEN

internal fun SubscriptionItem.matchesReviewedAccount(other: SubscriptionItem): Boolean =
    id == other.id && visibleName == other.visibleName

private fun ApiFailure.isConfirmedRemoval(): Boolean =
    this is ApiFailure.Http && (status == 404 || status == 410)

private fun ApiFailure.losesAccountAccess(): Boolean =
    isAuthorizationLostFailure() || isConfirmedRemoval()
