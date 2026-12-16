package ai.okou.android.connectors

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.TimedMemorySnapshot
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.api.generated.ConnectorDetailConnectorAuthMethodsItemGrantKind
import ai.okou.android.api.isUnauthenticatedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.retryAfterDelayMillis
import ai.okou.android.api.retryAfterSeconds
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.freshestMemorySnapshotMark
import ai.okou.android.isFreshMemorySnapshot
import ai.okou.android.markContentReadStart
import ai.okou.android.nextPaneFeedbackOrder
import ai.okou.android.normalizedRenameName
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl

internal const val CONNECTOR_ACCOUNT_NAME_LIMIT = 255
const val CONNECTOR_EXTERNAL_CODE_LIMIT = 4096
private const val RECENT_READ_LIMIT = 8

private class ReceiptAccountReadSuperseded : CancellationException()

data class ConnectorBrowseFilter(val keyword: String?, val category: String?) {
    companion object {
        fun of(query: String, category: String?): ConnectorBrowseFilter? =
            when {
                category != null -> ConnectorBrowseFilter(null, category)
                query.isNotBlank() ->
                    ConnectorBrowseFilter(query.trim().lowercase(Locale.ROOT), null)
                else -> null
            }
    }
}

data class ConnectorMatches(
    val filter: ConnectorBrowseFilter,
    val entries: ConnectorRead<ConnectorBrowse> = ConnectorRead(),
)

enum class ConnectorProblem {
    Failed,
    Network,
    BrowserUnavailable,
    AuthorizationIncomplete,
    DeviceAuthorizationDenied,
    DeviceCodeExpired,
    DeviceAuthorizationFailed,
    AuthorizationUnconfirmed,
    VerificationPending,
    VerificationNetwork,
}

enum class ConnectorResult {
    Authorized,
    Renamed,
    Disconnected,
}

data class ConnectorAction(
    val target: ConnectorAccountTarget,
    val busy: Boolean = false,
    val authorization: ConnectorAuthorization? = null,
    val browserOpened: Boolean = false,
    val problem: ConnectorProblem? = null,
    val result: ConnectorResult? = null,
    val startsAuthorization: Boolean = false,
) {
    val reconciling: Boolean
        get() = authorization is ConnectorAuthorization.Receipt

    val blocksOtherActions: Boolean
        get() = busy || authorization != null

    val awaitingExternalReceipt: Boolean
        get() =
            authorization is ConnectorAuthorization.External &&
                (problem == ConnectorProblem.VerificationPending ||
                    problem == ConnectorProblem.VerificationNetwork)
}

data class ConnectorImpact(val accountId: String, val read: ConnectorRead<Long>)

enum class ConnectorPermissionSave {
    Idle,
    Saving,
    Failed,
    CatalogChanged,
}

enum class ConnectorPermissionAccess {
    Pending,
    Editable,
    Unconnected,
    Denied,
}

data class ConnectorUiState(
    val browse: ConnectorRead<ConnectorBrowse> = ConnectorRead(),
    val connected: ConnectorRead<Map<String, ConnectedService>> = ConnectorRead(),
    val matches: ConnectorMatches? = null,
    val slug: String? = null,
    val selectedPreview: ConnectorEntry? = null,
    val detail: ConnectorRead<ConnectorServiceDetail> = ConnectorRead(),
    val accounts: ConnectorRead<List<ConnectorSavedAccount>> = ConnectorRead(),
    val cachedAccounts: ConnectorRead<List<ConnectorSavedAccount>>? = null,
    val permissions: ConnectorRead<ConnectorPermissionCatalog> = ConnectorRead(),
    val permissionGrants: ConnectorRead<Map<String, ConnectorPermissionGrant>> = ConnectorRead(),
    val permissionDraft: ConnectorFirewallDraft = ConnectorFirewallDraft(),
    val permissionSave: ConnectorPermissionSave = ConnectorPermissionSave.Idle,
    val permissionsOpen: Boolean = false,
    val impact: ConnectorImpact? = null,
    val action: ConnectorAction? = null,
) {
    val canChangeAccounts: Boolean
        get() = accounts.data != null && action?.blocksOtherActions != true

    val permissionAccess: ConnectorPermissionAccess
        get() {
            if (
                detail.failure == ConnectorReadFailure.Unavailable ||
                    detail.data?.hasPermissions == false ||
                    permissionGrants.failure == ConnectorReadFailure.Unavailable
            ) {
                return ConnectorPermissionAccess.Denied
            }
            val content = selectedAccountContent
            return when {
                content == null ->
                    if (accounts.failure == ConnectorReadFailure.Unavailable)
                        ConnectorPermissionAccess.Denied
                    else ConnectorPermissionAccess.Pending
                content.isEmpty() -> ConnectorPermissionAccess.Unconnected
                else -> ConnectorPermissionAccess.Editable
            }
        }

    val canEditPermissions: Boolean
        get() = permissionAccess == ConnectorPermissionAccess.Editable

    val confirmedPermissionGrants: Map<String, ConnectorPermissionGrant>?
        get() = permissionGrants.data?.takeIf { permissionGrants.confirmedAt != null }

    fun permissionSavePlan(now: Instant): ConnectorFirewallSavePlan? {
        if (
            !canEditPermissions ||
                permissionGrants.data == null ||
                (permissionDraft.edits.isEmpty() && !permissionDraft.resetPending)
        ) {
            return null
        }
        val catalog = permissions.data ?: return null
        return permissionDraft.savePlan(catalog, confirmedPermissionGrants, now)
    }

    val selectedAccountContent: List<ConnectorSavedAccount>?
        get() {
            val selected = slug ?: return null
            accounts.data?.let {
                return it
            }
            if (
                accounts.failure == ConnectorReadFailure.Unavailable ||
                    connected.failure == ConnectorReadFailure.Unavailable
            )
                return null
            val overview = connected.data
            overview?.get(selected)?.accounts?.let {
                return it
            }
            val cached = cachedAccounts?.data ?: return null
            // A confirmed overview takes precedence over an earlier detail snapshot.
            return if (overview != null) emptyList() else cached
        }

    fun accountsFor(slug: String): List<ConnectorSavedAccount> =
        if (this.slug == slug) selectedAccountContent.orEmpty()
        else connected.data?.get(slug)?.accounts.orEmpty()
}

private data class ServiceReadSnapshot(
    val detail: ConnectorRead<ConnectorServiceDetail>,
    val accounts: ConnectorRead<List<ConnectorSavedAccount>>,
    val permissions: ConnectorRead<ConnectorPermissionCatalog>,
    val permissionGrants: ConnectorRead<Map<String, ConnectorPermissionGrant>>,
)

sealed interface ConnectorPermissionInvalidation {
    data object Refresh : ConnectorPermissionInvalidation

    data object EditorSaved : ConnectorPermissionInvalidation

    data class CardApplied(val cardId: String) : ConnectorPermissionInvalidation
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

    val chatOptions =
        ChatConnectorOptions(
            service,
            viewModelScope,
            authorized,
            snapshotClock,
            onOverviewAccessLost = ::evictOverviewAccounts,
            onServiceAccountsAccessLost = ::evictServiceAccounts,
            onServicePoliciesAccessLost = ::evictServicePolicies,
            onUnauthenticated = { callerJob ->
                evictConnectorSnapshots(callerJob, evictChatOptions = false)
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
            canReportPolicyFailure = { origin ->
                when (origin) {
                    is ConnectorPolicyOrigin.Directory ->
                        open && mutableState.value.slug == origin.slug
                    is ConnectorPolicyOrigin.Composer -> true
                }
            },
            onError = { error ->
                notifySessionFailure(error)
                clearActionIfUnauthorized()
            },
        )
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
    private var permissionJob: Job? = null
    private var permissionGrantJob: Job? = null
    private val permissionWriteJobs = mutableMapOf<String, Job>()
    private var permissionGrantsInvalidated = false
    private var impactJob: Job? = null
    private var actionJob: Job? = null
    private var receiptAccountRead: Job? = null
    private var deviceJob: Job? = null
    private var verificationJob: Job? = null
    private var verificationFailures = 0
    private var verificationNotBefore: TimeMark? = null
    private var permissionsRequested = false
    private var open = false
    private var loadBrowse = true
    private var foreground = true
    val isForeground: Boolean
        get() = foreground

    private var filter: ConnectorBrowseFilter? = null
    private var authorizationDeadline: TimeMark? = null
    private var pendingExternalCode: String? = null

    init {
        viewModelScope.launch {
            permissionInvalidations.collect {
                if (it != ConnectorPermissionInvalidation.EditorSaved && authorized()) {
                    invalidatePermissionGrants()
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
            chatOptions.dismissPolicyFailures { it.origin is ConnectorPolicyOrigin.Directory }
        }
    }

    fun pause() {
        foreground = false
        pauseReads()
    }

    private fun pauseReads() {
        cancelReads()
        impactJob?.cancel()
        verificationJob?.cancel()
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
        if (permissionsRequested) refreshPermissions()
        mutableState.value.impact?.let { refreshImpact(it.accountId) }
        if (verificationNotBefore == null || !scheduleVerification()) checkAuthorization()
    }

    private fun refreshDirectory(browse: Boolean = true, accounts: Boolean = true) {
        if (loadBrowse && browse && browseJob?.isActive != true) {
            launchTracked({ browseJob = it }) {
                if (!canLoad()) return@launchTracked
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update { it.copy(browse = it.browse.starting(startedAt)) }
                try {
                    load({ service.discover(null, null) }) { read ->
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
        if (accounts && pendingAuthorizationTarget() == null && connectedJob?.isActive != true) {
            launchTracked({ connectedJob = it }) {
                if (!canLoad()) return@launchTracked
                accountsDeniedDuringOverview = emptySet()
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update { it.copy(connected = it.connected.starting(startedAt)) }
                try {
                    load(service::connected) { read ->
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
                            chatOptions.discardOverviewAccess()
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
                        if (value != null || unavailable) syncPermissionAccountAccess()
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
        launchTracked({ inspectionJob = it }) {
            load({ service.inspect(connected) }) { read ->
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
        launchTracked({ matchesJob = it }) {
            if (selected.keyword != null) delay(250)
            if (!canLoad()) return@launchTracked
            val startedAt = markContentReadStart(snapshotClock)
            mutableState.update { state ->
                val matches = state.matches?.takeIf { it.filter == selected } ?: return@update state
                state.copy(matches = matches.copy(entries = matches.entries.starting(startedAt)))
            }
            try {
                load({ service.discover(selected.keyword, selected.category) }) { read ->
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
        chatOptions.dismissPolicyFailures {
            it.origin is ConnectorPolicyOrigin.Directory && it.origin.slug != slug
        }
        previous.slug?.let { previousSlug ->
            val writingPrevious = permissionWriteJobs[previousSlug]?.isActive == true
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
            clearColdReadFailure(mutableState.value.detail) {
                it.copy(detail = it.detail.confirmed())
            }
            launchTimedRead(
                { detailJob = it },
                { it.detail },
                { state, read -> state.copy(detail = read) },
            ) {
                load({ service.detail(slug) }) { read ->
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
                        permissionJob?.cancel()
                        permissionJob = null
                        forgetPermissionGrants(slug)
                        recentServices.getFresh(slug)?.let { cached ->
                            putRecentService(
                                slug,
                                cached.copy(detail = read, permissions = deniedPermissions),
                            )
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
        if (pendingAuthorizationTarget()?.slug != slug && accountsJob?.isActive != true) {
            val state = mutableState.value
            if (state.selectedAccountContent == null) {
                clearColdReadFailure(state.accounts) { it.copy(accounts = it.accounts.confirmed()) }
            }
            launchTimedRead(
                { accountsJob = it },
                { it.accounts },
                { state, read -> state.copy(accounts = read) },
            ) {
                load({ readAccounts(slug) }) { read ->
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
                    chatOptions.discardServicePolicies(slug)
                }
            }
        } catch (error: ApiFailure.Http) {
            currentCoroutineContext().ensureActive()
            if (error.status in 403..404 && authorized()) {
                evictServiceAccounts(slug, callerJob)
                chatOptions.discardServiceAccounts(slug)
            }
            throw error
        }
    }

    fun showPermissions() {
        if (mutableState.value.slug == null) return
        if (!permissionsRequested) {
            mutableState.update {
                it.copy(
                    permissions = it.permissions.forEntry(),
                    permissionGrants = it.permissionGrants.forEntry(),
                    permissionsOpen = true,
                )
            }
        }
        permissionsRequested = true
        refreshPermissions()
    }

    fun hidePermissions(
        slug: String? = mutableState.value.slug,
        discardDraft: Boolean = true,
    ) {
        if (mutableState.value.slug != slug) return
        permissionsRequested = false
        permissionJob?.cancel()
        permissionJob = null
        permissionGrantJob?.cancel()
        permissionGrantJob = null
        if (!discardDraft) {
            mutableState.update {
                if (it.permissionsOpen) it.copy(permissionsOpen = false) else it
            }
            return
        }
        permissionGrantsInvalidated = false
        mutableState.update {
            it.copy(
                permissionDraft = ConnectorFirewallDraft(),
                permissionSave = ConnectorPermissionSave.Idle,
                permissionsOpen = false,
            )
        }
    }

    private fun refreshPermissions() {
        if (!permissionsRequested || !canLoad()) return
        val slug = mutableState.value.slug ?: return
        refreshPermissionCatalog(slug)
        refreshPermissionGrants(slug)
    }

    private fun refreshPermissionCatalog(slug: String, force: Boolean = false) {
        val state = mutableState.value
        if (
            !permissionsRequested ||
                !canLoad() ||
                state.slug != slug ||
                state.detail.failure == ConnectorReadFailure.Unavailable ||
                state.detail.data?.hasPermissions == false ||
                (!force && permissionJob?.isActive == true)
        )
            return
        if (force) {
            permissionJob?.cancel()
            permissionJob = null
        }
        clearColdReadFailure(state.permissions) {
            it.copy(permissions = it.permissions.confirmed())
        }
        launchTimedRead(
            { permissionJob = it },
            { it.permissions },
            { current, read -> current.copy(permissions = read) },
        ) {
            load({ service.firewall.catalog(slug) }) { read ->
                val catalog = read.data
                val previous = mutableState.value.permissions.data
                val typeChanged =
                    catalog != null && previous != null && catalog.target != previous.target
                // A same-name HTTP rule and tool are different permissions.
                if (typeChanged) permissionWriteJobs[slug]?.cancel()
                if (typeChanged || read.failure == ConnectorReadFailure.Unavailable) {
                    forgetPermissionGrants(slug)
                    recentServices.getFresh(slug)?.let { cached ->
                        putRecentService(slug, cached.copy(permissions = read))
                    }
                }
                mutableState.update { current ->
                    current.copy(
                        permissions = read.retaining(current.permissions),
                        permissionDraft =
                            if (catalog == null) current.permissionDraft
                            else
                                current.permissionDraft.prune(
                                    catalog,
                                    current.confirmedPermissionGrants,
                                    Clock.System.now(),
                                ),
                    )
                }
                if (typeChanged) refreshPermissionGrants(slug)
            }
        }
    }

    private fun refreshPermissionGrants(slug: String, onlyWhenStale: Boolean = false) {
        val state = mutableState.value
        if (
            !permissionsRequested ||
                !canLoad() ||
                state.slug != slug ||
                state.selectedAccountContent.isNullOrEmpty() ||
                state.detail.data?.hasPermissions == false ||
                state.detail.failure == ConnectorReadFailure.Unavailable ||
                state.permissions.failure == ConnectorReadFailure.Unavailable ||
                permissionGrantJob?.isActive == true ||
                permissionWriteJobs[slug]?.isActive == true ||
                (onlyWhenStale && state.permissionGrants.confirmedAt.isFreshMemorySnapshot())
        )
            return
        clearColdReadFailure(state.permissionGrants) {
            it.copy(permissionGrants = it.permissionGrants.confirmed())
        }
        launchTimedRead(
            { permissionGrantJob = it },
            { it.permissionGrants },
            { current, read -> current.copy(permissionGrants = read) },
        ) {
            do {
                permissionGrantsInvalidated = false
                var missingAccount = false
                val callerJob = currentCoroutineContext().job
                load({
                    try {
                        service.firewall.grants(slug)
                    } catch (failure: ApiFailure.Http) {
                        missingAccount = failure.status == 404
                        throw failure
                    }
                }) { read ->
                    if (missingAccount) {
                        clearMissingPermissionAccounts(slug, callerJob)
                        return@load
                    } else if (read.failure == ConnectorReadFailure.Unavailable) {
                        forgetPermissionGrants(slug, callerJob)
                    }
                    if (!permissionGrantsInvalidated) {
                        mutableState.update { current ->
                            val latest =
                                current.copy(
                                    permissionGrants = read.retaining(current.permissionGrants),
                                )
                            val catalog = latest.permissions.data
                            val confirmed = read.data
                            if (confirmed != null && catalog != null) {
                                latest.copy(
                                    permissionDraft =
                                        latest.permissionDraft.prune(
                                            catalog,
                                            confirmed,
                                            Clock.System.now(),
                                        ),
                                )
                            } else latest
                        }
                        val catalog = mutableState.value.permissions.data
                        if (catalog?.needsRefresh(read.data?.keys.orEmpty()) == true) {
                            refreshPermissionCatalog(slug, force = true)
                        }
                    }
                }
            } while (permissionGrantsInvalidated && canLoad())
        }
    }

    private fun invalidatePermissionGrants() {
        recentServices.retainEntries { _, snapshot ->
            val cleared = snapshot.value.copy(permissionGrants = ConnectorRead())
            freshestMemorySnapshotMark(
                    cleared.detail.confirmedAt,
                    cleared.accounts.confirmedAt,
                    cleared.permissions.confirmedAt,
                )
                ?.let { TimedMemorySnapshot(cleared, it) }
        }
        mutableState.update {
            it.copy(permissionGrants = it.permissionGrants.copy(confirmedAt = null))
        }
        permissionGrantsInvalidated = true
        mutableState.value.slug?.let(::refreshPermissionGrants)
    }

    private fun forgetPermissionGrants(slug: String, callerJob: Job? = null) {
        recentServices.getFresh(slug)?.let {
            putRecentService(slug, it.copy(permissionGrants = ConnectorRead()))
        }
        if (mutableState.value.slug != slug) return
        if (permissionGrantJob !== callerJob) {
            permissionGrantJob?.cancel()
            permissionGrantJob = null
        }
        permissionGrantsInvalidated = false
        mutableState.update {
            it.copy(
                permissionGrants = ConnectorRead(),
                permissionDraft = ConnectorFirewallDraft(),
                permissionSave =
                    it.permissionSave.takeIf { save ->
                        save == ConnectorPermissionSave.Saving
                    } ?: ConnectorPermissionSave.Idle,
            )
        }
    }

    private fun clearMissingPermissionAccounts(slug: String, callerJob: Job? = null) {
        invalidateReceiptAccountRead(slug, callerJob)
        invalidateRename(slug)
        if (connectedJob?.isActive == true) accountsDeniedDuringOverview += slug
        if (mutableState.value.slug == slug && accountsJob !== callerJob) {
            accountsJob?.cancel()
            accountsJob = null
        }
        publishAccounts(slug, emptyList(), callerJob)
        chatOptions.discardServiceAccounts(slug)
        chatOptions.invalidate(slug)
    }

    private fun syncPermissionAccountAccess(callerJob: Job? = null) {
        val state = mutableState.value
        val slug = state.slug ?: return
        when (state.permissionAccess) {
            ConnectorPermissionAccess.Editable ->
                refreshPermissionGrants(slug, onlyWhenStale = true)
            ConnectorPermissionAccess.Unconnected,
            ConnectorPermissionAccess.Pending -> forgetPermissionGrants(slug, callerJob)
            ConnectorPermissionAccess.Denied ->
                if (state.selectedAccountContent.isNullOrEmpty()) {
                    forgetPermissionGrants(slug, callerJob)
                }
        }
    }

    fun editPermissions(permissions: List<String>, choice: ConnectorFirewallChoice) =
        updatePermissionDraft {
            it.stage(permissions, choice)
        }

    fun resetPermissions() = updatePermissionDraft {
        ConnectorFirewallDraft(target = it.target, resetPending = true)
    }

    private fun updatePermissionDraft(update: (ConnectorFirewallDraft) -> ConnectorFirewallDraft) {
        if (!permissionsRequested || !canLoad()) return
        val state = mutableState.value
        val catalog = state.permissions.data
        if (
            !state.canEditPermissions ||
                catalog == null ||
                state.permissionGrants.data == null ||
                state.permissionSave == ConnectorPermissionSave.Saving
        )
            return
        val current =
            state.permissionDraft.takeIf { it.target == catalog.target }
                ?: ConnectorFirewallDraft(target = catalog.target)
        val draft =
            update(current)
                .prune(
                    catalog,
                    state.confirmedPermissionGrants,
                    Clock.System.now(),
                )
        mutableState.value =
            state.copy(
                permissionDraft = draft,
                permissionSave = ConnectorPermissionSave.Idle,
            )
    }

    fun savePermissions() {
        val state = mutableState.value
        val slug = state.slug ?: return
        if (!permissionsRequested || !canLoad() || permissionWriteJobs[slug]?.isActive == true)
            return
        val target = state.permissions.data?.target ?: return
        val plan = state.permissionSavePlan(Clock.System.now()) ?: return
        permissionGrantJob?.cancel()
        permissionGrantJob = null
        permissionGrantsInvalidated = false
        mutableState.value = state.copy(permissionSave = ConnectorPermissionSave.Saving)
        launchTracked({ permissionWriteJobs[slug] = it }) {
            var refreshCatalog = false
            try {
                val grants =
                    retryUnexecutedWrite(
                        canWrite = {
                            authorized() &&
                                mutableState.value.let {
                                    it.slug == slug &&
                                        it.canEditPermissions &&
                                        it.permissionSave == ConnectorPermissionSave.Saving
                                }
                        },
                        awaitRetired = {
                            mutableState.first {
                                !authorized() ||
                                    it.slug != slug ||
                                    !it.canEditPermissions ||
                                    it.permissionSave != ConnectorPermissionSave.Saving
                            }
                        },
                    ) {
                        service.firewall.save(target, plan)
                    }
                coroutineContext.ensureActive()
                if (!authorized()) return@launchTracked
                mutableState.update { current ->
                    if (current.slug != slug) current
                    else {
                        val confirmed =
                            if (current.canEditPermissions)
                                ConnectorRead(
                                    grants,
                                    confirmedAt =
                                        snapshotClock.markNow().takeUnless {
                                            permissionGrantsInvalidated
                                        },
                                )
                            else current.permissionGrants
                        if (current.permissionSave == ConnectorPermissionSave.Saving) {
                            current.copy(
                                permissionGrants = confirmed,
                                permissionDraft = ConnectorFirewallDraft(),
                                permissionSave = ConnectorPermissionSave.Idle,
                            )
                        } else {
                            val catalog = current.permissions.data
                            val draft =
                                if (current.canEditPermissions && catalog != null) {
                                    current.permissionDraft.prune(
                                        catalog,
                                        grants,
                                        Clock.System.now(),
                                    )
                                } else current.permissionDraft
                            current.copy(permissionGrants = confirmed, permissionDraft = draft)
                        }
                    }
                }
                if (mutableState.value.slug != slug) {
                    recentServices.getFresh(slug)?.let {
                        putRecentService(slug, it.copy(permissionGrants = ConnectorRead()))
                    }
                }
                onPermissionsSaved()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiFailure) {
                reportSessionFailure(error, coroutineContext.job)
                if (!authorized()) return@launchTracked
                val status = (error as? ApiFailure.Http)?.status
                when (status) {
                    400 -> {
                        recentServices.getFresh(slug)?.let {
                            putRecentService(
                                slug,
                                it.copy(permissions = it.permissions.copy(confirmedAt = null)),
                            )
                        }
                        refreshCatalog = true
                    }
                    404 -> clearMissingPermissionAccounts(slug)
                    403 -> forgetPermissionGrants(slug)
                    else ->
                        if (error.hasUncertainResponse()) {
                            recentServices.getFresh(slug)?.let {
                                putRecentService(slug, it.copy(permissionGrants = ConnectorRead()))
                            }
                        }
                }
                if (mutableState.value.slug != slug) return@launchTracked
                mutableState.update { current ->
                    when {
                        status == 403 ->
                            current.copy(
                                permissionGrants =
                                    ConnectorRead(
                                        failure = ConnectorReadFailure.Unavailable,
                                        confirmedAt = snapshotClock.markNow(),
                                    ),
                                permissionSave = ConnectorPermissionSave.Idle,
                            )
                        current.permissionSave != ConnectorPermissionSave.Saving -> current
                        else ->
                            current.copy(
                                permissions =
                                    if (status == 400) current.permissions.copy(confirmedAt = null)
                                    else current.permissions,
                                permissionGrants =
                                    if (error.hasUncertainResponse())
                                        current.permissionGrants.copy(confirmedAt = null)
                                    else current.permissionGrants,
                                permissionSave =
                                    when (status) {
                                        400 -> ConnectorPermissionSave.CatalogChanged
                                        404 -> ConnectorPermissionSave.Idle
                                        else -> ConnectorPermissionSave.Failed
                                    },
                            )
                    }
                }
            } finally {
                if (permissionWriteJobs[slug] === coroutineContext.job) {
                    permissionWriteJobs.remove(slug)
                }
                mutableState.update { current ->
                    if (
                        current.slug != slug ||
                            current.permissionSave != ConnectorPermissionSave.Saving
                    )
                        current
                    else current.copy(permissionSave = ConnectorPermissionSave.Idle)
                }
                if (refreshCatalog) refreshPermissionCatalog(slug, force = true)
                val current = mutableState.value
                val needsInitialGrants =
                    current.slug == slug &&
                        permissionsRequested &&
                        current.permissionGrants.data == null &&
                        current.permissionGrants.failure == null &&
                        current.permissionSave == ConnectorPermissionSave.Idle
                if (permissionGrantsInvalidated || needsInitialGrants) {
                    current.slug?.let(::refreshPermissionGrants)
                }
            }
        }
    }

    fun prepareDisconnect(id: String) {
        if (!canStart() || currentAccount(id) == null) return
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
        launchTracked({ impactJob = it }) {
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
        if (!canStart()) return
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
        return change(target, ConnectorResult.Renamed) {
            val saved = service.rename(target.slug, id, label)
            replaceAccount(target, id) { it.copy(displayName = saved) }
        }
    }

    fun setMemberPolicy(id: String, choice: ConnectorAccountPolicyRequestPolicy) {
        val target = currentAccount(id) ?: return
        if (!canStart()) return
        val account = mutableState.value.accountsFor(target.slug).find { it.id == id } ?: return
        val key = ConnectorAccountKey(target.slug, id)
        if (account.policy == null && key !in chatOptions.state.value.pendingPolicies) return
        chatOptions.saveDirectoryPolicy(target.slug, id, choice, account.policy)
    }

    fun disconnect(id: String) {
        val target = currentAccount(id) ?: return
        val impact = mutableState.value.impact ?: return
        if (impact.accountId != id || impact.read.data == null) return
        change(target, ConnectorResult.Disconnected) {
            service.disconnect(target.slug, id)
            replaceAccount(target, id) { null }
        }
    }

    private fun change(
        target: ConnectorAccountTarget,
        result: ConnectorResult,
        write: suspend () -> Unit,
    ): Boolean {
        if (!canStart()) return false
        return runAction(ConnectorAction(target), refreshOnFailure = false) {
            try {
                write()
            } catch (error: ApiFailure) {
                when {
                    error is ApiFailure.Http && error.status == 404 ->
                        chatOptions.invalidate(target.slug, target.connectionId)
                    error.hasUncertainResponse() && !error.connectionFailed() ->
                        invalidatePicker(target, result)
                }
                throw error
            }
            if (!authorized()) return@runAction
            complete(target, result)
            if (open && foreground) {
                refreshDirectory()
                refreshDetail()
            }
        }
    }

    fun startAuthorization(id: String?, methodId: String, values: Map<String, String>) {
        val state = mutableState.value
        val detail = state.detail.data ?: return
        val target =
            if (id == null) ConnectorAccountTarget(detail.entry.slug, null)
            else currentAccount(id) ?: return
        val method = detail.methods.firstOrNull { it.id == methodId } ?: return
        if (
            state.action?.target == target &&
                state.action.problem == ConnectorProblem.AuthorizationUnconfirmed
        )
            return
        if (
            id != null &&
                state.accountsFor(target.slug).find { it.id == id }?.authMethod != methodId
        )
            return
        if (!canStart()) return
        val mayAuthorize =
            method.grantKind == ConnectorDetailConnectorAuthMethodsItemGrantKind.MANUAL ||
                method.grantKind == ConnectorDetailConnectorAuthMethodsItemGrantKind.NONE ||
                method.grantKind == ConnectorDetailConnectorAuthMethodsItemGrantKind.AUTOMATIC
        runAction(
            ConnectorAction(target, startsAuthorization = true),
            mayAuthorize = mayAuthorize,
        ) {
            // A directory read can observe the grant before its receipt reaches this action.
            cancelAccountReads()
            mutableState.update { state ->
                if (state.connected.startedAt == null) state
                else state.copy(connected = state.connected.copy(startedAt = null))
            }
            when (val step = service.start(target, method, values)) {
                is ConnectorAuthorization.Receipt -> finishAuthorization(target, step.connectionId)
                else -> {
                    val deadline =
                        clock.markNow() +
                            when (step) {
                                is ConnectorAuthorization.Device -> step.expiresIn
                                is ConnectorAuthorization.External -> step.expiresIn
                                else -> 15.minutes
                            }
                    authorizationDeadline = deadline
                    updateAction { it.copy(authorization = step) }
                    if (step is ConnectorAuthorization.Device) {
                        trackDeviceAuthorization(target, step, deadline)
                    }
                }
            }
        }
    }

    fun openBrowser(launch: (HttpUrl) -> Boolean) {
        val action = mutableState.value.action ?: return
        if (!open || !authorized() || action.busy || action.awaitingExternalReceipt) return
        val step = action.authorization ?: return
        if (step is ConnectorAuthorization.Device && action.browserOpened) return
        if (authorizationExpired()) {
            // The device job may still be receiving the result of a poll sent before expiry.
            if (step !is ConnectorAuthorization.Device) {
                updateAction {
                    it.copy(
                        authorization = null,
                        problem = ConnectorProblem.AuthorizationIncomplete,
                    )
                }
            }
            return
        }
        val url =
            when (step) {
                is ConnectorAuthorization.Browser -> step.url
                is ConnectorAuthorization.Device -> step.url
                is ConnectorAuthorization.External -> step.url
                else -> return
            }
        if (!launch(url)) {
            updateAction { it.copy(problem = ConnectorProblem.BrowserUnavailable) }
            return
        }
        updateAction { it.copy(browserOpened = true, problem = null) }
    }

    private fun trackDeviceAuthorization(
        target: ConnectorAccountTarget,
        step: ConnectorAuthorization.Device,
        deadline: TimeMark,
    ) {
        deviceJob?.cancel()
        launchTracked({ deviceJob = it }) {
            val opened =
                withTimeoutOrNull(-deadline.elapsedNow()) {
                    mutableState.first {
                        it.action?.authorization == step && it.action.browserOpened
                    }
                }
            if (opened == null) {
                endDeviceAuthorization(step, ConnectorProblem.DeviceCodeExpired)
                return@launchTracked
            }
            var interval = step.interval
            var outcomeUncertain = false
            while (authorized() && !deadline.hasPassedNow()) {
                delay(minOf(interval.coerceAtLeast(1.seconds), -deadline.elapsedNow()))
                if (!authorized() || deadline.hasPassedNow()) break
                try {
                    when (val result = service.pollDevice(target.slug, step)) {
                        is ConnectorDeviceResult.Waiting -> interval = result.interval
                        is ConnectorDeviceResult.Complete -> {
                            val action = mutableState.value.action ?: return@launchTracked
                            runAction(action) {
                                finishAuthorization(target, result.connectionId)
                            }
                            return@launchTracked
                        }
                        is ConnectorDeviceResult.Terminal -> {
                            endDeviceAuthorization(step, result.problem())
                            return@launchTracked
                        }
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    reportSessionFailure(error, coroutineContext.job)
                    if (!error.hasUncertainResponse()) {
                        if (outcomeUncertain) break
                        endDeviceAuthorization(step, ConnectorProblem.DeviceAuthorizationFailed)
                        return@launchTracked
                    }
                    outcomeUncertain = outcomeUncertain || !error.connectionFailed()
                    interval = maxOf(interval, 5.seconds)
                }
            }
            if (!authorized()) return@launchTracked
            if (outcomeUncertain && mutableState.value.action?.authorization == step) {
                authorizationDeadline = null
                updateAction {
                    it.copy(
                        authorization = ConnectorAuthorization.DeviceVerification(step),
                        browserOpened = false,
                        problem = ConnectorProblem.VerificationPending,
                    )
                }
                checkAuthorization()
            } else {
                endDeviceAuthorization(step, ConnectorProblem.DeviceCodeExpired)
            }
        }
    }

    private fun endDeviceAuthorization(
        step: ConnectorAuthorization,
        problem: ConnectorProblem,
    ) {
        if (mutableState.value.action?.authorization != step) return
        authorizationDeadline = null
        updateAction {
            it.copy(authorization = null, browserOpened = false, problem = problem)
        }
    }

    fun completeExternal(code: String) {
        val action = mutableState.value.action ?: return
        val step = action.authorization as? ConnectorAuthorization.External ?: return
        val trimmed = code.trim()
        if (
            !open ||
                action.busy ||
                action.awaitingExternalReceipt ||
                trimmed.length !in 1..CONNECTOR_EXTERNAL_CODE_LIMIT
        )
            return
        if (authorizationExpired()) {
            updateAction {
                it.copy(authorization = null, problem = ConnectorProblem.AuthorizationIncomplete)
            }
            return
        }
        submitExternalCode(action, step, trimmed)
    }

    fun checkExternalAuthorization() {
        val action = mutableState.value.action ?: return
        val step = action.authorization as? ConnectorAuthorization.External ?: return
        val code = pendingExternalCode ?: return
        if (!open || !action.awaitingExternalReceipt) return
        // The server can still return the receipt of a completed session after its expiry.
        submitExternalCode(action, step, code)
    }

    private fun submitExternalCode(
        action: ConnectorAction,
        step: ConnectorAuthorization.External,
        code: String,
    ) {
        runAction(action) {
            pendingExternalCode = code
            val connectionId =
                try {
                    service.completeExternal(action.target.slug, step, code)
                } catch (error: ApiFailure.Http) {
                    if (!action.awaitingExternalReceipt || error.status != 400) throw error
                    // A 400 can also mean that the original exchange is still completing.
                    updateAction { it.copy(problem = ConnectorProblem.VerificationPending) }
                    return@runAction
                }
            pendingExternalCode = null
            finishAuthorization(action.target, connectionId)
        }
    }

    fun checkAuthorization() {
        val action = mutableState.value.action ?: return
        if (!open || action.busy || actionJob?.isActive == true) return
        when (val step = action.authorization) {
            is ConnectorAuthorization.Receipt ->
                runAction(action) { finishAuthorization(action.target, step.connectionId) }
            is ConnectorAuthorization.DeviceVerification -> {
                runAction(action) {
                    val result =
                        try {
                            service.pollDevice(action.target.slug, step.attempt)
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            reportSessionFailure(error, currentCoroutineContext()[Job])
                            updateAction {
                                it.copy(
                                    problem =
                                        if (error is ApiFailure.Network)
                                            ConnectorProblem.VerificationNetwork
                                        else ConnectorProblem.VerificationPending,
                                )
                            }
                            return@runAction
                        }
                    when (result) {
                        is ConnectorDeviceResult.Waiting ->
                            updateAction { it.copy(problem = ConnectorProblem.VerificationPending) }
                        is ConnectorDeviceResult.Complete ->
                            finishAuthorization(action.target, result.connectionId)
                        is ConnectorDeviceResult.Terminal ->
                            endDeviceAuthorization(step, result.problem())
                    }
                }
            }
            is ConnectorAuthorization.Browser -> {
                if (!action.browserOpened) return
                runAction(action) {
                    var receipt = service.oauthCompletion(action.target.slug, step.attemptId)
                    if (receipt == null) {
                        delay(700)
                        receipt = service.oauthCompletion(action.target.slug, step.attemptId)
                    }
                    if (receipt != null) finishAuthorization(action.target, receipt)
                    else
                        updateAction {
                            it.copy(
                                authorization =
                                    it.authorization.takeUnless { authorizationExpired() },
                                problem = ConnectorProblem.AuthorizationIncomplete,
                            )
                        }
                }
            }
            else -> Unit
        }
    }

    private suspend fun finishAuthorization(target: ConnectorAccountTarget, receipt: String) {
        if (target.connectionId != null && target.connectionId != receipt) {
            updateAction { it.copy(authorization = null) }
            throw ApiFailure.IncompatibleResponse()
        }
        updateAction {
            val authorization =
                when (val previous = it.authorization) {
                    is ConnectorAuthorization.Browser ->
                        ConnectorAuthorization.Receipt(receipt, fromBrowser = true)
                    is ConnectorAuthorization.Device ->
                        ConnectorAuthorization.Receipt(receipt, deviceCode = previous.code)
                    is ConnectorAuthorization.External ->
                        ConnectorAuthorization.Receipt(
                            receipt,
                            externalCodeSessionId = previous.sessionId,
                        )
                    is ConnectorAuthorization.Receipt -> previous
                    null -> ConnectorAuthorization.Receipt(receipt, fromMethodForm = true)
                    else -> ConnectorAuthorization.Receipt(receipt)
                }
            it.copy(authorization = authorization)
        }
        val connected = service.accountIsConnected(target.slug, receipt)
        val accounts = readReceiptAccounts(target.slug)
        if (!authorized()) return
        if (
            !connected ||
                accounts.none {
                    it.id == receipt && it.status == ConnectorAccountStatus.Connected
                }
        ) {
            updateAction {
                it.copy(
                    authorization = null,
                    problem = ConnectorProblem.AuthorizationIncomplete,
                )
            }
            return
        }
        invalidateConnectionReads()
        publishAccounts(target.slug, accounts)
        complete(ConnectorAccountTarget(target.slug, receipt), ConnectorResult.Authorized)
        if (open) {
            refreshDirectory()
            refreshDetail()
        }
    }

    private suspend fun readReceiptAccounts(slug: String): List<ConnectorSavedAccount> {
        while (true) {
            try {
                return coroutineScope {
                    val job = coroutineContext.job
                    receiptAccountRead = job
                    try {
                        readAccounts(slug)
                    } finally {
                        if (receiptAccountRead === job) receiptAccountRead = null
                    }
                }
            } catch (_: ReceiptAccountReadSuperseded) {
                // The grant already completed. Only its account read needs to run again.
                currentCoroutineContext().ensureActive()
            }
        }
    }

    private fun invalidateReceiptAccountRead(slug: String, callerJob: Job? = null) {
        val read = receiptAccountRead ?: return
        if (read !== callerJob && mutableState.value.action?.target?.slug == slug) {
            read.cancel(ReceiptAccountReadSuperseded())
        }
    }

    fun dismissAction() {
        val state = mutableState.value
        val action = state.action
        if (action?.busy == true) return
        if (action?.reconciling == true) {
            val receipt = action.authorization as? ConnectorAuthorization.Receipt
            if (receipt?.externalCodeSessionId != null) {
                updateAction { it.copy(authorization = receipt.copy(externalCodeSessionId = null)) }
            }
            return
        }
        deviceJob?.cancel()
        deviceJob = null
        verificationJob?.cancel()
        verificationJob = null
        verificationFailures = 0
        verificationNotBefore = null
        authorizationDeadline = null
        pendingExternalCode = null
        mutableState.update { it.copy(action = null) }
        if (action?.startsAuthorization == true && open && foreground) {
            // Complete reads deferred by authorization when the screen is still waiting for them.
            if (state.connected.data == null && state.connected.failure == null) {
                refreshDirectory(browse = false)
            }
            if (
                state.slug == action.target.slug &&
                    state.accounts.data == null &&
                    state.accounts.failure == null
            ) {
                refreshDetail()
            }
        }
    }

    private fun authorizationExpired() = authorizationDeadline?.hasPassedNow() == true

    private fun pendingAuthorizationTarget(): ConnectorAccountTarget? =
        mutableState.value.action
            ?.takeIf { action ->
                val starting = action.startsAuthorization && action.busy && action.problem == null
                starting || action.authorization != null
            }
            ?.target

    private fun currentAccount(id: String): ConnectorAccountTarget? {
        val state = mutableState.value
        val slug = state.slug ?: return null
        return if (state.accounts.data.orEmpty().any { it.id == id })
            ConnectorAccountTarget(slug, id)
        else null
    }

    private fun canStart(): Boolean =
        authorized() &&
            open &&
            foreground &&
            actionJob?.isActive != true &&
            mutableState.value.canChangeAccounts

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
        permissionJob?.cancel()
        permissionGrantJob?.cancel()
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
        invalidateReceiptAccountRead(slug)
        fun update(accounts: List<ConnectorSavedAccount>) = accounts.mapNotNull {
            if (it.id == id) replace(it) else it
        }

        invalidateConnectionReads()
        recentServices.getFresh(slug)?.let { cached ->
            putRecentService(
                slug,
                cached.copy(
                    accounts = cached.accounts.copy(data = cached.accounts.data?.let(::update)),
                ),
            )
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
        if (mutableState.value.slug == slug) syncPermissionAccountAccess()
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
        if (accounts.isEmpty()) forgetPermissionGrants(slug, callerJob)
        if (mutableState.value.slug == slug) syncPermissionAccountAccess(callerJob)
    }

    private fun runAction(
        action: ConnectorAction,
        mayAuthorize: Boolean = false,
        refreshOnFailure: Boolean = true,
        block: suspend () -> Unit,
    ): Boolean {
        if (!authorized() || actionJob?.isActive == true) return false
        verificationJob?.cancel()
        verificationJob = null
        verificationNotBefore = null
        mutableState.update { it.copy(action = action.copy(busy = true, problem = null)) }
        launchTracked({ actionJob = it }) {
            try {
                block()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                reportSessionFailure(error, coroutineContext.job)
                val definitive =
                    error is ApiFailure.Http &&
                        error.status in 400..499 &&
                        error.status != 408 &&
                        error.status != 429
                val connectionFailed = error.connectionFailed()
                val uncertain = error.hasUncertainResponse()
                val throttled = error is ApiFailure.Http && error.status == 429
                val canRetryBrowserReceipt = (uncertain || throttled) && !authorizationExpired()
                retryAfterDelayMillis(error.retryAfterSeconds())?.let {
                    verificationNotBefore = clock.markNow() + it.milliseconds
                }
                updateAction {
                    val checkExternalSession =
                        it.authorization is ConnectorAuthorization.External &&
                            (action.awaitingExternalReceipt || uncertain && !connectionFailed)
                    val verifying =
                        !definitive &&
                            (it.reconciling ||
                                it.awaitingBrowserReceipt && canRetryBrowserReceipt ||
                                checkExternalSession)
                    it.copy(
                        authorization =
                            if (definitive && it.reconciling) null else it.authorization,
                        problem =
                            when {
                                verifying && connectionFailed ->
                                    ConnectorProblem.VerificationNetwork
                                verifying -> ConnectorProblem.VerificationPending
                                connectionFailed -> ConnectorProblem.Network
                                mayAuthorize && uncertain ->
                                    ConnectorProblem.AuthorizationUnconfirmed
                                else -> ConnectorProblem.Failed
                            },
                    )
                }
                if (
                    mutableState.value.action?.problem == ConnectorProblem.AuthorizationUnconfirmed
                ) {
                    // The user can inspect the saved accounts after closing the form.
                    // A read started before the attempt cannot establish that list.
                    invalidateConnectionReads()
                    chatOptions.invalidate(action.target.slug, action.target.connectionId)
                    mutableState.update { state ->
                        if (state.slug != action.target.slug) state
                        else
                            state.copy(
                                accounts = ConnectorRead(),
                                cachedAccounts =
                                    state.accounts.takeIf { it.data != null }
                                        ?: state.cachedAccounts,
                            )
                    }
                }
                if (refreshOnFailure && open && foreground) {
                    refreshDirectory()
                    refreshDetail()
                }
            } finally {
                if (
                    action.authorization is ConnectorAuthorization.External &&
                        (!authorized() ||
                            mutableState.value.action?.awaitingExternalReceipt != true)
                )
                    pendingExternalCode = null
                mutableState.update { state ->
                    val current = state.action
                    if (current?.busy == true) state.copy(action = current.copy(busy = false))
                    else state
                }
                scheduleVerification()
            }
        }
        return true
    }

    private fun scheduleVerification(): Boolean {
        val action = mutableState.value.action
        val authReadback =
            action?.authorization is ConnectorAuthorization.Receipt ||
                action?.let {
                    it.awaitingBrowserReceipt &&
                        (it.problem == ConnectorProblem.VerificationPending ||
                            it.problem == ConnectorProblem.VerificationNetwork)
                } == true
        if (!open || !foreground || !authorized() || !authReadback) return false
        if (verificationJob?.isActive == true) return true
        val wait =
            verificationNotBefore?.let { -it.elapsedNow() }
                ?: when (verificationFailures++) {
                    0 -> 2.seconds
                    1 -> 8.seconds
                    else -> 30.seconds
                }
        val completingAction = actionJob
        launchTracked({ verificationJob = it }) {
            delay(wait)
            // Retry-After can be zero while the current action is still unwinding.
            completingAction?.join()
            if (verificationJob === coroutineContext.job) verificationJob = null
            if (open && foreground) checkAuthorization()
        }
        return true
    }

    private fun complete(target: ConnectorAccountTarget, result: ConnectorResult) {
        authorizationDeadline = null
        verificationFailures = 0
        verificationNotBefore = null
        invalidatePicker(target, result)
        mutableState.update { it.copy(action = ConnectorAction(target, result = result)) }
        if (result == ConnectorResult.Authorized || result == ConnectorResult.Disconnected) {
            onAccountChanged?.invoke(target.slug, target.connectionId)
        }
    }

    fun invalidateExternalChange(slug: String, connectionId: String?) {
        if (!authorized()) return
        chatOptions.invalidate(slug, connectionId)
        recentServices.remove(slug)
        invalidateReceiptAccountRead(slug)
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

    private fun invalidatePicker(target: ConnectorAccountTarget, result: ConnectorResult) {
        val changedConnection =
            target.connectionId.takeIf {
                result == ConnectorResult.Authorized || result == ConnectorResult.Disconnected
            }
        chatOptions.invalidate(target.slug, changedConnection)
    }

    private fun updateAction(update: (ConnectorAction) -> ConnectorAction) {
        if (authorized())
            mutableState.update { state -> state.copy(action = state.action?.let(update)) }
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

    private fun evictOverviewAccounts() {
        connectedJob?.cancel()
        connectedJob = null
        inspectionJob?.cancel()
        inspectionJob = null
        clearRecentServiceAccounts()
        mutableState.update { state ->
            state.copy(
                connected =
                    ConnectorRead(
                        failure = ConnectorReadFailure.Unavailable,
                        confirmedAt = snapshotClock.markNow(),
                    ),
                cachedAccounts = null,
            )
        }
        syncPermissionAccountAccess()
    }

    private fun evictServiceAccounts(slug: String, callerJob: Job? = null) {
        invalidateReceiptAccountRead(slug, callerJob)
        invalidateRename(slug)
        forgetPermissionGrants(slug, callerJob)
        if (connectedJob?.isActive == true) accountsDeniedDuringOverview += slug
        val denied =
            ConnectorRead<List<ConnectorSavedAccount>>(
                failure = ConnectorReadFailure.Unavailable,
                confirmedAt = snapshotClock.markNow(),
            )
        recentServices.getFresh(slug)?.let { cached ->
            putRecentService(slug, cached.copy(accounts = denied))
        }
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
        invalidateReceiptAccountRead(slug, callerJob)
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
        recentServices.getFresh(slug)?.let { cached ->
            putRecentService(slug, cached.copy(accounts = ConnectorRead()))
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
        invalidateReceiptAccountRead(slug)
        fun clearPolicy(accounts: List<ConnectorSavedAccount>) = accounts.map { account ->
            if (account.id == connectionId && account.policy != null) account.copy(policy = null)
            else account
        }

        val restartAccounts = mutableState.value.slug == slug && accountsJob?.isActive == true
        if (restartAccounts) {
            accountsJob?.cancel()
            accountsJob = null
        }
        recentServices.getFresh(slug)?.let { cached ->
            val updatedAccounts =
                cached.accounts.copy(
                    data = cached.accounts.data?.let(::clearPolicy),
                    confirmedAt = null,
                )
            putRecentService(slug, cached.copy(accounts = updatedAccounts))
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
        fun cancelOther(job: Job?): Job? {
            if (job != null && job !== callerJob) {
                job.cancel()
                return null
            }
            return job
        }
        browseJob = cancelOther(browseJob)
        connectedJob = cancelOther(connectedJob)
        inspectionJob = cancelOther(inspectionJob)
        matchesJob = cancelOther(matchesJob)
        detailJob = cancelOther(detailJob)
        accountsJob = cancelOther(accountsJob)
        permissionJob = cancelOther(permissionJob)
        permissionGrantJob = cancelOther(permissionGrantJob)
        val writeIterator = permissionWriteJobs.values.iterator()
        while (writeIterator.hasNext()) {
            val job = writeIterator.next()
            if (job !== callerJob) {
                job.cancel()
                writeIterator.remove()
            }
        }
        impactJob = cancelOther(impactJob)
        actionJob = cancelOther(actionJob)
        deviceJob = cancelOther(deviceJob)
        verificationJob = cancelOther(verificationJob)
    }

    private fun evictConnectorSnapshots(callerJob: Job? = null, evictChatOptions: Boolean = true) {
        renameEditor = null
        permissionsRequested = false
        permissionGrantsInvalidated = false
        cancelReadsExcept(callerJob)
        val keepCallerAction = callerJob != null && actionJob === callerJob
        if (!keepCallerAction) {
            authorizationDeadline = null
            pendingExternalCode = null
            verificationFailures = 0
            verificationNotBefore = null
        }
        recentMatches.clear()
        recentServices.clear()
        if (evictChatOptions) chatOptions.evictCachedSnapshots(callerJob)
        mutableState.update { state ->
            fun <T> ConnectorRead<T>.evicted(job: Job?) =
                ConnectorRead<T>(
                    startedAt = startedAt.takeIf { callerJob != null && job === callerJob },
                )
            state.copy(
                browse = state.browse.evicted(browseJob),
                connected = state.connected.evicted(connectedJob),
                matches =
                    state.matches?.let {
                        it.copy(entries = it.entries.evicted(matchesJob))
                    },
                selectedPreview = null,
                detail = state.detail.evicted(detailJob),
                accounts = state.accounts.evicted(accountsJob),
                cachedAccounts = null,
                permissions = state.permissions.evicted(permissionJob),
                permissionGrants = state.permissionGrants.evicted(permissionGrantJob),
                permissionDraft = ConnectorFirewallDraft(),
                permissionSave = ConnectorPermissionSave.Idle,
                permissionsOpen = false,
                impact =
                    state.impact?.let {
                        it.copy(read = it.read.evicted(impactJob))
                    },
                action = state.action.takeIf { keepCallerAction },
            )
        }
    }

    private fun clearActionIfUnauthorized() {
        if (authorized()) return
        deviceJob?.cancel()
        deviceJob = null
        verificationJob?.cancel()
        verificationJob = null
        authorizationDeadline = null
        pendingExternalCode = null
        verificationFailures = 0
        verificationNotBefore = null
        mutableState.update { if (it.action == null) it else it.copy(action = null) }
    }

    private fun reportSessionFailure(error: Exception, callerJob: Job? = null) {
        if (error.isUnauthenticatedFailure()) {
            evictConnectorSnapshots(callerJob)
        }
        notifySessionFailure(error)
        clearActionIfUnauthorized()
    }

    private fun notifySessionFailure(error: Exception) {
        if (error.isWorkspaceSessionFailure()) sessionFailure(error)
    }

    private inline fun clearColdReadFailure(
        read: ConnectorRead<*>,
        update: (ConnectorUiState) -> ConnectorUiState,
    ) {
        if (read.data == null && read.failureRound != null) mutableState.update(update)
    }

    private fun canLoad(): Boolean = authorized() && open && foreground

    private inline fun launchTracked(
        assign: (Job) -> Unit,
        crossinline block: suspend CoroutineScope.() -> Unit,
    ): Job =
        viewModelScope
            .launch(start = CoroutineStart.LAZY) { block() }
            .also {
                assign(it)
                it.start()
            }

    private fun <T> launchTimedRead(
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

    private suspend fun <T : Any> load(
        read: suspend () -> T,
        publish: (ConnectorRead<T>) -> Unit,
    ) {
        val callerJob = currentCoroutineContext()[Job]
        retryConnectorRead(
            read,
            canRead = ::canLoad,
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

private fun <T> ConnectorRead<T>.starting(startedAt: TimeMark): ConnectorRead<T> =
    (if (data == null) confirmed() else this).copy(startedAt = startedAt)

private fun ConnectorDeviceResult.Terminal.problem() =
    when (this) {
        ConnectorDeviceResult.Terminal.Denied -> ConnectorProblem.DeviceAuthorizationDenied
        ConnectorDeviceResult.Terminal.Expired -> ConnectorProblem.DeviceCodeExpired
        ConnectorDeviceResult.Terminal.Failed -> ConnectorProblem.DeviceAuthorizationFailed
    }

private val ConnectorAction.awaitingBrowserReceipt: Boolean
    get() = browserOpened && authorization is ConnectorAuthorization.Browser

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

internal fun recommendedConnectors(entries: List<ConnectorEntry>): List<ConnectorEntry> =
    entries
        .asSequence()
        .filter { it.rank != null }
        .groupBy { it.category }
        .values
        .filter { it.size >= 4 }
        .mapNotNull {
            it.minWithOrNull(compareBy({ entry -> entry.rank }, { entry -> entry.name }))
        }
        .sortedWith(compareBy({ it.rank }, { it.name }))
        .take(6)
