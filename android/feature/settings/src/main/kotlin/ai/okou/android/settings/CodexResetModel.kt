package ai.okou.android.settings

import ai.okou.android.CardTracker
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.targetUnavailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.yield

data class CodexResetRequest(val accountId: String, val idempotencyKey: String) : CodexResetLink

interface CodexResetService {
    suspend fun subscription(accountId: String): ModelAccountSubscription

    suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): SubscriptionResetResult
}

class CodexResetModel(
    private val service: CodexResetService,
    private val onFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
) {
    enum class Phase {
        Reading,
        Ready,
        ReadFailed,
        Applying,
        RetryApply,
        ResetDone,
        Unavailable,
    }

    // One instance per uninterrupted eligible identity. A StateFlow collector can miss a loss
    // and recovery between frames, so restoring the same name must produce a different review.
    class Review internal constructor(val visibleName: String?)

    data class Entry(
        val phase: Phase = Phase.Reading,
        val account: ModelAccountSubscription? = null,
        val outcome: SubscriptionResetOutcome? = null,
        val retryingApply: Boolean = false,
        val removed: Boolean = false,
        val review: Review? = null,
    ) {
        internal val eligibility: ResetEligibility
            get() =
                if (account?.isCodex == true) account.resetEligibility
                else ResetEligibility.Unsupported

        val cardLoading: Boolean
            get() = phase == Phase.Reading && account == null

        val cardEnabled: Boolean
            get() = phase != Phase.Unavailable && !cardLoading

        val readyReview: Review?
            get() = review.takeIf { phase == Phase.Ready }

        fun canConfirm(reviewed: Review): Boolean = readyReview === reviewed

        internal fun refreshed(latest: ModelAccountSubscription): Entry {
            val next = Entry(Phase.Ready, latest)
            if (next.eligibility != ResetEligibility.Eligible) return next
            val retained = review?.takeIf { account?.matchesReviewedAccount(latest) == true }
            return next.copy(review = retained ?: Review(latest.visibleName))
        }
    }

    private val mutable = MutableStateFlow<Map<CodexResetRequest, Entry>>(emptyMap())
    private val cards = CardTracker<CodexResetRequest>(scope)
    private val reads = mutableMapOf<CodexResetRequest, CoalescedRead<ModelAccountSubscription>>()
    private val queuedByAccount = mutableMapOf<String, SubscriptionAttempt>()
    internal val state = mutable.asStateFlow()

    fun refreshVisible() {
        for (request in cards.visibleKeys) refresh(request)
    }

    fun currentEntry(request: CodexResetRequest): Entry = mutable.value[request] ?: Entry()

    fun observe(request: CodexResetRequest): Flow<Entry> =
        state.map { it[request] ?: Entry() }.distinctUntilChanged()

    fun activate(request: CodexResetRequest) {
        if (!cards.activate(request)) return
        refresh(request)
    }

    fun deactivate(request: CodexResetRequest) {
        if (!cards.deactivate(request)) return
        reads[request]?.cancel(keepScheduledRetry = true)
        pruneInactive(request)
    }

    fun reset(request: CodexResetRequest, reviewed: Review) {
        val entry = mutable.value[request] ?: return
        if (isReading(request) || !entry.canConfirm(reviewed)) return
        submitReset(request, entry, retrying = false)
    }

    fun retryReset(request: CodexResetRequest) {
        val entry = mutable.value[request] ?: return
        if (entry.phase == Phase.RetryApply) submitReset(request, entry, retrying = true)
    }

    private fun isReading(request: CodexResetRequest): Boolean = reads[request]?.running == true

    private fun canRead(request: CodexResetRequest): Boolean {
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

    private fun refresh(request: CodexResetRequest) {
        if (cards.hasJob(request)) {
            cards.requestPending(request)
            return
        }
        if (!canRead(request) || !scope.isActive) return
        val slot = reads.getOrPut(request) { createRead(request) }
        slot.refresh()
        if (!slot.running && reads[request] === slot) reads.remove(request)
    }

    // Share one GET, leaving retry deadlines and budgets with each request's CoalescedRead.
    private inner class SubscriptionAttempt(accountId: String) {
        val requests = mutableSetOf<CodexResetRequest>()
        val result =
            scope.async(start = CoroutineStart.LAZY) {
                // Gather peers even on Main.immediate. Later invalidations and reset readbacks
                // must never join a request that has already reached the service.
                yield()
                queuedByAccount.remove(accountId)
                for (request in requests) reads.getValue(request).takePending()
                try {
                    Result.success(service.subscription(accountId))
                } catch (error: ApiFailure) {
                    ensureActive()
                    if (error.isWorkspaceSessionFailure()) {
                        // The callback can retire the session synchronously.
                        for (request in requests) clearAccessLost(request, removed = false)
                        onFailure(error)
                    }
                    Result.failure(error)
                }
            }
    }

    private fun createRead(request: CodexResetRequest): CoalescedRead<ModelAccountSubscription> {
        var attempt: SubscriptionAttempt? = null
        fun detach() {
            val current = attempt ?: return
            attempt = null
            current.requests.remove(request)
            if (current.requests.isEmpty()) {
                queuedByAccount.remove(request.accountId, current)
                current.result.cancel()
            }
        }

        lateinit var slot: CoalescedRead<ModelAccountSubscription>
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
                read = {
                    val next =
                        queuedByAccount.getOrPut(request.accountId) {
                            SubscriptionAttempt(request.accountId)
                        }
                    attempt = next
                    next.requests.add(request)
                    try {
                        next.result.await().getOrThrow()
                    } finally {
                        detach()
                    }
                },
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
                    // Cancellation can finish the reader before await resumes its finally block.
                    detach()
                    if (reads[request] === slot) reads.remove(request)
                    restoreInterruptedReading(request)
                    pruneInactive(request)
                },
                isAccessDenied = { it is ApiFailure && it.losesAccountAccess() },
            )
        return slot
    }

    private fun applyReadSuccess(request: CodexResetRequest, account: ModelAccountSubscription) {
        if (account.id != request.accountId) {
            clearAccessLost(request, removed = true)
            return
        }
        val current = currentEntry(request)
        if (current.phase == Phase.ResetDone) {
            put(request, current.copy(account = account, removed = false))
        } else {
            put(request, current.refreshed(account))
        }
    }

    private fun clearAccessLost(request: CodexResetRequest, removed: Boolean) {
        val current = mutable.value[request]
        if (current?.phase == Phase.ResetDone) {
            put(request, current.copy(account = null, removed = removed))
        } else {
            put(request, Entry(Phase.Unavailable, removed = removed))
        }
    }

    private fun failTransientRead(request: CodexResetRequest) {
        val current = mutable.value[request]
        if (current?.phase == Phase.ResetDone || current?.phase == Phase.Unavailable) return
        put(request, (current ?: Entry(Phase.Reading)).copy(phase = Phase.ReadFailed))
    }

    private fun restoreInterruptedReading(request: CodexResetRequest) {
        mutable.update { entries ->
            val latest = entries[request] ?: return@update entries
            if (latest.phase != Phase.Reading) entries
            else if (latest.account != null) {
                entries + (request to latest.copy(phase = Phase.Ready))
            } else entries - request
        }
    }

    private fun submitReset(request: CodexResetRequest, entry: Entry, retrying: Boolean) {
        val submission = entry.copy(phase = Phase.Applying, retryingApply = retrying, review = null)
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

    private fun put(request: CodexResetRequest, entry: Entry) {
        cards.markActive(request)
        mutable.update { it + (request to entry) }
    }

    private fun pruneInactive(request: CodexResetRequest) {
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

internal val ModelAccountSubscription.isCodex: Boolean
    get() = type == ModelAccountType.CODEX_OAUTH_TOKEN

private fun ApiFailure.isConfirmedRemoval(): Boolean =
    this is ApiFailure.Http && (status == 404 || status == 410)

private fun ApiFailure.losesAccountAccess(): Boolean =
    isAuthorizationLostFailure() || isConfirmedRemoval()
