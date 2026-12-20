package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.markContentReadStart
import ai.okou.android.state.SettingsDestination
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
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
    val refreshFailure: SettingsRefreshFailure? = null,
) {
    val showMemberCreditBalances: Boolean
        get() =
            showWorkspaceCredits && memberCredits.value != null && (orgMembers.value?.size ?: 0) > 1
}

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

    private var visible: SettingsDestination? = null
    private var inAdminMemberSection = false
    private var failureReportedForVisit = false

    private var restoreJob: Job? = null
    private var restored = cache == null
    private var usagePackRead: Job? = null
    private var usagePackRefreshRequested = false
    private var usagePackRevision = 0L
    private var workspaceCreditsRead: Job? = null
    private var workspaceCreditsRefreshRequested = false
    private var workspaceCreditsRevision = 0L
    private var orgMembersRead: Job? = null
    private var orgMembersRevision = 0L

    fun visible(destination: SettingsDestination?) {
        if (visible == destination) return
        visible = destination
        failureReportedForVisit = false
        mutable.update { if (it.refreshFailure != null) it.copy(refreshFailure = null) else it }
        if (destination !in creditBalanceDestinations) {
            cancelUsagePackRead()
            cancelWorkspaceCreditsRead()
        } else if (destination != SettingsDestination.CreditBalance) {
            cancelWorkspaceCreditsRead()
        }
        if (destination !in adminMemberDestinations) {
            if (destination != null) inAdminMemberSection = false
            cancelOrgMembersRead()
        } else if (!inAdminMemberSection) {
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
            if (it.refreshFailure === failure) it.copy(refreshFailure = null) else it
        }
    }

    fun evictSnapshots() {
        memberCreditsSnapshots.clear()
        orgMembersSnapshots.clear()
    }

    fun refreshOnBillingInvalidation() {
        if (!canReadPersisted()) return
        if (
            visible in creditBalanceDestinations &&
                usagePackRead?.isActive != true &&
                workspaceCreditsRead?.isActive != true
        ) {
            failureReportedForVisit = false
        }
        if (visible in creditBalanceDestinations) {
            refreshUsagePack(forceRefresh = true)
        }
        if (visible == SettingsDestination.CreditBalance) {
            refreshWorkspaceCredits(forceRefresh = true)
        }
    }

    fun revokeAdminAccess() {
        workspaceCreditsRefreshRequested = false
        workspaceCreditsRevision++
        orgMembersRevision++
        val retiringCredits = workspaceCreditsRead
        workspaceCreditsRead = null
        val retiringMembers = orgMembersRead
        orgMembersRead = null
        memberCreditsSnapshots.clear()
        orgMembersSnapshots.clear()
        cache?.save(
            identity,
            WORKSPACE_CREDITS_CACHE_KEY,
            WorkspaceCreditSummary.serializer(),
            null,
        )
        mutable.update {
            reconcileRefreshFailure(
                it.copy(
                    showWorkspaceCredits = false,
                    workspaceCredits = SettingsRead(),
                    memberCredits = SettingsRead(),
                    orgMembers = SettingsRead(),
                ),
            )
        }
        if (!hasVisibleRefreshFailure(mutable.value)) failureReportedForVisit = false
        onAdminAccessChanged(false)
        retiringCredits?.cancel()
        retiringMembers?.cancel()
    }

    fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        inAdminMemberSection = false
        usagePackRefreshRequested = false
        workspaceCreditsRefreshRequested = false
        usagePackRevision++
        workspaceCreditsRevision++
        orgMembersRevision++
        memberCreditsSnapshots.clear()
        orgMembersSnapshots.clear()
        val retiringRestore = restoreJob
        restoreJob = null
        val retiringPack = usagePackRead
        usagePackRead = null
        val retiringCredits = workspaceCreditsRead
        workspaceCreditsRead = null
        val retiringMembers = orgMembersRead
        orgMembersRead = null
        mutable.update { current ->
            val usagePack = current.usagePack.withoutActiveRead()
            val workspaceCredits = current.workspaceCredits.withoutActiveRead()
            val memberCredits = SettingsRead<List<UsagePackMemberCredits>>()
            val orgMembers = SettingsRead<List<WorkspaceMemberProfile>>()
            val next =
                if (
                    usagePack == current.usagePack &&
                        workspaceCredits == current.workspaceCredits &&
                        memberCredits == current.memberCredits &&
                        orgMembers == current.orgMembers
                ) {
                    current
                } else {
                    current.copy(
                        usagePack = usagePack,
                        workspaceCredits = workspaceCredits,
                        memberCredits = memberCredits,
                        orgMembers = orgMembers,
                    )
                }
            reconcileRefreshFailure(next)
        }
        retiringRestore?.cancel()
        retiringPack?.cancel()
        retiringCredits?.cancel()
        retiringMembers?.cancel()
    }

    private fun canReadPersisted() = restored && authorized()

    private fun hydrateAdminMemoryCaches() {
        val showAdmin = mutable.value.showWorkspaceCredits
        val freshMembers = if (showAdmin) orgMembersSnapshots.getFresh(Unit) else null
        val freshMemberCredits = if (showAdmin) memberCreditsSnapshots.getFresh(Unit) else null
        mutable.update { current ->
            val nextMembers =
                if (freshMembers != null) SettingsRead(freshMembers) else SettingsRead()
            val nextMemberCredits =
                if (freshMemberCredits != null) SettingsRead(freshMemberCredits) else SettingsRead()
            if (current.orgMembers == nextMembers && current.memberCredits == nextMemberCredits) {
                current
            } else {
                current.copy(orgMembers = nextMembers, memberCredits = nextMemberCredits)
            }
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
        if (canReadPersisted()) {
            if (visible in creditBalanceDestinations) {
                refreshUsagePack()
            }
            if (visible == SettingsDestination.CreditBalance) {
                refreshWorkspaceCredits()
            }
        }
        if (
            (visible == SettingsDestination.MemberCreditBalances ||
                visible == SettingsDestination.CreditUsage) && authorized()
        ) {
            refreshOrgMembers(skipAdminCheck = false)
        }
    }

    private fun refreshUsagePack(forceRefresh: Boolean = false) {
        if (!canReadPersisted() || visible !in creditBalanceDestinations) return
        if (usagePackRead?.isActive == true) {
            if (forceRefresh) usagePackRefreshRequested = true
            return
        }
        usagePackRefreshRequested = false
        val token = ++usagePackRevision
        val membersFreshOnStart = memberCreditsSnapshots.getFresh(Unit) != null
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    mutable.update { current ->
                        val pack = current.usagePack
                        val nextPack =
                            (if (pack.initialFailure) SettingsRead() else pack).copy(
                                refreshing = pack.value != null && pack.isStale(nowMillis()),
                                initialReadStartedAt =
                                    if (pack.value == null) markContentReadStart(clock) else null,
                            )
                        val nextMembers =
                            if (current.showWorkspaceCredits) {
                                val members = current.memberCredits
                                (if (members.initialFailure) SettingsRead() else members).copy(
                                    refreshing = members.value != null && !membersFreshOnStart,
                                    initialReadStartedAt =
                                        if (members.value == null) markContentReadStart(clock)
                                        else null,
                                )
                            } else SettingsRead()
                        current.copy(usagePack = nextPack, memberCredits = nextMembers)
                    }
                    val response =
                        readWithBoundedRetry({
                            canReadPersisted() &&
                                usagePackRevision == token &&
                                visible in creditBalanceDestinations
                        }) {
                            service.usagePackCredits()
                        }
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || usagePackRevision != token) return@launch
                    val readAt = nowMillis()
                    cache?.save(
                        identity,
                        USAGE_PACK_CACHE_KEY,
                        UsagePackCredits.serializer(),
                        ConfirmedSetting(response.personal, readAt),
                    )
                    val adminNow = mutable.value.showWorkspaceCredits
                    val nextMemberCredits: SettingsRead<List<UsagePackMemberCredits>> =
                        when {
                            !adminNow -> SettingsRead()
                            response.memberCredits != null -> {
                                memberCreditsSnapshots.put(Unit, response.memberCredits)
                                SettingsRead(response.memberCredits)
                            }
                            else -> {
                                memberCreditsSnapshots.clear()
                                SettingsRead(value = null, unavailable = true)
                            }
                        }
                    mutable.update { current ->
                        reconcileRefreshFailure(
                            current.copy(
                                usagePack = SettingsRead(response.personal, readAt = readAt),
                                memberCredits = nextMemberCredits,
                            ),
                        )
                    }
                    if (!hasVisibleRefreshFailure(mutable.value)) failureReportedForVisit = false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (usagePackRevision != token) return@launch
                    onSessionFailure(error)
                    if (!authorized()) return@launch
                    val denied = error.isAccessDeniedFailure()
                    if (denied) {
                        usagePackRefreshRequested = false
                        cache?.save(
                            identity,
                            USAGE_PACK_CACHE_KEY,
                            UsagePackCredits.serializer(),
                            null,
                        )
                        memberCreditsSnapshots.clear()
                    }
                    mutable.update { current ->
                        val packValue = current.usagePack.value.takeUnless { denied }
                        val membersValue =
                            current.memberCredits.value.takeUnless {
                                denied || !current.showWorkspaceCredits
                            }
                        reconcileRefreshFailure(
                            current.copy(
                                usagePack =
                                    SettingsRead(
                                        value = packValue,
                                        unavailable = true,
                                        readAt =
                                            current.usagePack.readAt.takeIf { packValue != null },
                                    ),
                                memberCredits =
                                    if (current.showWorkspaceCredits) {
                                        SettingsRead(value = membersValue, unavailable = true)
                                    } else SettingsRead(),
                            ),
                        )
                    }
                    val after = mutable.value
                    if (!hasVisibleRefreshFailure(after)) failureReportedForVisit = false
                    if (
                        (visible == SettingsDestination.CreditBalance &&
                            after.usagePack.value != null) || memberBalancesContentVisible(after)
                    ) {
                        reportRefreshFailure()
                    }
                } finally {
                    if (usagePackRead === currentCoroutineContext()[Job]) {
                        usagePackRead = null
                        mutable.update { current ->
                            val pack = current.usagePack.withoutActiveRead()
                            val members = current.memberCredits.withoutActiveRead()
                            if (pack == current.usagePack && members == current.memberCredits) {
                                current
                            } else {
                                current.copy(usagePack = pack, memberCredits = members)
                            }
                        }
                        val rerun =
                            currentCoroutineContext().isActive &&
                                usagePackRefreshRequested &&
                                canReadPersisted() &&
                                visible in creditBalanceDestinations
                        usagePackRefreshRequested = false
                        if (rerun) {
                            failureReportedForVisit = false
                            refreshUsagePack()
                        }
                    }
                }
            }
        usagePackRead = job
        job.start()
    }

    private fun refreshWorkspaceCredits(forceRefresh: Boolean = false) {
        if (!canReadPersisted() || visible != SettingsDestination.CreditBalance) return
        if (workspaceCreditsRead?.isActive == true) {
            if (forceRefresh) workspaceCreditsRefreshRequested = true
            return
        }
        workspaceCreditsRefreshRequested = false
        val token = ++workspaceCreditsRevision
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    mutable.update { current ->
                        val before = current.workspaceCredits
                        current.copy(
                            workspaceCredits =
                                (if (before.initialFailure) SettingsRead() else before).copy(
                                    refreshing =
                                        before.value != null && before.isStale(nowMillis()),
                                    initialReadStartedAt =
                                        if (before.value == null) markContentReadStart(clock)
                                        else null,
                                ),
                        )
                    }
                    var checkAccess: (suspend () -> Boolean)? = {
                        val admin = confirmWorkspaceCreditAccess()
                        if (admin && visible == SettingsDestination.CreditBalance) {
                            refreshOrgMembers(skipAdminCheck = true)
                        }
                        admin
                    }
                    val summary =
                        readWithBoundedRetry({
                            canReadPersisted() &&
                                workspaceCreditsRevision == token &&
                                visible == SettingsDestination.CreditBalance
                        }) {
                            if (checkAccess?.invoke() == false) return@readWithBoundedRetry null
                            // A billing retry can reuse the role confirmed for this visible
                            // refresh.
                            checkAccess = null
                            val billing = service.recoveryBilling()
                            WorkspaceCreditSummary(
                                credits = billing.credits,
                                creditBreakdown = billing.creditBreakdown,
                                tier = billing.tier,
                                autoRecharge = billing.autoRecharge,
                                creditGrants = billing.creditGrants,
                            )
                        } ?: return@launch
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || workspaceCreditsRevision != token) return@launch
                    val readAt = nowMillis()
                    mutable.update {
                        reconcileRefreshFailure(
                            it.copy(workspaceCredits = SettingsRead(summary, readAt = readAt)),
                        )
                    }
                    if (!hasVisibleRefreshFailure(mutable.value)) failureReportedForVisit = false
                    cache?.save(
                        identity,
                        WORKSPACE_CREDITS_CACHE_KEY,
                        WorkspaceCreditSummary.serializer(),
                        ConfirmedSetting(summary, readAt),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (workspaceCreditsRevision != token) return@launch
                    onSessionFailure(error)
                    if (!authorized()) return@launch
                    val denied = error.isAccessDeniedFailure()
                    if (denied) {
                        workspaceCreditsRefreshRequested = false
                        cache?.save(
                            identity,
                            WORKSPACE_CREDITS_CACHE_KEY,
                            WorkspaceCreditSummary.serializer(),
                            null,
                        )
                    }
                    mutable.update { current ->
                        val credits = current.workspaceCredits
                        val value = credits.value.takeUnless { denied }
                        reconcileRefreshFailure(
                            current.copy(
                                workspaceCredits =
                                    SettingsRead(
                                        value = value,
                                        unavailable = true,
                                        readAt = credits.readAt.takeIf { value != null },
                                    ),
                            ),
                        )
                    }
                    val after = mutable.value
                    if (!hasVisibleRefreshFailure(after)) failureReportedForVisit = false
                    if (after.showWorkspaceCredits && after.workspaceCredits.value != null) {
                        reportRefreshFailure()
                    }
                } finally {
                    if (workspaceCreditsRead === currentCoroutineContext()[Job]) {
                        workspaceCreditsRead = null
                        mutable.update { current ->
                            val credits = current.workspaceCredits.withoutActiveRead()
                            if (credits == current.workspaceCredits) current
                            else current.copy(workspaceCredits = credits)
                        }
                        val rerun =
                            currentCoroutineContext().isActive &&
                                workspaceCreditsRefreshRequested &&
                                canReadPersisted() &&
                                visible == SettingsDestination.CreditBalance
                        workspaceCreditsRefreshRequested = false
                        if (rerun) {
                            failureReportedForVisit = false
                            refreshWorkspaceCredits()
                        }
                    }
                }
            }
        workspaceCreditsRead = job
        job.start()
    }

    private fun refreshOrgMembers(skipAdminCheck: Boolean) {
        if (!authorized() || visible !in adminMemberDestinations) return
        if (orgMembersRead?.isActive == true) return
        val fresh = orgMembersSnapshots.getFresh(Unit)
        if (
            fresh != null &&
                mutable.value.orgMembers.value == null &&
                mutable.value.showWorkspaceCredits
        ) {
            mutable.update { it.copy(orgMembers = SettingsRead(fresh)) }
        }
        val token = ++orgMembersRevision
        val freshOnStart = fresh != null
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    mutable.update { current ->
                        val before = current.orgMembers
                        if (!current.showWorkspaceCredits) current
                        else {
                            current.copy(
                                orgMembers =
                                    (if (before.initialFailure) SettingsRead() else before).copy(
                                        refreshing = before.value != null && !freshOnStart,
                                        initialReadStartedAt =
                                            if (before.value == null) markContentReadStart(clock)
                                            else null,
                                    ),
                            )
                        }
                    }
                    var checkAccess: (suspend () -> Boolean)? =
                        if (skipAdminCheck) null else ::confirmWorkspaceCreditAccess
                    val members =
                        readWithBoundedRetry({
                            authorized() &&
                                orgMembersRevision == token &&
                                visible in adminMemberDestinations
                        }) {
                            if (checkAccess?.invoke() == false) return@readWithBoundedRetry null
                            checkAccess = null
                            service.orgMembers()
                        } ?: return@launch
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || orgMembersRevision != token) return@launch
                    orgMembersSnapshots.put(Unit, members)
                    mutable.update {
                        reconcileRefreshFailure(it.copy(orgMembers = SettingsRead(members)))
                    }
                    if (!hasVisibleRefreshFailure(mutable.value)) failureReportedForVisit = false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || orgMembersRevision != token) return@launch
                    if (error is ApiFailure.Http && error.status == 403) {
                        revokeAdminAccess()
                        return@launch
                    }
                    onSessionFailure(error)
                    if (!authorized()) return@launch
                    val denied = error.isAccessDeniedFailure()
                    if (denied) orgMembersSnapshots.clear()
                    mutable.update { current ->
                        reconcileRefreshFailure(
                            current.copy(
                                orgMembers =
                                    SettingsRead(
                                        value = current.orgMembers.value.takeUnless { denied },
                                        unavailable = true,
                                        refreshing = false,
                                    ),
                            ),
                        )
                    }
                    val after = mutable.value
                    if (!hasVisibleRefreshFailure(after)) failureReportedForVisit = false
                    if (!denied && memberBalancesContentVisible(after)) {
                        reportRefreshFailure()
                    }
                } finally {
                    if (orgMembersRead === currentCoroutineContext()[Job]) {
                        orgMembersRead = null
                        mutable.update { current ->
                            val members = current.orgMembers.withoutActiveRead()
                            if (members == current.orgMembers) current
                            else current.copy(orgMembers = members)
                        }
                    }
                }
            }
        orgMembersRead = job
        job.start()
    }

    private suspend fun confirmWorkspaceCreditAccess(): Boolean {
        val admin = readWorkspaceAdmin()
        currentCoroutineContext().ensureActive()
        if (!authorized()) return false
        val current = mutable.value
        if (admin != current.showWorkspaceCredits) {
            if (!admin) {
                revokeAdminAccess()
            } else {
                val freshMembers = memberCreditsSnapshots.getFresh(Unit)
                mutable.update {
                    it.copy(
                        showWorkspaceCredits = true,
                        workspaceCredits =
                            SettingsRead(
                                initialReadStartedAt = it.workspaceCredits.initialReadStartedAt,
                            ),
                        memberCredits =
                            if (freshMembers != null) SettingsRead(freshMembers)
                            else SettingsRead(),
                    )
                }
                onAdminAccessChanged(true)
                if (
                    visible in creditBalanceDestinations &&
                        usagePackRead?.isActive != true &&
                        mutable.value.memberCredits.value == null
                ) {
                    refreshUsagePack()
                }
            }
        }
        return admin
    }

    private fun cancelUsagePackRead() {
        usagePackRefreshRequested = false
        usagePackRevision++
        usagePackRead?.cancel()
        usagePackRead = null
        mutable.update { current ->
            val pack = current.usagePack.withoutActiveRead()
            val members = current.memberCredits.withoutActiveRead()
            if (pack == current.usagePack && members == current.memberCredits) current
            else current.copy(usagePack = pack, memberCredits = members)
        }
    }

    private fun cancelWorkspaceCreditsRead() {
        workspaceCreditsRefreshRequested = false
        workspaceCreditsRevision++
        workspaceCreditsRead?.cancel()
        workspaceCreditsRead = null
        mutable.update { current ->
            val credits = current.workspaceCredits.withoutActiveRead()
            if (credits == current.workspaceCredits) current
            else current.copy(workspaceCredits = credits)
        }
    }

    private fun cancelOrgMembersRead() {
        orgMembersRevision++
        orgMembersRead?.cancel()
        orgMembersRead = null
        mutable.update { current ->
            val members = current.orgMembers.withoutActiveRead()
            if (members == current.orgMembers) current else current.copy(orgMembers = members)
        }
    }

    private fun hasVisibleRefreshFailure(state: CreditBalanceState): Boolean =
        when (visible) {
            SettingsDestination.CreditBalance ->
                (state.usagePack.value != null && state.usagePack.unavailable) ||
                    (state.showWorkspaceCredits &&
                        state.workspaceCredits.value != null &&
                        state.workspaceCredits.unavailable)
            SettingsDestination.MemberCreditBalances ->
                memberBalancesContentVisible(state) &&
                    (state.memberCredits.unavailable || state.orgMembers.unavailable)
            else -> false
        }

    private fun reconcileRefreshFailure(state: CreditBalanceState): CreditBalanceState =
        if (state.refreshFailure != null && !hasVisibleRefreshFailure(state)) {
            state.copy(refreshFailure = null)
        } else state

    private fun memberBalancesContentVisible(
        state: CreditBalanceState = mutable.value,
    ): Boolean =
        visible == SettingsDestination.MemberCreditBalances &&
            state.orgMembers.value != null &&
            state.memberCredits.value != null

    private fun reportRefreshFailure() {
        if (visible !in creditBalanceDestinations || failureReportedForVisit) return
        failureReportedForVisit = true
        mutable.update { it.copy(refreshFailure = SettingsRefreshFailure()) }
    }

    companion object {
        const val USAGE_PACK_CACHE_KEY = "usage-pack-v2"
        const val WORKSPACE_CREDITS_CACHE_KEY = "workspace-credits-v2"
    }
}
