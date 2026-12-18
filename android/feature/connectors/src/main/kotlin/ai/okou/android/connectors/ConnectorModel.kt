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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.TimeMark
import kotlin.time.TimeSource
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
    private val onPermissionsSaved: () -> Unit = {},
    private val onAccountChanged: ((slug: String, connectionId: String?) -> Unit)? = null,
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
        TimedLruSnapshots<String, ServiceReadSnapshot>(RECENT_READ_LIMIT, snapshotClock)
    private var browseJob: Job? = null
    private var connectedJob: Job? = null
    private var accountsDeniedDuringOverview = emptySet<String>()
    private var inspectionJob: Job? = null
    private var matchesJob: Job? = null
    private var detailJob: Job? = null
    private var accountsJob: Job? = null
    private var impactJob: Job? = null
    private var open = false
    private var loadBrowse = true
    private var foreground = true
    val isForeground: Boolean
        get() = foreground

    private var filter: ConnectorBrowseFilter? = null

    private val reads: ConnectorReadRunner =
        ConnectorReadRunner(
            scope = viewModelScope,
            mutableState = mutableState,
            snapshotClock = snapshotClock,
            canLoad = ::canLoad,
            reportSessionFailure = ::reportSessionFailure,
        )

    val memberPolicies: ConnectorMemberPolicyStore =
        ConnectorMemberPolicyStore(
            service,
            viewModelScope,
            authorized,
            onUnauthenticated = { callerJob ->
                evictConnectorSnapshots(callerJob, evictPolicies = false)
            },
            onPolicySaved = { slug, id, saved ->
                replaceAccount(ConnectorAccountTarget(slug, id), id) { it.copy(policy = saved) }
                if (canLoad()) {
                    refreshDirectory()
                    refreshDetail()
                }
            },
            onPolicyAccountMissing = { slug, id ->
                replaceAccount(ConnectorAccountTarget(slug, id), id) { null }
                recentServices.remove(slug)
                if (canLoad()) {
                    refreshDirectory()
                    refreshDetail()
                }
            },
            onPolicyInvalidated = ::invalidateAccountPolicy,
            canReportPolicyFailure = { slug -> open && mutableState.value.slug == slug },
            onError = { error ->
                notifySessionFailure(error)
                authorization.clearIfUnauthorized()
            },
        )

    private val permissions: ConnectorPermissionsController =
        ConnectorPermissionsController(
            service = service,
            reads = reads,
            mutableState = mutableState,
            snapshotClock = snapshotClock,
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
            reads = reads,
            mutableState = mutableState,
            clock = clock,
            authorized = authorized,
            isOpen = { open },
            isForeground = { foreground },
            onAccountChanged = onAccountChanged,
            reportSessionFailure = ::reportSessionFailure,
            readAccounts = ::readAccounts,
            publishAccounts = { slug, accounts -> publishAccounts(slug, accounts) },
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
    }

    override fun onCleared() {
        renameEditor = null
    }

    fun setOpen(open: Boolean, loadBrowse: Boolean = true) {
        val browseChanged = this.loadBrowse != loadBrowse
        this.loadBrowse = loadBrowse
        if (this.open == open) {
            if (open && browseChanged) {
                if (!loadBrowse) {
                    browseJob?.cancel()
                    mutableState.update { state ->
                        if (state.browse.startedAt == null) state
                        else state.copy(browse = state.browse.copy(startedAt = null))
                    }
                } else if (foreground) {
                    mutableState.update { it.copy(browse = it.browse.forEntry()) }
                    refreshDirectory(accounts = false)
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
    }

    fun resume() {
        foreground = true
        if (open) refreshVisible()
    }

    fun enterDirectoryTab(connected: Boolean) {
        mutableState.update { state ->
            val matches = state.matches?.let { it.copy(entries = it.entries.forEntry()) }
            state.copy(
                browse = if (!connected && loadBrowse) state.browse.forEntry() else state.browse,
                connected = state.connected.forEntry(),
                matches = matches,
            )
        }
        if (open && foreground) {
            refreshDirectory(browse = !connected)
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
    }

    private fun refreshDirectory(browse: Boolean = true, accounts: Boolean = true) {
        if (loadBrowse && browse && browseJob?.isActive != true) {
            reads.launchTracked({ browseJob = it }) {
                if (!canLoad()) return@launchTracked
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update { it.copy(browse = it.browse.starting(startedAt)) }
                try {
                    reads.load({ service.discover(null, null) }) { read ->
                        val unavailable = read.failure == ConnectorReadFailure.Unavailable
                        if (unavailable) {
                            matchesJob?.cancel()
                            recentMatches.clear()
                        }
                        mutableState.update { state ->
                            state.copy(
                                browse = read.retaining(state.browse),
                                selectedPreview = state.selectedPreview.takeUnless { unavailable },
                                matches =
                                    if (unavailable) state.matches?.copy(entries = read)
                                    else state.matches,
                            )
                        }
                    }
                } finally {
                    mutableState.update { state ->
                        if (state.browse.startedAt === startedAt)
                            state.copy(browse = state.browse.copy(startedAt = null))
                        else state
                    }
                }
            }
        }
        if (accounts && authorization.pendingTarget() == null && connectedJob?.isActive != true) {
            reads.launchTracked({ connectedJob = it }) {
                if (!canLoad()) return@launchTracked
                accountsDeniedDuringOverview = emptySet()
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update { it.copy(connected = it.connected.starting(startedAt)) }
                try {
                    reads.load(service::connected) { read ->
                        val value =
                            read.data?.let { incoming ->
                                // Keep any denial (or subsequent confirmation) newer than this
                                // request.
                                val denied = accountsDeniedDuringOverview
                                if (denied.isEmpty()) incoming
                                else
                                    (incoming - denied) +
                                        mutableState.value.connected.data.orEmpty().filterKeys {
                                            it in denied
                                        }
                            }
                        val unavailable = read.failure == ConnectorReadFailure.Unavailable
                        if (unavailable) {
                            inspectionJob?.cancel()
                            memberPolicies.clearAll()
                            clearRecentServiceAccounts()
                        }
                        mutableState.update { state ->
                            val connected = value?.mapValues { (slug, service) ->
                                val statuses =
                                    state.connected.data?.get(slug)?.accounts.orEmpty().associate {
                                        it.id to it.status
                                    }
                                service.withStatuses(statuses)
                            }
                            state.copy(
                                connected = read.copy(data = connected).retaining(state.connected),
                                cachedAccounts = state.cachedAccounts.takeUnless { unavailable },
                            )
                        }
                        if (value != null) inspectConnected(value)
                        if (value != null || unavailable) permissions.syncAccountAccess()
                    }
                } finally {
                    if (connectedJob === coroutineContext.job)
                        accountsDeniedDuringOverview = emptySet()
                    mutableState.update { state ->
                        if (state.connected.startedAt === startedAt)
                            state.copy(connected = state.connected.copy(startedAt = null))
                        else state
                    }
                }
            }
        }
    }

    private fun inspectConnected(connected: Map<String, ConnectedService>) {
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
                                state.selectedPreview.takeUnless {
                                    read.failure == ConnectorReadFailure.Unavailable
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

    fun select(slug: String?, preview: ConnectorEntry? = null) {
        val previous = mutableState.value
        if (previous.slug == slug) {
            if (preview != null && previous.detail.failure != ConnectorReadFailure.Unavailable) {
                mutableState.update { it.copy(selectedPreview = preview) }
            }
            return
        }
        renameEditor = null
        memberPolicies.dismissPolicyFailures { it.slug != slug }
        previous.slug?.let { previousSlug ->
            val writingPrevious = permissions.isWriting(previousSlug)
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
                putRecentService(previousSlug, snapshot)
            } else recentServices.remove(previousSlug)
        }
        cancelDetailReads()
        hidePermissions()
        impactJob?.cancel()
        impactJob = null
        val cached = slug?.let(recentServices::getFresh)
        val accounts = cached?.accounts?.forEntry()
        val detail = cached?.detail?.forEntry() ?: ConnectorRead()
        mutableState.update {
            it.copy(
                slug = slug,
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
        val slug = mutableState.value.slug ?: return
        if (detailJob?.isActive != true) {
            reads.clearColdReadFailure(mutableState.value.detail) {
                it.copy(detail = it.detail.confirmed())
            }
            reads.launchTimedRead(
                { detailJob = it },
                { it.detail },
                { state, read -> state.copy(detail = read) },
            ) {
                reads.load({ service.detail(slug) }) { read ->
                    val unavailable = read.failure == ConnectorReadFailure.Unavailable
                    val deniedPermissions =
                        if (unavailable || read.data?.hasPermissions == false)
                            ConnectorRead<ConnectorPermissionCatalog>(
                                failure = ConnectorReadFailure.Unavailable,
                                confirmedAt = read.confirmedAt,
                            )
                        else null
                    if (deniedPermissions != null) {
                        invalidateRename(slug)
                        permissions.cancelCatalog()
                        permissions.forgetGrants(slug)
                        updateRecentService(slug) { cached ->
                            cached.copy(detail = read, permissions = deniedPermissions)
                        }
                    }
                    mutableState.update { state ->
                        state.copy(
                            detail = read.retaining(state.detail),
                            selectedPreview = state.selectedPreview.takeUnless { unavailable },
                            permissions = deniedPermissions ?: state.permissions,
                        )
                    }
                }
            }
        }
        refreshAccounts(slug)
    }

    private fun refreshAccounts(slug: String) {
        if (authorization.pendingTarget()?.slug != slug && accountsJob?.isActive != true) {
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
                reads.load({ readAccounts(slug) }) { read ->
                    if (read.data != null) publishAccounts(slug, read.data)
                    else if (read.failure != ConnectorReadFailure.Unavailable) {
                        mutableState.update { state ->
                            state.copy(accounts = read.retaining(state.accounts))
                        }
                    }
                }
            }
        }
    }

    private suspend fun readAccounts(slug: String): List<ConnectorSavedAccount> {
        val callerJob = currentCoroutineContext().job
        try {
            return service.accounts(slug) {
                if (authorized()) {
                    evictServicePolicies(slug, callerJob)
                    memberPolicies.cancelService(slug)
                }
            }
        } catch (error: ApiFailure.Http) {
            currentCoroutineContext().ensureActive()
            if (error.status in 403..404 && authorized()) {
                evictServiceAccounts(slug, callerJob)
                memberPolicies.cancelService(slug)
            }
            throw error
        }
    }

    fun showPermissions() = permissions.show()

    fun hidePermissions(
        slug: String? = mutableState.value.slug,
        discardDraft: Boolean = true,
    ) = permissions.hide(slug, discardDraft)

    fun editPermissions(permissions: List<String>, choice: ConnectorFirewallChoice) =
        this.permissions.edit(permissions, choice)

    fun resetPermissions() = permissions.reset()

    fun savePermissions() = permissions.save()

    private fun clearMissingPermissionAccounts(slug: String, callerJob: Job? = null) {
        authorization.invalidateReceiptAccountRead(slug, callerJob)
        invalidateRename(slug)
        if (connectedJob?.isActive == true) accountsDeniedDuringOverview += slug
        if (mutableState.value.slug == slug && accountsJob !== callerJob) {
            accountsJob?.cancel()
            accountsJob = null
        }
        publishAccounts(slug, emptyList(), callerJob)
        memberPolicies.cancelService(slug)
    }

    fun prepareDisconnect(id: String) {
        if (!authorization.canStart() || mutableState.value.currentAccount(id) == null) return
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
        val slug = mutableState.value.slug ?: return
        if (impactJob?.isActive == true) return
        reads.launchTracked({ impactJob = it }) {
            val callerJob = coroutineContext.job
            retryConnectorRead(
                read = { service.impact(slug, id) },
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
        if (!authorization.canStart()) return
        val state = mutableState.value
        val slug = state.slug ?: return
        if (state.detail.failure == ConnectorReadFailure.Unavailable) return
        val account = state.accounts.data?.firstOrNull { it.id == id } ?: return
        renameEditor =
            ConnectorRenameEditor(
                slug,
                id,
                account.displayName ?: account.identity ?: fallbackName,
            )
    }

    fun submitRename(editor: ConnectorRenameEditor, name: String) {
        if (renameEditor !== editor) return
        val submitted = normalizedRenameName(name)
        if (rename(editor.accountId, submitted)) {
            editor.submitted = submitted
        }
    }

    fun closeRename(editor: ConnectorRenameEditor) {
        if (renameEditor === editor) renameEditor = null
    }

    private fun invalidateRename(slug: String) {
        if (renameEditor?.target?.slug == slug) renameEditor = null
    }

    fun rename(id: String, name: String): Boolean {
        val label = normalizedRenameName(name)
        if (label.isEmpty() || label.length > CONNECTOR_ACCOUNT_NAME_LIMIT) return false
        val state = mutableState.value
        val slug = state.slug ?: return false
        val account = state.accounts.data.orEmpty().firstOrNull { it.id == id } ?: return false
        val confirmedName = account.displayName ?: account.identity
        if (confirmedName != null && label == normalizedRenameName(confirmedName)) return false
        val target = ConnectorAccountTarget(slug, id)
        return authorization.change(target, ConnectorResult.Renamed) {
            val saved = service.rename(target.slug, id, label)
            replaceAccount(target, id) { it.copy(displayName = saved) }
        }
    }

    fun setMemberPolicy(id: String, choice: ConnectorAccountPolicyChoice) {
        val target = mutableState.value.currentAccount(id) ?: return
        if (!authorization.canStart()) return
        val account = mutableState.value.accountsFor(target.slug).find { it.id == id } ?: return
        val key = ConnectorAccountKey(target.slug, id)
        if (account.policy == null && key !in memberPolicies.state.value.pendingPolicies) return
        memberPolicies.savePolicy(target.slug, id, choice, account.policy)
    }

    fun disconnect(id: String) {
        val target = mutableState.value.currentAccount(id) ?: return
        val impact = mutableState.value.impact ?: return
        if (impact.accountId != id || impact.read.data == null) return
        authorization.change(target, ConnectorResult.Disconnected) {
            service.disconnect(target.slug, id)
            replaceAccount(target, id) { null }
        }
    }

    fun startAuthorization(id: String?, methodId: String, values: Map<String, String>) =
        authorization.startAuthorization(id, methodId, values)

    fun openBrowser(launch: (HttpUrl) -> Boolean) = authorization.openBrowser(launch)

    fun completeExternal(code: String) = authorization.completeExternal(code)

    fun checkExternalAuthorization() = authorization.checkExternalAuthorization()

    fun checkAuthorization() = authorization.checkAuthorization()

    fun onNativeAuthorizationReturn(attemptId: String): Boolean =
        authorization.onNativeAuthorizationReturn(attemptId)

    fun dismissAction() = authorization.dismissAction()

    private fun invalidateConnectionReads() {
        browseJob?.cancel()
        detailJob?.cancel()
        cancelAccountReads()
        mutableState.update {
            if (it.browse.startedAt == null && it.connected.startedAt == null) it
            else
                it.copy(
                    browse = it.browse.copy(startedAt = null),
                    connected = it.connected.copy(startedAt = null),
                )
        }
    }

    private fun cancelAccountReads() {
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
        val slug = target.slug
        authorization.invalidateReceiptAccountRead(slug)
        fun update(accounts: List<ConnectorSavedAccount>) = accounts.mapNotNull {
            if (it.id == id) replace(it) else it
        }

        invalidateConnectionReads()
        updateRecentService(slug) { cached ->
            cached.copy(accounts = cached.accounts.copy(data = cached.accounts.data?.let(::update)))
        }
        mutableState.update { state ->
            val overview = state.connected.data
            val service = overview?.get(slug)
            val updated =
                if (overview == null || service == null) overview
                else {
                    val accounts = update(service.accounts)
                    if (accounts.isEmpty()) overview - slug
                    else overview + (slug to service.copy(accounts = accounts))
                }
            state.copy(
                connected = state.connected.copy(data = updated),
                accounts =
                    if (state.slug == slug)
                        state.accounts.copy(data = state.accounts.data?.let(::update))
                    else state.accounts,
                cachedAccounts =
                    if (state.slug == slug)
                        state.cachedAccounts?.let { it.copy(data = it.data?.let(::update)) }
                    else state.cachedAccounts,
            )
        }
        if (mutableState.value.slug == slug) permissions.syncAccountAccess()
    }

    private fun publishAccounts(
        slug: String,
        accounts: List<ConnectorSavedAccount>,
        callerJob: Job? = null,
    ) {
        val editor = renameEditor
        if (
            editor != null &&
                editor.target.slug == slug &&
                accounts.none { it.id == editor.accountId }
        ) {
            closeRename(editor)
        }
        val confirmed = ConnectorRead(accounts, confirmedAt = snapshotClock.markNow())
        val cached = recentServices.getFresh(slug)
        if (cached != null) putRecentService(slug, cached.copy(accounts = confirmed))
        mutableState.update { state ->
            val knownServices = state.connected.data
            // The account read has no catalog data. Keep the overview's current entry.
            val entry =
                knownServices?.get(slug)?.entry
                    ?: state.detail.data?.entry?.takeIf { it.slug == slug }
                    ?: cached?.detail?.data?.entry
            val services =
                when {
                    knownServices == null -> null
                    accounts.isEmpty() -> knownServices - slug
                    entry != null -> knownServices + (slug to ConnectedService(entry, accounts))
                    else -> knownServices
                }
            state.copy(
                connected = state.connected.copy(data = services),
                accounts = if (state.slug == slug) confirmed else state.accounts,
                cachedAccounts = if (state.slug == slug) null else state.cachedAccounts,
                permissionGrants =
                    if (
                        state.slug == slug &&
                            accounts.isNotEmpty() &&
                            state.accounts.data.isNullOrEmpty() &&
                            state.permissionGrants.failure == ConnectorReadFailure.Unavailable
                    )
                        ConnectorRead()
                    else state.permissionGrants,
            )
        }
        if (accounts.isEmpty()) permissions.forgetGrants(slug, callerJob)
        if (mutableState.value.slug == slug) permissions.syncAccountAccess(callerJob)
    }

    fun invalidateExternalChange(slug: String, connectionId: String?) {
        if (!authorized()) return
        connectionId?.let { memberPolicies.cancelAccount(slug, it) }
        recentServices.remove(slug)
        authorization.invalidateReceiptAccountRead(slug)
        connectedJob?.cancel()
        connectedJob = null
        inspectionJob?.cancel()
        inspectionJob = null
        val selected = mutableState.value.slug == slug
        if (selected) {
            accountsJob?.cancel()
            accountsJob = null
        }
        mutableState.update { state ->
            val connected = state.connected.data?.minus(slug)?.takeIf { it.isNotEmpty() }
            state.copy(
                connected = ConnectorRead(data = connected),
                accounts = if (selected) ConnectorRead() else state.accounts,
                cachedAccounts = if (selected) null else state.cachedAccounts,
            )
        }
        if (canLoad()) {
            refreshDirectory(browse = false)
            if (selected) refreshDetail()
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

    private fun evictServiceAccounts(slug: String, callerJob: Job? = null) {
        authorization.invalidateReceiptAccountRead(slug, callerJob)
        invalidateRename(slug)
        permissions.forgetGrants(slug, callerJob)
        if (connectedJob?.isActive == true) accountsDeniedDuringOverview += slug
        val denied =
            ConnectorRead<List<ConnectorSavedAccount>>(
                failure = ConnectorReadFailure.Unavailable,
                confirmedAt = snapshotClock.markNow(),
            )
        updateRecentService(slug) { cached -> cached.copy(accounts = denied) }
        if (mutableState.value.slug == slug && accountsJob !== callerJob) {
            accountsJob?.cancel()
            accountsJob = null
        }
        mutableState.update { state ->
            state.copy(
                accounts = if (state.slug == slug) denied else state.accounts,
                cachedAccounts = if (state.slug == slug) null else state.cachedAccounts,
                connected = state.connected.copy(data = state.connected.data?.minus(slug)),
            )
        }
    }

    private fun evictServicePolicies(slug: String, callerJob: Job? = null) {
        authorization.invalidateReceiptAccountRead(slug, callerJob)
        fun clearPolicies(accounts: List<ConnectorSavedAccount>) = accounts.map {
            if (it.policy == null) it else it.copy(policy = null)
        }

        val restartAccounts =
            mutableState.value.slug == slug &&
                accountsJob !== callerJob &&
                accountsJob?.isActive == true
        if (restartAccounts) {
            accountsJob?.cancel()
            accountsJob = null
        }
        updateRecentService(slug) { cached -> cached.copy(accounts = ConnectorRead()) }
        mutableState.update { state ->
            val overview = state.connected.data
            val connectedService = overview?.get(slug)
            val updatedOverview =
                if (overview == null || connectedService == null) overview
                else
                    overview +
                        (slug to
                            connectedService.copy(
                                accounts = clearPolicies(connectedService.accounts),
                            ))
            state.copy(
                connected = state.connected.copy(data = updatedOverview),
                accounts =
                    if (state.slug == slug)
                        state.accounts.copy(
                            data = state.accounts.data?.let(::clearPolicies),
                            startedAt = state.accounts.startedAt.takeUnless { restartAccounts },
                            confirmedAt = null,
                        )
                    else state.accounts,
                cachedAccounts =
                    if (state.slug == slug)
                        state.cachedAccounts?.let {
                            it.copy(data = it.data?.let(::clearPolicies), confirmedAt = null)
                        }
                    else state.cachedAccounts,
            )
        }
        if (restartAccounts && canLoad()) refreshDetail()
    }

    private fun invalidateAccountPolicy(
        slug: String,
        connectionId: String,
        mayHaveSaved: Boolean,
    ) {
        if (!authorized()) return
        authorization.invalidateReceiptAccountRead(slug)
        fun clearPolicy(accounts: List<ConnectorSavedAccount>) = accounts.map { account ->
            if (account.id == connectionId && account.policy != null) account.copy(policy = null)
            else account
        }

        val restartAccounts = mutableState.value.slug == slug && accountsJob?.isActive == true
        if (restartAccounts) {
            accountsJob?.cancel()
            accountsJob = null
        }
        updateRecentService(slug) { cached ->
            val updatedAccounts =
                cached.accounts.copy(
                    data = cached.accounts.data?.let(::clearPolicy),
                    confirmedAt = null,
                )
            cached.copy(accounts = updatedAccounts)
        }
        mutableState.update { state ->
            val overview = state.connected.data
            val connectedService = overview?.get(slug)
            val updatedOverview =
                if (overview == null || connectedService == null) overview
                else
                    overview +
                        (slug to
                            connectedService.copy(
                                accounts = clearPolicy(connectedService.accounts),
                            ))
            state.copy(
                connected = state.connected.copy(data = updatedOverview),
                accounts =
                    if (state.slug == slug)
                        state.accounts.copy(
                            data = state.accounts.data?.let(::clearPolicy),
                            startedAt = state.accounts.startedAt.takeUnless { restartAccounts },
                            confirmedAt = null,
                        )
                    else state.accounts,
                cachedAccounts =
                    if (state.slug == slug)
                        state.cachedAccounts?.let { cached ->
                            cached.copy(
                                data = cached.data?.let(::clearPolicy),
                                confirmedAt = null,
                            )
                        }
                    else state.cachedAccounts,
            )
        }
        if ((restartAccounts || mayHaveSaved) && mutableState.value.slug == slug && canLoad()) {
            refreshAccounts(slug)
        }
    }

    private fun cancelReadsExcept(callerJob: Job?) {
        browseJob = cancelOtherJob(browseJob, callerJob)
        connectedJob = cancelOtherJob(connectedJob, callerJob)
        inspectionJob = cancelOtherJob(inspectionJob, callerJob)
        matchesJob = cancelOtherJob(matchesJob, callerJob)
        detailJob = cancelOtherJob(detailJob, callerJob)
        accountsJob = cancelOtherJob(accountsJob, callerJob)
        permissions.cancelJobsExcept(callerJob)
        impactJob = cancelOtherJob(impactJob, callerJob)
        authorization.cancelJobsExcept(callerJob)
    }

    private fun evictConnectorSnapshots(callerJob: Job? = null, evictPolicies: Boolean = true) {
        renameEditor = null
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
            )
        }
    }

    private fun reportSessionFailure(error: Exception, callerJob: Job? = null) {
        if (error.isUnauthenticatedFailure()) {
            evictConnectorSnapshots(callerJob)
        }
        notifySessionFailure(error)
        authorization.clearIfUnauthorized()
    }

    private fun notifySessionFailure(error: Exception) {
        if (error.isWorkspaceSessionFailure()) sessionFailure(error)
    }

    private fun canLoad(): Boolean = authorized() && open && foreground

    private fun updateRecentService(
        slug: String,
        transform: (ServiceReadSnapshot) -> ServiceReadSnapshot,
    ) {
        recentServices.getFresh(slug)?.let { putRecentService(slug, transform(it)) }
    }

    private fun putRecentService(slug: String, snapshot: ServiceReadSnapshot) {
        val freshest =
            freshestMemorySnapshotMark(
                snapshot.detail.confirmedAt,
                snapshot.accounts.confirmedAt,
                snapshot.permissions.confirmedAt,
                snapshot.permissionGrants.confirmedAt,
            )
        if (freshest != null) {
            recentServices.putSnapshot(slug, TimedMemorySnapshot(snapshot, freshest))
        } else {
            recentServices.remove(slug)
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
