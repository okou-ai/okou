package ai.okou.android.connectors

import ai.okou.android.FeedbackReceipt
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.isUnauthenticatedFailure
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ConnectorAccountKey(val target: ConnectorTarget, val connectionId: String)

data class PendingMemberPolicy(
    val choice: ConnectorAccountPolicyChoice,
    val projected: ConnectorMemberPolicy,
    val version: Long,
)

data class ConnectorPolicyFailure(
    val target: ConnectorTarget,
    val connectionId: String,
    val unconfirmed: Boolean,
)

data class ConnectorMemberPolicyState(
    val pendingPolicies: Map<ConnectorAccountKey, PendingMemberPolicy> = emptyMap(),
    val policyFailures: List<FeedbackReceipt<ConnectorPolicyFailure>> = emptyList(),
) {
    fun displayedPolicy(
        target: ConnectorTarget,
        connectionId: String,
        confirmed: ConnectorMemberPolicy?,
    ): ConnectorMemberPolicy? =
        pendingPolicies[ConnectorAccountKey(target, connectionId)]?.projected ?: confirmed

    fun withoutPolicyFailuresFor(
        target: ConnectorTarget,
        connectionId: String,
    ): List<FeedbackReceipt<ConnectorPolicyFailure>> {
        val retained = policyFailures.filterNot {
            it.value.target == target && it.value.connectionId == connectionId
        }
        return if (retained.size == policyFailures.size) policyFailures else retained
    }
}

/** Coordinates optimistic, coalesced workspace member access policy writes for connector detail. */
class ConnectorMemberPolicyStore(
    private val service: ConnectorService,
    private val scope: CoroutineScope,
    private val authorized: () -> Boolean,
    private val wallClock: Clock = Clock.System,
    private val onUnauthenticated: (Job?) -> Unit = {},
    private val onPolicySaved: (ConnectorTarget, String, ConnectorMemberPolicy) -> Unit =
        { _, _, _ ->
        },
    private val onPolicyAccountMissing: (ConnectorTarget, String) -> Unit = { _, _ -> },
    private val onPolicyInvalidated: (ConnectorTarget, String, Boolean) -> Unit = { _, _, _ -> },
    private val canReportPolicyFailure: (ConnectorTarget) -> Boolean = { true },
    private val onError: (Exception) -> Unit,
) {
    private val mutable = MutableStateFlow(ConnectorMemberPolicyState())
    val state = mutable.asStateFlow()
    private val policyJobs = mutableMapOf<ConnectorAccountKey, Job>()
    private var policyVersion = 0L

    fun cancelAccount(target: ConnectorTarget, connectionId: String) {
        val key = ConnectorAccountKey(target, connectionId)
        val retiring = policyJobs.remove(key)
        mutable.update { previous ->
            val pending = previous.pendingPolicies - key
            val failures = previous.withoutPolicyFailuresFor(target, connectionId)
            if (
                pending.size == previous.pendingPolicies.size &&
                    failures.size == previous.policyFailures.size
            ) {
                previous
            } else {
                previous.copy(pendingPolicies = pending, policyFailures = failures)
            }
        }
        retiring?.cancel()
    }

    fun cancelService(target: ConnectorTarget) {
        val retiring = detachPendingPoliciesFor(target)
        mutable.update { previous ->
            val pending = previous.pendingPolicies.filterKeys { it.target != target }
            val failures = previous.policyFailures.filterNot { it.value.target == target }
            if (
                pending.size == previous.pendingPolicies.size &&
                    failures.size == previous.policyFailures.size
            ) {
                previous
            } else {
                previous.copy(pendingPolicies = pending, policyFailures = failures)
            }
        }
        retiring.forEach(Job::cancel)
    }

    fun dismissPolicyFailure(receipt: FeedbackReceipt<ConnectorPolicyFailure>) {
        mutable.update { state ->
            if (receipt in state.policyFailures)
                state.copy(policyFailures = state.policyFailures - receipt)
            else state
        }
    }

    fun dismissPolicyFailures(predicate: (ConnectorPolicyFailure) -> Boolean) {
        mutable.update { state ->
            val retained = state.policyFailures.filterNot { predicate(it.value) }
            if (retained.size == state.policyFailures.size) state
            else state.copy(policyFailures = retained)
        }
    }

    fun savePolicy(
        target: ConnectorTarget,
        connectionId: String,
        policy: ConnectorAccountPolicyChoice,
        confirmedPolicy: ConnectorMemberPolicy? = null,
    ) {
        if (!authorized()) return
        val key = ConnectorAccountKey(target, connectionId)
        val current = mutable.value
        val existing = current.pendingPolicies[key]
        if (existing == null) {
            if (confirmedPolicy != null && confirmedPolicy.matchesPermanentChoice(policy)) return
        } else if (existing.choice == policy) {
            val updated =
                existing.copy(
                    projected =
                        if (policy.isTimedGrant()) policy.optimisticPolicy(wallClock.now())
                        else existing.projected,
                )
            mutable.update { state ->
                val failures = state.withoutPolicyFailuresFor(key.target, key.connectionId)
                val pendingChanged =
                    updated != existing && state.pendingPolicies[key]?.version == existing.version
                if (!pendingChanged && failures.size == state.policyFailures.size) state
                else
                    state.copy(
                        pendingPolicies =
                            if (pendingChanged) state.pendingPolicies + (key to updated)
                            else state.pendingPolicies,
                        policyFailures = failures,
                    )
            }
            return
        }
        val pending =
            PendingMemberPolicy(
                choice = policy,
                projected = policy.optimisticPolicy(wallClock.now()),
                version = ++policyVersion,
            )
        mutable.update { state ->
            state.copy(
                pendingPolicies = state.pendingPolicies + (key to pending),
                policyFailures = state.withoutPolicyFailuresFor(key.target, key.connectionId),
            )
        }
        if (policyJobs[key]?.isActive != true) {
            val job =
                scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        runPolicyWrites(key, confirmedPolicy)
                    } finally {
                        if (policyJobs[key] === coroutineContext[Job]) {
                            policyJobs.remove(key)
                            clearPendingPolicy(key)
                        }
                    }
                }
            policyJobs[key] = job
            job.start()
        }
    }

    private suspend fun runPolicyWrites(
        key: ConnectorAccountKey,
        initialConfirmed: ConnectorMemberPolicy?,
    ) {
        var baseline = initialConfirmed
        var hasUnresolvedWrite = false
        val callerJob = currentCoroutineContext()[Job]
        while (authorized()) {
            val attempted = mutable.value.pendingPolicies[key] ?: return
            val outcome =
                attemptCoalescedWrite(
                    canWrite = authorized,
                    isSuperseded = {
                        mutable.value.pendingPolicies[key]?.version != attempted.version
                    },
                    awaitSuperseded = {
                        mutable.first { it.pendingPolicies[key]?.version != attempted.version }
                    },
                    onError = { reportFailure(it, callerJob) },
                ) {
                    service.setAccountPolicy(key.target, key.connectionId, attempted.choice)
                }
            currentCoroutineContext().ensureActive()
            if (outcome == null || !authorized()) {
                clearPendingPolicy(key)
                return
            }
            when (outcome) {
                is CoalescedWriteAttempt.Confirmed -> {
                    baseline = outcome.value
                    hasUnresolvedWrite = false
                    onPolicySaved(key.target, key.connectionId, outcome.value)
                    val latest = mutable.value.pendingPolicies[key] ?: return
                    val settled =
                        latest.version == attempted.version ||
                            outcome.value.matchesPermanentChoice(latest.choice)
                    if (settled && tryClearPendingPolicy(key, latest.version)) return
                }
                CoalescedWriteAttempt.Superseded -> {
                    val latest = mutable.value.pendingPolicies[key] ?: return
                    val known = baseline
                    if (
                        !hasUnresolvedWrite &&
                            known != null &&
                            known.matchesPermanentChoice(latest.choice) &&
                            tryClearPendingPolicy(key, latest.version)
                    ) {
                        return
                    }
                }
                is CoalescedWriteAttempt.Rejected,
                is CoalescedWriteAttempt.Unresolved -> {
                    val error =
                        when (outcome) {
                            is CoalescedWriteAttempt.Rejected -> outcome.error
                            is CoalescedWriteAttempt.Unresolved -> outcome.error
                        }
                    val status = (error as? ApiFailure.Http)?.status
                    if (outcome is CoalescedWriteAttempt.Unresolved) hasUnresolvedWrite = true
                    handlePolicyWriteFailure(key.target, key.connectionId, error)
                    val latest = mutable.value.pendingPolicies[key] ?: return
                    val fatalAccessOrMissing = status == 404 || status == 403
                    if (!fatalAccessOrMissing && latest.version != attempted.version) {
                        val known = baseline
                        if (
                            !hasUnresolvedWrite &&
                                known != null &&
                                known.matchesPermanentChoice(latest.choice) &&
                                tryClearPendingPolicy(key, latest.version)
                        ) {
                            return
                        }
                        continue
                    }
                    if (
                        settleFailedPolicyWrite(
                            key,
                            latest,
                            fatalAccessOrMissing,
                            hasUnresolvedWrite,
                        )
                    )
                        return
                }
            }
        }
        clearPendingPolicy(key)
    }

    private fun clearPendingPolicy(key: ConnectorAccountKey) {
        mutable.update { state ->
            if (key in state.pendingPolicies)
                state.copy(pendingPolicies = state.pendingPolicies - key)
            else state
        }
    }

    private fun tryClearPendingPolicy(key: ConnectorAccountKey, version: Long): Boolean {
        while (true) {
            val state = mutable.value
            val current = state.pendingPolicies[key] ?: return true
            if (current.version != version) return false
            if (
                mutable.compareAndSet(
                    state,
                    state.copy(pendingPolicies = state.pendingPolicies - key),
                )
            )
                return true
        }
    }

    private fun settleFailedPolicyWrite(
        key: ConnectorAccountKey,
        latest: PendingMemberPolicy,
        fatalAccessOrMissing: Boolean,
        unconfirmed: Boolean,
    ): Boolean {
        while (true) {
            val state = mutable.value
            val currentPending = state.pendingPolicies[key]
            if (
                !fatalAccessOrMissing &&
                    currentPending != null &&
                    currentPending.version != latest.version
            ) {
                return false
            }
            val failure =
                if (authorized() && canReportPolicyFailure(key.target)) {
                    FeedbackReceipt(
                        ConnectorPolicyFailure(key.target, key.connectionId, unconfirmed),
                    )
                } else null
            val next =
                state.copy(
                    pendingPolicies = state.pendingPolicies - key,
                    policyFailures =
                        if (failure != null) state.policyFailures + failure
                        else state.policyFailures,
                )
            if (mutable.compareAndSet(state, next)) return true
        }
    }

    private fun detachPendingPoliciesFor(target: ConnectorTarget): List<Job> {
        val retiring = mutableListOf<Job>()
        val iterator = policyJobs.entries.iterator()
        while (iterator.hasNext()) {
            val (key, job) = iterator.next()
            if (key.target == target) {
                iterator.remove()
                retiring += job
            }
        }
        return retiring
    }

    private fun handlePolicyWriteFailure(
        target: ConnectorTarget,
        connectionId: String,
        error: Exception,
    ) {
        if (!authorized()) return
        val status = (error as? ApiFailure.Http)?.status
        if (status == 404) {
            onPolicyAccountMissing(target, connectionId)
            return
        }
        val mayHaveSaved = error.hasUncertainResponse()
        if (status != 403 && !mayHaveSaved) return
        onPolicyInvalidated(target, connectionId, mayHaveSaved)
    }

    fun clearAll(callerJob: Job? = null) {
        val cancelledPolicies = mutableSetOf<ConnectorAccountKey>()
        val retiring = mutableListOf<Job>()
        val iterator = policyJobs.entries.iterator()
        while (iterator.hasNext()) {
            val (key, job) = iterator.next()
            if (job !== callerJob) {
                iterator.remove()
                cancelledPolicies += key
                retiring += job
            }
        }
        mutable.update { previous ->
            val pendingPolicies =
                if (cancelledPolicies.isEmpty()) previous.pendingPolicies
                else previous.pendingPolicies - cancelledPolicies
            if (pendingPolicies == previous.pendingPolicies && previous.policyFailures.isEmpty()) {
                previous
            } else {
                previous.copy(pendingPolicies = pendingPolicies, policyFailures = emptyList())
            }
        }
        retiring.forEach(Job::cancel)
    }

    private fun reportFailure(error: Exception, callerJob: Job? = null) {
        if (error.isUnauthenticatedFailure()) {
            clearAll(callerJob)
            onUnauthenticated(callerJob)
        }
        onError(error)
    }
}

internal fun ConnectorAccountPolicyChoice.optimisticPolicy(
    now: Instant,
): ConnectorMemberPolicy =
    when (this) {
        ConnectorAccountPolicyChoice.AllowAlways ->
            ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = null)
        ConnectorAccountPolicyChoice.AllowHour ->
            ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = now + 1.hours)
        ConnectorAccountPolicyChoice.AllowDay ->
            ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = now + 24.hours)
        ConnectorAccountPolicyChoice.AllowWeek ->
            ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = now + 7.days)
        ConnectorAccountPolicyChoice.Deny ->
            ConnectorMemberPolicy(allowed = false, enabled = false, expiresAt = null)
    }

private fun ConnectorAccountPolicyChoice.isTimedGrant(): Boolean =
    when (this) {
        ConnectorAccountPolicyChoice.AllowHour,
        ConnectorAccountPolicyChoice.AllowDay,
        ConnectorAccountPolicyChoice.AllowWeek -> true
        ConnectorAccountPolicyChoice.AllowAlways,
        ConnectorAccountPolicyChoice.Deny -> false
    }

private fun ConnectorMemberPolicy.matchesPermanentChoice(
    choice: ConnectorAccountPolicyChoice,
): Boolean =
    when (choice) {
        ConnectorAccountPolicyChoice.AllowAlways -> enabled && expiresAt == null
        ConnectorAccountPolicyChoice.Deny -> !enabled && expiresAt == null
        ConnectorAccountPolicyChoice.AllowHour,
        ConnectorAccountPolicyChoice.AllowDay,
        ConnectorAccountPolicyChoice.AllowWeek -> false
    }
