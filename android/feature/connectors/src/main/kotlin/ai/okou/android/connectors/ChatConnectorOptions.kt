package ai.okou.android.connectors

import ai.okou.android.FeedbackReceipt
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.TimedMemorySnapshot
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedWriteAttempt
import ai.okou.android.api.attemptCoalescedWrite
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.api.generated.ConnectorOverviewItemAccountsItem
import ai.okou.android.api.isUnauthenticatedFailure
import ai.okou.android.freshestMemorySnapshotMark
import ai.okou.android.isFreshMemorySnapshot
import ai.okou.android.nextPaneFeedbackOrder
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

data class ChatConnectorSummary(
    val entry: ConnectorEntry,
    val accounts: List<ConnectorOverviewItemAccountsItem>,
    val hasPermissions: Boolean,
) {
    fun hasSameAccountDetails(previous: ChatConnectorSummary): Boolean =
        accounts.size == previous.accounts.size &&
            accounts.indices.all { index ->
                val account = accounts[index]
                previous.accounts[index].copy(enabled = account.enabled) == account
            }
}

data class ChatConnectorDetails(
    val accounts: ConnectorRead<List<ConnectorSavedAccount>> = ConnectorRead(),
    val policies: ConnectorRead<Map<String, ConnectorMemberPolicy>> = ConnectorRead(),
)

data class ConnectorAccountKey(val slug: String, val connectionId: String)

sealed interface ConnectorPolicyOrigin {
    val composerTargetKey: String?
        get() = (this as? Composer)?.targetKey

    data class Composer(val targetKey: String) : ConnectorPolicyOrigin

    data class Directory(val slug: String) : ConnectorPolicyOrigin
}

data class PendingMemberPolicy(
    val choice: ConnectorAccountPolicyRequestPolicy,
    val projected: ConnectorMemberPolicy,
    val origin: ConnectorPolicyOrigin,
    val version: Long,
)

data class ConnectorPolicyFailure(
    val origin: ConnectorPolicyOrigin,
    val slug: String,
    val connectionId: String,
)

data class ChatConnectorOptionsState(
    val overview: ConnectorRead<List<ChatConnectorSummary>> = ConnectorRead(),
    val details: Map<String, ChatConnectorDetails> = emptyMap(),
    val revision: Long = 0,
    val pendingPolicies: Map<ConnectorAccountKey, PendingMemberPolicy> = emptyMap(),
    val policyFailures: List<FeedbackReceipt<ConnectorPolicyFailure>> = emptyList(),
) {
    fun displayedPolicy(
        slug: String,
        connectionId: String,
        confirmed: ConnectorMemberPolicy?,
    ): ConnectorMemberPolicy? =
        pendingPolicies[ConnectorAccountKey(slug, connectionId)]?.projected ?: confirmed

    fun withoutPolicyFailuresFor(
        slug: String,
        connectionId: String,
    ): List<FeedbackReceipt<ConnectorPolicyFailure>> {
        val retained = policyFailures.filterNot {
            it.value.slug == slug && it.value.connectionId == connectionId
        }
        return if (retained.size == policyFailures.size) policyFailures else retained
    }
}

private const val RECENT_POLICY_LIMIT = 8

private class MemberPolicyRead(val accountIds: Set<String>, val job: Job)

/** All composers and connector details in the authorized workspace share these reads and writes. */
class ChatConnectorOptions(
    private val service: ConnectorService,
    private val scope: CoroutineScope,
    private val authorized: () -> Boolean,
    private val clock: TimeSource,
    private val wallClock: Clock = Clock.System,
    private val onOverviewAccessLost: () -> Unit = {},
    private val onServiceAccountsAccessLost: (String) -> Unit = {},
    private val onServicePoliciesAccessLost: (String) -> Unit = {},
    private val onUnauthenticated: (Job?) -> Unit = {},
    private val onPolicySaved: (String, String, ConnectorMemberPolicy) -> Unit = { _, _, _ -> },
    private val onPolicyAccountMissing: (String, String) -> Unit = { _, _ -> },
    private val onPolicyInvalidated: (String, String, Boolean) -> Unit = { _, _, _ -> },
    private val canReportPolicyFailure: (ConnectorPolicyOrigin) -> Boolean = { true },
    private val onError: (Exception) -> Unit,
) {
    private val mutable = MutableStateFlow(ChatConnectorOptionsState())
    val state = mutable.asStateFlow()
    private var overviewRequest: Job? = null
    private val accountRequests = mutableMapOf<String, Job>()
    private val policyRequests = mutableMapOf<String, MemberPolicyRead>()
    private val recentPolicies =
        TimedLruSnapshots<String, Map<String, TimedMemorySnapshot<ConnectorMemberPolicy?>>>(
            RECENT_POLICY_LIMIT,
            clock,
        )
    private val policyJobs = mutableMapOf<ConnectorAccountKey, Job>()
    private var policyVersion = 0L

    fun invalidate(slug: String, changedConnection: String? = null) =
        invalidateCache(slug, changedConnection, cancelPendingPolicy = true)

    private fun invalidateCache(
        slug: String,
        changedConnection: String?,
        cancelPendingPolicy: Boolean,
    ) {
        if (!authorized()) return
        changedConnection?.let { id ->
            forgetPolicy(slug, id)
            if (cancelPendingPolicy) {
                val key = ConnectorAccountKey(slug, id)
                policyJobs.remove(key)?.cancel()
            }
        }
        cancelDetails(slug)
        overviewRequest?.cancel()
        overviewRequest = null
        mutable.update { previous ->
            val pending =
                if (cancelPendingPolicy && changedConnection != null) {
                    previous.pendingPolicies - ConnectorAccountKey(slug, changedConnection)
                } else previous.pendingPolicies
            val failures =
                if (cancelPendingPolicy && changedConnection != null) {
                    previous.withoutPolicyFailuresFor(slug, changedConnection)
                } else previous.policyFailures
            previous.copy(
                overview = previous.overview.copy(confirmedAt = null),
                details = previous.details - slug,
                revision = previous.revision + 1,
                pendingPolicies = pending,
                policyFailures = failures,
            )
        }
    }

    fun discardOverviewAccess() {
        overviewRequest?.cancel()
        overviewRequest = null
        for (slug in
            (mutable.value.details.keys + accountRequests.keys + policyRequests.keys).toSet()) {
            cancelDetails(slug)
        }
        val retiringPolicies = detachAllPendingPolicies()
        recentPolicies.clear()
        mutable.update { previous ->
            if (
                previous.overview.data == null &&
                    previous.overview.failure == ConnectorReadFailure.Unavailable &&
                    previous.overview.confirmedAt == null &&
                    previous.details.isEmpty() &&
                    previous.pendingPolicies.isEmpty() &&
                    previous.policyFailures.isEmpty()
            ) {
                previous
            } else {
                previous.copy(
                    overview = ConnectorRead(failure = ConnectorReadFailure.Unavailable),
                    details = emptyMap(),
                    pendingPolicies = emptyMap(),
                    policyFailures = emptyList(),
                )
            }
        }
        retiringPolicies.forEach(Job::cancel)
    }

    fun discardServiceAccounts(slug: String) {
        cancelDetails(slug)
        recentPolicies.remove(slug)
        val retiringPolicies = detachPendingPoliciesFor(slug)
        mutable.update { previous ->
            val pending = previous.pendingPolicies.filterKeys { it.slug != slug }
            val failures = previous.policyFailures.filterNot { it.value.slug == slug }
            if (
                slug !in previous.details &&
                    pending.size == previous.pendingPolicies.size &&
                    failures.size == previous.policyFailures.size
            ) {
                previous
            } else {
                previous.copy(
                    details = previous.details - slug,
                    revision = previous.revision + 1,
                    pendingPolicies = pending,
                    policyFailures = failures,
                )
            }
        }
        retiringPolicies.forEach(Job::cancel)
    }

    fun showOverview(opening: Boolean) {
        if (!authorized()) return
        val snapshot = mutable.value
        val previous = snapshot.overview
        val visible = if (opening) previous.forEntry() else previous.confirmed()
        if (visible != previous) mutable.update { it.copy(overview = visible) }
        if (visible.confirmedAt.isFreshMemorySnapshot() || overviewRequest?.isActive == true) return
        val request =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val callerJob = coroutineContext.job
                    withConnectorReadClock<List<ChatConnectorSummary>>(
                        clock,
                        update = { transform ->
                            mutable.update { current ->
                                current.copy(overview = transform(current.overview))
                            }
                        },
                    ) {
                        readOverview(previous.data, callerJob)
                    }
                } finally {
                    if (overviewRequest === coroutineContext.job) overviewRequest = null
                }
            }
        overviewRequest = request
        request.start()
    }

    private suspend fun readOverview(previous: List<ChatConnectorSummary>?, callerJob: Job) {
        retryConnectorRead(
            read = { service.chatOverview() },
            canRead = authorized,
            onError = { reportFailure(it, callerJob) },
            publish = { next ->
                val unavailable = next.failure == ConnectorReadFailure.Unavailable
                val retiringPolicies = if (unavailable) detachAllPendingPolicies() else emptyList()
                mutable.update { snapshot ->
                    val details =
                        if (next.data != null || unavailable) {
                            reconcileDetails(snapshot, previous, next.data.orEmpty())
                        } else snapshot.details
                    snapshot.copy(
                        overview = next.cached().retaining(snapshot.overview),
                        details = details,
                        pendingPolicies = if (unavailable) emptyMap() else snapshot.pendingPolicies,
                        policyFailures = if (unavailable) emptyList() else snapshot.policyFailures,
                    )
                }
                retiringPolicies.forEach(Job::cancel)
                if (unavailable) onOverviewAccessLost()
            },
        )
    }

    private fun reconcileDetails(
        snapshot: ChatConnectorOptionsState,
        previous: List<ChatConnectorSummary>?,
        next: List<ChatConnectorSummary>,
    ): Map<String, ChatConnectorDetails> {
        val incoming = next.associateBy { it.entry.slug }
        val old = (snapshot.overview.data ?: previous).orEmpty().associateBy { it.entry.slug }
        retainOverviewPolicies(incoming)
        val retained = snapshot.details.toMutableMap()
        for (slug in snapshot.details.keys + accountRequests.keys + policyRequests.keys) {
            val summary = incoming[slug]
            val before = old[slug]
            if (summary != null && summary.accounts == before?.accounts) continue
            if (summary == null || before == null || !summary.hasSameAccountDetails(before)) {
                cancelDetails(slug)
                retained.remove(slug)
            } else {
                // The account metadata stays valid when only the member policy changes.
                cancelPolicyRead(slug)
                val detail = retained[slug] ?: continue
                retained[slug] = withCachedPolicies(summary, detail.accounts)
            }
        }
        return retained
    }

    fun showAccounts(slug: String, opening: Boolean) {
        if (!authorized()) return
        val snapshot = mutable.value
        val summary = snapshot.overview.data?.find { it.entry.slug == slug } ?: return
        val previous = snapshot.details[slug] ?: ChatConnectorDetails()
        val visible =
            if (opening) withCachedPolicies(summary, previous.accounts.forEntry()) else previous
        if (visible != previous) updateDetails(slug) { visible }
        // Account reads filter against the overview's connection IDs.
        if (snapshot.overview.confirmedAt == null) return
        if (visible.accounts.confirmedAt.isFreshMemorySnapshot()) {
            showPolicies(slug)
            return
        }
        if (accountRequests[slug]?.isActive == true) return
        if (visible.accounts.failureRound != null)
            updateDetails(slug) { it.copy(accounts = it.accounts.confirmed()) }
        val request =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val callerJob = coroutineContext.job
                    withConnectorReadClock<List<ConnectorSavedAccount>>(
                        clock,
                        update = { transform ->
                            updateDetails(slug) { it.copy(accounts = transform(it.accounts)) }
                        },
                    ) {
                        retryConnectorRead(
                            read = { service.chatAccounts(summary) },
                            canRead = authorized,
                            onError = { reportFailure(it, callerJob) },
                            publish = { next ->
                                val accounts = next.cached()
                                val unavailable = next.failure == ConnectorReadFailure.Unavailable
                                val retiringPolicies =
                                    if (unavailable) {
                                        recentPolicies.remove(slug)
                                        cancelPolicyRead(slug)
                                        detachPendingPoliciesFor(slug)
                                    } else emptyList()
                                mutable.update { snapshot ->
                                    val current = snapshot.details[slug] ?: ChatConnectorDetails()
                                    val policies =
                                        when {
                                            unavailable -> ConnectorRead()
                                            next.data != null ->
                                                cachedPolicies(
                                                    slug,
                                                    next.data.map { it.id },
                                                )
                                            else -> current.policies
                                        }
                                    val updatedDetail =
                                        current.copy(
                                            accounts = accounts.retaining(current.accounts),
                                            policies = policies,
                                        )
                                    val details =
                                        if (updatedDetail != current)
                                            snapshot.details + (slug to updatedDetail)
                                        else snapshot.details
                                    val pending =
                                        if (unavailable)
                                            snapshot.pendingPolicies.filterKeys { it.slug != slug }
                                        else snapshot.pendingPolicies
                                    val failures =
                                        if (unavailable)
                                            snapshot.policyFailures.filterNot {
                                                it.value.slug == slug
                                            }
                                        else snapshot.policyFailures
                                    if (
                                        details === snapshot.details &&
                                            pending.size == snapshot.pendingPolicies.size &&
                                            failures.size == snapshot.policyFailures.size
                                    ) {
                                        snapshot
                                    } else {
                                        snapshot.copy(
                                            details = details,
                                            pendingPolicies = pending,
                                            policyFailures = failures,
                                        )
                                    }
                                }
                                retiringPolicies.forEach(Job::cancel)
                                if (unavailable) onServiceAccountsAccessLost(slug)
                            },
                        )
                    }
                    showPolicies(slug)
                } finally {
                    if (accountRequests[slug] === coroutineContext.job) accountRequests.remove(slug)
                }
            }
        accountRequests[slug] = request
        request.start()
    }

    private fun showPolicies(slug: String) {
        if (!authorized()) return
        val details = mutable.value.details[slug] ?: return
        val accounts = details.accounts.data ?: return
        val inFlight = policyRequests[slug]?.takeIf { it.job.isActive }
        if (inFlight != null) {
            if (accounts.all { it.id in inFlight.accountIds }) return
            // A newly observed account may be absent from the older policy response.
            cancelPolicyRead(slug)
        }
        if (
            accounts.isEmpty() ||
                details.policies.confirmedAt.isFreshMemorySnapshot() ||
                details.policies.failure == ConnectorReadFailure.Unavailable
        )
            return
        val ids = accounts.mapTo(HashSet()) { it.id }
        val request =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val callerJob = coroutineContext.job
                    withConnectorReadClock<Map<String, ConnectorMemberPolicy>>(
                        clock,
                        update = { transform ->
                            mutable.update { snapshot ->
                                val current = snapshot.details[slug] ?: return@update snapshot
                                val next = current.copy(policies = transform(current.policies))
                                if (next != current)
                                    snapshot.copy(details = snapshot.details + (slug to next))
                                else snapshot
                            }
                        },
                    ) {
                        retryConnectorRead(
                            read = { service.accountPolicies(slug) },
                            canRead = authorized,
                            onError = { reportFailure(it, callerJob) },
                            publish = { publishPolicies(slug, ids, it.cached()) },
                        )
                    }
                } finally {
                    if (policyRequests[slug]?.job === coroutineContext.job)
                        policyRequests.remove(slug)
                }
            }
        policyRequests[slug] = MemberPolicyRead(ids, request)
        request.start()
    }

    private fun publishPolicies(
        slug: String,
        requestedIds: Set<String>,
        read: ConnectorRead<Map<String, ConnectorMemberPolicy>>,
    ) {
        if (read.failure == ConnectorReadFailure.Unavailable) {
            evictServicePolicies(slug)
            onServicePoliciesAccessLost(slug)
            return
        }
        val current = mutable.value.details[slug]?.accounts?.data
        val ids = current?.map { it.id } ?: requestedIds
        val values = read.data
        if (values != null) {
            val confirmedAt = checkNotNull(read.confirmedAt)
            putRecentPolicies(
                slug,
                ids.associateWith { TimedMemorySnapshot(values[it], confirmedAt) },
            )
            if (current == null) return
        }
        mutable.update { snapshot ->
            val existing = snapshot.details[slug] ?: return@update snapshot
            val policies =
                if (values == null) read.retaining(existing.policies)
                else read.copy(data = values.filterKeys(ids.toSet()::contains))
            snapshot.copy(details = snapshot.details + (slug to existing.copy(policies = policies)))
        }
    }

    fun discardServicePolicies(slug: String) {
        cancelPolicyRead(slug)
        evictServicePolicies(slug)
    }

    private fun evictServicePolicies(slug: String) {
        recentPolicies.remove(slug)
        val retiring = detachPendingPoliciesFor(slug)
        mutable.update { snapshot ->
            val detail = snapshot.details[slug]
            val details =
                if (detail == null) snapshot.details
                else {
                    val denied =
                        ConnectorRead<Map<String, ConnectorMemberPolicy>>(
                            failure = ConnectorReadFailure.Unavailable,
                        )
                    snapshot.details + (slug to detail.copy(policies = denied))
                }
            snapshot.copy(
                details = details,
                pendingPolicies = snapshot.pendingPolicies.filterKeys { it.slug != slug },
                policyFailures = snapshot.policyFailures.filterNot { it.value.slug == slug },
            )
        }
        retiring.forEach(Job::cancel)
    }

    private fun withCachedPolicies(
        summary: ChatConnectorSummary,
        accounts: ConnectorRead<List<ConnectorSavedAccount>>,
    ): ChatConnectorDetails {
        val ids = accounts.data?.map { it.id } ?: summary.accounts.map { it.connectionId }
        return ChatConnectorDetails(accounts, cachedPolicies(summary.entry.slug, ids))
    }

    private fun cachedPolicies(
        slug: String,
        ids: List<String>,
    ): ConnectorRead<Map<String, ConnectorMemberPolicy>> {
        val saved = recentPolicies.getFresh(slug) ?: return ConnectorRead()
        val fresh = ids.mapNotNull { id -> saved[id]?.forEntry()?.let { id to it } }
        val values = fresh.mapNotNull { (id, policy) -> policy.value?.let { id to it } }.toMap()
        val confirmedAt =
            fresh
                .takeIf { it.size == ids.size }
                ?.maxByOrNull { it.second.confirmedAt.elapsedNow() }
                ?.second
                ?.confirmedAt
        return ConnectorRead(
            data = values.takeIf { it.isNotEmpty() || confirmedAt != null },
            confirmedAt = confirmedAt,
        )
    }

    private fun retainOverviewPolicies(incoming: Map<String, ChatConnectorSummary>) {
        recentPolicies.retainEntries { slug, snapshot ->
            val accounts = incoming[slug]?.accounts.orEmpty().associateBy { it.connectionId }
            val retained =
                snapshot.value.filter { (id, policy) ->
                    val account = accounts[id]
                    val memberPolicy = policy.value
                    account != null &&
                        policy.isFresh() &&
                        (memberPolicy == null || memberPolicy.enabled == account.enabled)
                }
            val freshest = freshestMemorySnapshotMark(retained.values.map { it.confirmedAt })
            freshest?.let { TimedMemorySnapshot(retained, it) }
        }
    }

    private fun forgetPolicy(slug: String, connectionId: String) {
        val saved = recentPolicies.getFresh(slug) ?: return
        putRecentPolicies(slug, saved - connectionId)
    }

    private fun putRecentPolicies(
        slug: String,
        policies: Map<String, TimedMemorySnapshot<ConnectorMemberPolicy?>>,
    ) {
        val fresh = policies.filterValues { it.isFresh() }
        val freshest = freshestMemorySnapshotMark(fresh.values.map { it.confirmedAt })
        if (freshest == null) recentPolicies.remove(slug)
        else recentPolicies.putSnapshot(slug, TimedMemorySnapshot(fresh, freshest))
    }

    private fun cancelDetails(slug: String) {
        accountRequests.remove(slug)?.cancel()
        cancelPolicyRead(slug)
    }

    private fun cancelPolicyRead(slug: String) {
        policyRequests.remove(slug)?.job?.cancel()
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

    fun handOffPolicyOrigin(fromTargetKey: String, toTargetKey: String) {
        if (fromTargetKey == toTargetKey) return
        val from = ConnectorPolicyOrigin.Composer(fromTargetKey)
        val to = ConnectorPolicyOrigin.Composer(toTargetKey)
        while (true) {
            val state = mutable.value
            val hasPending = state.pendingPolicies.values.any { it.origin == from }
            val hasFailures = state.policyFailures.any { it.value.origin == from }
            if (!hasPending && !hasFailures) return
            val pending =
                if (!hasPending) state.pendingPolicies
                else
                    state.pendingPolicies.mapValues { (_, entry) ->
                        if (entry.origin == from) entry.copy(origin = to) else entry
                    }
            val failures =
                if (!hasFailures) state.policyFailures
                else
                    state.policyFailures.map { receipt ->
                        if (receipt.value.origin == from) {
                            FeedbackReceipt(receipt.value.copy(origin = to))
                        } else receipt
                    }
            if (
                mutable.compareAndSet(
                    state,
                    state.copy(pendingPolicies = pending, policyFailures = failures),
                )
            ) {
                return
            }
        }
    }

    fun savePolicy(
        targetKey: String,
        slug: String,
        connectionId: String,
        policy: ConnectorAccountPolicyRequestPolicy,
    ) {
        if (!authorized()) return
        val state = mutable.value
        val details = state.details[slug] ?: return
        val accounts = details.accounts.data ?: return
        if (accounts.none { it.id == connectionId }) return
        val key = ConnectorAccountKey(slug, connectionId)
        val confirmed = details.policies.data?.get(connectionId)
        if (confirmed == null && key !in state.pendingPolicies) return
        enqueuePolicySave(
            key = key,
            choice = policy,
            origin = ConnectorPolicyOrigin.Composer(targetKey),
            confirmed = confirmed,
        )
    }

    fun saveDirectoryPolicy(
        slug: String,
        connectionId: String,
        policy: ConnectorAccountPolicyRequestPolicy,
        confirmedPolicy: ConnectorMemberPolicy? = null,
    ) {
        if (!authorized()) return
        val key = ConnectorAccountKey(slug, connectionId)
        val confirmed =
            confirmedPolicy ?: mutable.value.details[slug]?.policies?.data?.get(connectionId)
        enqueuePolicySave(
            key = key,
            choice = policy,
            origin = ConnectorPolicyOrigin.Directory(slug),
            confirmed = confirmed,
        )
    }

    private fun enqueuePolicySave(
        key: ConnectorAccountKey,
        choice: ConnectorAccountPolicyRequestPolicy,
        origin: ConnectorPolicyOrigin,
        confirmed: ConnectorMemberPolicy?,
    ) {
        val current = mutable.value
        val existing = current.pendingPolicies[key]
        if (existing == null) {
            if (confirmed != null && confirmed.matchesPermanentChoice(choice)) return
        } else if (existing.choice == choice) {
            val updated =
                existing.copy(
                    projected =
                        if (choice.isTimedGrant()) choice.optimisticPolicy(wallClock.now())
                        else existing.projected,
                    origin = origin,
                )
            mutable.update { state ->
                val failures = state.withoutPolicyFailuresFor(key.slug, key.connectionId)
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
                choice = choice,
                projected = choice.optimisticPolicy(wallClock.now()),
                origin = origin,
                version = ++policyVersion,
            )
        mutable.update { state ->
            state.copy(
                pendingPolicies = state.pendingPolicies + (key to pending),
                policyFailures = state.withoutPolicyFailuresFor(key.slug, key.connectionId),
            )
        }
        if (policyJobs[key]?.isActive != true) {
            val job =
                scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        runPolicyWrites(key, confirmed)
                    } finally {
                        if (policyJobs[key] === coroutineContext.job) policyJobs.remove(key)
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
                    isDefinitivelyRejected = {
                        !it.hasUncertainResponse() || it.connectionFailed()
                    },
                ) {
                    service.setAccountPolicy(key.slug, key.connectionId, attempted.choice)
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
                    applyPolicyReceipt(key.slug, key.connectionId, outcome.value)
                    onPolicySaved(key.slug, key.connectionId, outcome.value)
                    val latest = mutable.value.pendingPolicies[key] ?: return
                    val settled =
                        latest.version == attempted.version ||
                            outcome.value.matchesPermanentChoice(latest.choice)
                    if (settled && tryClearPendingPolicy(key, latest.version)) return
                }
                CoalescedWriteAttempt.Superseded -> {
                    val latest = mutable.value.pendingPolicies[key] ?: return
                    val known = confirmedPolicyFor(key, baseline)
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
                    handlePolicyWriteFailure(key.slug, key.connectionId, error)
                    val latest = mutable.value.pendingPolicies[key] ?: return
                    val fatalAccessOrMissing = status == 404 || status == 403
                    if (!fatalAccessOrMissing && latest.version != attempted.version) {
                        val known = confirmedPolicyFor(key, baseline)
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
                    if (settleFailedPolicyWrite(key, latest, fatalAccessOrMissing)) return
                }
            }
        }
        clearPendingPolicy(key)
    }

    private fun confirmedPolicyFor(
        key: ConnectorAccountKey,
        baseline: ConnectorMemberPolicy?,
    ): ConnectorMemberPolicy? =
        mutable.value.details[key.slug]?.policies?.data?.get(key.connectionId) ?: baseline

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
            val resolvedOrigin = currentPending?.origin ?: latest.origin
            val failure =
                if (authorized() && canReportPolicyFailure(resolvedOrigin)) {
                    FeedbackReceipt(
                        ConnectorPolicyFailure(resolvedOrigin, key.slug, key.connectionId),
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

    private fun detachAllPendingPolicies(): List<Job> =
        policyJobs.values.toList().also { policyJobs.clear() }

    private fun detachPendingPoliciesFor(slug: String): List<Job> {
        val retiring = mutableListOf<Job>()
        val iterator = policyJobs.entries.iterator()
        while (iterator.hasNext()) {
            val (key, job) = iterator.next()
            if (key.slug == slug) {
                iterator.remove()
                retiring += job
            }
        }
        return retiring
    }

    private fun handlePolicyWriteFailure(slug: String, connectionId: String, error: Exception) {
        if (!authorized()) return
        val status = (error as? ApiFailure.Http)?.status
        if (status == 404) {
            invalidateCache(slug, connectionId, cancelPendingPolicy = false)
            onPolicyAccountMissing(slug, connectionId)
            return
        }
        val mayHaveSaved = error.hasUncertainResponse() && !error.connectionFailed()
        if (status != 403 && !mayHaveSaved) return
        val refreshOverview = mayHaveSaved && overviewRequest?.isActive == true
        if (refreshOverview) overviewRequest?.cancel()
        val interrupted = policyRequests[slug]?.job?.isActive == true
        cancelPolicyRead(slug)
        forgetPolicy(slug, connectionId)
        mutable.update { state ->
            val detail = state.details[slug] ?: return@update state
            val policies =
                detail.policies.copy(
                    data = detail.policies.data?.minus(connectionId),
                    confirmedAt = null,
                    failure =
                        detail.policies.failure.takeUnless {
                            mayHaveSaved && it == ConnectorReadFailure.Unavailable
                        },
                )
            state.copy(
                details = state.details + (slug to detail.copy(policies = policies)),
                // An open picker observes this revision and reads just the missing policy data.
                revision = if (mayHaveSaved) state.revision + 1 else state.revision,
            )
        }
        onPolicyInvalidated(slug, connectionId, mayHaveSaved)
        if (refreshOverview) showOverview(opening = false)
        if (interrupted) showPolicies(slug)
    }

    private fun applyPolicyReceipt(
        slug: String,
        connectionId: String,
        value: ConnectorMemberPolicy,
    ) {
        // An overview already in flight may still report the pre-save effective access.
        val refreshOverview = overviewRequest?.isActive == true
        if (refreshOverview) overviewRequest?.cancel()
        val interrupted = policyRequests[slug]?.job?.isActive == true
        cancelPolicyRead(slug)
        putRecentPolicies(
            slug,
            recentPolicies.getFresh(slug).orEmpty() +
                (connectionId to TimedMemorySnapshot(value, clock.markNow())),
        )
        mutable.update { snapshot ->
            val overview = snapshot.overview
            val summaries =
                overview.data?.map { summary ->
                    if (summary.entry.slug != slug) summary
                    else
                        summary.copy(
                            accounts =
                                summary.accounts.map {
                                    if (it.connectionId == connectionId)
                                        it.copy(enabled = value.enabled)
                                    else it
                                },
                        )
                }
            val detail = snapshot.details[slug]
            val details =
                if (detail?.accounts?.data?.any { it.id == connectionId } == true) {
                    val policies =
                        detail.policies.copy(
                            data = detail.policies.data.orEmpty() + (connectionId to value),
                            failure =
                                detail.policies.failure.takeUnless {
                                    it == ConnectorReadFailure.Unavailable
                                },
                        )
                    snapshot.details + (slug to detail.copy(policies = policies))
                } else snapshot.details
            snapshot.copy(overview = overview.copy(data = summaries), details = details)
        }
        if (refreshOverview) showOverview(opening = false)
        if (interrupted) showPolicies(slug)
    }

    private fun updateDetails(
        slug: String,
        update: (ChatConnectorDetails) -> ChatConnectorDetails,
    ) {
        mutable.update { snapshot ->
            val current = snapshot.details[slug] ?: ChatConnectorDetails()
            val next = update(current)
            if (next != current) snapshot.copy(details = snapshot.details + (slug to next))
            else snapshot
        }
    }

    internal fun evictCachedSnapshots(callerJob: Job? = null) {
        if (overviewRequest != null && overviewRequest !== callerJob) {
            overviewRequest?.cancel()
            overviewRequest = null
        }
        val accountIterator = accountRequests.entries.iterator()
        while (accountIterator.hasNext()) {
            val (_, job) = accountIterator.next()
            if (job !== callerJob) {
                accountIterator.remove()
                job.cancel()
            }
        }
        val policyIterator = policyRequests.entries.iterator()
        while (policyIterator.hasNext()) {
            val (_, read) = policyIterator.next()
            if (read.job !== callerJob) {
                policyIterator.remove()
                read.job.cancel()
            }
        }
        val cancelledPolicies = mutableSetOf<ConnectorAccountKey>()
        val policyWriteIterator = policyJobs.entries.iterator()
        while (policyWriteIterator.hasNext()) {
            val (key, job) = policyWriteIterator.next()
            if (job !== callerJob) {
                policyWriteIterator.remove()
                cancelledPolicies += key
                job.cancel()
            }
        }
        recentPolicies.clear()
        mutable.update { previous ->
            val keepOverviewStart = callerJob != null && overviewRequest === callerJob
            val overview =
                ConnectorRead<List<ChatConnectorSummary>>(
                    startedAt = previous.overview.startedAt.takeIf { keepOverviewStart },
                )
            val details =
                previous.details.mapValues { (slug, detail) ->
                    val keepAccountStart = callerJob != null && accountRequests[slug] === callerJob
                    val keepPolicyStart =
                        callerJob != null && policyRequests[slug]?.job === callerJob
                    detail.copy(
                        accounts =
                            ConnectorRead(
                                startedAt = detail.accounts.startedAt.takeIf { keepAccountStart },
                            ),
                        policies =
                            ConnectorRead(
                                startedAt = detail.policies.startedAt.takeIf { keepPolicyStart },
                            ),
                    )
                }
            val pendingPolicies =
                if (cancelledPolicies.isEmpty()) previous.pendingPolicies
                else previous.pendingPolicies - cancelledPolicies
            if (
                previous.overview == overview &&
                    details == previous.details &&
                    pendingPolicies == previous.pendingPolicies &&
                    previous.policyFailures.isEmpty()
            ) {
                previous
            } else {
                previous.copy(
                    overview = overview,
                    details = details,
                    pendingPolicies = pendingPolicies,
                    policyFailures = emptyList(),
                )
            }
        }
    }

    private fun reportFailure(error: Exception, callerJob: Job? = null) {
        if (error.isUnauthenticatedFailure()) {
            evictCachedSnapshots(callerJob)
            onUnauthenticated(callerJob)
        }
        onError(error)
    }

    private fun <T> ConnectorRead<T>.cached() =
        when {
            data != null -> copy(confirmedAt = clock.markNow())
            failure == ConnectorReadFailure.Unavailable -> this
            else -> copy(failureRound = nextPaneFeedbackOrder())
        }
}

internal fun ConnectorAccountPolicyRequestPolicy.optimisticPolicy(
    now: Instant,
): ConnectorMemberPolicy =
    when (this) {
        ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS ->
            ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = null)
        ConnectorAccountPolicyRequestPolicy.ALLOW_1H ->
            ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = now + 1.hours)
        ConnectorAccountPolicyRequestPolicy.ALLOW_24H ->
            ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = now + 24.hours)
        ConnectorAccountPolicyRequestPolicy.ALLOW_7D ->
            ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = now + 7.days)
        ConnectorAccountPolicyRequestPolicy.DENY ->
            ConnectorMemberPolicy(allowed = false, enabled = false, expiresAt = null)
    }

private fun ConnectorAccountPolicyRequestPolicy.isTimedGrant(): Boolean =
    when (this) {
        ConnectorAccountPolicyRequestPolicy.ALLOW_1H,
        ConnectorAccountPolicyRequestPolicy.ALLOW_24H,
        ConnectorAccountPolicyRequestPolicy.ALLOW_7D -> true
        ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS,
        ConnectorAccountPolicyRequestPolicy.DENY -> false
    }

private fun ConnectorMemberPolicy.matchesPermanentChoice(
    choice: ConnectorAccountPolicyRequestPolicy,
): Boolean =
    when (choice) {
        ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS -> enabled && expiresAt == null
        ConnectorAccountPolicyRequestPolicy.DENY -> !enabled && expiresAt == null
        ConnectorAccountPolicyRequestPolicy.ALLOW_1H,
        ConnectorAccountPolicyRequestPolicy.ALLOW_24H,
        ConnectorAccountPolicyRequestPolicy.ALLOW_7D -> false
    }
