package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isWorkspaceSessionFailure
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
    private val reads = mutableMapOf<ResetRequest, CoalescedRead<SubscriptionItem>>()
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
        cancelRead(request)
        pruneInactive(request)
    }

    internal fun reset(request: ResetRequest, reviewed: SubscriptionItem) {
        val entry = mutable.value[request] ?: return
        if (
            isReading(request) ||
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

    private fun isReading(request: ResetRequest): Boolean = reads[request]?.running == true

    private fun cancelRead(request: ResetRequest) {
        reads.remove(request)?.cancel()
    }

    private fun canRead(request: ResetRequest): Boolean {
        if (!cards.isVisible(request) || cards.hasJob(request)) return false
        val current = mutable.value[request] ?: return true
        return when (current.phase) {
            Phase.Reading,
            Phase.Ready,
            Phase.ReadFailed -> true
            Phase.Unavailable,
            Phase.ResetDone -> !current.removed
            Phase.Applying,
            Phase.RetryApply -> false
        }
    }

    private fun refresh(request: ResetRequest) {
        if (cards.hasJob(request)) {
            cards.requestPending(request)
            return
        }
        if (!canRead(request) || !scope.isActive) return
        val slot = reads.getOrPut(request) { createRead(request) }
        slot.refresh()
        if (!slot.running && reads[request] === slot) reads.remove(request)
    }

    private fun createRead(request: ResetRequest): CoalescedRead<SubscriptionItem> {
        lateinit var slot: CoalescedRead<SubscriptionItem>
        slot =
            CoalescedRead(
                scope = scope,
                canRead = { canRead(request) },
                onStart = {
                    val current = mutable.value[request]
                    if (current?.phase == Phase.ResetDone || current?.phase == Phase.Unavailable) {
                        cards.markActive(request)
                    } else {
                        put(request, (current ?: Entry(Phase.Reading)).copy(phase = Phase.Reading))
                    }
                },
                read = { service.subscription(request.accountId) },
                onSuccess = { account -> applyReadSuccess(request, account) },
                onFailure = { error, denied ->
                    when {
                        error !is ApiFailure -> throw error
                        error.isWorkspaceSessionFailure() -> Unit
                        denied -> clearAccessLost(request, removed = error.isConfirmedRemoval())
                        else -> failTransientRead(request)
                    }
                },
                onFinish = {
                    if (reads[request] === slot) reads.remove(request)
                    restoreInterruptedReading(request)
                    pruneInactive(request)
                },
                onSessionFailure = { error ->
                    if (error is ApiFailure) {
                        clearAccessLost(request, removed = false)
                        onFailure(error)
                    }
                },
                isAccessDenied = { it is ApiFailure && it.losesAccountAccess() },
            )
        return slot
    }

    private fun applyReadSuccess(request: ResetRequest, account: SubscriptionItem) {
        if (account.id != request.accountId) {
            clearAccessLost(request, removed = true)
            return
        }
        val current = mutable.value[request]
        if (current?.phase == Phase.ResetDone) {
            put(request, current.copy(account = account, removed = false))
        } else {
            put(request, Entry(Phase.Ready, account = account))
        }
    }

    private fun clearAccessLost(request: ResetRequest, removed: Boolean) {
        val current = mutable.value[request]
        if (current?.phase == Phase.ResetDone) {
            put(request, current.copy(account = null, removed = removed))
        } else {
            put(request, Entry(Phase.Unavailable, removed = removed))
        }
    }

    private fun failTransientRead(request: ResetRequest) {
        val current = mutable.value[request]
        if (current?.phase == Phase.ResetDone || current?.phase == Phase.Unavailable) return
        put(request, (current ?: Entry(Phase.Reading)).copy(phase = Phase.ReadFailed))
    }

    private fun restoreInterruptedReading(request: ResetRequest) {
        mutable.update { entries ->
            val latest = entries[request] ?: return@update entries
            if (latest.phase != Phase.Reading) entries
            else if (latest.account != null) {
                entries + (request to latest.copy(phase = Phase.Ready))
            } else entries - request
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
                } else if (cards.takePending(request)) {
                    refresh(request)
                }
                pruneInactive(request)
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

    private fun put(request: ResetRequest, entry: Entry) {
        cards.markActive(request)
        mutable.update { it + (request to entry) }
    }

    private fun pruneInactive(request: ResetRequest) {
        val entries = mutable.value
        val entry = entries[request] ?: return
        if (
            cards.isVisible(request) ||
                cards.hasPending(request) ||
                cards.hasJob(request) ||
                isReading(request)
        )
            return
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
