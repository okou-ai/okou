package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.boundedRetryDelayMillis
import ai.okou.android.api.finiteReadRetryDelays
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.rerunWhileRetriesRemain
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.state.SettingsDestination
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

private val creditBalanceDestinations =
    setOf(
        SettingsDestination.CreditBalance,
        SettingsDestination.MemberCreditBalances,
    )

private val adminMemberDestinations =
    setOf(
        SettingsDestination.CreditBalance,
        SettingsDestination.MemberCreditBalances,
        SettingsDestination.CreditUsage,
    )

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class WorkspaceCreditSummary(
    val credits: Double,
    val creditBreakdown: List<WorkspaceCreditBreakdownItem>,
    val tier: String = "",
    val autoRecharge: WorkspaceAutoRechargeSummary? = null,
    val creditGrants: List<WorkspaceCreditGrant> = emptyList(),
)

data class CreditBalanceState(
    val usagePack: SettingsRead<UsagePackCredits> = SettingsRead(),
    val workspaceCredits: SettingsRead<WorkspaceCreditSummary> = SettingsRead(),
    val memberCredits: SettingsRead<List<UsagePackMemberCredits>> = SettingsRead(),
    val orgMembers: SettingsRead<List<WorkspaceMemberProfile>> = SettingsRead(),
    val showWorkspaceCredits: Boolean = false,
    val destination: SettingsDestination? = null,
    internal val dismissedOrder: Long? = null,
) {
    val showMemberCreditBalances: Boolean
        get() =
            showWorkspaceCredits && memberCredits.value != null && (orgMembers.value?.size ?: 0) > 1

    private val memberContentVisible: Boolean
        get() = memberCredits.value != null && orgMembers.value != null

    // Both reads on a page share one receipt until the last failed read recovers.
    val refreshFailure: SettingsRefreshFailure?
        get() =
            when (destination) {
                SettingsDestination.CreditBalance ->
                    usagePack.refreshFailure
                        ?: workspaceCredits.refreshFailure.takeIf { showWorkspaceCredits }
                SettingsDestination.MemberCreditBalances ->
                    if (memberContentVisible)
                        memberCredits.refreshFailure ?: orgMembers.refreshFailure
                    else null
                else -> null
            }

    // A dismissal covers all reads requested so far, including coalesced work.
    private fun notice(dismissedAtStart: Long?) =
        if (dismissedOrder != null && dismissedOrder != dismissedAtStart) null
        else refreshFailure ?: SettingsRefreshFailure()

    internal fun balanceNotice(dismissedAtStart: Long?) =
        if (destination == SettingsDestination.CreditBalance) notice(dismissedAtStart) else null

    internal fun memberNotice(dismissedAtStart: Long?) =
        if (destination == SettingsDestination.MemberCreditBalances && memberContentVisible)
            notice(dismissedAtStart)
        else null

    internal fun clearNotices(destination: SettingsDestination?, dismissedOrder: Long? = null) =
        copy(
            destination = destination,
            dismissedOrder = dismissedOrder,
            usagePack = usagePack.clearNotice(),
            workspaceCredits = workspaceCredits.clearNotice(),
            memberCredits = memberCredits.clearNotice(),
            orgMembers = orgMembers.clearNotice(),
        )
}

private fun <T> SettingsRead<T>.clearNotice(): SettingsRead<T> =
    if (refreshFailure != null) copy(refreshFailure = null) else this

/**
 * Owns Credit balance, admin Member balances, and the shared 10-minute admin member directory for
 * one authorized workspace session. Personal [UsagePackCredits] and admin [WorkspaceCreditSummary]
 * persist to disk; admin [memberCredits] and [orgMembers] stay strictly in memory.
 */
class CreditBalanceSettings(
    private val scope: CoroutineScope,
    private val service: CreditBalanceService,
    private val identity: WorkspaceIdentity,
    initialWorkspaceAdmin: Boolean,
    private val readWorkspaceAdmin: suspend () -> Boolean,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val onAdminAccessChanged: (Boolean) -> Unit,
    private val cache: WorkspaceSettingsCache? = null,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val clock: TimeSource = MemorySnapshotClock,
) {
    private val mutable =
        MutableStateFlow(CreditBalanceState(showWorkspaceCredits = initialWorkspaceAdmin))
    val state = mutable.asStateFlow()

    private val memberCreditsSnapshots =
        TimedLruSnapshots<Unit, List<UsagePackMemberCredits>>(capacity = 1, clock = clock)
    private val orgMembersSnapshots =
        TimedLruSnapshots<Unit, List<WorkspaceMemberProfile>>(capacity = 1, clock = clock)

    private var foreground = true
    private val visible: SettingsDestination?
        get() = mutable.value.destination.takeIf { foreground }

    private var inAdminMemberSection = false
    private var restoreJob: Job? = null
    private var restored = cache == null

    // A final failure also settles queued refreshes. Carry the dismissal at the latest request
    // through retries and any follow-up access check for that same refresh.
    private var usagePackDismissedOrder: Long? = null
    private var workspaceDismissedOrder: Long? = null
    private var orgMembersDismissedOrder: Long? = null
    private var billingRevision = 0L
    private var membersRequested = false
    private var roleCheck: RoleCheck? = null

    private val usagePackRead =
        CoalescedRead(
            scope = scope,
            canRead = ::canReadUsagePack,
            onStart = {
                val membersStale = memberCreditsSnapshots.getFresh(Unit) == null
                mutable.update { current ->
                    current.copy(
                        usagePack =
                            current.usagePack.startingRead(
                                clock,
                                current.usagePack.isStale(nowMillis()),
                                keepFailure = true,
                            ),
                        memberCredits =
                            if (current.showWorkspaceCredits)
                                current.memberCredits.startingRead(
                                    clock,
                                    membersStale,
                                    keepFailure = true,
                                )
                            else SettingsRead(),
                    )
                }
            },
            read = service::usagePackCredits,
            onSuccess = ::publishUsagePack,
            onFailure = { _, denied ->
                if (denied) {
                    saveUsagePack(null)
                    memberCreditsSnapshots.clear()
                }
                val dismissedAtStart = usagePackDismissedOrder
                val current = mutable.value
                val pack =
                    current.usagePack.failedRead(denied) { current.balanceNotice(dismissedAtStart) }
                val members =
                    if (current.showWorkspaceCredits)
                        current.memberCredits.failedRead(denied) {
                            current.memberNotice(dismissedAtStart)
                        }
                    else SettingsRead()
                publishPackReads(pack, members)
            },
            onFinish = {
                mutable.update {
                    it.copy(
                        usagePack = it.usagePack.withoutActiveRead(),
                        memberCredits = it.memberCredits.withoutActiveRead(),
                    )
                }
            },
            onSessionFailure = onSessionFailure,
        )

    private val workspaceCreditsRead =
        adminRead(
            canRead = ::canReadWorkspaceCredits,
            onStart = {
                mutable.update { current ->
                    val credits = current.workspaceCredits
                    current.copy(
                        workspaceCredits =
                            credits.startingRead(
                                clock,
                                credits.isStale(nowMillis()),
                                keepFailure = true,
                            ),
                    )
                }
            },
            read = {
                if (membersRequested) {
                    membersRequested = false
                    refreshOrgMembers(workspaceDismissedOrder)
                }
                service.recoveryBilling()
            },
            onSuccess = { billing ->
                val summary =
                    WorkspaceCreditSummary(
                        credits = billing.credits,
                        creditBreakdown = billing.creditBreakdown,
                        tier = billing.tier,
                        autoRecharge = billing.autoRecharge,
                        creditGrants = billing.creditGrants,
                    )
                val readAt = nowMillis()
                mutable.update {
                    it.copy(workspaceCredits = SettingsRead(summary, readAt = readAt))
                }
                saveWorkspaceCredits(ConfirmedSetting(summary, readAt))
            },
            onFailure = { error, invalidated ->
                failBalance(error.isAccessDeniedFailure())
                // A billing denial settles this read. A newer membership change still applies.
                if (invalidated) recheckAfterBillingFailure()
            },
            onFinish = {
                membersRequested = false
                mutable.update {
                    it.copy(workspaceCredits = it.workspaceCredits.withoutActiveRead())
                }
            },
        )

    private val orgMembersRead =
        adminRead(
            canRead = ::canReadOrgMembers,
            recheckOnRetry = true,
            onStart = {
                val fresh = orgMembersSnapshots.getFresh(Unit)
                mutable.update { current ->
                    if (!current.showWorkspaceCredits) current
                    else {
                        val members =
                            if (fresh != null && current.orgMembers.value == null)
                                SettingsRead(fresh)
                            else current.orgMembers
                        current.copy(
                            orgMembers =
                                members.startingRead(clock, fresh == null, keepFailure = true),
                        )
                    }
                }
            },
            read = service::orgMembers,
            onSuccess = { members ->
                orgMembersSnapshots.put(Unit, members)
                mutable.update { it.copy(orgMembers = SettingsRead(members)) }
            },
            onFailure = { error, invalidated ->
                if ((error as? ApiFailure.Http)?.status == 403) {
                    revokeAdminAccess()
                } else {
                    failDirectory(error.isAccessDeniedFailure())
                    if (invalidated) recheckAfterDirectoryFailure()
                }
            },
            onFinish = {
                mutable.update { it.copy(orgMembers = it.orgMembers.withoutActiveRead()) }
            },
        )

    fun visible(destination: SettingsDestination?, foreground: Boolean = true) {
        val changedPage = mutable.value.destination != destination
        if (!changedPage && this.foreground == foreground) return
        this.foreground = foreground
        if (changedPage) mutable.update { it.clearNotices(destination) }
        if (destination !in creditBalanceDestinations) usagePackRead.cancel()
        if (destination != SettingsDestination.CreditBalance) workspaceCreditsRead.cancel()
        if (destination !in adminMemberDestinations) {
            if (destination != null) inAdminMemberSection = false
            orgMembersRead.cancel()
            cancelRoleCheck()
            return
        }
        if (!authorized()) {
            synchronizeAfterSessionFailure()
            return
        }
        if (!foreground) {
            // Retain the wait, never a grant issued before the pause.
            billingRevision++
            usagePackRead.pause()
            val check = roleCheck
            check?.reader?.pause()
            if (check?.holds(workspaceCreditsRead) != true) workspaceCreditsRead.pause()
            if (check?.holds(orgMembersRead) != true) orgMembersRead.pause()
            return
        }
        if (!inAdminMemberSection) {
            inAdminMemberSection = true
            hydrateAdminMemoryCaches()
        }
        if (!restored && restoreJob == null && destination in creditBalanceDestinations) {
            startRestore()
        }
        refresh()
    }

    fun leaveSettings() {
        inAdminMemberSection = false
        visible(null)
    }

    fun dismissRefreshFailure(failure: SettingsRefreshFailure) {
        mutable.update {
            if (it.refreshFailure === failure) it.clearNotices(it.destination, failure.order)
            else it
        }
    }

    fun evictSnapshots() {
        memberCreditsSnapshots.clear()
        orgMembersSnapshots.clear()
    }

    fun refreshOnCreditInvalidation(billing: Boolean) {
        // Both cards belong to the same refresh even when one must wait for an earlier read.
        val dismissedAtStart = mutable.value.dismissedOrder
        if (canReadUsagePack()) {
            usagePackDismissedOrder = dismissedAtStart
            usagePackRead.refresh()
        }

        // Keep the directory's last role check until a new admin read needs one.
        val refreshBalance =
            canReadWorkspaceCredits() && (billing || mutable.value.showWorkspaceCredits)
        if (!billing && !refreshBalance) return

        if (roleCheck?.result?.isCompleted == true) roleCheck = null
        if (billing) {
            billingRevision++
            // A running directory read can outlive the balance page. Queue its own follow-up
            // before a page change can cancel the workspace read.
            if (visible == SettingsDestination.CreditBalance && !orgMembersRead.running) {
                membersRequested = true
            } else {
                refreshOrgMembers(dismissedAtStart)
            }
        }
        if (refreshBalance) {
            workspaceDismissedOrder = dismissedAtStart
            workspaceCreditsRead.refresh()
        }
    }

    fun revokeAdminAccess() {
        workspaceCreditsRead.cancel()
        orgMembersRead.cancel()
        cancelRoleCheck()
        evictSnapshots()
        saveWorkspaceCredits(null)
        mutable.update {
            it.copy(
                showWorkspaceCredits = false,
                workspaceCredits = SettingsRead(),
                memberCredits = SettingsRead(),
                orgMembers = SettingsRead(),
            )
        }
        onAdminAccessChanged(false)
    }

    fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        inAdminMemberSection = false
        restoreJob?.cancel()
        restoreJob = null
        usagePackRead.cancel()
        workspaceCreditsRead.cancel()
        orgMembersRead.cancel()
        cancelRoleCheck()
        evictSnapshots()
        mutable.update {
            it.copy(
                usagePack = it.usagePack.copy(refreshFailure = null),
                workspaceCredits = it.workspaceCredits.copy(refreshFailure = null),
                memberCredits = SettingsRead(),
                orgMembers = SettingsRead(),
            )
        }
    }

    private fun canReadPersisted() = restored && authorized()

    private fun canReadUsagePack() = visible in creditBalanceDestinations && canReadPersisted()

    private fun canReadWorkspaceCredits() =
        visible == SettingsDestination.CreditBalance && canReadPersisted()

    private fun canReadOrgMembers() = visible in adminMemberDestinations && authorized()

    private fun hydrateAdminMemoryCaches() {
        val showAdmin = mutable.value.showWorkspaceCredits
        val freshMembers = if (showAdmin) orgMembersSnapshots.getFresh(Unit) else null
        val freshMemberCredits = if (showAdmin) memberCreditsSnapshots.getFresh(Unit) else null
        mutable.update { current ->
            val nextMembers =
                if (freshMembers != null) SettingsRead(freshMembers) else SettingsRead()
            val nextMemberCredits =
                if (freshMemberCredits != null) SettingsRead(freshMemberCredits) else SettingsRead()
            current.copy(orgMembers = nextMembers, memberCredits = nextMemberCredits)
        }
    }

    private fun startRestore() {
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val pack = restore(USAGE_PACK_CACHE_KEY, UsagePackCredits.serializer())
                    val credits =
                        if (mutable.value.showWorkspaceCredits) {
                            restore(
                                WORKSPACE_CREDITS_CACHE_KEY,
                                WorkspaceCreditSummary.serializer(),
                            )
                        } else SettingsRead()
                    if (!authorized()) return@launch
                    val showAdmin = mutable.value.showWorkspaceCredits
                    mutable.update {
                        it.copy(
                            usagePack = pack,
                            workspaceCredits = if (showAdmin) credits else SettingsRead(),
                        )
                    }
                    restored = true
                    refresh()
                } finally {
                    if (restoreJob === currentCoroutineContext()[Job]) restoreJob = null
                }
            }
        restoreJob = job
        job.start()
    }

    private suspend fun <T> restore(key: String, serializer: KSerializer<T>): SettingsRead<T> {
        val confirmed = cache?.load(identity, key, serializer) ?: return SettingsRead()
        return SettingsRead(confirmed.value, readAt = confirmed.readAt)
    }

    private fun refresh() {
        if (roleCheck?.result?.isCompleted == true) roleCheck = null
        val dismissedAtStart = mutable.value.dismissedOrder
        refreshUsagePack(dismissedAtStart)
        refreshWorkspaceCredits(dismissedAtStart)
        if (orgMembersRead.running) {
            orgMembersRead.join()
        } else if (
            visible == SettingsDestination.MemberCreditBalances ||
                visible == SettingsDestination.CreditUsage
        ) {
            refreshOrgMembers(dismissedAtStart)
        }
        roleCheck?.reader?.takeIf { it.running }?.join()
    }

    private fun refreshUsagePack(dismissedAtStart: Long?) {
        if (!canReadUsagePack()) return
        if (!usagePackRead.running) usagePackDismissedOrder = dismissedAtStart
        usagePackRead.join()
    }

    private fun publishUsagePack(response: UsagePackCreditsResponse) {
        val readAt = nowMillis()
        saveUsagePack(ConfirmedSetting(response.personal, readAt))
        val members = response.memberCredits
        val memberCredits: SettingsRead<List<UsagePackMemberCredits>> =
            when {
                !mutable.value.showWorkspaceCredits -> SettingsRead()
                members != null -> {
                    memberCreditsSnapshots.put(Unit, members)
                    SettingsRead(members)
                }
                else -> {
                    memberCreditsSnapshots.clear()
                    SettingsRead(unavailable = true)
                }
            }
        publishPackReads(SettingsRead(response.personal, readAt = readAt), memberCredits)
    }

    private fun publishPackReads(
        pack: SettingsRead<UsagePackCredits>,
        members: SettingsRead<List<UsagePackMemberCredits>>,
    ) {
        mutable.update {
            it.copy(
                usagePack = pack,
                memberCredits = members,
                // A missing member projection replaces the whole member page with an inline error.
                orgMembers =
                    if (members.value == null) it.orgMembers.clearNotice() else it.orgMembers,
            )
        }
    }

    private fun saveUsagePack(data: ConfirmedSetting<UsagePackCredits>?) {
        cache?.save(identity, USAGE_PACK_CACHE_KEY, UsagePackCredits.serializer(), data)
    }

    private fun saveWorkspaceCredits(data: ConfirmedSetting<WorkspaceCreditSummary>?) {
        cache?.save(
            identity,
            WORKSPACE_CREDITS_CACHE_KEY,
            WorkspaceCreditSummary.serializer(),
            data,
        )
    }

    private fun refreshWorkspaceCredits(dismissedAtStart: Long?) {
        if (!canReadWorkspaceCredits()) return
        membersRequested = !orgMembersRead.running
        if (!workspaceCreditsRead.running) workspaceDismissedOrder = dismissedAtStart
        workspaceCreditsRead.join()
    }

    private fun refreshOrgMembers(dismissedAtStart: Long?) {
        if (!canReadOrgMembers()) return
        orgMembersDismissedOrder = dismissedAtStart
        orgMembersRead.refresh()
    }

    private fun failBalance(denied: Boolean) {
        if (denied) saveWorkspaceCredits(null)
        mutable.update { current ->
            val failed =
                current.workspaceCredits.failedRead(denied) {
                    current.balanceNotice(workspaceDismissedOrder)
                }
            current.copy(workspaceCredits = failed)
        }
    }

    private fun failDirectory(denied: Boolean) {
        if (denied) orgMembersSnapshots.clear()
        mutable.update { current ->
            val failed =
                current.orgMembers.failedRead(denied) {
                    current.memberNotice(orgMembersDismissedOrder)
                }
            current.copy(orgMembers = failed)
        }
    }

    private fun recheckAfterBillingFailure() {
        // Billing exhausted, but an independent directory refresh can still use the new grant.
        if (membersRequested) refreshOrgMembers(workspaceDismissedOrder)
        else if (!orgMembersRead.running) checkRole()
    }

    private fun recheckAfterDirectoryFailure() {
        // A scheduled balance retry will check access at its original deadline. Otherwise
        // only the grant needs refreshing, even though the directory itself has settled.
        if (!workspaceCreditsRead.running) checkRole()
    }

    private fun <T : Any> adminRead(
        canRead: () -> Boolean,
        recheckOnRetry: Boolean = false,
        onStart: () -> Unit,
        read: suspend () -> T,
        onSuccess: (T) -> Unit,
        onFailure: (error: Exception, grantInvalidated: Boolean) -> Unit,
        onFinish: () -> Unit,
    ): CoalescedRead<T> {
        var grant: RoleCheck? = null
        var roleRetries = 0
        var dataRetries = 0
        lateinit var request: CoalescedRead<T>
        request =
            CoalescedRead(
                scope = scope,
                canRead = canRead,
                onStart = {
                    grant = null
                    roleRetries = 0
                    dataRetries = 0
                    onStart()
                },
                read = {
                    if (recheckOnRetry || grant?.revision != billingRevision) {
                        val spent = dataRetries + roleRetries
                        val check = checkRole(spent, previous = grant)
                        val error = check.await(request, spent)
                        currentCoroutineContext().ensureActive()
                        if (!canRead()) return@CoalescedRead null
                        // An exhausted lookup settles queued demand. Only a successful grant
                        // needs to be current before dispatching protected data.
                        if (error == null && check.revision != billingRevision)
                            return@CoalescedRead null
                        request.takePending()
                        if (error != null) {
                            onFailure(error, false)
                            return@CoalescedRead null
                        }
                        if (!mutable.value.showWorkspaceCredits) return@CoalescedRead null
                        grant = check
                        roleRetries += check.retries
                    }
                    read()
                },
                // The lookup and the protected read spend one bounded retry budget.
                retryDelay = { error, retries ->
                    dataRetries = retries + 1
                    error.boundedApiRetryDelayMillis(retries + roleRetries)
                },
                rerunPendingOnFailure = { remaining ->
                    rerunWhileRetriesRemain(remaining - roleRetries)
                },
                onSuccess = onSuccess,
                onFailure = { error, _ ->
                    val invalidated =
                        grant?.revision != billingRevision && !error.isWorkspaceSessionFailure()
                    onFailure(error, invalidated)
                },
                onSessionFailure = onSessionFailure,
                onFinish = {
                    grant = null
                    onFinish()
                },
            )
        return request
    }

    private fun cancelRoleCheck() {
        roleCheck?.reader?.cancel()
        roleCheck = null
    }

    // Directory retries revalidate their own grant. If a newer lookup already exists, join it
    // even if it has just settled so both readers observe the same result.
    private fun checkRole(spent: Int = 0, previous: RoleCheck? = null): RoleCheck {
        val current = roleCheck
        if (current != null && current !== previous) return current
        val check = RoleCheck(spent)
        roleCheck = check
        check.reader.join()
        return check
    }

    // This task belongs to the credit section. Switching pages can cancel a data read without
    // losing the membership retries or shortening a server-directed wait.
    private inner class RoleCheck(spent: Int) {
        var revision = billingRevision
            private set

        private val waiters = mutableSetOf<CoalescedRead<*>>()
        private val attempts = mutableListOf(CompletableDeferred<Exception?>())
        val retries
            get() = attempts.lastIndex

        val result
            get() = attempts.last()

        val reader =
            CoalescedRead(
                scope = scope,
                canRead = ::canReadOrgMembers,
                read = ::readCurrentRole,
                retryDelay = { error, index ->
                    // A resync during a failed lookup can use only the remaining attempts.
                    val invalidated =
                        revision != billingRevision && !error.isAuthorizationLostFailure()
                    if (invalidated || error.isTransientApiFailure()) {
                        boundedRetryDelayMillis(spent + index, error)?.also {
                            // A reader with fewer attempts left must settle on this failure.
                            val failed = result
                            attempts.add(CompletableDeferred())
                            failed.complete(error)
                        }
                    } else null
                },
                onSuccess = { admin ->
                    publishWorkspaceRole(admin)
                    result.complete(null)
                },
                onSessionFailure = onSessionFailure,
                onFailure = { error, denied ->
                    if (denied && !error.isWorkspaceSessionFailure()) revokeAdminAccess()
                    result.complete(error)
                },
                onFinish = { result.cancel() },
            )

        // Waiting for a shared role retry is part of the caller's original data budget.
        fun holds(request: CoalescedRead<*>) = reader.running && request in waiters

        suspend fun await(request: CoalescedRead<*>, spent: Int): Exception? {
            waiters += request
            try {
                val remaining = finiteReadRetryDelays.size - spent
                var index = 0
                while (true) {
                    val error = attempts[index].await()
                    if (index == remaining || index == retries) return error
                    index++
                }
            } finally {
                waiters -= request
            }
        }

        private suspend fun readCurrentRole(): Boolean {
            // A resync can invalidate a grant while the lookup is in flight.
            var admin: Boolean
            do {
                revision = billingRevision
                admin = readWorkspaceAdmin()
                currentCoroutineContext().ensureActive()
            } while (admin && revision != billingRevision && canReadOrgMembers())
            return admin
        }
    }

    private fun publishWorkspaceRole(admin: Boolean) {
        if (admin == mutable.value.showWorkspaceCredits) return
        if (!admin) {
            revokeAdminAccess()
            return
        }
        val freshMembers = memberCreditsSnapshots.getFresh(Unit)
        mutable.update {
            it.copy(
                showWorkspaceCredits = true,
                workspaceCredits =
                    SettingsRead(initialReadStartedAt = it.workspaceCredits.initialReadStartedAt),
                memberCredits =
                    if (freshMembers != null) SettingsRead(freshMembers) else SettingsRead(),
            )
        }
        onAdminAccessChanged(true)
        if (
            visible in creditBalanceDestinations &&
                !usagePackRead.running &&
                mutable.value.memberCredits.value == null
        ) {
            refreshUsagePack(usagePackDismissedOrder)
        }
    }

    companion object {
        const val USAGE_PACK_CACHE_KEY = "usage-pack-v2"
        const val WORKSPACE_CREDITS_CACHE_KEY = "workspace-credits-v2"
    }
}
