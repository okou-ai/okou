package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.api.generated.ConnectorOverviewItemAccountsItem
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.isFreshMemorySnapshot
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class ChatConnectorSummary(
    val entry: ConnectorEntry,
    val accounts: List<ConnectorOverviewItemAccountsItem>,
) {
    fun hasSameAccountDetails(previous: ChatConnectorSummary): Boolean =
        accounts.size == previous.accounts.size &&
            accounts.indices.all { index ->
                val account = accounts[index]
                previous.accounts[index].copy(enabled = account.enabled) == account
            }
}

internal data class ChatConnectorDetails(
    val accounts: ConnectorRead<List<ConnectorSavedAccount>> = ConnectorRead(),
    val policies: ConnectorRead<Map<String, ConnectorMemberPolicy>> = ConnectorRead(),
)

internal enum class ChatConnectorSavePhase {
    Saving,
    Failed,
}

internal data class ChatConnectorSave(
    val composerKey: String,
    val slug: String,
    val connectionId: String,
    val phase: ChatConnectorSavePhase,
) {
    val saving: Boolean
        get() = phase == ChatConnectorSavePhase.Saving
}

internal data class ChatConnectorOptionsState(
    val overview: ConnectorRead<List<ChatConnectorSummary>> = ConnectorRead(),
    val details: Map<String, ChatConnectorDetails> = emptyMap(),
    val revision: Long = 0,
    val policySave: ChatConnectorSave? = null,
)

private data class ConfirmedMemberPolicy(
    val value: ConnectorMemberPolicy?,
    val confirmedAt: TimeMark,
)

private class MemberPolicyRead(val accountIds: Set<String>, val job: Job)

/** All composers in the authorized workspace share these reads and policy receipts. */
internal class ChatConnectorOptions(
    private val service: ConnectorService,
    private val scope: CoroutineScope,
    private val authorized: () -> Boolean,
    private val clock: TimeSource,
    private val onPolicySaved: (String, String, ConnectorMemberPolicy) -> Unit = { _, _, _ -> },
    private val onError: (Exception) -> Unit,
) {
    private val mutable = MutableStateFlow(ChatConnectorOptionsState())
    val state = mutable.asStateFlow()
    private var overviewRequest: Job? = null
    private val accountRequests = mutableMapOf<String, Job>()
    private val policyRequests = mutableMapOf<String, MemberPolicyRead>()
    private val recentPolicies = mutableMapOf<String, Map<String, ConfirmedMemberPolicy>>()
    private val policyWrites = Mutex()
    private var readFailureRound = 0L

    fun invalidate(slug: String, changedConnection: String? = null) {
        if (!authorized()) return
        changedConnection?.let { forgetPolicy(slug, it) }
        cancelDetails(slug)
        overviewRequest?.cancel()
        overviewRequest = null
        val previous = mutable.value
        mutable.value =
            previous.copy(
                overview = previous.overview.copy(confirmedAt = null),
                details = previous.details - slug,
                revision = previous.revision + 1,
            )
    }

    fun discardServiceAccounts(slug: String) {
        cancelDetails(slug)
        recentPolicies.remove(slug)
        val previous = mutable.value
        if (slug in previous.details) {
            mutable.value =
                previous.copy(details = previous.details - slug, revision = previous.revision + 1)
        }
    }

    fun showOverview(opening: Boolean) {
        if (!authorized()) return
        val snapshot = mutable.value
        val previous = snapshot.overview
        val visible = if (opening) previous.forEntry() else previous.confirmed()
        if (visible != previous) mutable.value = snapshot.copy(overview = visible)
        if (visible.confirmedAt.isFreshMemorySnapshot() || overviewRequest?.isActive == true) return
        val request =
            scope.launch(start = CoroutineStart.LAZY) {
                withConnectorReadClock<List<ChatConnectorSummary>>(
                    clock,
                    update = { transform ->
                        val current = mutable.value
                        mutable.value = current.copy(overview = transform(current.overview))
                    },
                ) {
                    readOverview(previous.data)
                }
            }
        overviewRequest = request
        request.start()
    }

    private suspend fun readOverview(previous: List<ChatConnectorSummary>?) {
        retryConnectorRead(
            read = { service.chatOverview() },
            canRead = authorized,
            onError = onError,
            publish = { next ->
                val snapshot = mutable.value
                val details =
                    if (next.data != null || next.failure == ConnectorReadFailure.Unavailable) {
                        reconcileDetails(snapshot, previous, next.data.orEmpty())
                    } else snapshot.details
                mutable.value =
                    snapshot.copy(
                        overview = next.cached().retaining(snapshot.overview),
                        details = details,
                    )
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
        if (visible.accounts.data != null) {
            showPolicies(slug)
            return
        }
        if (accountRequests[slug]?.isActive == true) return
        if (visible.accounts.failureRound != null)
            updateDetails(slug) { it.copy(accounts = it.accounts.confirmed()) }
        val request =
            scope.launch(start = CoroutineStart.LAZY) {
                withConnectorReadClock<List<ConnectorSavedAccount>>(
                    clock,
                    update = { transform ->
                        updateDetails(slug) { it.copy(accounts = transform(it.accounts)) }
                    },
                ) {
                    retryConnectorRead(
                        read = { service.chatAccounts(summary) },
                        canRead = authorized,
                        onError = onError,
                        publish = { next ->
                            val accounts = next.cached()
                            if (next.failure == ConnectorReadFailure.Unavailable) {
                                recentPolicies.remove(slug)
                                cancelPolicyRead(slug)
                            }
                            updateDetails(slug) {
                                val policies =
                                    when {
                                        next.failure == ConnectorReadFailure.Unavailable ->
                                            ConnectorRead()
                                        next.data != null ->
                                            cachedPolicies(
                                                slug,
                                                next.data.map { it.id },
                                            )
                                        else -> it.policies
                                    }
                                it.copy(
                                    accounts = accounts.retaining(it.accounts),
                                    policies = policies,
                                )
                            }
                        },
                    )
                }
                showPolicies(slug)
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
        if (accounts.isEmpty() || details.policies.confirmedAt != null) return
        val ids = accounts.mapTo(HashSet()) { it.id }
        val request =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    retryConnectorRead(
                        read = { service.accountPolicies(slug) },
                        canRead = authorized,
                        onError = onError,
                        publish = { publishPolicies(slug, ids, it.cached()) },
                    )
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
        val current = mutable.value.details[slug]?.accounts?.data
        val ids = current?.map { it.id } ?: requestedIds
        val values = read.data
        if (values != null) {
            val confirmedAt = checkNotNull(read.confirmedAt)
            recentPolicies[slug] = ids.associateWith {
                ConfirmedMemberPolicy(values[it], confirmedAt)
            }
        } else if (read.failure == ConnectorReadFailure.Unavailable) {
            recentPolicies.remove(slug)
        }
        if (current != null) {
            updateDetails(slug) {
                val policies =
                    if (values == null) read.retaining(it.policies)
                    else read.copy(data = values.filterKeys(ids.toSet()::contains))
                it.copy(policies = policies)
            }
        }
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
        val saved = recentPolicies[slug] ?: return ConnectorRead()
        val fresh = ids.mapNotNull { id ->
            saved[id]?.takeIf { it.confirmedAt.isFreshMemorySnapshot() }?.let { id to it }
        }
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
        recentPolicies.entries.removeAll { entry ->
            val accounts = incoming[entry.key]?.accounts.orEmpty().associateBy { it.connectionId }
            val retained =
                entry.value.filter { (id, policy) ->
                    val account = accounts[id]
                    account != null &&
                        policy.confirmedAt.isFreshMemorySnapshot() &&
                        (policy.value == null || policy.value.enabled == account.enabled)
                }
            if (retained.isNotEmpty()) entry.setValue(retained)
            retained.isEmpty()
        }
    }

    private fun forgetPolicy(slug: String, connectionId: String) {
        val saved = recentPolicies[slug] ?: return
        val retained = saved - connectionId
        if (retained.isEmpty()) recentPolicies.remove(slug) else recentPolicies[slug] = retained
    }

    private fun cancelDetails(slug: String) {
        accountRequests.remove(slug)?.cancel()
        cancelPolicyRead(slug)
    }

    private fun cancelPolicyRead(slug: String) {
        policyRequests.remove(slug)?.job?.cancel()
    }

    fun dismissFailure() {
        val snapshot = mutable.value
        val save = snapshot.policySave ?: return
        if (save.saving) return
        mutable.value = snapshot.copy(policySave = null)
    }

    fun savePolicy(
        target: ComposerTarget,
        slug: String,
        connectionId: String,
        policy: ConnectorAccountPolicyRequestPolicy,
    ) {
        if (!authorized() || mutable.value.policySave?.saving == true) return
        val details = mutable.value.details[slug] ?: return
        val accounts = details.accounts.data ?: return
        if (details.policies.data?.containsKey(connectionId) != true) return
        if (accounts.none { it.id == connectionId }) return
        val saving =
            ChatConnectorSave(target.key, slug, connectionId, ChatConnectorSavePhase.Saving)
        mutable.value = mutable.value.copy(policySave = saving)
        scope.launch {
            try {
                updateMemberPolicy(slug, connectionId, policy)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                onError(error)
                if (authorized()) {
                    mutable.value =
                        mutable.value.copy(
                            policySave = saving.copy(phase = ChatConnectorSavePhase.Failed),
                        )
                }
                return@launch
            }
            if (authorized()) mutable.value = mutable.value.copy(policySave = null)
        }
    }

    // The directory can submit another change while a dismissed picker's save is pending.
    suspend fun updateMemberPolicy(
        slug: String,
        connectionId: String,
        policy: ConnectorAccountPolicyRequestPolicy,
    ) = policyWrites.withLock {
        if (!authorized()) return@withLock
        val saved =
            try {
                service.setAccountPolicy(slug, connectionId, policy)
            } catch (error: ApiFailure) {
                handlePolicyWriteFailure(slug, connectionId, error)
                throw error
            }
        if (!authorized()) return@withLock
        applyPolicyReceipt(slug, connectionId, saved)
        onPolicySaved(slug, connectionId, saved)
    }

    private fun handlePolicyWriteFailure(slug: String, connectionId: String, error: ApiFailure) {
        if (!authorized()) return
        val status = (error as? ApiFailure.Http)?.status
        if (status == 404) {
            invalidate(slug, connectionId)
            return
        }
        val mayHaveSaved = error.hasUncertainResponse() && !error.connectionFailed()
        if (status != 403 && !mayHaveSaved) return
        val interrupted = policyRequests[slug]?.job?.isActive == true
        cancelPolicyRead(slug)
        forgetPolicy(slug, connectionId)
        if (status == 403) {
            updateDetails(slug) {
                it.copy(
                    policies =
                        it.policies.copy(
                            data = it.policies.data?.minus(connectionId),
                            confirmedAt = null,
                        ),
                )
            }
        }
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
        recentPolicies[slug] =
            recentPolicies[slug].orEmpty() +
                (connectionId to ConfirmedMemberPolicy(value, clock.markNow()))
        val snapshot = mutable.value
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
                    )
                snapshot.details + (slug to detail.copy(policies = policies))
            } else snapshot.details
        mutable.value = snapshot.copy(overview = overview.copy(data = summaries), details = details)
        if (refreshOverview) showOverview(opening = false)
        if (interrupted) showPolicies(slug)
    }

    private fun updateDetails(
        slug: String,
        update: (ChatConnectorDetails) -> ChatConnectorDetails,
    ) {
        val snapshot = mutable.value
        val current = snapshot.details[slug] ?: ChatConnectorDetails()
        val next = update(current)
        if (next != current)
            mutable.value = snapshot.copy(details = snapshot.details + (slug to next))
    }

    private fun <T> ConnectorRead<T>.cached() =
        when {
            data != null -> copy(confirmedAt = clock.markNow())
            failure == ConnectorReadFailure.Unavailable -> this
            else -> copy(failureRound = ++readFailureRound)
        }
}
