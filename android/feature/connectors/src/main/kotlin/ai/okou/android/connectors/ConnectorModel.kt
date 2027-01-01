package ai.okou.android.connectors

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.RenameForm
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.TimedMemorySnapshot
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isUnauthenticatedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.chat.trimJsWhitespace
import ai.okou.android.freshestMemorySnapshotMark
import ai.okou.android.markContentReadStart
import ai.okou.android.renameForm
import ai.okou.android.state.ConnectorDirectoryScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl

private const val RECENT_READ_LIMIT = 8

private class ReceiptAccountReadSuperseded : CancellationException()

private class OverviewAttempt(private val earlierAccountList: Any?) {
    // Keep the selection with each update. The search query may change before the overview arrives.
    val updates = mutableMapOf<ConnectorTarget, ConnectorEntry?>()

    // Only the list already dispatched when this overview began can be older.
    fun supersedes(accountList: Any?): Boolean =
        accountList != null && accountList === earlierAccountList
}

internal fun cancelOtherJob(job: Job?, callerJob: Job?): Job? {
    if (job != null && job !== callerJob) {
        job.cancel()
        return null
    }
    return job
}

class ConnectorModel(
    private val service: ConnectorService,
    private val authorized: () -> Boolean,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val snapshotClock: TimeSource = MemorySnapshotClock,
    permissionInvalidations: Flow<Unit> = emptyFlow(),
    realtimeInvalidations: Flow<ConnectorRealtimeInvalidation> = emptyFlow(),
    private val onAccountChanged: ((target: ConnectorTarget, connectionId: String?) -> Unit)? =
        null,
    private val wallClock: Clock = Clock.System,
    private val sessionFailure: (Exception) -> Unit,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ConnectorUiState())
    val uiState = mutableState.asStateFlow()

    internal fun directoryChanged() {
        if (!authorized()) return
        val saved = service.directory.currentAccounts?.overview()
        val confirmed = mutableState.value.connected.isConfirmed
        mutableState.update { state ->
            val existing = state.connected
            if (existing.failure == ConnectorReadFailure.Unavailable) return@update state
            // An older sync cannot replace the other services still visible after a denial.
            if (saved == null && service.directory.current != null) return@update state
            val custom = existing.data.orEmpty().filterKeys { it is ConnectorTarget.Custom }
            val builtins =
                saved.orEmpty().mapValues { (key, entry) ->
                    entry.copy(entry = existing.data?.get(key)?.entry)
                }
            state.copy(
                connected =
                    existing.copy(
                        // A newly synced account may still need its service name.
                        confirmedAt =
                            existing.confirmedAt.takeUnless {
                                builtins.values.any { it.entry == null }
                            },
                        data =
                            (custom + builtins).takeUnless {
                                saved == null && it.isEmpty()
                            },
                    ),
            )
        }
        if (canLoad()) {
            if (confirmed) refreshDirectory(browse = false, custom = false)
            val target = mutableState.value.target
            if (target is ConnectorTarget.Builtin) refreshAccounts(target, invalidate = true)
        }
        permissions.invalidate()
    }

    private fun ConnectorRead<Map<ConnectorTarget, ConnectedService>>.forDirectoryEntry():
        ConnectorRead<Map<ConnectorTarget, ConnectedService>> {
        if (failure == ConnectorReadFailure.Unavailable) return this
        val live = forEntry()
        if (live.isConfirmed || !authorized()) return live
        return live.copy(data = service.directory.currentAccounts?.overview())
    }

    var renameEditor by mutableStateOf<ConnectorRenameEditor?>(null)
        private set

    private val recentMatches =
        TimedLruSnapshots<ConnectorBrowseFilter, ConnectorRead<ConnectorBrowse>>(
            RECENT_READ_LIMIT,
            snapshotClock,
        )
    private val recentServices =
        TimedLruSnapshots<ConnectorTarget, ServiceReadSnapshot>(RECENT_READ_LIMIT, snapshotClock)
    private var overviewAttempt: OverviewAttempt? = null
    private var activeAccountList: Any? = null
    private var pendingInspection: Map<ConnectorTarget, ConnectedService>? = null
    private var overviewDeferred = false
    private var deferredAccountsTarget: ConnectorTarget? = null
    // A custom receipt can outlive selection and overlap a built-in authorization.
    private val receiptAccountReads = mutableMapOf<ConnectorTarget, Job>()
    private var matchesDebouncePending = false
    private var customEditorIconJob: Job? = null
    private var customEditorSaveJob: Job? = null
    // Readback on Main and dispatch on IO can each claim an update only before its PUT.
    private val unsentCustomUpdate = AtomicReference<Job?>()
    private var open = false
    private var loadBrowse = true
    private var loadCustom = true
    private var foreground = true
    val isForeground: Boolean
        get() = foreground

    val isSessionAuthorized: Boolean
        get() = authorized()

    fun hasPendingPermissionChanges(): Boolean =
        uiState.value.permissionSavePlan(wallClock.now()) != null

    private var filter: ConnectorBrowseFilter? = null

    val customAuthorization: CustomConnectorAuthorization =
        CustomConnectorAuthorization(
            service = service,
            scope = viewModelScope,
            onSessionFailure = { error -> reportSessionFailure(error) },
            clock = clock,
            authorized = authorized,
        )

    val memberPolicies: ConnectorMemberPolicyStore =
        ConnectorMemberPolicyStore(
            service,
            viewModelScope,
            authorized,
            wallClock = wallClock,
            onUnauthenticated = { callerJob ->
                evictConnectorSnapshots(callerJob, evictPolicies = false)
            },
            onPolicySaved = { target, id, saved ->
                replaceAccount(ConnectorAccountTarget(target, id), id) { it.copy(policy = saved) }
                if (canLoad()) refreshConnections()
            },
            onPolicyAccountMissing = { target, id ->
                replaceAccount(ConnectorAccountTarget(target, id), id) { null }
                recentServices.remove(target)
                if (canLoad()) refreshConnections()
            },
            onPolicyInvalidated = ::invalidateAccountPolicy,
            canReportPolicyFailure = { target -> open && mutableState.value.target == target },
            onError = { error ->
                notifySessionFailure(error)
                authorization.clearIfUnauthorized()
                if (!authorized()) customAuthorization.clear()
            },
        )

    private val permissions: ConnectorPermissionsController =
        ConnectorPermissionsController(
            service = service,
            scope = viewModelScope,
            mutableState = mutableState,
            snapshotClock = snapshotClock,
            wallClock = wallClock,
            authorized = authorized,
            canLoad = ::canLoad,
            reportSessionFailure = ::reportSessionFailure,
            updateRecentService = ::updateRecentService,
            clearRecentPermissions = ::clearRecentServicePermissions,
            onMissingPermissionAccounts = ::clearMissingPermissionAccounts,
        )

    private val authorization: ConnectorAuthorizationController =
        ConnectorAuthorizationController(
            service = service,
            scope = viewModelScope,
            mutableState = mutableState,
            clock = clock,
            authorized = authorized,
            isOpen = { open },
            isForeground = { foreground },
            onAccountChanged = onAccountChanged,
            reportSessionFailure = ::reportSessionFailure,
            readReceiptAccounts = ::readReceiptAccounts,
            publishAccounts = { target, accounts ->
                permissions.onAccountChanged(target)
                publishAccounts(target, accounts)
            },
            invalidateConnectionReads = ::invalidateConnectionReads,
            pauseAccountReads = ::pauseAccountReads,
            resumeAccountReads = ::resumeAccountReads,
            refreshConnections = ::refreshConnections,
            cancelPolicyAccount = memberPolicies::cancelAccount,
        )

    private val browseRead =
        CoalescedRead<ConnectorBrowse>(
            scope = viewModelScope,
            canRead = { canLoad() && loadBrowse },
            onStart = {
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update { state ->
                    state.copy(browse = state.browse.starting(state.browse.startedAt ?: startedAt))
                }
            },
            read = { service.discover(null, null) },
            onSuccess = { data ->
                val confirmedAt = snapshotClock.markNow()
                mutableState.update { state ->
                    state.copy(browse = ConnectorRead(data, confirmedAt = confirmedAt))
                }
            },
            onFailure = { error, denied ->
                val read = error.toConnectorRead<ConnectorBrowse>(snapshotClock)
                if (denied) {
                    matchesRead.cancel()
                    recentMatches.clear()
                }
                mutableState.update { state ->
                    state.copy(
                        browse = read.retaining(state.browse),
                        selectedPreview =
                            state.selectedPreview?.takeUnless { denied && !it.isCustom },
                        matches =
                            if (denied) state.matches?.copy(entries = read) else state.matches,
                    )
                }
            },
            onFinish = {
                mutableState.update { state ->
                    if (state.browse.startedAt == null) state
                    else state.copy(browse = state.browse.copy(startedAt = null))
                }
            },
            onSessionFailure = ::reportSessionFailure,
            isAccessDenied = Exception::isConnectorUnavailable,
        )

    private val customConnectorsRead: CoalescedRead<List<CustomConnectorDefinition>> =
        CoalescedRead(
            scope = viewModelScope,
            canRead = { canLoad() && loadCustom },
            onStart = {
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update { state ->
                    state.copy(
                        customConnectors =
                            state.customConnectors.starting(
                                state.customConnectors.startedAt ?: startedAt,
                            ),
                    )
                }
            },
            read = service::customConnectors,
            onSuccess = { list ->
                if (!customConnectorsRead.pending)
                    applyCustomDefinitions(CustomConnectorSource.Directory, list)
            },
            onFailure = { error, denied ->
                val read = error.toConnectorRead<List<CustomConnectorDefinition>>(snapshotClock)
                updateDefinitions { state ->
                    state.copy(
                        customConnectors = read.retaining(state.customConnectors),
                        selectedPreview =
                            state.selectedPreview?.takeUnless { denied && it.isCustom },
                    )
                }
            },
            onFinish = {
                mutableState.update { state ->
                    if (state.customConnectors.startedAt == null) state
                    else
                        state.copy(
                            customConnectors = state.customConnectors.copy(startedAt = null),
                        )
                }
            },
            onSessionFailure = ::reportSessionFailure,
            isAccessDenied = Exception::isConnectorUnavailable,
        )

    private val connectedRead: CoalescedRead<Map<ConnectorTarget, ConnectedService>> =
        CoalescedRead(
            scope = viewModelScope,
            canRead = { canLoad() && authorization.pendingTarget() == null },
            onStart = {
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update { state ->
                    state.copy(
                        connected =
                            state.connected.starting(state.connected.startedAt ?: startedAt),
                    )
                }
            },
            read = {
                overviewAttempt = OverviewAttempt(activeAccountList)
                service.connected()
            },
            onSuccess = { incoming ->
                if (connectedRead.pending) return@CoalescedRead
                val confirmedAt = snapshotClock.markNow()
                val value = reconcileOverview(incoming)
                val changedTarget = retireChangedAccountList(value)
                // A later built-in sync can leave the overview incomplete again. Keep custom
                // previews in sync with confirmed membership without extending their lifetime.
                fun ConnectorRead<List<ConnectorSavedAccount>>.updatedPreview(
                    target: ConnectorTarget?,
                ) =
                    if (target is ConnectorTarget.Custom && data != null)
                        copy(data = value[target]?.accounts.orEmpty())
                    else this
                recentServices.updateValues { target, cached ->
                    val accounts = cached.accounts.updatedPreview(target)
                    if (accounts === cached.accounts) cached else cached.copy(accounts = accounts)
                }
                mutableState.update { state ->
                    val connected = value.mapValues { (target, service) ->
                        val statuses =
                            state.connected.data?.get(target)?.accounts.orEmpty().associate {
                                it.id to it.status
                            }
                        service.withStatuses(statuses)
                    }
                    state.copy(
                        connected = ConnectorRead(connected, confirmedAt = confirmedAt),
                        accounts =
                            if (changedTarget == null) state.accounts
                            else ConnectorRead(startedAt = state.accounts.startedAt),
                        cachedAccounts =
                            if (changedTarget == null)
                                state.cachedAccounts?.updatedPreview(state.target)
                            else
                                ConnectorRead(
                                    connected[changedTarget]?.accounts.orEmpty(),
                                    confirmedAt = confirmedAt,
                                ),
                        // Only denials newer than this overview still override it.
                        unavailableAccountTargets =
                            state.unavailableAccountTargets.intersect(
                                overviewAttempt?.updates.orEmpty().keys,
                            ),
                    )
                }
                inspectConnected(value)
                permissions.syncAccountAccess()
                reconcileAccountRead(changedTarget)
            },
            onFailure = { error, denied ->
                val read =
                    error.toConnectorRead<Map<ConnectorTarget, ConnectedService>>(snapshotClock)
                // A service read started during this overview can independently confirm access.
                val withdrawn =
                    mutableState.value.target?.takeIf {
                        denied && it !in overviewAttempt?.updates.orEmpty()
                    }
                if (denied) {
                    service.directory.rejectAccounts()
                    inspectionRead.cancel()
                    memberPolicies.clearAll()
                    clearRecentServiceAccounts()
                    withdrawn?.let(::invalidateRename)
                }
                mutableState.update { state ->
                    state.copy(
                        connected = read.retaining(state.connected),
                        accounts =
                            if (withdrawn != null && state.accounts.data != null)
                                state.accounts.copy(data = null, confirmedAt = null)
                            else state.accounts,
                        cachedAccounts = state.cachedAccounts.takeUnless { denied },
                    )
                }
                if (denied) {
                    permissions.syncAccountAccess()
                    reconcileAccountRead(null)
                }
            },
            onFinish = {
                overviewAttempt = null
                mutableState.update { state ->
                    if (state.connected.startedAt == null) state
                    else state.copy(connected = state.connected.copy(startedAt = null))
                }
            },
            onSessionFailure = ::reportSessionFailure,
            isAccessDenied = Exception::isConnectorUnavailable,
        )

    private val inspectionRead: CoalescedRead<Map<String, ConnectorAccountStatus>> =
        CoalescedRead(
            scope = viewModelScope,
            canRead = { canLoad() && pendingInspection != null },
            read = { pendingInspection?.let { service.inspect(it) } },
            onSuccess = { statuses ->
                if (inspectionRead.pending) return@CoalescedRead
                mutableState.update { state ->
                    val data =
                        state.connected.data?.mapValues { (_, service) ->
                            service.withStatuses(statuses, preserveScopeMismatch = true)
                        }
                    state.copy(connected = state.connected.copy(data = data))
                }
            },
            onFailure = { _, _ -> },
            onFinish = { pendingInspection = null },
            onSessionFailure = ::reportSessionFailure,
        )

    private val matchesRead =
        CoalescedRead<ConnectorBrowse>(
            scope = viewModelScope,
            canRead = { canLoad() && filter != null },
            onStart = {
                val selected = filter ?: return@CoalescedRead
                if (!matchesDebouncePending) markMatchesStarted(selected)
            },
            read = {
                val selected = filter ?: return@CoalescedRead null
                if (matchesDebouncePending) {
                    matchesDebouncePending = false
                    delay(250)
                    currentCoroutineContext().ensureActive()
                    if (!canLoad() || filter != selected) return@CoalescedRead null
                }
                markMatchesStarted(selected)
                service.discover(selected.keyword, selected.category)
            },
            onSuccess = { data ->
                val selected = filter ?: return@CoalescedRead
                val confirmedAt = snapshotClock.markNow()
                val read = ConnectorRead(data, confirmedAt = confirmedAt)
                recentMatches.putSnapshot(selected, TimedMemorySnapshot(read, confirmedAt))
                mutableState.update { state ->
                    state.copy(matches = ConnectorMatches(selected, read))
                }
            },
            onFailure = { error, denied ->
                val selected = filter ?: return@CoalescedRead
                val read = error.toConnectorRead<ConnectorBrowse>(snapshotClock)
                if (denied) {
                    read.confirmedAt?.let { confirmedAt ->
                        recentMatches.putSnapshot(selected, TimedMemorySnapshot(read, confirmedAt))
                    }
                }
                mutableState.update { state ->
                    val previous = state.matches?.takeIf { it.filter == selected }
                    state.copy(
                        matches = ConnectorMatches(selected, read.retaining(previous?.entries)),
                        selectedPreview =
                            state.selectedPreview?.takeUnless { denied && !it.isCustom },
                    )
                }
            },
            onFinish = {
                matchesDebouncePending = false
                mutableState.update { state ->
                    val matches = state.matches ?: return@update state
                    if (matches.entries.startedAt == null) state
                    else
                        state.copy(
                            matches =
                                matches.copy(entries = matches.entries.copy(startedAt = null)),
                        )
                }
            },
            onSessionFailure = ::reportSessionFailure,
            isAccessDenied = Exception::isConnectorUnavailable,
        )

    private val detailRead: CoalescedRead<ConnectorServiceDetail> =
        CoalescedRead(
            scope = viewModelScope,
            canRead = { canLoad() && mutableState.value.target != null },
            onStart = {
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update { state ->
                    state.copy(detail = state.detail.starting(state.detail.startedAt ?: startedAt))
                }
            },
            read = {
                val target = mutableState.value.target ?: return@CoalescedRead null
                service.detail(target)
            },
            onSuccess = { data ->
                if (detailRead.pending) return@CoalescedRead
                val target = mutableState.value.target ?: return@CoalescedRead
                if (data.customDefinition != null) {
                    applyCustomDefinitions(
                        CustomConnectorSource.Detail,
                        listOf(data.customDefinition),
                    )
                    return@CoalescedRead
                }
                val confirmedAt = snapshotClock.markNow()
                val read = ConnectorRead(data, confirmedAt = confirmedAt)
                val deniedPermissions =
                    if (!data.hasPermissions) denyPermissions(target, confirmedAt) else null
                if (deniedPermissions != null) {
                    updateRecentService(target) { cached ->
                        cached.copy(detail = read, permissions = deniedPermissions)
                    }
                }
                val previous = updateDefinitions { state ->
                    state.copy(
                        detail = read,
                        permissions = deniedPermissions ?: state.permissions,
                    )
                }
                permissions.syncDetailAccess(previous)
            },
            onFailure = { error, denied ->
                val target = mutableState.value.target ?: return@CoalescedRead
                val read = error.toConnectorRead<ConnectorServiceDetail>(snapshotClock)
                val deniedPermissions =
                    if (denied) denyPermissions(target, read.confirmedAt) else null
                if (deniedPermissions != null) {
                    invalidateRename(target)
                    updateRecentService(target) { cached ->
                        cached.copy(detail = read, permissions = deniedPermissions)
                    }
                }
                val editor =
                    if (denied) reconcileCustomEditorAfterRead(target, null)
                    else mutableState.value.customEditor
                updateDefinitions { state ->
                    state.copy(
                        detail = read.retaining(state.detail),
                        selectedPreview = state.selectedPreview.takeUnless { denied },
                        permissions = deniedPermissions ?: state.permissions,
                        customEditor = editor,
                    )
                }
            },
            onFinish = {
                mutableState.update { state ->
                    if (state.detail.startedAt == null) state
                    else state.copy(detail = state.detail.copy(startedAt = null))
                }
            },
            onSessionFailure = ::reportSessionFailure,
            isAccessDenied = Exception::isConnectorUnavailable,
        )

    private fun denyPermissions(
        target: ConnectorTarget,
        confirmedAt: TimeMark?,
    ): ConnectorRead<ConnectorPermissionCatalog> {
        permissions.cancelCatalog()
        permissions.forgetGrants(target)
        return ConnectorRead(failure = ConnectorReadFailure.Unavailable, confirmedAt = confirmedAt)
    }

    private val accountsRead: CoalescedRead<List<ConnectorSavedAccount>> =
        CoalescedRead(
            scope = viewModelScope,
            canRead = {
                val target = mutableState.value.target
                canLoad() &&
                    target != null &&
                    authorization.pendingTarget()?.target != target &&
                    target !in receiptAccountReads
            },
            onStart = {
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update { state ->
                    val base =
                        if (state.selectedAccountContent == null) state.accounts.confirmed()
                        else state.accounts
                    state.copy(accounts = base.copy(startedAt = base.startedAt ?: startedAt))
                }
            },
            read = {
                val target = mutableState.value.target ?: return@CoalescedRead null
                // Policies load before the account request. Order the actual list dispatch.
                activeAccountList = null
                readAccounts(target) { activeAccountList = Any() }
            },
            onSuccess = { accounts ->
                if (accountsRead.pending) return@CoalescedRead
                val state = mutableState.value
                val target = state.target ?: return@CoalescedRead
                val overview = overviewAttempt
                if (overview != null && !overview.supersedes(activeAccountList)) {
                    overview.updates[target] = state.selectedPreview
                }
                publishAccounts(target, accounts)
            },
            onFailure = { error, denied ->
                if (!denied) {
                    val read = error.toConnectorRead<List<ConnectorSavedAccount>>(snapshotClock)
                    mutableState.update { state ->
                        state.copy(accounts = read.retaining(state.accounts))
                    }
                }
            },
            onFinish = {
                activeAccountList = null
                mutableState.update { state ->
                    if (state.accounts.startedAt == null) state
                    else state.copy(accounts = state.accounts.copy(startedAt = null))
                }
            },
            onSessionFailure = ::reportSessionFailure,
            isAccessDenied = Exception::isConnectorUnavailable,
        )

    private val impactRead: CoalescedRead<ConnectorImpact.Confirmed> =
        CoalescedRead(
            scope = viewModelScope,
            canRead = {
                canLoad() && mutableState.value.target != null && mutableState.value.impact != null
            },
            read = {
                val state = mutableState.value
                val target = state.target ?: return@CoalescedRead null
                val id = state.impact?.accountId ?: return@CoalescedRead null
                ConnectorImpact.Confirmed(id, service.impact(target, id))
            },
            onSuccess = { impact ->
                if (!impactRead.pending) mutableState.update { it.copy(impact = impact) }
            },
            onFailure = { error, _ ->
                val failure = error.toConnectorReadFailure()
                mutableState.update { state ->
                    val id = state.impact?.accountId ?: return@update state
                    state.copy(impact = ConnectorImpact.Failed(id, failure))
                }
            },
            onSessionFailure = ::reportSessionFailure,
            isAccessDenied = Exception::isConnectorUnavailable,
        )

    init {
        viewModelScope.launch {
            permissionInvalidations.collect {
                if (authorized()) permissions.invalidate()
            }
        }
        viewModelScope.launch {
            realtimeInvalidations.collect { invalidation ->
                invalidateRealtime(
                    targets = invalidation.targets,
                    accountAccessChanged = invalidation.accountAccessChanged,
                    resync = invalidation.resync,
                )
            }
        }
        viewModelScope.launch {
            customAuthorization.state.collect { snapshot ->
                val receipt = snapshot?.authorizedConnectionId ?: return@collect
                val target = ConnectorTarget.Custom(snapshot.connector.id)
                if (!authorized()) {
                    if (isCurrentCustomReceipt(target, receipt)) customAuthorization.clear()
                    return@collect
                }
                val refreshedAccounts =
                    try {
                        readReceiptAccounts(target)
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        if (error is ApiFailure && error.isWorkspaceSessionFailure()) {
                            reportSessionFailure(error)
                            if (isCurrentCustomReceipt(target, receipt)) customAuthorization.clear()
                            return@collect
                        }
                        null
                    }
                val stillCurrent = isCurrentCustomReceipt(target, receipt)
                if (!authorized()) {
                    if (stillCurrent) customAuthorization.clear()
                    return@collect
                }
                if (mutableState.value.target == target) {
                    invalidateConnectionReads()
                } else {
                    invalidateDirectoryConnectionReads()
                }
                recentServices.remove(target)
                memberPolicies.cancelAccount(target, receipt)
                if (refreshedAccounts != null) {
                    publishAccounts(target, refreshedAccounts)
                }
                if (stillCurrent) {
                    mutableState.update {
                        it.copy(
                            action =
                                ConnectorAction(
                                    ConnectorAccountTarget(target, receipt),
                                    result = ConnectorResult.Authorized,
                                    addedAccount = snapshot.connectionId == null,
                                ),
                        )
                    }
                    customAuthorization.clear()
                }
                onAccountChanged?.invoke(target, receipt)
                if (canLoad()) {
                    refreshDirectory(browse = false)
                    if (mutableState.value.target == target && refreshedAccounts == null) {
                        refreshDetail()
                    }
                }
            }
        }
    }

    override fun onCleared() {
        renameEditor = null
        customAuthorization.clear()
        mutableState.value.customEditor?.session?.clearSensitiveInput()
        mutableState.update { it.copy(customEditor = null) }
    }

    fun setOpen(open: Boolean, loadBrowse: Boolean = true, loadCustom: Boolean = loadBrowse) {
        val browseChanged = this.loadBrowse != loadBrowse
        val customChanged = this.loadCustom != loadCustom
        this.loadBrowse = loadBrowse
        this.loadCustom = loadCustom
        if (this.open == open) {
            if (open && (browseChanged || customChanged)) {
                if (browseChanged && !loadBrowse) browseRead.cancel()
                if (customChanged && !loadCustom) customConnectorsRead.cancel()
                if (foreground) {
                    val refreshBrowse = browseChanged && loadBrowse
                    val refreshCustom = customChanged && loadCustom
                    if (refreshBrowse || refreshCustom) {
                        updateDefinitions {
                            it.copy(
                                browse = if (refreshBrowse) it.browse.forEntry() else it.browse,
                                customConnectors =
                                    if (refreshCustom) it.customConnectors.forEntry()
                                    else it.customConnectors,
                            )
                        }
                        refreshDirectory(
                            browse = refreshBrowse,
                            accounts = false,
                            custom = refreshCustom,
                        )
                    }
                }
            }
            return
        }
        this.open = open
        if (open) {
            updateDefinitions { state ->
                val accounts = state.accounts.confirmed().retaining(state.cachedAccounts).forEntry()
                state.copy(
                    browse = if (loadBrowse) state.browse.forEntry() else state.browse,
                    connected = state.connected.forDirectoryEntry(),
                    customConnectors =
                        if (loadCustom) state.customConnectors.forEntry()
                        else state.customConnectors,
                    matches = state.matches?.let { it.copy(entries = it.entries.forEntry()) },
                    detail = state.detail.forEntry(),
                    accounts =
                        ConnectorRead(
                            failure = accounts.failure,
                            confirmedAt = accounts.confirmedAt,
                        ),
                    cachedAccounts = accounts.takeIf { it.data != null },
                    permissions = state.permissions.forEntry(),
                    permissionGrants = state.permissionGrants.forEntry(),
                )
            }
            refreshVisible()
        } else {
            hidePermissions(discardDraft = false)
            clearImpact()
            pauseReads()
            memberPolicies.dismissPolicyFailures { true }
        }
    }

    fun pause() {
        foreground = false
        pauseReads()
    }

    private fun pauseReads() {
        cancelReads(keepScheduledRetry = open)
        authorization.pauseVerification()
        customAuthorization.pause()
    }

    fun resume() {
        foreground = true
        if (open) refreshVisible()
    }

    fun enterDirectoryTab(scope: ConnectorDirectoryScope) {
        val wantsBrowse = scope == ConnectorDirectoryScope.All
        updateDefinitions { state ->
            val matches = state.matches?.let { it.copy(entries = it.entries.forEntry()) }
            state.copy(
                browse = if (wantsBrowse && loadBrowse) state.browse.forEntry() else state.browse,
                connected = state.connected.forDirectoryEntry(),
                customConnectors =
                    if (loadCustom) state.customConnectors.forEntry() else state.customConnectors,
                matches = matches,
            )
        }
        if (open && foreground) {
            refreshDirectory(browse = wantsBrowse, accounts = true, custom = true)
            refreshMatches()
        }
    }

    private fun refreshVisible() {
        if (!foreground) return
        refreshDirectory()
        refreshMatches()
        refreshDetail()
        if (permissions.requested) permissions.refresh()
        refreshImpact()
        authorization.refreshPendingVerification()
        customAuthorization.resume()
    }

    private fun refreshConnections() {
        refreshDirectory()
        refreshDetail()
    }

    private fun refreshDirectory(
        browse: Boolean = true,
        accounts: Boolean = true,
        custom: Boolean = true,
    ) {
        if (loadBrowse && browse) browseRead.refresh()
        if (loadCustom && custom) customConnectorsRead.refresh()
        if (accounts) {
            overviewDeferred = authorization.pendingTarget() != null
            if (!overviewDeferred) connectedRead.refresh()
        }
    }

    private fun inspectConnected(connected: Map<ConnectorTarget, ConnectedService>) {
        pendingInspection = connected
        inspectionRead.refresh()
    }

    fun setFilter(next: ConnectorBrowseFilter?) {
        if (next == filter) return
        matchesRead.cancel()
        filter = next
        val matches = next?.let {
            ConnectorMatches(it, recentMatches.getFresh(it)?.forEntry() ?: ConnectorRead())
        }
        mutableState.update { it.copy(matches = matches) }
        if (canLoad() && next != null) {
            matchesDebouncePending = next.keyword != null
            matchesRead.refresh()
        }
    }

    private fun refreshMatches() {
        if (filter != null) matchesRead.refresh()
    }

    private fun markMatchesStarted(selected: ConnectorBrowseFilter) {
        val current = mutableState.value.matches?.takeIf { it.filter == selected } ?: return
        if (current.entries.startedAt != null) return
        val startedAt = markContentReadStart(snapshotClock)
        mutableState.update { state ->
            val matches = state.matches?.takeIf { it.filter == selected } ?: return@update state
            if (matches.entries.startedAt != null) state
            else state.copy(matches = matches.copy(entries = matches.entries.starting(startedAt)))
        }
    }

    fun select(target: ConnectorTarget?, preview: ConnectorEntry? = null) {
        val previous = mutableState.value
        if (previous.target == target) {
            if (preview != null && previous.detail.failure != ConnectorReadFailure.Unavailable) {
                mutableState.update { it.copy(selectedPreview = preview) }
            }
            return
        }
        renameEditor = null
        customAuthorization.clear()
        if (mutableState.value.customEditor?.saving != true) {
            closeCustomEditor()
        }
        memberPolicies.dismissPolicyFailures { it.target != target }
        previous.target?.let { previousTarget ->
            val writingPrevious = permissions.isWriting(previousTarget)
            val snapshot =
                ServiceReadSnapshot(
                    previous.detail.confirmed().copy(startedAt = null),
                    previous.accounts
                        .confirmed()
                        .retaining(previous.cachedAccounts)
                        .copy(startedAt = null),
                    previous.permissions.confirmed().copy(startedAt = null),
                    if (writingPrevious) ConnectorRead()
                    else previous.permissionGrants.confirmed().copy(startedAt = null),
                )
            if (
                snapshot.detail.isConfirmed ||
                    snapshot.accounts.isConfirmed ||
                    snapshot.permissions.isConfirmed ||
                    snapshot.permissionGrants.isConfirmed
            ) {
                putRecentService(previousTarget, snapshot)
            } else recentServices.remove(previousTarget)
        }
        cancelDetailReads()
        hidePermissions()
        impactRead.cancel()
        val cached = target?.let(recentServices::getFresh)
        val accounts = cached?.accounts?.forEntry()
        val detail = cached?.detail?.forEntry() ?: ConnectorRead()
        updateDefinitions {
            it.copy(
                target = target,
                selectedPreview =
                    preview.takeUnless { detail.failure == ConnectorReadFailure.Unavailable },
                detail = detail,
                accounts =
                    ConnectorRead(failure = accounts?.failure, confirmedAt = accounts?.confirmedAt),
                cachedAccounts = accounts?.takeIf { it.data != null },
                permissions = cached?.permissions?.forEntry() ?: ConnectorRead(),
                permissionGrants = cached?.permissionGrants?.forEntry() ?: ConnectorRead(),
                impact = null,
            )
        }
        authorization.dismissAction()
        refreshDetail()
    }

    private fun refreshDetail() {
        val target = mutableState.value.target ?: return
        detailRead.join()
        refreshAccounts(target)
    }

    private fun refreshAccounts(target: ConnectorTarget, invalidate: Boolean = false) {
        if (mutableState.value.target != target) return
        if (authorization.pendingTarget()?.target == target) {
            deferredAccountsTarget = target
            return
        }
        deferredAccountsTarget = null
        if (invalidate) accountsRead.refresh() else accountsRead.join()
    }

    private suspend fun readReceiptAccounts(target: ConnectorTarget): List<ConnectorSavedAccount> {
        // The pending receipt supplies the account list for every refresh of this target.
        if (mutableState.value.target == target) accountsRead.cancel()
        while (true) {
            try {
                return coroutineScope {
                    val job = coroutineContext.job
                    receiptAccountReads[target] = job
                    try {
                        readAccounts(target)
                    } finally {
                        receiptAccountReads.remove(target, job)
                    }
                }
            } catch (_: ReceiptAccountReadSuperseded) {
                // The grant already completed. Only its account read needs to run again.
                currentCoroutineContext().ensureActive()
            }
        }
    }

    private fun invalidateReceiptAccountRead(target: ConnectorTarget) {
        receiptAccountReads[target]?.cancel(ReceiptAccountReadSuperseded())
    }

    private suspend fun readAccounts(
        target: ConnectorTarget,
        onListStart: () -> Unit = {},
    ): List<ConnectorSavedAccount> {
        try {
            return service.accounts(target, onListStart = onListStart) {
                if (authorized()) {
                    evictServicePolicies(target)
                    memberPolicies.cancelService(target)
                }
            }
        } catch (error: ApiFailure.Http) {
            currentCoroutineContext().ensureActive()
            if (error.status in 403..404 && authorized()) {
                evictServiceAccounts(target)
                memberPolicies.cancelService(target)
            }
            throw error
        }
    }

    fun showPermissions() = permissions.show()

    fun hidePermissions(
        target: ConnectorTarget? = mutableState.value.target,
        discardDraft: Boolean = true,
    ) = permissions.hide(target, discardDraft)

    fun editPermissions(permissions: List<String>, choice: ConnectorFirewallChoice) =
        this.permissions.edit(permissions, choice)

    fun resetPermissions() = permissions.reset()

    fun savePermissions() = permissions.save()

    private fun clearMissingPermissionAccounts(target: ConnectorTarget) {
        invalidateReceiptAccountRead(target)
        invalidateRename(target)
        overviewAttempt?.updates?.set(target, null)
        if (mutableState.value.target == target) {
            accountsRead.cancel()
        }
        publishAccounts(target, emptyList())
        memberPolicies.cancelService(target)
    }

    fun prepareDisconnect(id: String) {
        if (!canStartAction() || mutableState.value.currentAccount(id) == null) return
        impactRead.cancel()
        refreshImpact(id)
    }

    private fun refreshImpact(id: String? = mutableState.value.impact?.accountId) {
        if (id == null) return
        mutableState.update { it.copy(impact = ConnectorImpact.Checking(id)) }
        impactRead.refresh()
    }

    fun clearImpact() {
        impactRead.cancel()
        mutableState.update { it.copy(impact = null) }
    }

    fun openRename(id: String, fallbackName: String) {
        if (!canStartAction()) return
        val state = mutableState.value
        val target = state.target ?: return
        if (state.detail.failure == ConnectorReadFailure.Unavailable) return
        val account = state.accounts.data?.firstOrNull { it.id == id } ?: return
        renameEditor = ConnectorRenameEditor(target, id, account.savedLabel ?: fallbackName)
    }

    fun openPostConnectNaming(id: String): Boolean {
        if (!canStartAction()) return false
        val state = mutableState.value
        val target = state.target ?: return false
        if (state.detail.failure == ConnectorReadFailure.Unavailable) return false
        val account = state.accounts.data?.firstOrNull { it.id == id } ?: return false
        if (account.displayName.orEmpty().trimJsWhitespace().isNotEmpty()) return false
        renameEditor = ConnectorRenameEditor(target, id, initialName = "", postConnect = true)
        return true
    }

    internal fun submitRename(
        editor: ConnectorRenameEditor,
        form: RenameForm,
        fallbackName: String,
    ) {
        if (renameEditor !== editor || mutableState.value.target != editor.target.target) return
        val name = editor.draft.nameToSave(form) ?: return
        if (rename(editor.accountId, name, fallbackName, postConnect = editor.postConnect)) {
            editor.submitted = name
        }
    }

    fun closeRename(editor: ConnectorRenameEditor) {
        if (renameEditor === editor) renameEditor = null
    }

    private fun invalidateRename(target: ConnectorTarget) {
        if (renameEditor?.target?.target == target) renameEditor = null
    }

    internal fun rename(
        id: String,
        name: String,
        fallbackName: String = "",
        postConnect: Boolean = false,
    ): Boolean {
        if (!canStartAction()) return false
        val state = mutableState.value
        val selected = state.target ?: return false
        val account = state.accounts.data.orEmpty().firstOrNull { it.id == id } ?: return false
        val confirmedName =
            if (postConnect) account.displayName.orEmpty() else account.savedLabel ?: fallbackName
        val form =
            renameForm(
                name,
                confirmedName,
                enabled = true,
                maxLength = CONNECTOR_ACCOUNT_NAME_LIMIT,
                normalize = String::trimJsWhitespace,
            )
        if (!form.canSave) return false
        val target = ConnectorAccountTarget(selected, id)
        val editor = renameEditor
        // Reentry can temporarily clear the scoped list without retiring the account.
        fun retired(current: ConnectorUiState) =
            !authorized() ||
                renameEditor !== editor ||
                current.target != selected ||
                current.detail.failure == ConnectorReadFailure.Unavailable ||
                (current.accounts.isConfirmed && current.currentAccount(id) == null)

        return authorization.change(
            target,
            ConnectorResult.Renamed,
            onNotFound = {
                replaceAccount(target, id) { null }
                renameEditor?.takeIf { it.target == target }?.let(::closeRename)
                if (canLoad()) {
                    refreshDirectory(browse = false)
                    refreshDetail()
                }
            },
        ) {
            // Selection gates a pending send, but must not hide a response after dispatch.
            val saved =
                retryUnexecutedWrite(
                    canWrite = authorized,
                    awaitRetired = { mutableState.first(::retired) },
                ) {
                    service.rename(selected, id, form.name) {
                        val current = mutableState.value
                        if (retired(current)) throw CancellationException("Rename target retired")
                        // Without confirmation at dispatch, report a save failure to the editor.
                        check(current.accounts.data != null) { "Unconfirmed rename account" }
                    }
                }
            replaceAccount(target, id) { it.copy(displayName = saved) }
        }
    }

    fun setMemberPolicy(id: String, choice: ConnectorAccountPolicyChoice) {
        val target = mutableState.value.currentAccount(id) ?: return
        if (!canStartAction()) return
        val account = mutableState.value.accountsFor(target.target).find { it.id == id } ?: return
        val key = ConnectorAccountKey(target.target, id)
        if (account.policy == null && key !in memberPolicies.state.value.pendingPolicies) return
        memberPolicies.savePolicy(target.target, id, choice, account.policy)
    }

    fun disconnect(reviewed: ConnectorImpact.Confirmed) {
        if (!canStartAction()) return
        val state = mutableState.value
        if (state.impact != reviewed) return
        val id = reviewed.accountId
        val target = state.currentAccount(id) ?: return
        authorization.change(target, ConnectorResult.Disconnected) {
            try {
                service.disconnect(target.target, id)
            } catch (error: ApiFailure.Http) {
                // A concurrent chat selection can reject a custom disconnect with HTTP 400.
                if (target.target is ConnectorTarget.Custom && error.status == 400) {
                    currentCoroutineContext().ensureActive()
                    refreshImpact()
                }
                throw error
            }
            replaceAccount(target, id) { null }
        }
    }

    fun shareCustomConnector(
        id: String,
        reviewed: CustomConnectorAccessMode,
        mode: CustomConnectorAccessMode,
    ): Boolean {
        if (!canStartDefinitionAction()) return false
        val definition = selectedCustomDefinition(id) ?: return false
        val access = definition.access?.takeIf { it.owner } ?: return false
        if (access.mode != reviewed || access.mode == mode) return false
        val target = ConnectorTarget.Custom(id)
        return authorization.changeDefinition(
            target = target,
            result = ConnectorResult.CustomShared,
            onFailure = { error ->
                when {
                    error is ApiFailure.Http && error.status == 404 -> {
                        evictMissingCustomConnector(target)
                        if (canLoad()) {
                            refreshDirectory(browse = false, accounts = true, custom = true)
                        }
                        ConnectorProblem.ConnectorUnavailable
                    }
                    (error is ApiFailure.Http && error.status == 403) ||
                        error.hasUncertainResponse() -> {
                        refreshCustomDefinitionAfterFailure(target)
                        ConnectorProblem.Failed
                    }
                    else -> null
                }
            },
        ) {
            service.shareCustomConnector(id, mode)
            if (!authorized()) return@changeDefinition
            invalidateConnectionReads()
            applyCustomAccessMode(target, mode)
            if (canLoad()) {
                refreshDirectory(browse = false, accounts = false, custom = true)
                refreshDetail()
            }
        }
    }

    internal fun deleteCustomConnector(reviewed: CustomConnectorDeleteTarget): Boolean {
        if (!canStartDefinitionAction() || mutableState.value.deleteTarget !== reviewed)
            return false
        val target = ConnectorTarget.Custom(reviewed.id)
        return authorization.changeDefinition(
            target = target,
            result = ConnectorResult.CustomDeleted,
            onFailure = { error ->
                val uncertain = error.hasUncertainResponse()
                when {
                    (error is ApiFailure.Http && error.status == 403) || uncertain -> {
                        refreshCustomDefinitionAfterFailure(target, refreshAccounts = uncertain)
                        ConnectorProblem.Failed
                    }
                    else -> null
                }
            },
        ) {
            try {
                service.deleteCustomConnector(reviewed.id) {
                    if (mutableState.value.deleteTarget !== reviewed)
                        throw CancellationException("Connector changed before deletion")
                }
            } catch (error: ApiFailure.Http) {
                if (error.status != 404) throw error
            }
            if (!authorized()) return@changeDefinition
            removeDeletedCustomConnector(target)
            if (canLoad()) {
                refreshDirectory(browse = false, accounts = true, custom = true)
            }
        }
    }

    fun canOpenCustomCreate(): Boolean = authorized() && canStartDefinitionAction()

    fun openCustomCreate(): Boolean {
        if (!canOpenCustomCreate()) return false
        mutableState.value.customEditor?.session?.clearSensitiveInput()
        renameEditor = null
        customAuthorization.clear()
        customEditorIconJob?.cancel()
        customEditorIconJob = null
        mutableState.update {
            it.copy(
                customEditor = CustomConnectorEditorState(CustomConnectorEditorSession.forCreate()),
                createdCustomConnector = null,
            )
        }
        return true
    }

    fun openCustomEdit(id: String): Boolean {
        if (!authorized() || !canStartDefinitionAction()) return false
        val current = mutableState.value
        if (current.customEditor?.saving == true) return false
        val definition = selectedCustomDefinition(id) ?: return false
        if (!definition.canEdit || definition.integrationManaged) return false
        current.customEditor?.session?.clearSensitiveInput()
        renameEditor = null
        customAuthorization.clear()
        customEditorIconJob?.cancel()
        customEditorIconJob = null
        mutableState.update {
            it.copy(
                customEditor =
                    CustomConnectorEditorState(CustomConnectorEditorSession.forEdit(definition)),
            )
        }
        return true
    }

    fun closeCustomEditor(force: Boolean = false) {
        val current = mutableState.value.customEditor ?: return
        if (!force && current.saving) return
        current.session.clearSensitiveInput()
        customEditorIconJob?.cancel()
        customEditorIconJob = null
        if (force) {
            customEditorSaveJob?.cancel()
            customEditorSaveJob = null
        }
        mutableState.update { it.copy(customEditor = null) }
    }

    fun consumeCreatedCustomConnector(id: String) {
        mutableState.update { state ->
            if (state.createdCustomConnector?.id == id) state.copy(createdCustomConnector = null)
            else state
        }
    }

    fun pickCustomEditorIcon(load: suspend () -> CustomConnectorIconResult) {
        val editor = mutableState.value.customEditor ?: return
        if (editor.saving) return
        val session = editor.session
        customEditorIconJob?.cancel()
        mutableState.update { state ->
            val current =
                state.customEditor?.takeIf { it.session === session } ?: return@update state
            state.copy(customEditor = current.copy(iconLoading = true, iconError = null))
        }
        var launched: Job? = null
        launched = viewModelScope.launch {
            try {
                val result = load()
                if (!authorized()) return@launch
                mutableState.update { state ->
                    val current =
                        state.customEditor?.takeIf { it.session === session } ?: return@update state
                    when (result) {
                        is CustomConnectorIconResult.Success -> {
                            session.setIcon(result.dataUrl)
                            state.copy(
                                customEditor = current.copy(iconLoading = false, iconError = null),
                            )
                        }
                        is CustomConnectorIconResult.Failure ->
                            state.copy(
                                customEditor =
                                    current.copy(iconLoading = false, iconError = result.error),
                            )
                    }
                }
            } finally {
                if (customEditorIconJob === launched) {
                    customEditorIconJob = null
                    mutableState.update { state ->
                        val current =
                            state.customEditor?.takeIf { it.session === session && it.iconLoading }
                                ?: return@update state
                        state.copy(customEditor = current.copy(iconLoading = false))
                    }
                }
            }
        }
        customEditorIconJob = launched
    }

    fun removeCustomEditorIcon() {
        val editor = mutableState.value.customEditor ?: return
        if (editor.saving) return
        customEditorIconJob?.cancel()
        customEditorIconJob = null
        editor.session.setIcon(null)
        mutableState.update { state ->
            val current =
                state.customEditor?.takeIf { it.session === editor.session } ?: return@update state
            state.copy(customEditor = current.copy(iconLoading = false, iconError = null))
        }
    }

    fun clearCustomEditorInvalidPrefix() {
        mutableState.update { state ->
            val current =
                state.customEditor?.takeIf {
                    it.problem == CustomConnectorSaveProblem.InvalidPrefix
                } ?: return@update state
            state.copy(customEditor = current.copy(problem = null))
        }
    }

    fun clearCustomEditorProblem() {
        mutableState.update { state ->
            val current = state.customEditor?.takeIf { it.problem != null } ?: return@update state
            if (current.session.isEditing && current.editAccessLost) return@update state
            state.copy(customEditor = current.copy(problem = null))
        }
    }

    fun requestCustomEditorSave(): Boolean {
        if (!authorized()) return false
        val editor = mutableState.value.customEditor ?: return false
        if (editor.saving || editor.iconLoading || editor.editAccessLost) return false
        if (!editor.session.canSubmit) return false
        val input = editor.session.buildWriteInput()
        val baseline = editor.session.baseline
        if (baseline != null && editor.session.disconnectsOAuthConnections(input)) {
            val pending = PendingOAuthWrite(baseline, input)
            mutableState.update { state ->
                val current =
                    state.customEditor?.takeIf { it.session === editor.session }
                        ?: return@update state
                state.copy(
                    customEditor = current.copy(pendingOAuthWrite = pending, problem = null),
                )
            }
            return true
        }
        return submitCustomEditorWrite(editor.session, input)
    }

    fun confirmCustomEditorOAuthSave(): Boolean {
        if (!authorized()) return false
        val editor = mutableState.value.customEditor ?: return false
        val pending = editor.pendingOAuthWrite ?: return false
        if (editor.saving || editor.iconLoading) return false
        val session = editor.session
        if (
            session.baseline != pending.baseline ||
                !session.canSubmit ||
                session.buildWriteInput() != pending.input
        ) {
            dismissCustomEditorOAuthConfirm()
            return false
        }
        return submitCustomEditorWrite(session, pending.input)
    }

    fun dismissCustomEditorOAuthConfirm() {
        val editor = mutableState.value.customEditor ?: return
        if (editor.saving) return
        mutableState.update { state ->
            val current =
                state.customEditor?.takeIf { it.session === editor.session } ?: return@update state
            state.copy(customEditor = current.copy(pendingOAuthWrite = null))
        }
    }

    private fun submitCustomEditorWrite(
        session: CustomConnectorEditorSession,
        input: CustomConnectorWriteInput,
    ): Boolean {
        if (customEditorSaveJob?.isActive == true) return false
        customEditorIconJob?.cancel()
        customEditorIconJob = null
        mutableState.update { state ->
            val current =
                state.customEditor?.takeIf { it.session === session } ?: return@update state
            state.copy(
                customEditor = current.copy(saving = true, problem = null, iconLoading = false),
            )
        }
        val launched =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                performCustomEditorWrite(session, input)
            }
        customEditorSaveJob = launched
        if (session.isEditing) unsentCustomUpdate.set(launched)
        return launched.start()
    }

    private suspend fun performCustomEditorWrite(
        session: CustomConnectorEditorSession,
        input: CustomConnectorWriteInput,
    ) {
        val callerJob = currentCoroutineContext().job
        try {
            val saved =
                if (session.isCreate) {
                    service.createCustomConnector(input)
                } else {
                    service.updateCustomConnector(checkNotNull(session.editingId), input) {
                        if (!unsentCustomUpdate.compareAndSet(callerJob, null)) {
                            throw CancellationException(
                                "Connector changed before submission",
                            )
                        }
                    }
                }
            if (!authorized()) return
            session.clearSensitiveInput()
            invalidateConnectionReads()
            applyCustomDefinitions(
                if (session.isCreate) CustomConnectorSource.Create
                else CustomConnectorSource.Update,
                listOf(saved),
            )
            if (canLoad()) {
                refreshDirectory(browse = false, accounts = session.isEditing, custom = true)
                if (session.isEditing) refreshDetail()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            reportSessionFailure(error, callerJob)
            if (!authorized()) return
            val problem = mapCustomEditorSaveProblem(error)
            val uncertain = problem == CustomConnectorSaveProblem.Unconfirmed
            if (session.isEditing) {
                val target = ConnectorTarget.Custom(checkNotNull(session.editingId))
                when {
                    problem == CustomConnectorSaveProblem.Unavailable ->
                        evictMissingCustomConnector(target)
                    problem == CustomConnectorSaveProblem.Forbidden || uncertain ->
                        refreshCustomDefinitionAfterFailure(
                            target,
                            refreshAccounts = uncertain,
                        )
                }
            } else if (uncertain && canLoad()) {
                refreshDirectory(browse = false, accounts = false, custom = true)
            }
            mutableState.update { state ->
                val current =
                    state.customEditor?.takeIf { it.session === session } ?: return@update state
                state.copy(
                    customEditor =
                        current.copy(
                            saving = false,
                            pendingOAuthWrite = null,
                            problem = current.problem ?: problem,
                        ),
                )
            }
        } finally {
            unsentCustomUpdate.compareAndSet(callerJob, null)
            if (customEditorSaveJob === callerJob) customEditorSaveJob = null
        }
    }

    private fun applyCustomDefinitions(
        source: CustomConnectorSource,
        received: List<CustomConnectorDefinition>,
    ) {
        val current = mutableState.value
        if (
            source == CustomConnectorSource.Update && current.customEditor?.editAccessLost == true
        ) {
            // A successful PUT acknowledges the write, but cannot restore revoked access.
            mutableState.update { it.copy(customEditor = null) }
            return
        }
        val now = snapshotClock.markNow()
        val recent =
            recentServices.keys.toList().mapNotNull { target ->
                recentServices.getFresh(target)?.detail?.forEntry()?.data?.customDefinition
            }
        val refresh = CustomConnectorRefresh(source, received, now, current, recent)
        val selected = current.target as? ConnectorTarget.Custom
        if (selected != null && refresh.covers(selected) && refresh[selected] == null) {
            // An in-flight detail cannot prove access after removal or a version conflict.
            if (source == CustomConnectorSource.Directory) detailRead.cancel()
            invalidateRename(selected)
        }
        val deniedPermissions =
            if (source == CustomConnectorSource.Detail)
                denyPermissions(received.single().target, now)
            else null
        recentServices.updateValues { target, cached ->
            if (!refresh.covers(target)) cached
            else
                cached.copy(
                    detail = refresh.detail(target, cached.detail),
                    permissions = deniedPermissions ?: cached.permissions,
                )
        }
        val editing = current.customEditor?.session?.baseline?.target
        val editor =
            when {
                source == CustomConnectorSource.Create || source == CustomConnectorSource.Update ->
                    null
                editing == null || !refresh.covers(editing) -> current.customEditor
                source == CustomConnectorSource.Directory &&
                    current.customEditor.problem == CustomConnectorSaveProblem.Unavailable ->
                    current.customEditor
                else -> reconcileCustomEditorAfterRead(editing, refresh[editing])
            }
        val created = refresh.created
        updateDefinitions { state ->
            val detail = refresh.detail(state.target, state.detail)
            state.copy(
                customConnectors = refresh.directory(),
                detail = detail,
                selectedPreview =
                    state.selectedPreview?.let { preview ->
                        if (!refresh.covers(preview.target)) preview
                        else if (detail.failure == ConnectorReadFailure.Unavailable) null
                        else detail.data?.entry ?: preview
                    },
                permissions = deniedPermissions ?: state.permissions,
                customEditor = editor,
                createdCustomConnector = created ?: state.createdCustomConnector,
            )
        }
        if (created != null) selectCreatedCustomConnector(created, now)
    }

    private fun selectCreatedCustomConnector(created: CustomConnectorDefinition, now: TimeMark) {
        putRecentService(
            created.target,
            ServiceReadSnapshot(
                detail = ConnectorRead(created.toServiceDetail(), confirmedAt = now),
                accounts = ConnectorRead(emptyList(), confirmedAt = now),
                permissions =
                    ConnectorRead(failure = ConnectorReadFailure.Unavailable, confirmedAt = now),
                permissionGrants =
                    ConnectorRead(failure = ConnectorReadFailure.Unavailable, confirmedAt = now),
            ),
        )
        select(created.target, created.toConnectorEntry())
    }

    private fun reconcileCustomEditorAfterRead(
        target: ConnectorTarget,
        definition: CustomConnectorDefinition?,
    ): CustomConnectorEditorState? {
        val editor = mutableState.value.customEditor ?: return null
        val previous = editor.session.baseline ?: return editor
        if (previous.target != target) return editor

        val unsent =
            if (editor.saving && definition != previous) unsentCustomUpdate.getAndSet(null)
            else null
        unsent?.cancel()
        if (definition != null) editor.session.receiveConfirmed(definition)
        val problem =
            when {
                definition == null -> CustomConnectorSaveProblem.Unavailable
                editor.problem == CustomConnectorSaveProblem.Unavailable -> null
                editor.problem == CustomConnectorSaveProblem.Forbidden &&
                    !previous.canEdit &&
                    definition.canEdit -> null
                else -> editor.problem
            }
        // Keep the request pending until its receipt, but track loss and restoration of access.
        if (editor.saving && unsent == null) return editor.copy(problem = problem)
        return editor.copy(
            saving = false,
            pendingOAuthWrite = editor.pendingOAuthWrite?.takeIf { it.baseline == definition },
            problem = problem,
        )
    }

    private fun mapCustomEditorSaveProblem(error: Exception): CustomConnectorSaveProblem =
        when {
            error is ApiFailure.Http &&
                error.status == 400 &&
                error.code == "BAD_REQUEST" &&
                error.serverMessage?.startsWith("Invalid prefix URL: ") == true ->
                CustomConnectorSaveProblem.InvalidPrefix
            error is ApiFailure.Http && error.status == 404 ->
                CustomConnectorSaveProblem.Unavailable
            error is ApiFailure.Http && error.status == 403 -> CustomConnectorSaveProblem.Forbidden
            error.hasUncertainResponse() -> CustomConnectorSaveProblem.Unconfirmed
            error.connectionFailed() -> CustomConnectorSaveProblem.Network
            else -> CustomConnectorSaveProblem.Failed
        }

    fun openCustomAuthorization(
        connectionId: String?,
        addingAccount: Boolean = false,
        proactiveReconnect: Boolean = false,
    ) {
        if (!canStartAction()) return
        val state = mutableState.value
        val definition =
            state.detail.data?.customDefinition
                ?: (state.target as? ConnectorTarget.Custom)?.let {
                    state.userCustomByTarget?.get(it)
                }
                ?: return
        val account =
            if (connectionId != null) {
                val saved =
                    state.selectedAccountContent?.firstOrNull { it.id == connectionId } ?: return
                val label = saved.displayName?.takeIf(String::isNotBlank) ?: saved.identity
                CustomConnectorAccountReview(
                    id = saved.id,
                    label = label,
                    connected = saved.status == ConnectorAccountStatus.Connected,
                    missingRequiredFields = saved.missingRequiredFields,
                    configuredFieldKeys = saved.configuredFieldKeys,
                    identity = saved.identity?.takeIf { it != label },
                )
            } else null
        customAuthorization.open(
            connector = definition,
            account = account,
            connectionId = connectionId,
            addingAccount = addingAccount,
            proactiveReconnect = proactiveReconnect,
        )
    }

    fun closeCustomAuthorization() {
        if (!customAuthorization.canDismiss) return
        customAuthorization.clear()
    }

    internal suspend fun readScopeChanges(
        slug: String,
        id: String,
    ): ConnectorRead<ConnectorScopeChanges> =
        try {
            ConnectorRead(data = service.scopeChanges(slug, id))
        } catch (error: ApiFailure) {
            reportSessionFailure(error)
            error.toConnectorRead(snapshotClock)
        }

    fun startAuthorization(
        id: String?,
        methodId: String,
        values: Map<String, String>,
        allowNativeApp: Boolean = true,
    ) {
        if (!customAuthorization.canDismiss) return
        authorization.startAuthorization(id, methodId, values, allowNativeApp)
    }

    private fun canStartAction(): Boolean =
        authorization.canStart() &&
            customAuthorization.canDismiss &&
            mutableState.value.customEditor?.saving != true

    private fun canStartDefinitionAction(): Boolean =
        authorization.canStartDefinition() &&
            customAuthorization.canDismiss &&
            mutableState.value.customEditor?.saving != true

    private fun selectedCustomDefinition(id: String): CustomConnectorDefinition? {
        val state = mutableState.value
        if (
            state.target != ConnectorTarget.Custom(id) ||
                state.detail.failure == ConnectorReadFailure.Unavailable
        )
            return null
        return state.customDefinition
    }

    // Publish the selection and its delete target together. Collectors can skip intermediate
    // values.
    private fun updateDefinitions(change: (ConnectorUiState) -> ConnectorUiState) =
        mutableState.getAndUpdate { previous ->
            val next = change(previous)
            val target =
                next.customDefinition
                    ?.takeIf {
                        next.detail.failure != ConnectorReadFailure.Unavailable &&
                            it.access?.owner == true
                    }
                    ?.let { definition ->
                        previous.deleteTarget?.takeIf {
                            it.id == definition.id && it.displayName == definition.displayName
                        } ?: CustomConnectorDeleteTarget(definition.id, definition.displayName)
                    }
            if (target === previous.deleteTarget) next else next.copy(deleteTarget = target)
        }

    private fun applyCustomAccessMode(
        target: ConnectorTarget.Custom,
        mode: CustomConnectorAccessMode,
    ) {
        fun CustomConnectorDefinition.withMode(): CustomConnectorDefinition =
            access?.let { copy(access = it.copy(mode = mode)) } ?: this

        fun ConnectorEntry.withMode(): ConnectorEntry =
            customAccess?.let { copy(customAccess = it.copy(mode = mode)) } ?: this

        fun ConnectorServiceDetail.withMode(): ConnectorServiceDetail =
            if (entry.target != target) this
            else
                copy(
                    entry = entry.withMode(),
                    customDefinition = customDefinition?.withMode(),
                )

        updateRecentService(target) { cached ->
            cached.copy(detail = cached.detail.copy(data = cached.detail.data?.withMode()))
        }
        updateDefinitions { state ->
            val updatedCustom =
                state.customConnectors.data?.map { definition ->
                    if (definition.target == target) definition.withMode() else definition
                }
            val updatedConnected =
                state.connected.data?.let { overview ->
                    val existing = overview[target]
                    if (existing == null) overview
                    else overview + (target to existing.copy(entry = existing.entry?.withMode()))
                }
            state.copy(
                customConnectors = state.customConnectors.copy(data = updatedCustom),
                connected = state.connected.copy(data = updatedConnected),
                detail =
                    if (state.target == target)
                        state.detail.copy(data = state.detail.data?.withMode())
                    else state.detail,
                selectedPreview =
                    if (state.selectedPreview?.target == target) state.selectedPreview.withMode()
                    else state.selectedPreview,
            )
        }
    }

    private fun refreshCustomDefinitionAfterFailure(
        target: ConnectorTarget.Custom,
        refreshAccounts: Boolean = false,
    ) {
        recentServices.remove(target)
        invalidateConnectionReads()
        if (canLoad()) {
            refreshDirectory(browse = false, accounts = refreshAccounts, custom = true)
            refreshDetail()
        }
    }

    private fun removeDeletedCustomConnector(target: ConnectorTarget.Custom) {
        evictCustomConnectorState(
            target = target,
            detailIfSelected = ConnectorRead(),
            clearSelectedPreview = false,
        )
    }

    private fun evictMissingCustomConnector(target: ConnectorTarget.Custom) {
        evictCustomConnectorState(
            target = target,
            detailIfSelected =
                ConnectorRead(
                    failure = ConnectorReadFailure.Unavailable,
                    confirmedAt = snapshotClock.markNow(),
                ),
            clearSelectedPreview = true,
        )
    }

    private fun evictCustomConnectorState(
        target: ConnectorTarget.Custom,
        detailIfSelected: ConnectorRead<ConnectorServiceDetail>,
        clearSelectedPreview: Boolean,
    ) {
        invalidateConnectionReads()
        impactRead.cancel()
        invalidateRename(target)
        if (customAuthorization.state.value?.connector?.target == target) {
            customAuthorization.clear()
        }
        memberPolicies.cancelService(target)
        memberPolicies.dismissPolicyFailures { it.target == target }
        recentServices.remove(target)
        updateDefinitions { state ->
            val isSelected = state.target == target
            state.copy(
                customConnectors =
                    state.customConnectors.copy(
                        data = state.customConnectors.data?.filterNot { it.target == target },
                    ),
                connected = state.connected.copy(data = state.connected.data?.minus(target)),
                detail = if (isSelected) detailIfSelected else state.detail,
                selectedPreview =
                    if (isSelected && clearSelectedPreview) null else state.selectedPreview,
                accounts = if (isSelected) ConnectorRead() else state.accounts,
                cachedAccounts = if (isSelected) null else state.cachedAccounts,
                permissions = if (isSelected) ConnectorRead() else state.permissions,
                permissionGrants = if (isSelected) ConnectorRead() else state.permissionGrants,
                impact = if (isSelected) null else state.impact,
            )
        }
    }

    private fun isCurrentCustomReceipt(target: ConnectorTarget.Custom, receipt: String): Boolean {
        val active = customAuthorization.state.value ?: return false
        return ConnectorTarget.Custom(active.connector.id) == target &&
            active.authorizedConnectionId == receipt
    }

    fun openBrowser(launch: (HttpUrl) -> Boolean) = authorization.openBrowser(launch)

    fun openStravaNative(attemptId: String, launch: (HttpUrl) -> Boolean) =
        authorization.openStravaNative(attemptId, launch)

    fun beginGoogleNativeAuthorization(attemptId: String): Boolean =
        authorization.beginGoogleNativeAuthorization(attemptId)

    fun resetGoogleNativeLaunch(attemptId: String) =
        authorization.resetGoogleNativeLaunch(attemptId)

    fun fallbackNativeToBrowser(attemptId: String) =
        authorization.fallbackNativeToBrowser(attemptId)

    fun cancelGoogleNativeAuthorization(attemptId: String) =
        authorization.cancelGoogleNativeAuthorization(attemptId)

    fun completeGoogleNativeAuthorization(attemptId: String, serverAuthCode: String) =
        authorization.completeGoogleNativeAuthorization(attemptId, serverAuthCode)

    fun completeExternal(code: String) = authorization.completeExternal(code)

    fun checkExternalAuthorization() = authorization.checkExternalAuthorization()

    fun checkAuthorization() = authorization.checkAuthorization()

    fun onNativeAuthorizationReturn(attemptId: String, ticket: String? = null): Boolean {
        val builtin = authorization.onNativeAuthorizationReturn(attemptId, ticket)
        val custom = open && customAuthorization.onNativeAuthorizationReturn(attemptId, ticket)
        return builtin || custom
    }

    fun dismissAction() = authorization.dismissAction()

    private fun invalidateConnectionReads(keepScheduledRetry: Boolean = false) {
        cancelDetailReads(keepScheduledRetry)
        invalidateDirectoryConnectionReads(keepScheduledRetry)
    }

    private fun invalidateDirectoryConnectionReads(keepScheduledRetry: Boolean = false) {
        browseRead.cancel(keepScheduledRetry)
        customConnectorsRead.cancel(keepScheduledRetry)
        connectedRead.cancel(keepScheduledRetry)
        inspectionRead.cancel(keepScheduledRetry)
    }

    private fun pauseAccountReads() {
        if (connectedRead.running || inspectionRead.running) overviewDeferred = true
        if (accountsRead.running) deferredAccountsTarget = mutableState.value.target
        connectedRead.cancel()
        inspectionRead.cancel()
        accountsRead.cancel()
    }

    private fun resumeAccountReads() {
        if (overviewDeferred) connectedRead.join()
        if (deferredAccountsTarget != null && deferredAccountsTarget == mutableState.value.target) {
            accountsRead.join()
        }
        overviewDeferred = false
        deferredAccountsTarget = null
    }

    private fun cancelReads(keepScheduledRetry: Boolean = false) {
        invalidateConnectionReads(keepScheduledRetry)
        matchesRead.cancel(keepScheduledRetry)
        permissions.cancelReads(keepScheduledRetry)
        impactRead.cancel(keepScheduledRetry)
    }

    private fun cancelDetailReads(keepScheduledRetry: Boolean = false) {
        detailRead.cancel(keepScheduledRetry)
        accountsRead.cancel(keepScheduledRetry)
    }

    private fun replaceAccount(
        target: ConnectorAccountTarget,
        id: String,
        replace: (ConnectorSavedAccount) -> ConnectorSavedAccount?,
    ) {
        if (!authorized()) return
        val connectorTarget = target.target
        invalidateReceiptAccountRead(connectorTarget)
        fun update(accounts: List<ConnectorSavedAccount>) = accounts.mapNotNull {
            if (it.id == id) replace(it) else it
        }

        invalidateConnectionReads()
        updateRecentService(connectorTarget) { cached ->
            cached.copy(accounts = cached.accounts.copy(data = cached.accounts.data?.let(::update)))
        }
        mutableState.update { state ->
            val overview = state.connected.data
            val service = overview?.get(connectorTarget)
            val updated =
                if (overview == null || service == null) overview
                else {
                    val accounts = update(service.accounts)
                    if (accounts.isEmpty()) overview - connectorTarget
                    else overview + (connectorTarget to service.copy(accounts = accounts))
                }
            state.copy(
                connected = state.connected.copy(data = updated),
                accounts =
                    if (state.target == connectorTarget)
                        state.accounts.copy(data = state.accounts.data?.let(::update))
                    else state.accounts,
                cachedAccounts =
                    if (state.target == connectorTarget)
                        state.cachedAccounts?.let { it.copy(data = it.data?.let(::update)) }
                    else state.cachedAccounts,
            )
        }
        if (mutableState.value.target == connectorTarget) permissions.syncAccountAccess()
    }

    // An older list can still arrive on first open, before any scoped data is visible.
    // Discard that reply but keep the open detail's request for independent confirmation.
    private fun reconcileAccountRead(changedTarget: ConnectorTarget?) {
        if (overviewAttempt?.supersedes(activeAccountList) == true) accountsRead.refresh()
        else if (changedTarget != null) refreshAccounts(changedTarget)
    }

    // In two panes a directory refresh can change membership without reopening the detail.
    // Only a scoped list can authorize edits, even when the overview already has the new names.
    private fun retireChangedAccountList(
        overview: Map<ConnectorTarget, ConnectedService>,
    ): ConnectorTarget? {
        val state = mutableState.value
        val target = state.target ?: return null
        val accounts = state.accounts.data ?: return null
        if (target in overviewAttempt?.updates.orEmpty()) return null
        val ids = overview[target]?.accounts.orEmpty().mapTo(mutableSetOf()) { it.id }
        if (accounts.size == ids.size && accounts.all { it.id in ids }) return null
        for (account in accounts) {
            if (account.id in ids) continue
            if (renameEditor?.accountId == account.id) invalidateRename(target)
            if (state.impact?.accountId == account.id) clearImpact()
            memberPolicies.cancelAccount(target, account.id)
        }
        return target
    }

    private fun reconcileOverview(
        incoming: Map<ConnectorTarget, ConnectedService>,
    ): Map<ConnectorTarget, ConnectedService> {
        val updates = overviewAttempt?.updates
        if (updates.isNullOrEmpty()) return incoming
        val state = mutableState.value
        val merged = incoming.toMutableMap()
        for ((target, preview) in updates) {
            val current = state.connected.data?.get(target)
            // A scoped read can finish before the first overview has any rows to update.
            val cached = if (current == null) recentServices.getFresh(target) else null
            val accounts =
                current?.accounts
                    ?: state.accounts.data?.takeIf { state.target == target }
                    ?: cached?.accounts?.data
            if (accounts.isNullOrEmpty()) {
                merged.remove(target)
                continue
            }
            val entry =
                incoming[target]?.entry ?: state.accountEntry(target, cached, preview) ?: continue
            merged[target] = ConnectedService(entry, accounts)
        }
        return merged
    }

    // Account reads carry no artwork. Prefer the catalog entry from the overview.
    private fun ConnectorUiState.accountEntry(
        target: ConnectorTarget,
        cached: ServiceReadSnapshot?,
        preview: ConnectorEntry? = selectedPreview,
    ): ConnectorEntry? {
        val cachedEntry = cached?.detail?.data?.entry
        return connected.data?.get(target)?.entry
            ?: detail.data?.entry?.takeIf { it.target == target }
            ?: when (target) {
                is ConnectorTarget.Builtin ->
                    cachedEntry
                        ?: builtinCatalogEntry(target, filter)
                        ?: preview?.takeIf { it.target == target }
                is ConnectorTarget.Custom ->
                    userCustomByTarget?.get(target)?.toConnectorEntry() ?: cachedEntry
            }
    }

    private fun publishAccounts(
        target: ConnectorTarget,
        accounts: List<ConnectorSavedAccount>,
    ) {
        val editor = renameEditor
        if (
            editor != null &&
                editor.target.target == target &&
                accounts.none { it.id == editor.accountId }
        ) {
            closeRename(editor)
        }
        val confirmed = ConnectorRead(accounts, confirmedAt = snapshotClock.markNow())
        val cached = recentServices.getFresh(target)
        if (cached != null) putRecentService(target, cached.copy(accounts = confirmed))
        mutableState.update { state ->
            val services =
                state.connected.data?.let { known ->
                    if (accounts.isEmpty()) return@let known - target
                    val entry = state.accountEntry(target, cached) ?: return@let known
                    known + (target to ConnectedService(entry, accounts))
                }
            state.copy(
                connected = state.connected.copy(data = services),
                unavailableAccountTargets = state.unavailableAccountTargets - target,
                accounts = if (state.target == target) confirmed else state.accounts,
                cachedAccounts = if (state.target == target) null else state.cachedAccounts,
            )
        }
        if (mutableState.value.target == target) permissions.syncAccountAccess()
        else if (accounts.isEmpty()) permissions.forgetGrants(target)
    }

    fun invalidateExternalChange(target: ConnectorTarget, connectionId: String?) {
        if (!authorized()) return
        connectionId?.let { memberPolicies.cancelAccount(target, it) }
        recentServices.remove(target)
        invalidateReceiptAccountRead(target)
        connectedRead.cancel()
        inspectionRead.cancel()
        if (target is ConnectorTarget.Custom) {
            customConnectorsRead.cancel()
        }
        val selected = mutableState.value.target == target
        if (selected) {
            accountsRead.cancel()
            detailRead.cancel(keepScheduledRetry = target is ConnectorTarget.Builtin)
            permissions.onAccountChanged(target)
        }
        mutableState.update { state ->
            val connected = state.connected.data?.minus(target)?.takeIf { it.isNotEmpty() }
            state.copy(
                connected = ConnectorRead(data = connected),
                accounts = if (selected) ConnectorRead() else state.accounts,
                cachedAccounts = if (selected) null else state.cachedAccounts,
            )
        }
        if (canLoad()) {
            refreshDirectory(
                browse = false,
                accounts = true,
                custom = target is ConnectorTarget.Custom,
            )
            if (selected) refreshDetail()
        }
    }

    fun invalidateRealtime(
        targets: Set<ConnectorTarget>,
        accountAccessChanged: Boolean,
        resync: Boolean,
    ) {
        if (!authorized()) return
        if (!resync && !accountAccessChanged && targets.isEmpty()) return
        val hasCustomTarget = targets.any { it is ConnectorTarget.Custom }
        val selectedTarget = mutableState.value.target
        val selectedAffected = resync || accountAccessChanged || selectedTarget in targets
        if (resync || accountAccessChanged) {
            recentServices.clear()
            receiptAccountReads.keys.toList().forEach(::invalidateReceiptAccountRead)
        } else {
            for (target in targets) {
                recentServices.remove(target)
                invalidateReceiptAccountRead(target)
            }
        }
        if (!canLoad()) return
        refreshDirectory(
            browse = resync,
            accounts = true,
            custom = resync || accountAccessChanged || hasCustomTarget,
        )
        if (selectedAffected && selectedTarget != null) {
            if (resync || selectedTarget is ConnectorTarget.Custom) detailRead.refresh()
            else detailRead.join()
            refreshAccounts(selectedTarget, invalidate = true)
            refreshImpact()
        }
    }

    private fun clearRecentServicePermissions() {
        recentServices.retainEntries { _, snapshot ->
            val cleared =
                snapshot.value.copy(
                    permissions = ConnectorRead(),
                    permissionGrants = ConnectorRead(),
                )
            freshestMemorySnapshotMark(cleared.detail.confirmedAt, cleared.accounts.confirmedAt)
                ?.let { TimedMemorySnapshot(cleared, it) }
        }
    }

    private fun clearRecentServiceAccounts() {
        recentServices.retainEntries { _, snapshot ->
            val cleared =
                snapshot.value.copy(
                    accounts = ConnectorRead(),
                    permissionGrants = ConnectorRead(),
                )
            freshestMemorySnapshotMark(
                    cleared.detail.confirmedAt,
                    cleared.accounts.confirmedAt,
                    cleared.permissions.confirmedAt,
                )
                ?.let { TimedMemorySnapshot(cleared, it) }
        }
    }

    private fun evictServiceAccounts(target: ConnectorTarget) {
        if (target is ConnectorTarget.Builtin) service.directory.rejectAccounts()
        invalidateRename(target)
        permissions.forgetGrants(target)
        overviewAttempt?.updates?.set(target, null)
        val denied =
            ConnectorRead<List<ConnectorSavedAccount>>(
                failure = ConnectorReadFailure.Unavailable,
                confirmedAt = snapshotClock.markNow(),
            )
        updateRecentService(target) { cached -> cached.copy(accounts = denied) }
        mutableState.update { state ->
            state.copy(
                accounts = if (state.target == target) denied else state.accounts,
                unavailableAccountTargets = state.unavailableAccountTargets + target,
                cachedAccounts = if (state.target == target) null else state.cachedAccounts,
                connected = state.connected.copy(data = state.connected.data?.minus(target)),
            )
        }
    }

    private fun evictServicePolicies(target: ConnectorTarget) {
        fun clearPolicies(accounts: List<ConnectorSavedAccount>) = accounts.map {
            if (it.policy == null) it else it.copy(policy = null)
        }

        updateRecentService(target) { cached -> cached.copy(accounts = ConnectorRead()) }
        mutableState.update { state ->
            val overview = state.connected.data
            val connectedService = overview?.get(target)
            val updatedOverview =
                if (overview == null || connectedService == null) overview
                else
                    overview +
                        (target to
                            connectedService.copy(
                                accounts = clearPolicies(connectedService.accounts),
                            ))
            state.copy(
                connected = state.connected.copy(data = updatedOverview),
                accounts =
                    if (state.target == target)
                        state.accounts.copy(
                            data = state.accounts.data?.let(::clearPolicies),
                            confirmedAt = null,
                        )
                    else state.accounts,
                cachedAccounts =
                    if (state.target == target)
                        state.cachedAccounts?.let {
                            it.copy(data = it.data?.let(::clearPolicies), confirmedAt = null)
                        }
                    else state.cachedAccounts,
            )
        }
    }

    private fun invalidateAccountPolicy(
        target: ConnectorTarget,
        connectionId: String,
        mayHaveSaved: Boolean,
    ) {
        if (!authorized()) return
        invalidateReceiptAccountRead(target)
        fun clearPolicy(accounts: List<ConnectorSavedAccount>) = accounts.map { account ->
            if (account.id == connectionId && account.policy != null) account.copy(policy = null)
            else account
        }

        val restartAccounts = mutableState.value.target == target && accountsRead.running
        if (restartAccounts) accountsRead.cancel()
        updateRecentService(target) { cached ->
            val updatedAccounts =
                cached.accounts.copy(
                    data = cached.accounts.data?.let(::clearPolicy),
                    confirmedAt = null,
                )
            cached.copy(accounts = updatedAccounts)
        }
        mutableState.update { state ->
            val overview = state.connected.data
            val connectedService = overview?.get(target)
            val updatedOverview =
                if (overview == null || connectedService == null) overview
                else
                    overview +
                        (target to
                            connectedService.copy(
                                accounts = clearPolicy(connectedService.accounts),
                            ))
            state.copy(
                connected = state.connected.copy(data = updatedOverview),
                accounts =
                    if (state.target == target)
                        state.accounts.copy(
                            data = state.accounts.data?.let(::clearPolicy),
                            startedAt = state.accounts.startedAt.takeUnless { restartAccounts },
                            confirmedAt = null,
                        )
                    else state.accounts,
                cachedAccounts =
                    if (state.target == target)
                        state.cachedAccounts?.let { cached ->
                            cached.copy(
                                data = cached.data?.let(::clearPolicy),
                                confirmedAt = null,
                            )
                        }
                    else state.cachedAccounts,
            )
        }
        if ((restartAccounts || mayHaveSaved) && mutableState.value.target == target && canLoad()) {
            refreshAccounts(target)
        }
    }

    private fun cancelWorkExcept(callerJob: Job?) {
        cancelReads()
        customEditorIconJob = cancelOtherJob(customEditorIconJob, callerJob)
        customEditorSaveJob = cancelOtherJob(customEditorSaveJob, callerJob)
        permissions.cancelWritesExcept(callerJob)
        authorization.cancelJobsExcept(callerJob)
    }

    private fun evictConnectorSnapshots(callerJob: Job? = null, evictPolicies: Boolean = true) {
        renameEditor = null
        customAuthorization.clear()
        mutableState.value.customEditor?.session?.clearSensitiveInput()
        permissions.resetOnEviction()
        cancelWorkExcept(callerJob)
        val keepCallerAction = authorization.isCallerAction(callerJob)
        authorization.resetOnEviction(keepCallerAction)
        recentMatches.clear()
        recentServices.clear()
        if (evictPolicies) memberPolicies.clearAll(callerJob)
        updateDefinitions { state ->
            state.copy(
                browse = ConnectorRead(),
                connected = ConnectorRead(),
                unavailableAccountTargets = emptySet(),
                customConnectors = ConnectorRead(),
                matches = state.matches?.copy(entries = ConnectorRead()),
                selectedPreview = null,
                detail = ConnectorRead(),
                accounts = ConnectorRead(),
                cachedAccounts = null,
                permissions = ConnectorRead(),
                permissionGrants = ConnectorRead(),
                permissionDraft = ConnectorFirewallDraft(),
                permissionSave = ConnectorPermissionSave.Idle,
                permissionsOpen = false,
                impact = state.impact?.let { ConnectorImpact.Checking(it.accountId) },
                action = state.action.takeIf { keepCallerAction },
                customEditor = null,
                createdCustomConnector = null,
            )
        }
    }

    private fun reportSessionFailure(error: Exception, callerJob: Job? = null) {
        if (error.isUnauthenticatedFailure()) {
            evictConnectorSnapshots(callerJob)
        }
        notifySessionFailure(error)
        authorization.clearIfUnauthorized()
        if (!authorized()) customAuthorization.clear()
    }

    private fun notifySessionFailure(error: Exception) {
        if (error.isWorkspaceSessionFailure()) sessionFailure(error)
    }

    private fun canLoad(): Boolean = authorized() && open && foreground

    private fun updateRecentService(
        target: ConnectorTarget,
        transform: (ServiceReadSnapshot) -> ServiceReadSnapshot,
    ) {
        recentServices.getFresh(target)?.let { putRecentService(target, transform(it)) }
    }

    private fun putRecentService(target: ConnectorTarget, snapshot: ServiceReadSnapshot) {
        val freshest =
            freshestMemorySnapshotMark(
                snapshot.detail.confirmedAt,
                snapshot.accounts.confirmedAt,
                snapshot.permissions.confirmedAt,
                snapshot.permissionGrants.confirmedAt,
            )
        if (freshest != null) {
            recentServices.putSnapshot(target, TimedMemorySnapshot(snapshot, freshest))
        } else {
            recentServices.remove(target)
        }
    }
}

private fun ConnectedService.withStatuses(
    statuses: Map<String, ConnectorAccountStatus>,
    preserveScopeMismatch: Boolean = false,
): ConnectedService =
    copy(
        accounts =
            accounts.map { account ->
                val status = statuses[account.id] ?: account.status
                if (
                    preserveScopeMismatch &&
                        account.status == ConnectorAccountStatus.UpdatePermissions &&
                        status == ConnectorAccountStatus.Connected
                )
                    account
                else account.copy(status = status)
            },
    )
