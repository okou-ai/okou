package ai.okou.android.connectors

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.TimedMemorySnapshot
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isUnauthenticatedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.freshestMemorySnapshotMark
import ai.okou.android.markContentReadStart
import ai.okou.android.nextPaneFeedbackOrder
import ai.okou.android.normalizedRenameName
import ai.okou.android.state.ConnectorDirectoryScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.Clock
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl

private const val RECENT_READ_LIMIT = 8

internal class ConnectorReadRunner(
    private val scope: CoroutineScope,
    private val mutableState: MutableStateFlow<ConnectorUiState>,
    private val snapshotClock: TimeSource,
    private val canLoad: () -> Boolean,
    private val reportSessionFailure: (Exception, Job?) -> Unit,
) {
    fun clearColdReadFailure(
        read: ConnectorRead<*>,
        update: (ConnectorUiState) -> ConnectorUiState,
    ) {
        if (read.data == null && read.failureRound != null) mutableState.update(update)
    }

    fun launchTracked(assign: (Job) -> Unit, block: suspend CoroutineScope.() -> Unit): Job =
        scope
            .launch(start = CoroutineStart.LAZY) { block() }
            .also {
                assign(it)
                it.start()
            }

    fun <T> launchTimedRead(
        assign: (Job) -> Unit,
        state: (ConnectorUiState) -> ConnectorRead<T>,
        replace: (ConnectorUiState, ConnectorRead<T>) -> ConnectorUiState,
        read: suspend () -> Unit,
    ): Job =
        launchTracked(assign) {
            if (!canLoad()) return@launchTracked
            withConnectorReadClock<T>(
                snapshotClock,
                update = { transform ->
                    mutableState.update { replace(it, transform(state(it))) }
                },
            ) {
                read()
            }
        }

    suspend fun <T : Any> load(read: suspend () -> T, publish: (ConnectorRead<T>) -> Unit) {
        val callerJob = currentCoroutineContext()[Job]
        retryConnectorRead(
            read,
            canRead = canLoad,
            onError = { reportSessionFailure(it, callerJob) },
            publish = {
                publish(
                    if (it.isConfirmed) it.copy(confirmedAt = snapshotClock.markNow())
                    else it.copy(failureRound = nextPaneFeedbackOrder()),
                )
            },
        )
    }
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
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    realtimeInvalidations: Flow<ConnectorRealtimeInvalidation> = emptyFlow(),
    private val onPermissionsSaved: () -> Unit = {},
    private val onAccountChanged: ((target: ConnectorTarget, connectionId: String?) -> Unit)? =
        null,
    private val wallClock: Clock = Clock.System,
    private val sessionFailure: (Exception) -> Unit,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ConnectorUiState())
    val uiState = mutableState.asStateFlow()
    var renameEditor by mutableStateOf<ConnectorRenameEditor?>(null)
        private set

    private val recentMatches =
        TimedLruSnapshots<ConnectorBrowseFilter, ConnectorRead<ConnectorBrowse>>(
            RECENT_READ_LIMIT,
            snapshotClock,
        )
    private val recentServices =
        TimedLruSnapshots<ConnectorTarget, ServiceReadSnapshot>(RECENT_READ_LIMIT, snapshotClock)
    private var browseJob: Job? = null
    private var connectedJob: Job? = null
    private var customConnectorsJob: Job? = null
    private var browseRefreshPending = false
    private var connectedRefreshPending = false
    private var customConnectorsRefreshPending = false
    private var accountsDeniedDuringOverview = emptySet<ConnectorTarget>()
    private var inspectionJob: Job? = null
    private var matchesJob: Job? = null
    private var detailJob: Job? = null
    private var accountsJob: Job? = null
    private var impactJob: Job? = null
    private var customEditorIconJob: Job? = null
    private var customEditorSaveJob: Job? = null
    private var pendingOAuthWrite: Pair<CustomConnectorEditorSession, CustomConnectorWriteInput>? =
        null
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

    private val reads: ConnectorReadRunner =
        ConnectorReadRunner(
            scope = viewModelScope,
            mutableState = mutableState,
            snapshotClock = snapshotClock,
            canLoad = ::canLoad,
            reportSessionFailure = ::reportSessionFailure,
        )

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
                if (canLoad()) {
                    refreshDirectory()
                    refreshDetail()
                }
            },
            onPolicyAccountMissing = { target, id ->
                replaceAccount(ConnectorAccountTarget(target, id), id) { null }
                recentServices.remove(target)
                if (canLoad()) {
                    refreshDirectory()
                    refreshDetail()
                }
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
            reads = reads,
            mutableState = mutableState,
            snapshotClock = snapshotClock,
            wallClock = wallClock,
            authorized = authorized,
            canLoad = ::canLoad,
            onPermissionsSaved = onPermissionsSaved,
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
            readAccounts = ::readAccounts,
            publishAccounts = { target, accounts -> publishAccounts(target, accounts) },
            invalidateConnectionReads = ::invalidateConnectionReads,
            cancelAccountReads = ::cancelAccountReads,
            refreshDirectory = { browse -> refreshDirectory(browse = browse) },
            refreshDetail = ::refreshDetail,
            cancelPolicyAccount = memberPolicies::cancelAccount,
        )

    init {
        viewModelScope.launch {
            permissionInvalidations.collect {
                if (it != ConnectorPermissionInvalidation.EditorSaved && authorized()) {
                    permissions.invalidate()
                }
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
                        readAccounts(target)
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
        pendingOAuthWrite = null
        mutableState.value.customEditor?.session?.clearSensitiveInput()
    }

    fun setOpen(open: Boolean, loadBrowse: Boolean = true, loadCustom: Boolean = loadBrowse) {
        val browseChanged = this.loadBrowse != loadBrowse
        val customChanged = this.loadCustom != loadCustom
        this.loadBrowse = loadBrowse
        this.loadCustom = loadCustom
        if (this.open == open) {
            if (open && (browseChanged || customChanged)) {
                if (browseChanged && !loadBrowse) {
                    browseRefreshPending = false
                    browseJob?.cancel()
                    mutableState.update { state ->
                        if (state.browse.startedAt == null) state
                        else state.copy(browse = state.browse.copy(startedAt = null))
                    }
                }
                if (customChanged && !loadCustom) {
                    customConnectorsRefreshPending = false
                    customConnectorsJob?.cancel()
                    mutableState.update { state ->
                        if (state.customConnectors.startedAt == null) state
                        else
                            state.copy(
                                customConnectors = state.customConnectors.copy(startedAt = null),
                            )
                    }
                }
                if (foreground) {
                    val refreshBrowse = browseChanged && loadBrowse
                    val refreshCustom = customChanged && loadCustom
                    if (refreshBrowse || refreshCustom) {
                        mutableState.update {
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
            mutableState.update { state ->
                val accounts = state.accounts.confirmed().retaining(state.cachedAccounts).forEntry()
                state.copy(
                    browse = if (loadBrowse) state.browse.forEntry() else state.browse,
                    connected = state.connected.forEntry(),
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
        cancelReads()
        impactJob?.cancel()
        authorization.pauseVerification()
        customAuthorization.pause()
    }

    fun resume() {
        foreground = true
        if (open) refreshVisible()
    }

    fun enterDirectoryTab(scope: ConnectorDirectoryScope) {
        val wantsBrowse = scope == ConnectorDirectoryScope.All
        mutableState.update { state ->
            val matches = state.matches?.let { it.copy(entries = it.entries.forEntry()) }
            state.copy(
                browse = if (wantsBrowse && loadBrowse) state.browse.forEntry() else state.browse,
                connected = state.connected.forEntry(),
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
        mutableState.value.impact?.let { refreshImpact(it.accountId) }
        authorization.refreshPendingVerification()
        customAuthorization.resume()
    }

    private fun refreshDirectory(
        browse: Boolean = true,
        accounts: Boolean = true,
        custom: Boolean = true,
    ) {
        if (loadBrowse && browse) {
            if (browseJob?.isActive == true) {
                browseRefreshPending = true
            } else {
                browseRefreshPending = false
                reads.launchTracked({ browseJob = it }) {
                    if (!canLoad()) return@launchTracked
                    val startedAt = markContentReadStart(snapshotClock)
                    mutableState.update { it.copy(browse = it.browse.starting(startedAt)) }
                    try {
                        do {
                            browseRefreshPending = false
                            reads.load({ service.discover(null, null) }) { read ->
                                val unavailable = read.failure == ConnectorReadFailure.Unavailable
                                if (unavailable) {
                                    browseRefreshPending = false
                                    matchesJob?.cancel()
                                    recentMatches.clear()
                                }
                                mutableState.update { state ->
                                    state.copy(
                                        browse = read.retaining(state.browse),
                                        selectedPreview =
                                            state.selectedPreview?.takeUnless {
                                                unavailable && !it.isCustom
                                            },
                                        matches =
                                            if (unavailable) state.matches?.copy(entries = read)
                                            else state.matches,
                                    )
                                }
                            }
                        } while (isActive && canLoad() && loadBrowse && browseRefreshPending)
                    } finally {
                        if (browseJob === coroutineContext.job) browseJob = null
                        mutableState.update { state ->
                            if (state.browse.startedAt === startedAt)
                                state.copy(browse = state.browse.copy(startedAt = null))
                            else state
                        }
                    }
                }
            }
        }
        if (loadCustom && custom) {
            if (customConnectorsJob?.isActive == true) {
                customConnectorsRefreshPending = true
            } else {
                customConnectorsRefreshPending = false
                reads.launchTracked({ customConnectorsJob = it }) {
                    if (!canLoad()) return@launchTracked
                    val startedAt = markContentReadStart(snapshotClock)
                    mutableState.update {
                        it.copy(customConnectors = it.customConnectors.starting(startedAt))
                    }
                    try {
                        do {
                            customConnectorsRefreshPending = false
                            reads.load(service::customConnectors) { read ->
                                val unavailable = read.failure == ConnectorReadFailure.Unavailable
                                if (unavailable) customConnectorsRefreshPending = false
                                val confirmedEditorUpdate =
                                    read.data?.let { list ->
                                        val editorSession = mutableState.value.customEditor?.session
                                        if (editorSession != null && editorSession.isEditing) {
                                            list
                                                .firstOrNull {
                                                    !it.integrationManaged &&
                                                        it.id.equals(
                                                            editorSession.editingId,
                                                            ignoreCase = true,
                                                        )
                                                }
                                                ?.let(::receiveConfirmedCustomEditor)
                                        } else null
                                    }
                                mutableState.update { state ->
                                    state.copy(
                                        customConnectors = read.retaining(state.customConnectors),
                                        selectedPreview =
                                            state.selectedPreview?.takeUnless {
                                                unavailable && it.isCustom
                                            },
                                        customEditor =
                                            reconcileCustomEditorAfterRead(
                                                editor = state.customEditor,
                                                confirmed = confirmedEditorUpdate,
                                            ),
                                    )
                                }
                            }
                        } while (
                            isActive && canLoad() && loadCustom && customConnectorsRefreshPending
                        )
                    } finally {
                        if (customConnectorsJob === coroutineContext.job) {
                            customConnectorsJob = null
                        }
                        mutableState.update { state ->
                            if (state.customConnectors.startedAt === startedAt)
                                state.copy(
                                    customConnectors =
                                        state.customConnectors.copy(startedAt = null),
                                )
                            else state
                        }
                    }
                }
            }
        }
        if (accounts && authorization.pendingTarget() == null) {
            if (connectedJob?.isActive == true) {
                connectedRefreshPending = true
            } else {
                connectedRefreshPending = false
                reads.launchTracked({ connectedJob = it }) {
                    if (!canLoad()) return@launchTracked
                    val startedAt = markContentReadStart(snapshotClock)
                    mutableState.update { it.copy(connected = it.connected.starting(startedAt)) }
                    try {
                        do {
                            connectedRefreshPending = false
                            accountsDeniedDuringOverview = emptySet()
                            reads.load(service::connected) { read ->
                                val value =
                                    read.data?.let { incoming ->
                                        // Keep any denial (or subsequent confirmation) newer than
                                        // this request.
                                        val denied = accountsDeniedDuringOverview
                                        if (denied.isEmpty()) incoming
                                        else
                                            (incoming - denied) +
                                                mutableState.value.connected.data
                                                    .orEmpty()
                                                    .filterKeys { it in denied }
                                    }
                                val unavailable = read.failure == ConnectorReadFailure.Unavailable
                                if (unavailable) {
                                    connectedRefreshPending = false
                                    inspectionJob?.cancel()
                                    memberPolicies.clearAll()
                                    clearRecentServiceAccounts()
                                }
                                mutableState.update { state ->
                                    val connected = value?.mapValues { (target, service) ->
                                        val statuses =
                                            state.connected.data
                                                ?.get(target)
                                                ?.accounts
                                                .orEmpty()
                                                .associate {
                                                    it.id to it.status
                                                }
                                        service.withStatuses(statuses)
                                    }
                                    state.copy(
                                        connected =
                                            read.copy(data = connected).retaining(state.connected),
                                        cachedAccounts =
                                            state.cachedAccounts.takeUnless { unavailable },
                                    )
                                }
                                if (value != null) inspectConnected(value)
                                if (value != null || unavailable) permissions.syncAccountAccess()
                            }
                        } while (
                            isActive &&
                                canLoad() &&
                                authorization.pendingTarget() == null &&
                                connectedRefreshPending
                        )
                    } finally {
                        if (connectedJob === coroutineContext.job) {
                            connectedJob = null
                            accountsDeniedDuringOverview = emptySet()
                        }
                        mutableState.update { state ->
                            if (state.connected.startedAt === startedAt)
                                state.copy(connected = state.connected.copy(startedAt = null))
                            else state
                        }
                    }
                }
            }
        }
    }

    private fun inspectConnected(connected: Map<ConnectorTarget, ConnectedService>) {
        inspectionJob?.cancel()
        reads.launchTracked({ inspectionJob = it }) {
            reads.load({ service.inspect(connected) }) { read ->
                val statuses = read.data
                if (statuses != null) {
                    mutableState.update { state ->
                        val data =
                            state.connected.data?.mapValues { (_, service) ->
                                service.withStatuses(statuses, preserveScopeMismatch = true)
                            }
                        state.copy(connected = state.connected.copy(data = data))
                    }
                }
            }
        }
    }

    fun setFilter(next: ConnectorBrowseFilter?) {
        if (next == filter) return
        filter = next
        matchesJob?.cancel()
        matchesJob = null
        val matches = next?.let {
            ConnectorMatches(it, recentMatches.getFresh(it)?.forEntry() ?: ConnectorRead())
        }
        mutableState.update { it.copy(matches = matches) }
        if (open && foreground) refreshMatches()
    }

    private fun refreshMatches() {
        val selected = filter ?: return
        if (matchesJob?.isActive == true) return
        reads.launchTracked({ matchesJob = it }) {
            if (selected.keyword != null) delay(250)
            if (!canLoad()) return@launchTracked
            val startedAt = markContentReadStart(snapshotClock)
            mutableState.update { state ->
                val matches = state.matches?.takeIf { it.filter == selected } ?: return@update state
                state.copy(matches = matches.copy(entries = matches.entries.starting(startedAt)))
            }
            try {
                reads.load({ service.discover(selected.keyword, selected.category) }) { read ->
                    if (filter != selected) return@load
                    if (read.isConfirmed) {
                        read.confirmedAt?.let { confirmedAt ->
                            recentMatches.putSnapshot(
                                selected,
                                TimedMemorySnapshot(read, confirmedAt),
                            )
                        }
                    }
                    mutableState.update { state ->
                        val previous = state.matches?.takeIf { it.filter == selected }
                        state.copy(
                            matches = ConnectorMatches(selected, read.retaining(previous?.entries)),
                            selectedPreview =
                                state.selectedPreview?.takeUnless {
                                    read.failure == ConnectorReadFailure.Unavailable && !it.isCustom
                                },
                        )
                    }
                }
            } finally {
                mutableState.update { state ->
                    val matches = state.matches ?: return@update state
                    if (matches.entries.startedAt === startedAt)
                        state.copy(
                            matches =
                                matches.copy(entries = matches.entries.copy(startedAt = null)),
                        )
                    else state
                }
            }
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
        impactJob?.cancel()
        impactJob = null
        val cached = target?.let(recentServices::getFresh)
        val accounts = cached?.accounts?.forEntry()
        val detail = cached?.detail?.forEntry() ?: ConnectorRead()
        mutableState.update {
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
        refreshDetail()
    }

    private fun refreshDetail() {
        val target = mutableState.value.target ?: return
        if (detailJob?.isActive != true) {
            reads.clearColdReadFailure(mutableState.value.detail) {
                it.copy(detail = it.detail.confirmed())
            }
            reads.launchTimedRead(
                { detailJob = it },
                { it.detail },
                { state, read -> state.copy(detail = read) },
            ) {
                reads.load({ service.detail(target) }) { read ->
                    val unavailable = read.failure == ConnectorReadFailure.Unavailable
                    val deniedPermissions =
                        if (unavailable || read.data?.hasPermissions == false)
                            ConnectorRead<ConnectorPermissionCatalog>(
                                failure = ConnectorReadFailure.Unavailable,
                                confirmedAt = read.confirmedAt,
                            )
                        else null
                    if (unavailable) invalidateRename(target)
                    if (deniedPermissions != null) {
                        permissions.cancelCatalog()
                        permissions.forgetGrants(target)
                        updateRecentService(target) { cached ->
                            cached.copy(detail = read, permissions = deniedPermissions)
                        }
                    }
                    val confirmedEditorUpdate =
                        read.data?.customDefinition?.let(::receiveConfirmedCustomEditor)
                    val unavailableCustom =
                        (target as? ConnectorTarget.Custom)?.takeIf { unavailable }
                    if (
                        unavailableCustom != null &&
                            mutableState.value.customEditor?.let {
                                !it.saving &&
                                    it.session.editingId?.equals(
                                        unavailableCustom.id,
                                        ignoreCase = true,
                                    ) == true
                            } == true
                    ) {
                        pendingOAuthWrite = null
                    }
                    mutableState.update { state ->
                        state.copy(
                            detail = read.retaining(state.detail),
                            selectedPreview = state.selectedPreview.takeUnless { unavailable },
                            permissions = deniedPermissions ?: state.permissions,
                            customEditor =
                                reconcileCustomEditorAfterRead(
                                    editor = state.customEditor,
                                    confirmed = confirmedEditorUpdate,
                                    unavailableTarget = unavailableCustom,
                                ),
                        )
                    }
                }
            }
        }
        refreshAccounts(target)
    }

    private fun refreshAccounts(target: ConnectorTarget) {
        if (authorization.pendingTarget()?.target != target && accountsJob?.isActive != true) {
            val state = mutableState.value
            if (state.selectedAccountContent == null) {
                reads.clearColdReadFailure(state.accounts) {
                    it.copy(accounts = it.accounts.confirmed())
                }
            }
            reads.launchTimedRead(
                { accountsJob = it },
                { it.accounts },
                { state, read -> state.copy(accounts = read) },
            ) {
                reads.load({ readAccounts(target) }) { read ->
                    if (read.data != null) publishAccounts(target, read.data)
                    else if (read.failure != ConnectorReadFailure.Unavailable) {
                        mutableState.update { state ->
                            state.copy(accounts = read.retaining(state.accounts))
                        }
                    }
                }
            }
        }
    }

    private suspend fun readAccounts(target: ConnectorTarget): List<ConnectorSavedAccount> {
        val callerJob = currentCoroutineContext().job
        try {
            return service.accounts(target) {
                if (authorized()) {
                    evictServicePolicies(target, callerJob)
                    memberPolicies.cancelService(target)
                }
            }
        } catch (error: ApiFailure.Http) {
            currentCoroutineContext().ensureActive()
            if (error.status in 403..404 && authorized()) {
                evictServiceAccounts(target, callerJob)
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

    private fun clearMissingPermissionAccounts(target: ConnectorTarget, callerJob: Job? = null) {
        authorization.invalidateReceiptAccountRead(target, callerJob)
        invalidateRename(target)
        if (connectedJob?.isActive == true) accountsDeniedDuringOverview += target
        if (mutableState.value.target == target && accountsJob !== callerJob) {
            accountsJob?.cancel()
            accountsJob = null
        }
        publishAccounts(target, emptyList(), callerJob)
        memberPolicies.cancelService(target)
    }

    fun prepareDisconnect(id: String) {
        if (!canStartAction() || mutableState.value.currentAccount(id) == null) return
        impactJob?.cancel()
        impactJob = null
        mutableState.update { it.copy(impact = ConnectorImpact(id, ConnectorRead())) }
        refreshImpact(id)
    }

    fun clearImpact() {
        impactJob?.cancel()
        impactJob = null
        mutableState.update { it.copy(impact = null) }
    }

    private fun refreshImpact(id: String) {
        val target = mutableState.value.target ?: return
        if (impactJob?.isActive == true) return
        reads.launchTracked({ impactJob = it }) {
            val callerJob = coroutineContext.job
            retryConnectorRead(
                read = { service.impact(target, id) },
                canRead = { authorized() && open && foreground },
                onError = { reportSessionFailure(it, callerJob) },
                publish = { read ->
                    mutableState.update { state ->
                        state.copy(
                            impact = ConnectorImpact(id, read.retaining(state.impact?.read)),
                        )
                    }
                },
            )
        }
    }

    fun openRename(id: String, fallbackName: String) {
        if (!canStartAction()) return
        val state = mutableState.value
        val target = state.target ?: return
        if (state.detail.failure == ConnectorReadFailure.Unavailable) return
        val account = state.accounts.data?.firstOrNull { it.id == id } ?: return
        renameEditor =
            ConnectorRenameEditor(
                target,
                id,
                account.displayName ?: account.identity ?: fallbackName,
            )
    }

    fun openPostConnectNaming(id: String): Boolean {
        if (!canStartAction()) return false
        val state = mutableState.value
        val target = state.target ?: return false
        if (state.detail.failure == ConnectorReadFailure.Unavailable) return false
        val account = state.accounts.data?.firstOrNull { it.id == id } ?: return false
        if (!account.displayName.isNullOrBlank()) return false
        renameEditor = ConnectorRenameEditor(target, id, initialName = "", postConnect = true)
        return true
    }

    fun submitRename(editor: ConnectorRenameEditor, name: String) {
        if (renameEditor !== editor) return
        val submitted = normalizedRenameName(name)
        if (rename(editor.accountId, submitted, compareDisplayNameOnly = editor.postConnect)) {
            editor.submitted = submitted
        }
    }

    fun closeRename(editor: ConnectorRenameEditor) {
        if (renameEditor === editor) renameEditor = null
    }

    private fun invalidateRename(target: ConnectorTarget) {
        if (renameEditor?.target?.target == target) renameEditor = null
    }

    fun rename(id: String, name: String, compareDisplayNameOnly: Boolean = false): Boolean {
        if (!canStartAction()) return false
        val label = normalizedRenameName(name)
        if (label.isEmpty() || label.length > CONNECTOR_ACCOUNT_NAME_LIMIT) return false
        val state = mutableState.value
        val selected = state.target ?: return false
        val account = state.accounts.data.orEmpty().firstOrNull { it.id == id } ?: return false
        val confirmedName =
            if (compareDisplayNameOnly) account.displayName
            else account.displayName ?: account.identity
        if (confirmedName != null && label == normalizedRenameName(confirmedName)) return false
        val target = ConnectorAccountTarget(selected, id)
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
            val saved = service.rename(target.target, id, label)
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

    fun disconnect(id: String) {
        if (!canStartAction()) return
        val target = mutableState.value.currentAccount(id) ?: return
        val impact = mutableState.value.impact ?: return
        if (impact.accountId != id || impact.read.data == null) return
        authorization.change(target, ConnectorResult.Disconnected) {
            service.disconnect(target.target, id)
            replaceAccount(target, id) { null }
        }
    }

    fun shareCustomConnector(id: String, mode: CustomConnectorAccessMode): Boolean {
        if (!canStartDefinitionAction()) return false
        val definition = selectedCustomDefinition(id) ?: return false
        val access = definition.access?.takeIf { it.owner } ?: return false
        if (access.mode == mode) return false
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

    fun deleteCustomConnector(id: String): Boolean {
        if (!canStartDefinitionAction()) return false
        val definition = selectedCustomDefinition(id) ?: return false
        if (definition.access?.owner != true) return false
        val target = ConnectorTarget.Custom(id)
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
                service.deleteCustomConnector(id)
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
        pendingOAuthWrite = null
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
        pendingOAuthWrite = null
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
        pendingOAuthWrite = null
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
            state.copy(customEditor = current.copy(problem = null))
        }
    }

    fun requestCustomEditorSave(): Boolean {
        if (!authorized()) return false
        val editor = mutableState.value.customEditor ?: return false
        if (editor.saving || editor.iconLoading) return false
        if (editor.problem == CustomConnectorSaveProblem.Unavailable) return false
        if (editor.session.isEditing && editor.session.baseline?.canEdit == false) return false
        if (!editor.session.canSubmit) return false
        val input = editor.session.buildWriteInput()
        if (editor.session.isEditing && editor.session.disconnectsOAuthConnections(input)) {
            pendingOAuthWrite = editor.session to input
            mutableState.update { state ->
                val current =
                    state.customEditor?.takeIf { it.session === editor.session }
                        ?: return@update state
                state.copy(
                    customEditor = current.copy(oauthConfirmPending = true, problem = null),
                )
            }
            return true
        }
        return submitCustomEditorWrite(editor.session, input)
    }

    fun confirmCustomEditorOAuthSave(): Boolean {
        if (!authorized()) return false
        val editor = mutableState.value.customEditor ?: return false
        if (editor.saving || editor.iconLoading || !editor.oauthConfirmPending) return false
        if (editor.problem == CustomConnectorSaveProblem.Unavailable) return false
        if (editor.session.isEditing && editor.session.baseline?.canEdit == false) return false
        val pending = pendingOAuthWrite?.takeIf { it.first === editor.session } ?: return false
        return submitCustomEditorWrite(editor.session, pending.second)
    }

    fun dismissCustomEditorOAuthConfirm() {
        val editor = mutableState.value.customEditor ?: return
        if (editor.saving) return
        pendingOAuthWrite = null
        mutableState.update { state ->
            val current =
                state.customEditor?.takeIf { it.session === editor.session } ?: return@update state
            state.copy(customEditor = current.copy(oauthConfirmPending = false))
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
        var launched: Job? = null
        launched = viewModelScope.launch {
            val callerJob = currentCoroutineContext()[Job]
            try {
                val saved =
                    if (session.isCreate) {
                        service.createCustomConnector(input)
                    } else {
                        service.updateCustomConnector(checkNotNull(session.editingId), input)
                    }
                if (!authorized()) return@launch
                pendingOAuthWrite = null
                session.clearSensitiveInput()
                invalidateConnectionReads()
                if (session.isCreate) {
                    applyCreatedCustomConnector(saved)
                    if (canLoad()) {
                        refreshDirectory(browse = false, accounts = false, custom = true)
                    }
                } else {
                    applyUpdatedCustomConnector(saved)
                    if (canLoad()) {
                        refreshDirectory(browse = false, accounts = true, custom = true)
                        refreshDetail()
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reportSessionFailure(error, callerJob)
                if (!authorized()) return@launch
                pendingOAuthWrite = null
                val problem = mapCustomEditorSaveProblem(error)
                if (session.isEditing) {
                    val target = ConnectorTarget.Custom(checkNotNull(session.editingId))
                    val uncertain =
                        error is ApiFailure &&
                            error.hasUncertainResponse() &&
                            !error.connectionFailed()
                    when {
                        error is ApiFailure.Http && error.status == 404 ->
                            evictMissingCustomConnector(target)
                        (error is ApiFailure.Http && error.status == 403) || uncertain ->
                            refreshCustomDefinitionAfterFailure(
                                target,
                                refreshAccounts = uncertain,
                            )
                    }
                } else if (
                    error is ApiFailure &&
                        error.hasUncertainResponse() &&
                        !error.connectionFailed() &&
                        canLoad()
                ) {
                    refreshDirectory(browse = false, accounts = false, custom = true)
                }
                mutableState.update { state ->
                    val current =
                        state.customEditor?.takeIf { it.session === session } ?: return@update state
                    state.copy(
                        customEditor =
                            current.copy(
                                saving = false,
                                oauthConfirmPending = false,
                                problem = problem,
                            ),
                    )
                }
            } finally {
                if (customEditorSaveJob === launched) {
                    customEditorSaveJob = null
                }
            }
        }
        customEditorSaveJob = launched
        return true
    }

    private fun applyCreatedCustomConnector(saved: CustomConnectorDefinition) {
        val now = snapshotClock.markNow()
        val entry = saved.toConnectorEntry()
        val detail =
            ConnectorServiceDetail(
                entry = entry,
                methods = emptyList(),
                googleSecurityWarning = false,
                hasPermissions = false,
                customDefinition = saved,
            )
        putRecentService(
            saved.target,
            ServiceReadSnapshot(
                detail = ConnectorRead(detail, confirmedAt = now),
                accounts = ConnectorRead(emptyList(), confirmedAt = now),
                permissions =
                    ConnectorRead(failure = ConnectorReadFailure.Unavailable, confirmedAt = now),
                permissionGrants =
                    ConnectorRead(failure = ConnectorReadFailure.Unavailable, confirmedAt = now),
            ),
        )
        mutableState.update { state ->
            val updatedList =
                state.customConnectors.data?.filterNot { it.target == saved.target }?.plus(saved)
                    ?: listOf(saved)
            state.copy(
                customConnectors =
                    state.customConnectors.copy(data = updatedList, confirmedAt = now),
                customEditor = null,
                createdCustomConnector = saved,
            )
        }
        select(saved.target, entry)
    }

    private fun applyUpdatedCustomConnector(saved: CustomConnectorDefinition) {
        val now = snapshotClock.markNow()
        val entry = saved.toConnectorEntry()
        val detail =
            ConnectorServiceDetail(
                entry = entry,
                methods = emptyList(),
                googleSecurityWarning = false,
                hasPermissions = false,
                customDefinition = saved,
            )
        updateRecentService(saved.target) { cached ->
            cached.copy(detail = ConnectorRead(detail, confirmedAt = now))
        }
        mutableState.update { state ->
            val updatedList =
                state.customConnectors.data?.map { existing ->
                    if (existing.target == saved.target) saved else existing
                }
            val updatedConnected =
                state.connected.data?.let { overview ->
                    val existing = overview[saved.target]
                    if (existing == null) overview
                    else overview + (saved.target to existing.copy(entry = entry))
                }
            state.copy(
                customConnectors = state.customConnectors.copy(data = updatedList),
                connected = state.connected.copy(data = updatedConnected),
                detail =
                    if (state.target == saved.target) ConnectorRead(detail, confirmedAt = now)
                    else state.detail,
                selectedPreview =
                    if (state.selectedPreview?.target == saved.target) entry
                    else state.selectedPreview,
                customEditor = null,
            )
        }
    }

    private data class ConfirmedCustomEditorUpdate(
        val session: CustomConnectorEditorSession,
        val restoredEditAccess: Boolean,
        val canEdit: Boolean,
    )

    private fun receiveConfirmedCustomEditor(
        definition: CustomConnectorDefinition,
    ): ConfirmedCustomEditorUpdate? {
        val session = mutableState.value.customEditor?.session ?: return null
        val wasRevoked = session.baseline?.canEdit == false
        if (!session.receiveConfirmed(definition)) return null
        if (!definition.canEdit && pendingOAuthWrite?.first === session) {
            pendingOAuthWrite = null
        }
        return ConfirmedCustomEditorUpdate(
            session = session,
            restoredEditAccess = wasRevoked && definition.canEdit,
            canEdit = definition.canEdit,
        )
    }

    private fun reconcileCustomEditorAfterRead(
        editor: CustomConnectorEditorState?,
        confirmed: ConfirmedCustomEditorUpdate? = null,
        unavailableTarget: ConnectorTarget.Custom? = null,
    ): CustomConnectorEditorState? {
        if (editor == null) return null
        if (
            unavailableTarget != null &&
                !editor.saving &&
                editor.session.editingId?.equals(unavailableTarget.id, ignoreCase = true) == true
        ) {
            return editor.copy(
                oauthConfirmPending = false,
                problem = CustomConnectorSaveProblem.Unavailable,
            )
        }
        if (confirmed == null || editor.session !== confirmed.session) return editor
        if (!confirmed.canEdit) {
            val nextProblem =
                if (editor.problem == CustomConnectorSaveProblem.Unavailable) null
                else editor.problem
            return if (
                !editor.saving && (editor.oauthConfirmPending || nextProblem != editor.problem)
            ) {
                editor.copy(oauthConfirmPending = false, problem = nextProblem)
            } else {
                editor
            }
        }
        val clearedProblem =
            when (editor.problem) {
                CustomConnectorSaveProblem.Forbidden -> confirmed.restoredEditAccess
                CustomConnectorSaveProblem.Unavailable -> true
                else -> false
            }
        return if (clearedProblem) editor.copy(problem = null) else editor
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
            error is ApiFailure.Network -> CustomConnectorSaveProblem.Network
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
        val target = ConnectorTarget.Custom(id)
        if (state.target != target) return null
        return state.detail.data?.customDefinition ?: state.userCustomByTarget?.get(target)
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
        mutableState.update { state ->
            val updatedCustom =
                state.customConnectors.data?.map { definition ->
                    if (definition.target == target) definition.withMode() else definition
                }
            val updatedConnected =
                state.connected.data?.let { overview ->
                    val existing = overview[target]
                    if (existing == null) overview
                    else overview + (target to existing.copy(entry = existing.entry.withMode()))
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
        impactJob?.cancel()
        impactJob = null
        invalidateRename(target)
        if (customAuthorization.state.value?.connector?.target == target) {
            customAuthorization.clear()
        }
        memberPolicies.cancelService(target)
        memberPolicies.dismissPolicyFailures { it.target == target }
        recentServices.remove(target)
        mutableState.update { state ->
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

    fun onNativeAuthorizationReturn(attemptId: String): Boolean {
        val builtin = authorization.onNativeAuthorizationReturn(attemptId)
        val custom = open && customAuthorization.onNativeAuthorizationReturn(attemptId)
        return builtin || custom
    }

    fun dismissAction() = authorization.dismissAction()

    private fun invalidateConnectionReads() {
        detailJob?.cancel()
        accountsJob?.cancel()
        invalidateDirectoryConnectionReads()
    }

    private fun invalidateDirectoryConnectionReads() {
        browseRefreshPending = false
        customConnectorsRefreshPending = false
        connectedRefreshPending = false
        browseJob?.cancel()
        customConnectorsJob?.cancel()
        connectedJob?.cancel()
        inspectionJob?.cancel()
        mutableState.update {
            if (
                it.browse.startedAt == null &&
                    it.connected.startedAt == null &&
                    it.customConnectors.startedAt == null
            )
                it
            else
                it.copy(
                    browse = it.browse.copy(startedAt = null),
                    connected = it.connected.copy(startedAt = null),
                    customConnectors = it.customConnectors.copy(startedAt = null),
                )
        }
    }

    private fun cancelAccountReads() {
        connectedRefreshPending = false
        connectedJob?.cancel()
        inspectionJob?.cancel()
        accountsJob?.cancel()
    }

    private fun cancelReads() {
        invalidateConnectionReads()
        matchesJob?.cancel()
        permissions.cancelReads()
        mutableState.update { state ->
            val matches = state.matches ?: return@update state
            if (matches.entries.startedAt == null) state
            else
                state.copy(matches = matches.copy(entries = matches.entries.copy(startedAt = null)))
        }
    }

    private fun cancelDetailReads() {
        detailJob?.cancel()
        accountsJob?.cancel()
    }

    private fun replaceAccount(
        target: ConnectorAccountTarget,
        id: String,
        replace: (ConnectorSavedAccount) -> ConnectorSavedAccount?,
    ) {
        if (!authorized()) return
        val connectorTarget = target.target
        authorization.invalidateReceiptAccountRead(connectorTarget)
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

    private fun publishAccounts(
        target: ConnectorTarget,
        accounts: List<ConnectorSavedAccount>,
        callerJob: Job? = null,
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
            val knownServices = state.connected.data
            // The account read has no catalog data. Keep the overview's current entry.
            val entry =
                knownServices?.get(target)?.entry
                    ?: state.detail.data?.entry?.takeIf { it.target == target }
                    ?: (target as? ConnectorTarget.Custom)?.let { customTarget ->
                        state.userCustomByTarget?.get(customTarget)?.toConnectorEntry()
                    }
                    ?: cached?.detail?.data?.entry
            val services =
                when {
                    knownServices == null -> null
                    accounts.isEmpty() -> knownServices - target
                    entry != null -> knownServices + (target to ConnectedService(entry, accounts))
                    else -> knownServices
                }
            state.copy(
                connected = state.connected.copy(data = services),
                accounts = if (state.target == target) confirmed else state.accounts,
                cachedAccounts = if (state.target == target) null else state.cachedAccounts,
                permissionGrants =
                    if (
                        state.target == target &&
                            accounts.isNotEmpty() &&
                            state.accounts.data.isNullOrEmpty() &&
                            state.permissionGrants.failure == ConnectorReadFailure.Unavailable
                    )
                        ConnectorRead()
                    else state.permissionGrants,
            )
        }
        if (accounts.isEmpty()) permissions.forgetGrants(target, callerJob)
        if (mutableState.value.target == target) permissions.syncAccountAccess(callerJob)
    }

    fun invalidateExternalChange(target: ConnectorTarget, connectionId: String?) {
        if (!authorized()) return
        connectionId?.let { memberPolicies.cancelAccount(target, it) }
        recentServices.remove(target)
        authorization.invalidateReceiptAccountRead(target)
        connectedRefreshPending = false
        connectedJob?.cancel()
        connectedJob = null
        inspectionJob?.cancel()
        inspectionJob = null
        if (target is ConnectorTarget.Custom) {
            customConnectorsRefreshPending = false
            customConnectorsJob?.cancel()
            customConnectorsJob = null
        }
        val selected = mutableState.value.target == target
        if (selected) {
            accountsJob?.cancel()
            accountsJob = null
            if (target is ConnectorTarget.Custom) {
                detailJob?.cancel()
                detailJob = null
            }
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
            selectedTarget?.let(authorization::invalidateReceiptAccountRead)
        } else {
            for (target in targets) {
                recentServices.remove(target)
                authorization.invalidateReceiptAccountRead(target)
            }
        }
        connectedRefreshPending = false
        connectedJob?.cancel()
        connectedJob = null
        inspectionJob?.cancel()
        inspectionJob = null
        if (resync || accountAccessChanged || hasCustomTarget) {
            customConnectorsRefreshPending = false
            customConnectorsJob?.cancel()
            customConnectorsJob = null
        }
        if (selectedAffected && selectedTarget != null) {
            accountsJob?.cancel()
            accountsJob = null
            if (resync || selectedTarget is ConnectorTarget.Custom) {
                detailJob?.cancel()
                detailJob = null
            }
        }
        if (canLoad()) {
            refreshDirectory(
                browse = resync,
                accounts = true,
                custom = resync || accountAccessChanged || hasCustomTarget,
            )
            if (selectedAffected && selectedTarget != null) refreshDetail()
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

    private fun evictServiceAccounts(target: ConnectorTarget, callerJob: Job? = null) {
        authorization.invalidateReceiptAccountRead(target, callerJob)
        invalidateRename(target)
        permissions.forgetGrants(target, callerJob)
        if (connectedJob?.isActive == true) accountsDeniedDuringOverview += target
        val denied =
            ConnectorRead<List<ConnectorSavedAccount>>(
                failure = ConnectorReadFailure.Unavailable,
                confirmedAt = snapshotClock.markNow(),
            )
        updateRecentService(target) { cached -> cached.copy(accounts = denied) }
        if (mutableState.value.target == target && accountsJob !== callerJob) {
            accountsJob?.cancel()
            accountsJob = null
        }
        mutableState.update { state ->
            state.copy(
                accounts = if (state.target == target) denied else state.accounts,
                cachedAccounts = if (state.target == target) null else state.cachedAccounts,
                connected = state.connected.copy(data = state.connected.data?.minus(target)),
            )
        }
    }

    private fun evictServicePolicies(target: ConnectorTarget, callerJob: Job? = null) {
        authorization.invalidateReceiptAccountRead(target, callerJob)
        fun clearPolicies(accounts: List<ConnectorSavedAccount>) = accounts.map {
            if (it.policy == null) it else it.copy(policy = null)
        }

        val restartAccounts =
            mutableState.value.target == target &&
                accountsJob !== callerJob &&
                accountsJob?.isActive == true
        if (restartAccounts) {
            accountsJob?.cancel()
            accountsJob = null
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
                            startedAt = state.accounts.startedAt.takeUnless { restartAccounts },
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
        if (restartAccounts && canLoad()) refreshDetail()
    }

    private fun invalidateAccountPolicy(
        target: ConnectorTarget,
        connectionId: String,
        mayHaveSaved: Boolean,
    ) {
        if (!authorized()) return
        authorization.invalidateReceiptAccountRead(target)
        fun clearPolicy(accounts: List<ConnectorSavedAccount>) = accounts.map { account ->
            if (account.id == connectionId && account.policy != null) account.copy(policy = null)
            else account
        }

        val restartAccounts = mutableState.value.target == target && accountsJob?.isActive == true
        if (restartAccounts) {
            accountsJob?.cancel()
            accountsJob = null
        }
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

    private fun cancelReadsExcept(callerJob: Job?) {
        browseRefreshPending = false
        connectedRefreshPending = false
        customConnectorsRefreshPending = false
        browseJob = cancelOtherJob(browseJob, callerJob)
        connectedJob = cancelOtherJob(connectedJob, callerJob)
        customConnectorsJob = cancelOtherJob(customConnectorsJob, callerJob)
        inspectionJob = cancelOtherJob(inspectionJob, callerJob)
        matchesJob = cancelOtherJob(matchesJob, callerJob)
        detailJob = cancelOtherJob(detailJob, callerJob)
        accountsJob = cancelOtherJob(accountsJob, callerJob)
        permissions.cancelJobsExcept(callerJob)
        impactJob = cancelOtherJob(impactJob, callerJob)
        customEditorIconJob = cancelOtherJob(customEditorIconJob, callerJob)
        customEditorSaveJob = cancelOtherJob(customEditorSaveJob, callerJob)
        authorization.cancelJobsExcept(callerJob)
    }

    private fun evictConnectorSnapshots(callerJob: Job? = null, evictPolicies: Boolean = true) {
        renameEditor = null
        customAuthorization.clear()
        pendingOAuthWrite = null
        mutableState.value.customEditor?.session?.clearSensitiveInput()
        permissions.resetOnEviction()
        cancelReadsExcept(callerJob)
        val keepCallerAction = authorization.isCallerAction(callerJob)
        authorization.resetOnEviction(keepCallerAction)
        recentMatches.clear()
        recentServices.clear()
        if (evictPolicies) memberPolicies.clearAll(callerJob)
        mutableState.update { state ->
            fun <T> ConnectorRead<T>.evicted(keepStartedAt: Boolean) =
                ConnectorRead<T>(startedAt = startedAt.takeIf { keepStartedAt })
            fun <T> ConnectorRead<T>.evicted(job: Job?) =
                evicted(callerJob != null && job === callerJob)
            state.copy(
                browse = state.browse.evicted(browseJob),
                connected = state.connected.evicted(connectedJob),
                customConnectors = state.customConnectors.evicted(customConnectorsJob),
                matches = state.matches?.let { it.copy(entries = it.entries.evicted(matchesJob)) },
                selectedPreview = null,
                detail = state.detail.evicted(detailJob),
                accounts = state.accounts.evicted(accountsJob),
                cachedAccounts = null,
                permissions = state.permissions.evicted(permissions.isCallerCatalogJob(callerJob)),
                permissionGrants =
                    state.permissionGrants.evicted(permissions.isCallerGrantJob(callerJob)),
                permissionDraft = ConnectorFirewallDraft(),
                permissionSave = ConnectorPermissionSave.Idle,
                permissionsOpen = false,
                impact = state.impact?.let { it.copy(read = it.read.evicted(impactJob)) },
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

private fun <T> ConnectorRead<T>.starting(startedAt: TimeMark): ConnectorRead<T> =
    (if (data == null) confirmed() else this).copy(startedAt = startedAt)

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
