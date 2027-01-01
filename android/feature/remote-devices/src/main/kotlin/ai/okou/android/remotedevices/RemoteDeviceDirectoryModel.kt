package ai.okou.android.remotedevices

import ai.okou.android.FeedbackReceipt
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.RenameForm
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isUnauthenticatedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.api.targetUnavailable
import ai.okou.android.chat.trimJsWhitespace
import ai.okou.android.isFreshMemorySnapshot
import ai.okou.android.markContentReadStart
import ai.okou.android.nextPaneFeedbackOrder
import ai.okou.android.renameForm
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.coroutines.coroutineContext
import kotlin.time.Clock
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class RemoteDeviceReadFailure {
    Transient,
    Unavailable,
}

enum class RemoteDeviceFeedbackKind {
    AccessLimit,
    RevocationPending,
    PolicySaveFailed,
    SharingSaveFailed,
    RenameFailed,
    DeleteFailed,
    UpdateOffline,
    UpdateUnconfirmed,
}

data class RemoteDeviceDetailFeedback(
    val deviceId: String,
    val kind: RemoteDeviceFeedbackKind,
)

sealed interface RemoteDeviceMutationResult {
    data object Succeeded : RemoteDeviceMutationResult

    data object Cancelled : RemoteDeviceMutationResult

    data class Failed(val kind: RemoteDeviceFeedbackKind) : RemoteDeviceMutationResult
}

data class RemoteDeviceRealtimeInvalidation(
    val remoteDevices: Boolean = false,
    val cloudUsage: Boolean = false,
    val resync: Boolean = false,
)

data class ComputerSetupState(
    val initialHostIds: Set<String>? = null,
    val linux: Boolean = false,
    val checked: Boolean = false,
)

// A return to the same computer and name starts a new review after any interruption.
class ComputerDeleteTarget internal constructor(val deviceId: String, val displayName: String)

// Saved rows are presentation only. They cannot enter a session or grant review.
data class SavedComputer(val id: String, val displayName: String, val osVersion: String)

data class RemoteDeviceDirectoryUiState(
    val savedComputers: List<SavedComputer> = emptyList(),
    val devices: List<RemoteDeviceItem>? = null,
    val recentAccess: Map<String, Int> = emptyMap(),
    val setup: ComputerSetupState? = null,
    val directoryConfirmedAt: TimeMark? = null,
    val directoryRefreshing: Boolean = false,
    val directoryStartedAt: TimeMark? = null,
    val directoryFailure: RemoteDeviceReadFailure? = null,
    val directoryFailureRound: Long? = null,
    val presenceByHostId: Map<String, RemoteDeviceHostPresence> = emptyMap(),
    val releases: RemoteDeviceReleasesInfo? = null,
    val updatingDeviceVersions: Map<String, String> = emptyMap(),
    val updateInFlightDeviceIds: Set<String> = emptySet(),
    val pendingPolicyDeviceIds: Set<String> = emptySet(),
    val pendingSharingDeviceIds: Set<String> = emptySet(),
    val pendingRenameDeviceIds: Set<String> = emptySet(),
    val pendingDeleteDeviceIds: Set<String> = emptySet(),
    val orgMembers: List<WorkspaceMemberSummary>? = null,
    val orgMembersConfirmedAt: TimeMark? = null,
    val orgMembersStartedAt: TimeMark? = null,
    val orgMembersFailureRound: Long? = null,
    val cloudUsage: CloudComputersUsage? = null,
    val cloudConfirmedAt: TimeMark? = null,
    val cloudRefreshing: Boolean = false,
    val cloudStartedAt: TimeMark? = null,
    val cloudFailed: Boolean = false,
    val cloudFailureRound: Long? = null,
    val detailFeedback: List<FeedbackReceipt<RemoteDeviceDetailFeedback>> = emptyList(),
    internal val deleteTarget: ComputerDeleteTarget? = null,
) {
    val myDevices: List<RemoteDeviceItem>
        get() = devices?.filter { !it.sharedWithMe }.orEmpty()

    val sharedDevices: List<RemoteDeviceItem>
        get() = devices?.filter { it.sharedWithMe }.orEmpty()

    val newComputers: List<RemoteDeviceItem>
        get() {
            val initial = setup?.initialHostIds ?: return emptyList()
            return devices.orEmpty().filter { device ->
                !device.sharedWithMe &&
                    !device.isAndroidHost &&
                    device.connections.any { it.id !in initial }
            }
        }

    val hasUsableDirectory: Boolean
        get() = devices != null

    val orgMembersLoading: Boolean
        get() = orgMembersStartedAt != null

    val orgMembersFailed: Boolean
        get() = orgMembersFailureRound != null

    internal fun accessed(deviceId: String): RemoteDeviceDirectoryUiState {
        val rank = (recentAccess.values.maxOrNull() ?: 0) + 1
        return copy(recentAccess = recentAccess + (deviceId to rank))
    }

    fun deviceById(id: String?): RemoteDeviceItem? =
        if (id == null) null else devices?.firstOrNull { it.id == id }

    fun presenceFor(device: RemoteDeviceItem): RemoteDeviceHostPresence? {
        if (device.sharedWithMe) return null
        if (device.connections.isEmpty()) return null
        val statuses = device.connections.mapNotNull { presenceByHostId[it.id] }
        if (statuses.isEmpty()) {
            return RemoteDeviceHostPresence(
                state = RemoteDeviceHostLiveState.Checking,
                lastSeenAt = device.latestConnectionSeenAt,
            )
        }
        val bestLastSeen =
            latestRemoteDeviceTimestamp(
                statuses.map { it.lastSeenAt } + device.latestConnectionSeenAt,
            )
        val state =
            when {
                statuses.any { it.state == RemoteDeviceHostLiveState.Online } ->
                    RemoteDeviceHostLiveState.Online
                statuses.size < device.connections.size ||
                    statuses.any { it.state == RemoteDeviceHostLiveState.Checking } ->
                    RemoteDeviceHostLiveState.Checking
                statuses.all { it.state == RemoteDeviceHostLiveState.Offline } ->
                    RemoteDeviceHostLiveState.Offline
                else -> RemoteDeviceHostLiveState.Unavailable
            }
        return RemoteDeviceHostPresence(
            state = state,
            lastSeenAt = bestLastSeen,
            osVersion = statuses.firstNotNullOfOrNull { it.osVersion },
        )
    }

    fun isOnline(device: RemoteDeviceItem): Boolean =
        presenceFor(device)?.state == RemoteDeviceHostLiveState.Online

    fun latestReleaseFor(device: RemoteDeviceItem): String? {
        if (device.sharedWithMe) return null
        val product = device.software?.product ?: return null
        return releases?.latestFor(product)
    }

    fun hasAvailableUpdate(device: RemoteDeviceItem): Boolean {
        if (device.sharedWithMe) return false
        val software = device.software ?: return false
        return hasComputerUpdate(software.version, latestReleaseFor(device))
    }

    fun isUpdating(device: RemoteDeviceItem): Boolean {
        if (device.id in updateInFlightDeviceIds) return true
        val software = device.software ?: return false
        return updatingDeviceVersions[device.id] == software.version
    }
}

class RemoteDeviceDirectoryModel(
    private val service: RemoteDeviceDirectoryService,
    private val authorized: () -> Boolean,
    private val snapshotClock: TimeSource = MemorySnapshotClock,
    realtimeInvalidations: Flow<RemoteDeviceRealtimeInvalidation> = emptyFlow(),
    private val onDirectoryMutated: () -> Unit = {},
    internal val phone: ThisPhone? = null,
    private val savedComputers: SavedComputers? = null,
    private val onSessionFailure: (Exception) -> Unit,
) : ViewModel() {
    private val mutableState = MutableStateFlow(RemoteDeviceDirectoryUiState())
    val uiState = mutableState.asStateFlow()
    internal var editor by mutableStateOf<ComputerEditor?>(null)
        private set

    internal val viewer = ComputerViewerState()

    private var open = false
    private var catalogOpen = false
    private var catalogInScope = false
    private var folderPickerOnly = false
    private var accessAtReadStart = 0
    private var directoryInvalidationVersion = 0L
    private var invalidationVersionAtReadStart = 0L
    private val foregroundFlow = MutableStateFlow(true)
    private val foreground: Boolean
        get() = foregroundFlow.value

    private var selectedRoute: String? = null
    private val selectedDeviceId: String?
        get() = if (selectedRoute == ThisPhoneId) phone?.link?.value?.linkedId else selectedRoute

    // The picker can outlive the screen. Never advance the same member cursor
    // from two overlapping reads.
    private val directoryLock = Mutex()

    private suspend fun readDirectory(): List<RemoteDeviceItem> =
        try {
            savedComputers?.read(service, authorized) { rows ->
                if (authorized()) mutableState.update { it.copy(savedComputers = rows) }
            } ?: service.listDevices()
        } catch (error: ApiFailure) {
            coroutineContext.ensureActive()
            if (error.isAuthorizationLostFailure() && authorized()) {
                // Either endpoint can deny a picker read while the catalog is closed.
                retireEditor(clearMembers = true)
                releasesRead.cancel()
                clearPresenceProbes()
                updateDevices { it.withoutDirectory() }
                recheckInteractiveSessions()
                savedComputers?.clear()
            }
            throw error
        }

    suspend fun listForMentions(): List<RemoteDeviceItem> = directoryLock.withLock {
        if (!authorized()) throw CancellationException()
        val directory = mutableState.value
        if (
            directory.directoryConfirmedAt.isFreshMemorySnapshot() &&
                directory.directoryFailure == null
        ) {
            directory.devices?.let {
                return@withLock it
            }
        }
        readDirectory()
    }

    private val directoryRead =
        CoalescedRead<List<RemoteDeviceItem>>(
            scope = viewModelScope,
            canRead = ::canLoad,
            onStart = ::markDirectoryRefreshStarted,
            read = {
                invalidationVersionAtReadStart = directoryInvalidationVersion
                directoryLock.withLock { readDirectory() }
            },
            onSuccess = ::onDirectoryLoaded,
            onFailure = { _, denied -> onDirectoryFailed(denied) },
            onFinish = {
                checkedHosts = null
                mutableState.update {
                    if (!it.directoryRefreshing && it.directoryStartedAt == null) it
                    else it.copy(directoryRefreshing = false, directoryStartedAt = null)
                }
            },
            onSessionFailure = ::reportIfSessionFailure,
            isAccessDenied = Throwable::isAuthorizationLostFailure,
        )

    private val cloudRead =
        CoalescedRead<CloudComputersUsage>(
            scope = viewModelScope,
            canRead = { canLoad() && catalogOpen },
            onStart = ::markCloudRefreshStarted,
            read = { service.cloudComputersUsage() },
            onSuccess = ::onCloudUsageLoaded,
            onFailure = { _, denied -> onCloudUsageFailed(denied) },
            onFinish = {
                mutableState.update {
                    if (!it.cloudRefreshing && it.cloudStartedAt == null) it
                    else it.copy(cloudRefreshing = false, cloudStartedAt = null)
                }
            },
            onSessionFailure = ::reportIfSessionFailure,
            isAccessDenied = Throwable::isAuthorizationLostFailure,
        )

    private val releasesRead =
        CoalescedRead<RemoteDeviceReleasesInfo>(
            scope = viewModelScope,
            canRead = { canLoad() && !folderPickerOnly },
            read = { service.releases() },
            onSuccess = { releases -> mutableState.update { it.copy(releases = releases) } },
            onFailure = { _, _ -> },
            onSessionFailure = ::reportIfSessionFailure,
            isAccessDenied = Throwable::isAuthorizationLostFailure,
        )

    private val orgMembersRead: CoalescedRead<List<WorkspaceMemberSummary>> =
        CoalescedRead(
            scope = viewModelScope,
            canRead = {
                val current = editor
                canLoad() &&
                    current is ComputerEditor.Sharing &&
                    current.availableFor(mutableState.value.deviceById(selectedDeviceId))
            },
            onStart = {
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update {
                    it.copy(
                        orgMembersStartedAt = it.orgMembersStartedAt ?: startedAt,
                        orgMembersFailureRound =
                            if (it.orgMembers == null) null else it.orgMembersFailureRound,
                    )
                }
            },
            read = { service.orgMembers() },
            // A resync during the last failed attempt must not restart the retry budget.
            rerunPendingOnFailure = { false },
            onSuccess = { members ->
                // An invalidated list can drop a valid selection during reconciliation.
                if (orgMembersRead.pending) return@CoalescedRead
                val confirmedAt = snapshotClock.markNow()
                mutableState.update {
                    it.copy(
                        orgMembers = members,
                        orgMembersConfirmedAt = confirmedAt,
                        orgMembersStartedAt = null,
                        orgMembersFailureRound = null,
                    )
                }
                reconcileSharingEditor()
            },
            onFailure = { _, denied -> onOrgMembersFailed(denied) },
            onFinish = {
                mutableState.update {
                    if (it.orgMembersLoading) it.copy(orgMembersStartedAt = null) else it
                }
            },
            onSessionFailure = ::reportIfSessionFailure,
            isAccessDenied = Throwable::isAuthorizationLostFailure,
        )

    private class ActiveInteractiveSession(
        val attempt: ComputerViewerState.Attempt,
        val host: String,
        val job: Job,
        var verifying: Boolean = true,
    )

    private data class CheckedHosts(val version: Long, val hostIds: Set<String>)

    private val presenceJobs = mutableMapOf<String, Job>()
    private val probedHostsThisVisit = mutableSetOf<String>()
    private var checkedHosts: CheckedHosts? = null
    private val activeSessions = mutableListOf<ActiveInteractiveSession>()

    init {
        if (phone != null) {
            viewModelScope.launch {
                var previous: PhoneLink = PhoneLink.Loading
                phone.link.collect { current ->
                    updateDevices { it }
                    if (current is PhoneLink.Linked) {
                        cancelLocalPhonePresenceProbes(current.id)
                    }
                    if (
                        current is PhoneLink.Linked &&
                            current.id != previous.savedId &&
                            authorized()
                    ) {
                        if (previous == PhoneLink.Loading || previous == PhoneLink.ReadFailed) {
                            // The directory can finish before the installation is read.
                            val directory = uiState.value
                            if (directory.directoryConfirmedAt != null) {
                                phone.confirmDirectory(directory.devices.orEmpty())
                            }
                        } else {
                            // Registration invalidates reads that started before the new slot
                            // existed.
                            onExternalChange()
                            onDirectoryMutated()
                        }
                    }
                    previous = current
                    recheckInteractiveSessions()
                }
            }
        }
        viewModelScope.launch {
            realtimeInvalidations.collect { invalidation ->
                handleRealtimeInvalidation(invalidation)
            }
        }
    }

    private fun canLoad(): Boolean = authorized() && open && foreground

    private fun ownsOrigin(origin: ComputerSessionOrigin, deviceId: String): Boolean =
        when (origin) {
            ComputerSessionOrigin.Catalog -> catalogInScope
            ComputerSessionOrigin.Detail -> selectedDeviceId == deviceId
        }

    internal fun openSession(
        deviceId: String,
        mode: ComputerMode,
        origin: ComputerSessionOrigin,
        limit: CaptureLimit? = null,
    ) {
        viewer.open(deviceId, mode, origin, limit)
    }

    fun closeSession() {
        viewer.close()
    }

    internal suspend fun withSession(
        attempt: ComputerViewerState.Attempt,
        session: ComputerSession,
        onHost: suspend (String) -> Unit,
        prepareTransport: suspend () -> Unit = {},
    ) {
        val deviceId = attempt.deviceId
        val mode = attempt.mode
        val job = coroutineContext.job
        var active: ActiveInteractiveSession? = null
        try {
            withComputer(
                deviceId = deviceId,
                resolve = { sessionHost(it, mode) },
                ownsContext = { ownsOrigin(attempt.origin, deviceId) && viewer.owns(attempt) },
                checkActiveOwner = { host ->
                    ownsOrigin(attempt.origin, deviceId) && viewer.owns(attempt, host)
                },
                beforeReverify = { host ->
                    val entry = ActiveInteractiveSession(attempt, host, job)
                    active = entry
                    activeSessions += entry
                },
                afterReverify = { active?.verifying = false },
            ) { access, host, checkOwner ->
                onHost(host)
                access.run(
                    host = host,
                    mode = mode,
                    checkOwner = checkOwner,
                    onAuthorized = { mutableState.update { it.accessed(deviceId) } },
                    prepareTransport = prepareTransport,
                    interact = session::run,
                )
            }
        } finally {
            active?.let { entry ->
                withContext(NonCancellable + Dispatchers.Main.immediate) { activeSessions -= entry }
            }
        }
    }

    internal suspend fun observeResources(deviceId: String, sample: (ComputerUsage) -> Unit) =
        withComputer(deviceId, { resourceHost(it) }, interactive = false) { access, host, checkOwner
            ->
            access.resources(host, checkOwner) { usage ->
                withContext(Dispatchers.Main.immediate) {
                    checkOwner()
                    sample(usage)
                }
            }
        }

    suspend fun listFolders(context: Context, hostId: String, path: String?): ComputerFolderResult {
        val device =
            uiState.value.devices?.firstOrNull { it.folderHost?.id == hostId }
                ?: return ComputerFolderResult.Failure.Access
        return try {
            withComputer(
                device.id,
                { it.folderHost?.id?.takeIf { host -> host == hostId } },
                interactive = false,
                ownsContext = { open },
            ) { access, host, checkOwner ->
                val result = access.listDirectories(context, host, path, checkOwner)
                checkOwner()
                result
            }
        } catch (failure: SessionException) {
            when (failure.failure) {
                ViewerFailure.Access -> ComputerFolderResult.Failure.Access
                ViewerFailure.Offline -> ComputerFolderResult.Failure.Offline
                ViewerFailure.Unsupported -> ComputerFolderResult.Failure.Unsupported
                ViewerFailure.Disconnected -> ComputerFolderResult.Failure.Disconnected
            }
        }
    }

    private suspend fun <T> withComputer(
        deviceId: String,
        resolve: RemoteDeviceDirectoryUiState.(RemoteDeviceItem) -> String?,
        interactive: Boolean = true,
        ownsContext: () -> Boolean = { selectedDeviceId == deviceId },
        checkActiveOwner: (String) -> Boolean = { ownsContext() },
        beforeReverify: (String) -> Unit = {},
        afterReverify: () -> Unit = {},
        use: suspend (ComputerSessionAccess, String, suspend () -> Unit) -> T,
    ): T {
        fun resolveCurrentHost(owns: () -> Boolean): String {
            val state = uiState.value
            val device = state.deviceById(deviceId)
            if (!authorized() || !open || !owns() || device == null) {
                throw SessionException(ViewerFailure.Access)
            }
            if (!foreground) {
                throw SessionException(ViewerFailure.Disconnected)
            }
            return state.resolve(device) ?: throw SessionException(ViewerFailure.Offline)
        }
        val access = service.sessions ?: throw SessionException(ViewerFailure.Unsupported)
        try {
            val host =
                withContext(Dispatchers.Main.immediate) {
                    resolveCurrentHost(ownsContext).also(beforeReverify)
                }
            if (interactive) {
                service.reverify()
                if (!foreground) foregroundFlow.first { it }
            }
            val checkOwner: suspend () -> Unit = {
                withContext(Dispatchers.Main.immediate) {
                    if (resolveCurrentHost { checkActiveOwner(host) } != host) {
                        throw SessionException(ViewerFailure.Disconnected)
                    }
                }
            }
            withContext(Dispatchers.Main.immediate) {
                afterReverify()
                if (resolveCurrentHost { checkActiveOwner(host) } != host) {
                    throw SessionException(ViewerFailure.Disconnected)
                }
            }
            return use(access, host, checkOwner)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reportIfSessionFailure(error)
            if (error is SessionException) throw error
            val failure =
                when {
                    // Both tunnel routes hide a revoked share behind a missing connection.
                    error.isWorkspaceSessionFailure() ||
                        (error is ApiFailure && error.targetUnavailable()) -> ViewerFailure.Access
                    error is ApiFailure.Http && error.code == "HOST_OFFLINE" ->
                        ViewerFailure.Offline
                    error is ApiFailure.Http && error.code == "HOST_UNSUPPORTED" ->
                        ViewerFailure.Unsupported
                    else -> ViewerFailure.Disconnected
                }
            throw SessionException(failure)
        }
    }

    private fun recheckInteractiveSessions() {
        val state = uiState.value
        val current = viewer.page.value
        if (current != null) {
            val attempt = current.attempt
            val device = state.deviceById(attempt.deviceId)
            val pageOwned = open && ownsOrigin(attempt.origin, attempt.deviceId)
            if (
                !authorized() || !pageOwned || device == null || !attempt.mode.supportedBy(device)
            ) {
                viewer.retire(attempt)
            }
        }
        if (activeSessions.isEmpty()) return
        for (entry in activeSessions.toList()) {
            val attempt = entry.attempt
            val device = state.deviceById(attempt.deviceId)
            val pageOwned = open && ownsOrigin(attempt.origin, attempt.deviceId)
            val viewerOwned = viewer.owns(attempt)
            when {
                !viewerOwned -> entry.job.cancel()
                !authorized() ||
                    !pageOwned ||
                    device == null ||
                    !attempt.mode.supportedBy(device) -> {
                    viewer.retire(attempt)
                    entry.job.cancel()
                }
                !entry.verifying && !foreground -> {
                    viewer.fail(attempt, ViewerFailure.Disconnected)
                    entry.job.cancel()
                }
                else -> {
                    val resolvedHost = state.sessionHost(device, attempt.mode)
                    if (resolvedHost != entry.host) {
                        val reason =
                            if (resolvedHost == null) ViewerFailure.Offline
                            else ViewerFailure.Disconnected
                        viewer.fail(attempt, reason)
                        entry.job.cancel()
                    }
                }
            }
        }
    }

    override fun onCleared() {
        retireEditor(clearMembers = true)
        viewer.close()
        for (entry in activeSessions.toList()) {
            entry.job.cancel()
        }
        activeSessions.clear()
    }

    internal fun openEditor(next: ComputerEditor) {
        if (!canLoad() || folderPickerOnly || editor === next) return
        if (!next.availableFor(mutableState.value.deviceById(selectedDeviceId))) return
        retireEditor()
        editor = next
        if (next is ComputerEditor.Sharing) {
            if (!mutableState.value.orgMembersConfirmedAt.isFreshMemorySnapshot()) {
                mutableState.update { it.copy(orgMembers = null, orgMembersConfirmedAt = null) }
            }
            orgMembersRead.join()
        }
    }

    internal fun closeEditor(current: ComputerEditor) {
        if (editor === current) retireEditor()
    }

    private fun retireEditor(clearMembers: Boolean = false) {
        val sharing = editor is ComputerEditor.Sharing
        editor = null
        if (!sharing && !clearMembers) return
        orgMembersRead.cancel()
        mutableState.update {
            it.copy(
                orgMembers = if (clearMembers) null else it.orgMembers,
                orgMembersConfirmedAt = if (clearMembers) null else it.orgMembersConfirmedAt,
                orgMembersFailureRound = null,
            )
        }
    }

    fun openComputerSetup() {
        if (!canLoad() || !catalogOpen || mutableState.value.setup != null) return
        mutableState.update { it.copy(setup = ComputerSetupState()) }
        // A cached directory can predate registration on another client.
        directoryRead.join()
    }

    fun selectSetupSystem(linux: Boolean) {
        mutableState.update { it.copy(setup = it.setup?.copy(linux = linux)) }
    }

    fun checkComputerConnection() {
        val state = mutableState.value
        val setup = state.setup ?: return
        if (!canLoad() || state.directoryRefreshing || directoryRead.running) return
        if (setup.initialHostIds != null) {
            mutableState.update { it.copy(setup = setup.copy(checked = true)) }
        }
        directoryRead.join()
    }

    fun dismissComputerSetup() {
        mutableState.update { it.copy(setup = null) }
    }

    fun setOpen(
        open: Boolean,
        catalogOpen: Boolean = open,
        catalogInScope: Boolean = catalogOpen,
        folderPickerOnly: Boolean = false,
    ) {
        val leavingPicker = this.folderPickerOnly && !folderPickerOnly
        this.folderPickerOnly = open && folderPickerOnly
        if (open && !folderPickerOnly && authorized()) phone?.prepare()
        val wasOpen = this.open
        val wasCatalogOpen = this.catalogOpen
        this.open = open
        this.catalogOpen = open && catalogOpen
        this.catalogInScope = open && (catalogOpen || catalogInScope)
        if (!this.catalogOpen && mutableState.value.setup != null) dismissComputerSetup()
        if (!open || folderPickerOnly) retireEditor()
        if (!open) {
            cancelActiveReads()
            mutableState.update { it.copy(detailFeedback = emptyList()) }
            recheckInteractiveSessions()
            return
        }
        if (!wasOpen) {
            expireStaleSnapshotsOnEntry(enteringCatalog = this.catalogOpen)
        } else if (this.catalogOpen && !wasCatalogOpen) {
            expireStaleCloudSnapshotOnEntry()
        }
        recheckInteractiveSessions()
        if (!this.catalogOpen) cloudRead.cancel()
        if (folderPickerOnly) releasesRead.cancel()
        if (!foreground) return
        if (!wasOpen) directoryRead.refresh()
        if (!wasOpen || leavingPicker) refreshReleasesIfNeeded()
        if (this.catalogOpen && !wasCatalogOpen) {
            cloudRead.refresh()
            if (wasOpen) {
                refreshOwnedHostPresences(
                    mutableState.value.devices.orEmpty(),
                    skipHostIds = activeCheckedHostIds(),
                )
            }
        }
    }

    fun foregroundChanged(resumed: Boolean) {
        if (resumed) phone?.checkSession()
        if (foreground == resumed) return
        foregroundFlow.value = resumed
        if (!open || !resumed) {
            cancelActiveReads(keepScheduledRetry = open)
            recheckInteractiveSessions()
            return
        }
        directoryRead.join()
        orgMembersRead.join()
        cloudRead.join()
        refreshReleasesIfNeeded()
    }

    fun select(deviceId: String?) {
        val changed = selectedRoute != deviceId
        selectedRoute = deviceId
        if (changed) {
            retireEditor()
            updateDevices { state ->
                if (state.detailFeedback.isEmpty()) state
                else state.copy(detailFeedback = emptyList())
            }
            recheckInteractiveSessions()
        }
        if (deviceId != null && canLoad()) {
            val device = mutableState.value.deviceById(selectedDeviceId)
            if (device != null && !device.sharedWithMe) {
                refreshReleasesIfNeeded()
                refreshDeviceHostPresences(device, force = false)
            }
        }
    }

    fun onExternalChange() {
        invalidateDirectory()
        directoryRead.refresh()
    }

    /** Reads the directory and asks the computer's hosts again, whatever was answered before. */
    fun checkConnection(deviceId: String) {
        if (!canLoad()) return
        invalidateDirectory()
        val device =
            mutableState.value.deviceById(deviceId)?.takeUnless {
                it.sharedWithMe || it.isThisPhone()
            }
        val hostIds = device?.connections?.mapTo(mutableSetOf()) { it.id }.orEmpty()
        if (device != null && hostIds.isNotEmpty()) {
            checkedHosts = CheckedHosts(directoryInvalidationVersion, hostIds)
            refreshDeviceHostPresences(device, force = true)
        }
        directoryRead.refresh()
        if (!directoryRead.running) checkedHosts = null
    }

    fun dismissFeedback(receipt: FeedbackReceipt<RemoteDeviceDetailFeedback>) {
        mutableState.update { state ->
            state.copy(detailFeedback = state.detailFeedback.filterNot { it == receipt })
        }
    }

    fun changePolicy(deviceId: String, choice: RemoteDevicePolicyChoice) {
        val state = mutableState.value
        val target = state.deviceById(deviceId)?.primaryAccessTarget ?: return
        fun isCurrent(): Boolean {
            if (!authorized()) return false
            val device = mutableState.value.deviceById(deviceId) ?: return false
            val now = Clock.System.now()
            if (choice == RemoteDevicePolicyChoice.StopNetwork) {
                return device.isForwardAccessAllowed(now)
            }
            if (device.primaryAccessTarget != target || device.controlPolicy(now) == null)
                return false
            return choice !is RemoteDevicePolicyChoice.Allow ||
                (phone?.link?.value.allowsGrants(device) &&
                    choice.duration in device.availableDurations)
        }
        if (deviceId in state.pendingPolicyDeviceIds || !isCurrent()) return
        launchDeviceMutation(
            updatePending = {
                copy(pendingPolicyDeviceIds = pendingPolicyDeviceIds.withPending(deviceId, it))
            },
            onFailure = { error ->
                val http = error as? ApiFailure.Http
                val kind =
                    when {
                        http?.status == 403 && http.code == "COMPUTER_ACCESS_LIMIT" -> {
                            refreshDirectoryAfterMutation()
                            RemoteDeviceFeedbackKind.AccessLimit
                        }
                        http?.status == 503 && http.code == "REVOCATION_PENDING" -> {
                            RemoteDeviceFeedbackKind.RevocationPending
                        }
                        http?.status == 404 -> {
                            refreshDirectoryAfterMutation()
                            RemoteDeviceFeedbackKind.PolicySaveFailed
                        }
                        else -> RemoteDeviceFeedbackKind.PolicySaveFailed
                    }
                emitFeedback(deviceId, kind)
                kind
            },
        ) {
            writeDevice(::isCurrent, reverify = choice is RemoteDevicePolicyChoice.Allow) {
                service.setServiceAccess(deviceId, target, choice)
            }
            invalidateDirectory(savedPolicyDeviceId = deviceId)
            onDirectoryMutated()
            refreshDirectoryAfterMutation(invalidate = false)
        }
    }

    internal fun saveSharing(source: ComputerEditor.Sharing, form: SharingForm) {
        val deviceId = source.deviceId
        fun isCurrent(): Boolean {
            if (!authorized() || editor !== source) return false
            val state = mutableState.value
            val confirmed =
                state.deviceById(deviceId)?.takeIf { it.canShare }?.sharing ?: return false
            val visible = visibleSharingMemberIds(state.orgMembers, source.currentUserId)
            return source.form(confirmed, visible, enabled = true) == form
        }

        if (
            !form.canSave || deviceId in mutableState.value.pendingSharingDeviceIds || !isCurrent()
        ) {
            return
        }

        source.result = null
        launchDeviceMutation(
            updatePending = {
                copy(pendingSharingDeviceIds = pendingSharingDeviceIds.withPending(deviceId, it))
            },
            onResult = { source.result = it },
            onFailure = { error ->
                val http = error as? ApiFailure.Http
                when {
                    http?.status == 503 && http.code == "REVOCATION_PENDING" ->
                        RemoteDeviceFeedbackKind.RevocationPending
                    http?.status == 404 -> {
                        refreshDirectoryAfterMutation()
                        RemoteDeviceFeedbackKind.SharingSaveFailed
                    }
                    else -> RemoteDeviceFeedbackKind.SharingSaveFailed
                }
            },
        ) {
            writeDevice(
                ::isCurrent,
                reverify = isSharingAudienceExpanded(form.confirmed, form.audience),
            ) {
                source.writeInFlight = true
                try {
                    service.setSharing(deviceId, form.audience)
                    updateDevices { state ->
                        state.withConfirmedDevice(deviceId) { it.copy(sharing = form.audience) }
                    }
                } finally {
                    source.writeInFlight = false
                    reconcileSharingEditor(deviceId)
                }
            }
            onDirectoryMutated()
            refreshDirectoryAfterMutation(invalidate = false)
        }
    }

    internal fun saveRename(source: ComputerEditor.Rename, form: RenameForm) {
        if (editor !== source || selectedDeviceId != source.deviceId) return
        val name = source.draft.nameToSave(form) ?: return
        renameDevice(source.deviceId, name) { result ->
            if (result != RemoteDeviceMutationResult.Cancelled) source.finish(name, result)
        }
    }

    fun renameDevice(
        deviceId: String,
        rawName: String,
        onResult: (RemoteDeviceMutationResult) -> Unit = {},
    ) {
        val state = mutableState.value
        val device = state.deviceById(deviceId)
        val form =
            renameForm(
                rawName,
                device?.displayName.orEmpty(),
                enabled =
                    authorized() &&
                        device?.canManage == true &&
                        deviceId !in state.pendingRenameDeviceIds,
                maxLength = RemoteDeviceNameMaxLength,
                normalize = String::trimJsWhitespace,
            )
        if (!form.canSave) {
            onResult(RemoteDeviceMutationResult.Cancelled)
            return
        }
        launchDeviceMutation(
            updatePending = {
                copy(pendingRenameDeviceIds = pendingRenameDeviceIds.withPending(deviceId, it))
            },
            onResult = onResult,
            onFailure = { error ->
                val http = error as? ApiFailure.Http
                if (http?.status == 404) {
                    refreshDirectoryAfterMutation()
                }
                RemoteDeviceFeedbackKind.RenameFailed
            },
        ) {
            val confirmedName =
                writeDevice(
                    isCurrent = { mutableState.value.deviceById(deviceId)?.canManage == true },
                ) {
                    service.renameDevice(deviceId, form.name)
                }
            directoryRead.cancel(keepScheduledRetry = true)
            savedComputers?.updateTitle(deviceId, confirmedName)
            updateDevices { state ->
                val saved =
                    state.savedComputers.map {
                        if (it.id == deviceId) it.copy(displayName = confirmedName) else it
                    }
                state
                    .withConfirmedDevice(deviceId) { it.copy(displayName = confirmedName) }
                    .copy(savedComputers = saved)
            }
            onDirectoryMutated()
            refreshDirectoryAfterMutation(invalidate = false)
        }
    }

    internal fun deleteDevice(
        reviewed: ComputerDeleteTarget,
        onResult: (RemoteDeviceMutationResult) -> Unit = {},
    ) {
        val deviceId = reviewed.deviceId
        fun canDelete(): Boolean {
            val state = mutableState.value
            if (state.deleteTarget !== reviewed) return false
            // Phone identity can change independently of the directory during token lookup.
            val device = state.deviceById(deviceId) ?: return false
            return phone?.link?.value.canManageRemotely(device)
        }
        if (
            !authorized() || deviceId in mutableState.value.pendingDeleteDeviceIds || !canDelete()
        ) {
            onResult(RemoteDeviceMutationResult.Cancelled)
            return
        }
        launchDeviceMutation(
            updatePending = {
                copy(pendingDeleteDeviceIds = pendingDeleteDeviceIds.withPending(deviceId, it))
            },
            onResult = onResult,
            onFailure = { error ->
                val http = error as? ApiFailure.Http
                when {
                    http?.status == 409 && http.code == "REVOCATION_PENDING" ->
                        RemoteDeviceFeedbackKind.RevocationPending
                    http?.status == 404 -> {
                        refreshDirectoryAfterMutation()
                        RemoteDeviceFeedbackKind.DeleteFailed
                    }
                    else -> RemoteDeviceFeedbackKind.DeleteFailed
                }
            },
        ) {
            writeDevice(
                ::canDelete,
                awaitRetired = { mutableState.first { it.deleteTarget !== reviewed } },
            ) { beforeWrite ->
                service.deleteDevice(deviceId, beforeWrite)
            }
            removeConfirmedDevice(deviceId)
        }
    }

    internal fun startPhone(target: PhoneLink, notification: PhoneNotification?) {
        if (authorized() && phone != null && phone.link.value == target) phone.start(notification)
    }

    internal fun unlinkPhone(target: PhoneLink, onUnlinked: () -> Unit) {
        if (!authorized() || phone == null || phone.link.value != target) return
        phone.unlink { id ->
            if (authorized()) {
                if (id != null) removeConfirmedDevice(id)
                if (phone.link.value == PhoneLink.Unlinked) onUnlinked()
            }
        }
    }

    private suspend fun removeConfirmedDevice(deviceId: String) {
        val invalidated = mutableState.value.directoryConfirmedAt == null
        val replaceRead = canLoad() && directoryRead.running && invalidated
        directoryRead.cancel(keepScheduledRetry = !foreground || replaceRead)
        // Keep the pending dialog until removal and the return to the catalog can happen together.
        savedComputers?.updateTitle(deviceId, null)
        if (editor?.deviceId == deviceId) retireEditor(clearMembers = true)
        val removedHostIds =
            mutableState.value.deviceById(deviceId)?.connections.orEmpty().mapTo(mutableSetOf()) {
                it.id
            }
        removedHostIds.forEach { presenceJobs.remove(it)?.cancel() }
        probedHostsThisVisit -= removedHostIds
        removeCheckedHosts(removedHostIds)
        updateDevices { current ->
            current.copy(
                devices = current.devices?.filterNot { it.id == deviceId },
                savedComputers = current.savedComputers.filterNot { it.id == deviceId },
                directoryConfirmedAt =
                    current.directoryConfirmedAt?.let { snapshotClock.markNow() },
                presenceByHostId = current.presenceByHostId - removedHostIds,
                updatingDeviceVersions = current.updatingDeviceVersions - deviceId,
                detailFeedback = current.detailFeedback.filterNot { it.value.deviceId == deviceId },
            )
        }
        if (replaceRead) {
            refreshDirectoryAfterMutation(invalidate = false)
        }
        recheckInteractiveSessions()
        onDirectoryMutated()
    }

    fun requestRemoteUpdate(deviceId: String) {
        if (!authorized() || deviceId in mutableState.value.updateInFlightDeviceIds) return
        fun updatableSoftware() =
            mutableState.value
                .deviceById(deviceId)
                ?.takeIf { it.canManage }
                ?.software
                ?.takeIf { it.supportsRemoteUpdate }
        val software = updatableSoftware() ?: return
        launchDeviceMutation(
            updatePending = {
                copy(updateInFlightDeviceIds = updateInFlightDeviceIds.withPending(deviceId, it))
            },
            onFailure = { error ->
                val http = error as? ApiFailure.Http
                val kind =
                    when (http?.status) {
                        409 -> {
                            refreshDirectoryAfterMutation()
                            RemoteDeviceFeedbackKind.UpdateOffline
                        }
                        404,
                        503 -> {
                            refreshDirectoryAfterMutation()
                            RemoteDeviceFeedbackKind.UpdateUnconfirmed
                        }
                        else -> RemoteDeviceFeedbackKind.UpdateUnconfirmed
                    }
                emitFeedback(deviceId, kind)
                kind
            },
        ) {
            writeDevice(isCurrent = { updatableSoftware() == software }) {
                service.updateDevice(deviceId, software.version)
            }
            mutableState.update { current ->
                current.copy(
                    updatingDeviceVersions =
                        current.updatingDeviceVersions + (deviceId to software.version),
                )
            }
        }
    }

    private fun handleRealtimeInvalidation(invalidation: RemoteDeviceRealtimeInvalidation) {
        if (invalidation.remoteDevices || (invalidation.resync && open)) {
            invalidateDirectory()
            directoryRead.refresh()
        }
        if (invalidation.resync || invalidation.cloudUsage) {
            cloudRead.refresh()
        }
        if (invalidation.resync) orgMembersRead.refresh()
    }

    private fun expireStaleSnapshotsOnEntry(enteringCatalog: Boolean) {
        updateDevices { current ->
            val keepDirectory = current.directoryConfirmedAt.isFreshMemorySnapshot()
            val keepCloud = !enteringCatalog || current.cloudConfirmedAt.isFreshMemorySnapshot()
            val keepOrgMembers = current.orgMembersConfirmedAt.isFreshMemorySnapshot()
            current.copy(
                devices = if (keepDirectory) current.devices else null,
                directoryConfirmedAt = if (keepDirectory) current.directoryConfirmedAt else null,
                directoryFailure = if (keepDirectory) current.directoryFailure else null,
                directoryFailureRound = if (keepDirectory) current.directoryFailureRound else null,
                presenceByHostId = if (keepDirectory) current.presenceByHostId else emptyMap(),
                releases = if (keepDirectory) current.releases else null,
                orgMembers = if (keepOrgMembers) current.orgMembers else null,
                orgMembersConfirmedAt = if (keepOrgMembers) current.orgMembersConfirmedAt else null,
                cloudUsage = if (keepCloud) current.cloudUsage else null,
                cloudConfirmedAt = if (keepCloud) current.cloudConfirmedAt else null,
                cloudFailed = if (keepCloud) current.cloudFailed else false,
                cloudFailureRound = if (keepCloud) current.cloudFailureRound else null,
            )
        }
    }

    private fun expireStaleCloudSnapshotOnEntry() {
        mutableState.update { current ->
            if (current.cloudConfirmedAt.isFreshMemorySnapshot()) {
                current
            } else {
                current.copy(
                    cloudUsage = null,
                    cloudConfirmedAt = null,
                    cloudFailed = false,
                    cloudFailureRound = null,
                )
            }
        }
    }

    private fun cancelActiveReads(keepScheduledRetry: Boolean = false) {
        directoryRead.cancel(keepScheduledRetry)
        cloudRead.cancel(keepScheduledRetry)
        releasesRead.cancel(keepScheduledRetry)
        orgMembersRead.cancel(keepScheduledRetry)
        clearPresenceProbes()
        mutableState.update {
            val cleaned =
                it.presenceByHostId.filterValues { presence ->
                    presence.state != RemoteDeviceHostLiveState.Checking
                }
            if (cleaned.size == it.presenceByHostId.size) it
            else it.copy(presenceByHostId = cleaned)
        }
    }

    private fun clearPresenceProbes() {
        val active = presenceJobs.values.toList()
        presenceJobs.clear()
        probedHostsThisVisit.clear()
        checkedHosts = null
        active.forEach { it.cancel() }
    }

    private fun invalidateDirectory(savedPolicyDeviceId: String? = null) {
        directoryInvalidationVersion++
        checkedHosts = null
        mutableState.update { state ->
            val devices =
                if (savedPolicyDeviceId == null) state.devices
                else
                    state.devices?.map { device ->
                        if (device.id == savedPolicyDeviceId)
                            device.copy(savedPolicy = RemoteDeviceControlPolicy.Saved.Syncing)
                        else device
                    }
            state.copy(devices = devices, directoryConfirmedAt = null)
        }
    }

    private fun refreshDirectoryAfterMutation(invalidate: Boolean = true) {
        if (invalidate) {
            invalidateDirectory()
        }
        if (canLoad()) {
            directoryRead.replace(keepScheduledRetry = true)
        }
    }

    // Reconcile the reviewed selection at publication, including changes within a single frame.
    private fun updateDevices(
        change: (RemoteDeviceDirectoryUiState) -> RemoteDeviceDirectoryUiState,
    ) {
        val selected = selectedRoute
        val link = phone?.link?.value
        mutableState.update { current ->
            val next = change(current)
            val target =
                next
                    .deviceById(selected)
                    ?.takeIf { it.canManage && link.canManageRemotely(it) }
                    ?.let { device ->
                        current.deleteTarget?.takeIf {
                            it.deviceId == device.id && it.displayName == device.displayName
                        } ?: ComputerDeleteTarget(device.id, device.displayName)
                    }
            if (target === current.deleteTarget) next else next.copy(deleteTarget = target)
        }
    }

    private fun RemoteDeviceDirectoryUiState.withConfirmedDevice(
        deviceId: String,
        transform: (RemoteDeviceItem) -> RemoteDeviceItem,
    ) =
        copy(
            devices = devices?.map { if (it.id == deviceId) transform(it) else it },
            directoryConfirmedAt = directoryConfirmedAt?.let { snapshotClock.markNow() },
        )

    private fun List<RemoteDeviceItem>.withSavedPolicyStatus(
        status: RemoteDeviceControlPolicy.Saved,
    ) = map {
        if (it.savedPolicy == null) it else it.copy(savedPolicy = status)
    }

    private fun markDirectoryRefreshStarted() {
        if (checkedHosts?.version == invalidationVersionAtReadStart) checkedHosts = null
        accessAtReadStart = mutableState.value.recentAccess.values.maxOrNull() ?: 0
        val startedAt = markContentReadStart(snapshotClock)
        mutableState.update {
            it.copy(
                devices =
                    if (it.directoryFailure == null) it.devices
                    else it.devices?.withSavedPolicyStatus(RemoteDeviceControlPolicy.Saved.Syncing),
                directoryRefreshing = true,
                directoryStartedAt = it.directoryStartedAt ?: startedAt,
                directoryFailure = if (it.devices == null) null else it.directoryFailure,
            )
        }
    }

    private fun onDirectoryLoaded(result: List<RemoteDeviceItem>) {
        val current = invalidationVersionAtReadStart == directoryInvalidationVersion
        val link = phone?.link?.value
        val devices =
            if (!current && link is PhoneLink.Removed) {
                result.filterNot { it.id == link.previousId }
            } else result
        if (current) phone?.confirmDirectory(devices)
        applyConfirmedDevices(devices, current)
        if (!canLoad()) return
        val skipHostIds = takeCheckedHostIdsForLoadedDirectory()
        if (catalogOpen) {
            refreshOwnedHostPresences(devices, skipHostIds)
        } else if (folderPickerOnly) {
            for (device in devices) {
                if (device.sharedWithMe) continue
                val host = device.folderHost ?: continue
                if (host.id !in skipHostIds) launchHostPresenceProbe(host)
            }
        } else {
            val targetIds = setOfNotNull(selectedDeviceId, viewer.page.value?.attempt?.deviceId)
            for (device in devices) {
                if (device.id in targetIds && !device.sharedWithMe) {
                    refreshDeviceHostPresences(device, force = true, skipHostIds = skipHostIds)
                }
            }
        }
    }

    private fun RemoteDeviceDirectoryUiState.withoutDirectory() =
        copy(
            devices = null,
            savedComputers = emptyList(),
            setup = null,
            directoryConfirmedAt = null,
            presenceByHostId = emptyMap(),
            releases = null,
            updatingDeviceVersions = emptyMap(),
        )

    private fun onDirectoryFailed(denied: Boolean) {
        val failure =
            if (denied) RemoteDeviceReadFailure.Unavailable else RemoteDeviceReadFailure.Transient
        checkedHosts = null
        if (denied) directoryInvalidationVersion++
        val feedbackOrder = nextPaneFeedbackOrder()
        updateDevices { current ->
            current.copy(
                devices =
                    current.devices?.withSavedPolicyStatus(
                        RemoteDeviceControlPolicy.Saved.Unconfirmed,
                    ),
                directoryRefreshing = false,
                directoryStartedAt = null,
                directoryFailure = failure,
                // The open setup panel owns its check error, including retry.
                directoryFailureRound = if (current.setup == null) feedbackOrder else null,
            )
        }
    }

    private fun applyConfirmedDevices(devices: List<RemoteDeviceItem>, fresh: Boolean) {
        val ownedHostIds =
            devices
                .asSequence()
                .filterNot { it.sharedWithMe }
                .flatMap { it.connections.asSequence() }
                .mapTo(mutableSetOf()) { it.id }
        val staleIds = presenceJobs.keys - ownedHostIds
        staleIds.forEach { presenceJobs.remove(it)?.cancel() }
        probedHostsThisVisit.retainAll(ownedHostIds)
        retainCheckedHosts(ownedHostIds)
        val byId = devices.associateBy { it.id }
        val currentEditor = editor
        if (currentEditor != null && !currentEditor.availableFor(byId[currentEditor.deviceId])) {
            retireEditor(clearMembers = true)
        }
        val confirmedAt = if (fresh) snapshotClock.markNow() else null
        updateDevices { current ->
            val retainedUpdating =
                current.updatingDeviceVersions.filter { (id, requestedVersion) ->
                    val currentVersion = byId[id]?.software?.version
                    currentVersion != null && currentVersion == requestedVersion
                }
            current.copy(
                devices = devices,
                // Keep grants made while this read was in flight.
                recentAccess =
                    current.recentAccess.filter { (id, rank) ->
                        rank > accessAtReadStart && id in byId
                    },
                setup =
                    current.setup?.let { visit ->
                        if (visit.initialHostIds == null) visit.copy(initialHostIds = ownedHostIds)
                        else visit
                    },
                directoryConfirmedAt = confirmedAt,
                directoryRefreshing = false,
                directoryStartedAt = null,
                directoryFailure = null,
                directoryFailureRound = null,
                presenceByHostId = current.presenceByHostId.filterKeys { it in ownedHostIds },
                updatingDeviceVersions = retainedUpdating,
            )
        }
        recheckInteractiveSessions()
        reconcileSharingEditor()
    }

    private fun reconcileSharingEditor(deviceId: String? = null) {
        val sharingEditor = editor as? ComputerEditor.Sharing ?: return
        if (deviceId != null && sharingEditor.deviceId != deviceId) return
        val state = mutableState.value
        if (sharingEditor.writeInFlight) return
        val confirmed = state.deviceById(sharingEditor.deviceId)?.sharing ?: return
        sharingEditor.reconcile(
            confirmed = confirmed,
            visibleMemberIds =
                visibleSharingMemberIds(state.orgMembers, sharingEditor.currentUserId),
        )
    }

    private fun activeCheckedHostIds(): Set<String> =
        checkedHosts?.takeIf { it.version == directoryInvalidationVersion }?.hostIds.orEmpty()

    private fun takeCheckedHostIdsForLoadedDirectory(): Set<String> {
        val checked = checkedHosts ?: return emptySet()
        if (checked.version != directoryInvalidationVersion) {
            checkedHosts = null
            return emptySet()
        }
        if (invalidationVersionAtReadStart == checked.version) {
            checkedHosts = null
        }
        return checked.hostIds
    }

    private fun retainCheckedHosts(ownedHostIds: Set<String>) {
        val checked = checkedHosts ?: return
        val remaining = checked.hostIds.filterTo(mutableSetOf()) { it in ownedHostIds }
        checkedHosts = if (remaining.isEmpty()) null else checked.copy(hostIds = remaining)
    }

    private fun removeCheckedHosts(removedHostIds: Set<String>) {
        val checked = checkedHosts ?: return
        val remaining = checked.hostIds - removedHostIds
        checkedHosts = if (remaining.isEmpty()) null else checked.copy(hostIds = remaining)
    }

    private fun RemoteDeviceItem.isThisPhone(): Boolean =
        phone?.link?.value?.let { routeId(it) == ThisPhoneId } == true

    private fun cancelLocalPhonePresenceProbes(phoneId: String) {
        val device = mutableState.value.deviceById(phoneId)?.takeIf { it.isThisPhone() } ?: return
        val hostIds = device.connections.mapTo(mutableSetOf()) { it.id }
        if (hostIds.isEmpty()) return
        hostIds.forEach { presenceJobs.remove(it)?.cancel() }
        probedHostsThisVisit -= hostIds
        removeCheckedHosts(hostIds)
        mutableState.update { current ->
            val cleaned = current.presenceByHostId - hostIds
            if (cleaned.size == current.presenceByHostId.size) current
            else current.copy(presenceByHostId = cleaned)
        }
    }

    private fun refreshOwnedHostPresences(
        devices: List<RemoteDeviceItem>,
        skipHostIds: Set<String> = emptySet(),
    ) {
        if (!canLoad()) return
        val ownedHosts =
            devices
                .asSequence()
                .filterNot { it.sharedWithMe || it.isThisPhone() }
                .flatMap { it.connections.asSequence() }
                .distinctBy { it.id }
        for (connection in ownedHosts) {
            if (connection.id in skipHostIds) continue
            launchHostPresenceProbe(connection)
        }
    }

    private fun refreshDeviceHostPresences(
        device: RemoteDeviceItem,
        force: Boolean,
        skipHostIds: Set<String> = emptySet(),
    ) {
        if (!canLoad() || device.sharedWithMe || device.isThisPhone()) return
        for (connection in device.connections) {
            if (connection.id in skipHostIds) continue
            if (!force && connection.id in probedHostsThisVisit) continue
            launchHostPresenceProbe(connection)
        }
    }

    private fun launchHostPresenceProbe(connection: RemoteDeviceConnectionInfo) {
        probedHostsThisVisit += connection.id
        presenceJobs.remove(connection.id)?.cancel()
        mutableState.update { current ->
            if (connection.id in current.presenceByHostId) {
                current
            } else {
                current.copy(
                    presenceByHostId =
                        current.presenceByHostId +
                            (connection.id to
                                RemoteDeviceHostPresence(
                                    state = RemoteDeviceHostLiveState.Checking,
                                    lastSeenAt = connection.lastSeenAt,
                                )),
                )
            }
        }
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val presence = service.hostPresence(connection.id)
                    if (!canLoad() || presenceJobs[connection.id] !== coroutineContext[Job]) {
                        return@launch
                    }
                    mutableState.update { current ->
                        current.copy(
                            presenceByHostId =
                                current.presenceByHostId + (connection.id to presence),
                        )
                    }
                    recheckInteractiveSessions()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reportIfSessionFailure(error)
                    if (!canLoad() || presenceJobs[connection.id] !== coroutineContext[Job]) {
                        return@launch
                    }
                    val unavailable = error.isAuthorizationLostFailure()
                    if (unavailable) {
                        directoryInvalidationVersion++
                        checkedHosts = null
                    }
                    mutableState.update { current ->
                        val devices =
                            if (unavailable) {
                                current.devices?.map { device ->
                                    if (device.connections.any { it.id == connection.id }) {
                                        device.copy(
                                            connections =
                                                device.connections.map { conn ->
                                                    if (conn.id == connection.id) {
                                                        conn.copy(lastSeenAt = null)
                                                    } else conn
                                                },
                                        )
                                    } else device
                                }
                            } else current.devices
                        current.copy(
                            devices = devices,
                            directoryConfirmedAt =
                                if (unavailable) null else current.directoryConfirmedAt,
                            presenceByHostId =
                                current.presenceByHostId +
                                    (connection.id to
                                        RemoteDeviceHostPresence(
                                            state = RemoteDeviceHostLiveState.Unavailable,
                                            lastSeenAt =
                                                if (unavailable) null else connection.lastSeenAt,
                                        )),
                        )
                    }
                    recheckInteractiveSessions()
                } finally {
                    if (presenceJobs[connection.id] === coroutineContext[Job]) {
                        presenceJobs.remove(connection.id)
                    }
                }
            }
        presenceJobs[connection.id] = job
        job.start()
    }

    private fun refreshReleasesIfNeeded() {
        if (mutableState.value.releases == null) {
            releasesRead.join()
        }
    }

    private fun markCloudRefreshStarted() {
        val startedAt = markContentReadStart(snapshotClock)
        mutableState.update {
            it.copy(
                cloudRefreshing = true,
                cloudStartedAt = it.cloudStartedAt ?: startedAt,
                cloudFailed = if (it.cloudUsage == null) false else it.cloudFailed,
            )
        }
    }

    private fun onCloudUsageLoaded(usage: CloudComputersUsage) {
        val confirmedAt = snapshotClock.markNow()
        mutableState.update {
            it.copy(
                cloudUsage = usage,
                cloudConfirmedAt = confirmedAt,
                cloudRefreshing = false,
                cloudStartedAt = null,
                cloudFailed = false,
                cloudFailureRound = null,
            )
        }
    }

    private fun onCloudUsageFailed(denied: Boolean) {
        val feedbackOrder = nextPaneFeedbackOrder()
        mutableState.update { current ->
            current.copy(
                cloudUsage = if (denied) null else current.cloudUsage,
                cloudConfirmedAt = if (denied) null else current.cloudConfirmedAt,
                cloudRefreshing = false,
                cloudStartedAt = null,
                cloudFailed = true,
                cloudFailureRound = feedbackOrder,
            )
        }
    }

    private fun onOrgMembersFailed(denied: Boolean) {
        val order = nextPaneFeedbackOrder()
        mutableState.update {
            it.copy(
                orgMembers = if (denied) null else it.orgMembers,
                orgMembersConfirmedAt = if (denied) null else it.orgMembersConfirmedAt,
                orgMembersStartedAt = null,
                orgMembersFailureRound = order,
            )
        }
        reconcileSharingEditor()
    }

    private suspend fun <T> writeDevice(
        isCurrent: () -> Boolean,
        reverify: Boolean = false,
        awaitRetired: (suspend () -> Unit)? = null,
        write: suspend (beforeWrite: () -> Unit) -> T,
    ): T {
        fun requireCurrentChoice() {
            if (!isCurrent()) throw CancellationException("Computer action no longer available")
        }
        if (reverify) {
            requireCurrentChoice()
            service.reverify()
        }
        // The retry owner check also runs after failures. Only check the choice before dispatch.
        return retryUnexecutedWrite(canWrite = authorized, awaitRetired = awaitRetired) {
            requireCurrentChoice()
            write(::requireCurrentChoice)
        }
    }

    private fun launchDeviceMutation(
        updatePending: RemoteDeviceDirectoryUiState.(Boolean) -> RemoteDeviceDirectoryUiState,
        onResult: (RemoteDeviceMutationResult) -> Unit = {},
        onFailure: (Exception) -> RemoteDeviceFeedbackKind,
        action: suspend () -> Unit,
    ) {
        mutableState.update { it.updatePending(true) }
        viewModelScope.launch {
            var result: RemoteDeviceMutationResult = RemoteDeviceMutationResult.Cancelled
            try {
                action()
                result = RemoteDeviceMutationResult.Succeeded
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportIfSessionFailure(error)
                if (!error.isUnauthenticatedFailure() && authorized()) {
                    result = RemoteDeviceMutationResult.Failed(onFailure(error))
                }
            } finally {
                mutableState.update { it.updatePending(false) }
                onResult(result)
            }
        }
    }

    private fun Set<String>.withPending(id: String, pending: Boolean): Set<String> =
        if (pending) this + id else this - id

    private fun emitFeedback(deviceId: String, kind: RemoteDeviceFeedbackKind) {
        if (!open || (selectedRoute != null && selectedDeviceId != deviceId)) return
        mutableState.update { current ->
            current.copy(
                detailFeedback =
                    current.detailFeedback +
                        FeedbackReceipt(RemoteDeviceDetailFeedback(deviceId, kind)),
            )
        }
    }

    private fun reportIfSessionFailure(error: Exception) {
        if (error.isUnauthenticatedFailure()) {
            evictSnapshotsOnUnauthenticated()
        }
        if (error.isWorkspaceSessionFailure()) {
            onSessionFailure(error)
        }
    }

    private fun evictSnapshotsOnUnauthenticated() {
        directoryInvalidationVersion++
        retireEditor(clearMembers = true)
        directoryRead.cancel()
        cloudRead.cancel()
        releasesRead.cancel()
        clearPresenceProbes()
        updateDevices { current ->
            current
                .withoutDirectory()
                .copy(
                    directoryRefreshing = false,
                    directoryStartedAt = null,
                    directoryFailure = null,
                    directoryFailureRound = null,
                    cloudUsage = null,
                    cloudConfirmedAt = null,
                    cloudRefreshing = false,
                    cloudStartedAt = null,
                    cloudFailed = false,
                    cloudFailureRound = null,
                    detailFeedback = emptyList(),
                )
        }
        recheckInteractiveSessions()
    }
}
