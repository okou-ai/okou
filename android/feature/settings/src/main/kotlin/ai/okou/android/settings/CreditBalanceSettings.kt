package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAuthorizationLostFailure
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
    onSessionFailure: (Exception) -> Unit,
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

    private val visible: SettingsDestination?
        get() = mutable.value.destination

    private var inAdminMemberSection = false
    private var restoreJob: Job? = null
    private var restored = cache == null

    // A final failure also settles queued refreshes. Carry the dismissal at the latest request
    // through retries and any follow-up access check for that same refresh.
    private var usagePackDismissedOrder: Long? = null
    private var workspaceDismissedOrder: Long? = null
    private var orgMembersDismissedOrder: Long? = null
    private var billingRevision = 0L
    private var workspaceAccessRevision: Long? = null
    private var roleCheck: RoleCheck? = null
    private var workspaceDirectoryRequest: DirectoryRequest? = null
    private var directoryAccessRevision: Long? = null
    private var directoryRequest = DirectoryRequest.Members

    private enum class Reader {
        Balance,
        Directory,
    }

    // The first reader owns the membership lookup, including its scheduled retries.
    private class RoleCheck(val owner: Reader) {
        val outcome = CompletableDeferred<RoleResult>()
    }

    private sealed interface RoleResult {
        class Confirmed(val revision: Long) : RoleResult

        class Failed(val denied: Boolean) : RoleResult

        data object Cancelled : RoleResult
    }

    private enum class DirectoryRequest {
        Members,
        MembersWithConfirmedAccess,
        AccessOnly,
    }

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
        CoalescedRead(
            scope = scope,
            canRead = ::canReadWorkspaceCredits,
            onStart = {
                workspaceAccessRevision = null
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
                // A retry can consume a resync while the directory is still busy.
                if (workspaceAccessRevision != billingRevision) {
                    workspaceAccessRevision = null
                    if (!confirmWorkspaceCreditAccess(Reader.Balance)) return@CoalescedRead null
                    workspaceAccessRevision = billingRevision
                    val dismissedAtStart = workspaceDismissedOrder
                    val request = workspaceDirectoryRequest
                    workspaceDirectoryRequest = null
                    if (request == DirectoryRequest.Members) {
                        refreshOrgMembers(
                            dismissedAtStart,
                            DirectoryRequest.MembersWithConfirmedAccess,
                        )
                    }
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
            onFailure = { error, denied ->
                failRoleCheck(Reader.Balance, denied)
                failBalance(denied)
                val dismissedAtStart = workspaceDismissedOrder
                // Billing exhausted after the role check. A newer directory request still needs
                // its own access check, without restarting billing.
                val request = workspaceDirectoryRequest
                if (
                    request != null &&
                        workspaceAccessRevision != null &&
                        !error.isAuthorizationLostFailure()
                ) {
                    refreshOrgMembers(dismissedAtStart, request)
                }
            },
            onFinish = {
                releaseRoleCheck(Reader.Balance)
                workspaceDirectoryRequest = null
                mutable.update {
                    it.copy(workspaceCredits = it.workspaceCredits.withoutActiveRead())
                }
            },
            onSessionFailure = onSessionFailure,
        )

    private val orgMembersRead =
        CoalescedRead(
            scope = scope,
            canRead = ::canReadOrgMembers,
            onStart = {
                if (directoryRequest == DirectoryRequest.AccessOnly) return@CoalescedRead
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
            read = {
                // A retry can consume a new invalidation. Only the first attempt can
                // share the workspace balance's role check.
                directoryAccessRevision = null
                if (directoryRequest == DirectoryRequest.MembersWithConfirmedAccess) {
                    directoryRequest = DirectoryRequest.Members
                } else if (!confirmWorkspaceCreditAccess(Reader.Directory)) {
                    return@CoalescedRead null
                }
                if (directoryRequest == DirectoryRequest.AccessOnly) return@CoalescedRead null
                directoryAccessRevision = billingRevision
                service.orgMembers()
            },
            onSuccess = { members ->
                orgMembersSnapshots.put(Unit, members)
                mutable.update { it.copy(orgMembers = SettingsRead(members)) }
            },
            onFailure = { error, denied ->
                failRoleCheck(Reader.Directory, denied)
                if ((error as? ApiFailure.Http)?.status == 403) {
                    revokeAdminAccess()
                } else {
                    failDirectory(denied)
                    // A resync after dispatch invalidates the grant even if the directory has
                    // exhausted its own retries. Only the role check is still outstanding.
                    if (
                        directoryAccessRevision != null &&
                            directoryAccessRevision != billingRevision &&
                            workspaceAccessRevision != billingRevision &&
                            roleCheck == null &&
                            !error.isAuthorizationLostFailure()
                    ) {
                        // Let a queued balance refresh check the role with its remaining retries.
                        if (workspaceCreditsRead.running) {
                            workspaceDirectoryRequest = DirectoryRequest.AccessOnly
                        } else {
                            refreshOrgMembers(orgMembersDismissedOrder, DirectoryRequest.AccessOnly)
                        }
                    }
                }
            },
            onFinish = {
                releaseRoleCheck(Reader.Directory)
                mutable.update { it.copy(orgMembers = it.orgMembers.withoutActiveRead()) }
            },
            onSessionFailure = onSessionFailure,
        )

    fun visible(destination: SettingsDestination?) {
        if (visible == destination) return
        mutable.update { it.clearNotices(destination) }
        if (destination !in creditBalanceDestinations) usagePackRead.cancel()
        if (destination !in adminMemberDestinations) {
            if (destination != null) inAdminMemberSection = false
            orgMembersRead.cancel()
        } else if (!inAdminMemberSection) {
            inAdminMemberSection = true
            hydrateAdminMemoryCaches()
        }
        if (!restored && restoreJob == null && destination in creditBalanceDestinations) {
            startRestore()
        }
        refresh()
        // Join the directory before cancellation can resume and finish it on Main.immediate.
        if (destination != SettingsDestination.CreditBalance) workspaceCreditsRead.cancel()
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
        if (roleCheck?.outcome?.isCompleted == true) roleCheck = null
        // Both cards belong to the same refresh even when one must wait for an earlier read.
        val dismissedAtStart = mutable.value.dismissedOrder
        if (canReadUsagePack()) {
            usagePackDismissedOrder = dismissedAtStart
            usagePackRead.refresh()
        }
        if (billing) {
            billingRevision++
            // A running directory read can outlive the balance page. Queue its own follow-up
            // before a page change can cancel the workspace read.
            if (visible == SettingsDestination.CreditBalance && !orgMembersRead.running) {
                workspaceDirectoryRequest = DirectoryRequest.Members
            } else {
                refreshOrgMembers(dismissedAtStart)
            }
        }
        if (canReadWorkspaceCredits() && (billing || mutable.value.showWorkspaceCredits)) {
            workspaceDismissedOrder = dismissedAtStart
            workspaceCreditsRead.refresh()
        }
    }

    fun revokeAdminAccess() {
        workspaceCreditsRead.cancel()
        orgMembersRead.cancel()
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
        if (roleCheck?.outcome?.isCompleted == true) roleCheck = null
        // Page entry can use an in-flight role check to load a fresh directory.
        if (directoryRequest == DirectoryRequest.AccessOnly)
            directoryRequest = DirectoryRequest.Members
        val dismissedAtStart = mutable.value.dismissedOrder
        refreshUsagePack(dismissedAtStart)
        refreshWorkspaceCredits(dismissedAtStart)
        if (
            !orgMembersRead.running &&
                (visible == SettingsDestination.MemberCreditBalances ||
                    visible == SettingsDestination.CreditUsage)
        ) {
            refreshOrgMembers(dismissedAtStart)
        }
    }

    private fun refreshUsagePack(dismissedAtStart: Long?) {
        if (!canReadUsagePack() || usagePackRead.running) return
        usagePackDismissedOrder = dismissedAtStart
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
        if (!canReadWorkspaceCredits() || workspaceCreditsRead.running) return
        workspaceDirectoryRequest = if (orgMembersRead.running) null else DirectoryRequest.Members
        workspaceDismissedOrder = dismissedAtStart
        workspaceCreditsRead.join()
    }

    private fun refreshOrgMembers(
        dismissedAtStart: Long?,
        request: DirectoryRequest = DirectoryRequest.Members,
    ) {
        if (!canReadOrgMembers()) return
        directoryRequest = request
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

    // A late retry of the other read must see the same failure. Only a new request resets it.
    private fun failRoleCheck(reader: Reader, denied: Boolean) {
        val check = roleCheck ?: return
        if (check.owner == reader) check.outcome.complete(RoleResult.Failed(denied))
    }

    private fun releaseRoleCheck(reader: Reader) {
        val check = roleCheck ?: return
        if (check.owner != reader || check.outcome.isCompleted) return
        roleCheck = null
        check.outcome.complete(RoleResult.Cancelled)
    }

    private suspend fun confirmWorkspaceCreditAccess(reader: Reader): Boolean {
        val other = roleCheck
        if (other != null && other.owner != reader) {
            val outcome = other.outcome.await()
            if (!canReadOrgMembers()) return false
            // The queued invalidation may be newer than the grant that woke this reader.
            if (outcome is RoleResult.Confirmed && outcome.revision != billingRevision) return false
            // The data request has not dispatched yet, so it can serve the queued refresh too.
            val read = if (reader == Reader.Balance) workspaceCreditsRead else orgMembersRead
            read.takePending()
            when (outcome) {
                is RoleResult.Confirmed -> return mutable.value.showWorkspaceCredits
                is RoleResult.Failed -> {
                    if (reader == Reader.Balance) failBalance(outcome.denied)
                    else failDirectory(outcome.denied)
                    return false
                }
                // The member page takes over when leaving the balance page cancels the lookup.
                RoleResult.Cancelled -> Unit
            }
        }
        val check = roleCheck ?: RoleCheck(reader).also { roleCheck = it }
        val revision = billingRevision
        val dismissedAtStart =
            if (reader == Reader.Balance) workspaceDismissedOrder else orgMembersDismissedOrder
        val admin = readWorkspaceAdmin()
        currentCoroutineContext().ensureActive()
        if (!authorized()) return false
        // A billing change or resync queued a fresh check. An older grant cannot cover it.
        if (admin && revision != billingRevision) return false
        roleCheck = null
        publishWorkspaceRole(admin, dismissedAtStart)
        check.outcome.complete(RoleResult.Confirmed(revision))
        return admin
    }

    private fun publishWorkspaceRole(admin: Boolean, dismissedAtStart: Long?) {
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
            refreshUsagePack(dismissedAtStart)
        }
    }

    companion object {
        const val USAGE_PACK_CACHE_KEY = "usage-pack-v2"
        const val WORKSPACE_CREDITS_CACHE_KEY = "workspace-credits-v2"
    }
}
