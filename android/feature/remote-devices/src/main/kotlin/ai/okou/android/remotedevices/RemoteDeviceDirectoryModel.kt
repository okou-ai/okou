package ai.okou.android.remotedevices

import ai.okou.android.FeedbackReceipt
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.isFreshMemorySnapshot
import ai.okou.android.markContentReadStart
import ai.okou.android.nextPaneFeedbackOrder
import ai.okou.android.normalizedRenameName
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.coroutines.coroutineContext
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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

data class RemoteDeviceRealtimeInvalidation(
    val remoteDevices: Boolean = false,
    val cloudUsage: Boolean = false,
    val resync: Boolean = false,
)

data class RemoteDeviceDirectoryUiState(
    val devices: List<RemoteDeviceItem>? = null,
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
    val orgMembersLoading: Boolean = false,
    val orgMembersFailed: Boolean = false,
    val cloudUsage: CloudComputersUsage? = null,
    val cloudConfirmedAt: TimeMark? = null,
    val cloudRefreshing: Boolean = false,
    val cloudStartedAt: TimeMark? = null,
    val cloudFailed: Boolean = false,
    val cloudFailureRound: Long? = null,
    val detailFeedback: List<FeedbackReceipt<RemoteDeviceFeedbackKind>> = emptyList(),
) {
    val myDevices: List<RemoteDeviceItem>
        get() = devices?.filter { !it.sharedWithMe }.orEmpty()

    val sharedDevices: List<RemoteDeviceItem>
        get() = devices?.filter { it.sharedWithMe }.orEmpty()

    val hasUsableDirectory: Boolean
        get() = devices != null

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
        return RemoteDeviceHostPresence(state = state, lastSeenAt = bestLastSeen)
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
    private val onSessionFailure: (Exception) -> Unit,
) : ViewModel() {
    private val mutableState = MutableStateFlow(RemoteDeviceDirectoryUiState())
    val uiState = mutableState.asStateFlow()

    private var open = false
    private var catalogOpen = false
    private var foreground = true
    private var selectedDeviceId: String? = null

    private var directoryJob: Job? = null
    private var directoryPendingRefresh = false
    private var cloudJob: Job? = null
    private var cloudPendingRefresh = false
    private var releasesJob: Job? = null
    private var orgMembersJob: Job? = null
    private val presenceJobs = mutableMapOf<String, Job>()
    private val probedHostsThisVisit = mutableSetOf<String>()

    init {
        viewModelScope.launch {
            realtimeInvalidations.collect { invalidation ->
                handleRealtimeInvalidation(invalidation)
            }
        }
    }

    private fun canLoad(): Boolean = authorized() && open && foreground

    fun setOpen(
        open: Boolean,
        catalogOpen: Boolean = open,
    ) {
        val wasOpen = this.open
        val wasCatalogOpen = this.catalogOpen
        val wasActive = wasOpen && foreground
        val wasCatalogActive = wasActive && wasCatalogOpen
        this.open = open
        this.catalogOpen = open && catalogOpen
        if (!open) {
            cancelOrgMembersRead()
            cancelActiveReads()
            mutableState.update { it.copy(detailFeedback = emptyList()) }
            return
        }
        if (!wasOpen) {
            expireStaleSnapshotsOnEntry(enteringCatalog = this.catalogOpen)
        } else if (this.catalogOpen && !wasCatalogOpen) {
            expireStaleCloudSnapshotOnEntry()
        }
        val nowActive = this.open && foreground
        val nowCatalogActive = nowActive && this.catalogOpen
        if (!nowActive) {
            cancelActiveReads()
            return
        }
        if (!wasActive) {
            refreshDirectory()
            refreshReleasesIfNeeded()
        } else if (wasCatalogActive && !nowCatalogActive) {
            cancelCloudRead()
        }
        if (nowCatalogActive && !wasCatalogActive) {
            refreshCloudUsage()
            if (wasActive) {
                refreshOwnedHostPresences(mutableState.value.devices.orEmpty())
            }
        }
    }

    fun foregroundChanged(resumed: Boolean) {
        if (foreground == resumed) return
        val wasActive = open && foreground
        foreground = resumed
        val nowActive = open && foreground
        if (!nowActive) {
            cancelActiveReads()
            return
        }
        if (!wasActive) {
            refreshDirectory()
            if (catalogOpen) {
                refreshCloudUsage()
            }
            refreshReleasesIfNeeded()
        }
    }

    fun select(deviceId: String?) {
        selectedDeviceId = deviceId
        if (deviceId != null && canLoad()) {
            val device = mutableState.value.deviceById(deviceId)
            if (device != null && !device.sharedWithMe) {
                refreshReleasesIfNeeded()
                refreshDeviceHostPresences(device, force = false)
            }
        }
    }

    fun onExternalChange() {
        mutableState.update { it.copy(directoryConfirmedAt = null) }
        if (canLoad()) {
            refreshDirectory()
        }
    }

    fun dismissFeedback(receipt: FeedbackReceipt<RemoteDeviceFeedbackKind>) {
        mutableState.update { state ->
            state.copy(detailFeedback = state.detailFeedback.filterNot { it == receipt })
        }
    }

    fun loadOrgMembers(force: Boolean = false) {
        if (!authorized()) return
        val current = mutableState.value
        if (!force && (current.orgMembers != null || orgMembersJob?.isActive == true)) return
        val previous = orgMembersJob
        orgMembersJob = null
        previous?.cancel()
        mutableState.update { it.copy(orgMembersLoading = true, orgMembersFailed = false) }
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val members = readWithBoundedRetry({ authorized() }) { service.orgMembers() }
                    if (!authorized() || orgMembersJob !== coroutineContext[Job]) return@launch
                    mutableState.update {
                        it.copy(
                            orgMembers = members,
                            orgMembersLoading = false,
                            orgMembersFailed = false,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reportIfSessionFailure(error)
                    if (orgMembersJob !== coroutineContext[Job]) return@launch
                    val clearData =
                        error.isWorkspaceSessionFailure() || error.isAccessDeniedFailure()
                    mutableState.update {
                        it.copy(
                            orgMembers = if (clearData) null else it.orgMembers,
                            orgMembersLoading = false,
                            orgMembersFailed = true,
                        )
                    }
                } finally {
                    if (orgMembersJob === coroutineContext[Job]) {
                        orgMembersJob = null
                    }
                }
            }
        orgMembersJob = job
        job.start()
    }

    fun changePolicy(deviceId: String, choice: RemoteDevicePolicyChoice) {
        if (!authorized()) return
        val state = mutableState.value
        if (deviceId in state.pendingPolicyDeviceIds) return
        val device = state.deviceById(deviceId) ?: return
        if (device.services == null) return
        mutableState.update {
            it.copy(pendingPolicyDeviceIds = it.pendingPolicyDeviceIds + deviceId)
        }
        viewModelScope.launch {
            try {
                service.setServiceAccess(deviceId, device.primaryAccessTarget, choice)
                onDirectoryMutated()
                refreshDirectoryAfterMutation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportIfSessionFailure(error)
                val http = error as? ApiFailure.Http
                when {
                    http?.status == 403 && http.code == "COMPUTER_ACCESS_LIMIT" -> {
                        refreshDirectoryAfterMutation()
                        emitFeedback(RemoteDeviceFeedbackKind.AccessLimit)
                    }
                    http?.status == 503 && http.code == "REVOCATION_PENDING" -> {
                        emitFeedback(RemoteDeviceFeedbackKind.RevocationPending)
                    }
                    else -> {
                        emitFeedback(RemoteDeviceFeedbackKind.PolicySaveFailed)
                    }
                }
            } finally {
                mutableState.update {
                    it.copy(pendingPolicyDeviceIds = it.pendingPolicyDeviceIds - deviceId)
                }
            }
        }
    }

    fun saveSharing(
        deviceId: String,
        audience: RemoteDeviceSharingAudience,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (!authorized()) {
            onResult(false)
            return
        }
        val state = mutableState.value
        if (deviceId in state.pendingSharingDeviceIds) {
            onResult(false)
            return
        }
        val device = state.deviceById(deviceId)
        val currentSharing = device?.sharing
        if (device == null || !device.canShare || currentSharing == null) {
            onResult(false)
            return
        }
        if (
            audience is RemoteDeviceSharingAudience.Members &&
                (audience.userIds.isEmpty() ||
                    audience.userIds.size > RemoteDeviceSharingMaxMembers)
        ) {
            onResult(false)
            return
        }
        val requireReverification = isSharingAudienceExpanded(currentSharing, audience)
        mutableState.update {
            it.copy(pendingSharingDeviceIds = it.pendingSharingDeviceIds + deviceId)
        }
        viewModelScope.launch {
            var succeeded = false
            try {
                service.setSharing(deviceId, audience, requireReverification)
                mutableState.update { current ->
                    current.copy(
                        devices =
                            current.devices?.map { item ->
                                if (item.id == deviceId) item.copy(sharing = audience) else item
                            },
                        directoryConfirmedAt =
                            if (current.devices != null) snapshotClock.markNow()
                            else current.directoryConfirmedAt,
                    )
                }
                onDirectoryMutated()
                refreshDirectoryAfterMutation(invalidateIfClosed = false)
                succeeded = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportIfSessionFailure(error)
                val http = error as? ApiFailure.Http
                if (http?.status == 503 && http.code == "REVOCATION_PENDING") {
                    emitFeedback(RemoteDeviceFeedbackKind.RevocationPending)
                } else {
                    emitFeedback(RemoteDeviceFeedbackKind.SharingSaveFailed)
                }
            } finally {
                mutableState.update {
                    it.copy(pendingSharingDeviceIds = it.pendingSharingDeviceIds - deviceId)
                }
                onResult(succeeded)
            }
        }
    }

    fun renameDevice(
        deviceId: String,
        rawName: String,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (!authorized()) {
            onResult(false)
            return
        }
        val trimmed = normalizedRenameName(rawName)
        if (trimmed.isEmpty() || trimmed.length > RemoteDeviceNameMaxLength) {
            onResult(false)
            return
        }
        val state = mutableState.value
        if (deviceId in state.pendingRenameDeviceIds) {
            onResult(false)
            return
        }
        val device = state.deviceById(deviceId)
        if (device == null || !device.canManage) {
            onResult(false)
            return
        }
        mutableState.update {
            it.copy(pendingRenameDeviceIds = it.pendingRenameDeviceIds + deviceId)
        }
        viewModelScope.launch {
            var succeeded = false
            try {
                val confirmedName = service.renameDevice(deviceId, trimmed)
                mutableState.update { current ->
                    current.copy(
                        devices =
                            current.devices?.map { item ->
                                if (item.id == deviceId) item.copy(displayName = confirmedName)
                                else item
                            },
                        directoryConfirmedAt =
                            if (current.devices != null) snapshotClock.markNow()
                            else current.directoryConfirmedAt,
                    )
                }
                onDirectoryMutated()
                refreshDirectoryAfterMutation(invalidateIfClosed = false)
                succeeded = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportIfSessionFailure(error)
                emitFeedback(RemoteDeviceFeedbackKind.RenameFailed)
            } finally {
                mutableState.update {
                    it.copy(pendingRenameDeviceIds = it.pendingRenameDeviceIds - deviceId)
                }
                onResult(succeeded)
            }
        }
    }

    fun deleteDevice(deviceId: String, onResult: (Boolean) -> Unit = {}) {
        if (!authorized()) {
            onResult(false)
            return
        }
        val state = mutableState.value
        if (deviceId in state.pendingDeleteDeviceIds) {
            onResult(false)
            return
        }
        val device = state.deviceById(deviceId)
        if (device == null || !device.canManage) {
            onResult(false)
            return
        }
        val removedHostIds = device.connections.mapTo(mutableSetOf()) { it.id }
        mutableState.update {
            it.copy(pendingDeleteDeviceIds = it.pendingDeleteDeviceIds + deviceId)
        }
        viewModelScope.launch {
            var deleted = false
            try {
                service.deleteDevice(deviceId)
                cancelStaleDirectoryRead()
                removedHostIds.forEach { presenceJobs.remove(it)?.cancel() }
                probedHostsThisVisit -= removedHostIds
                mutableState.update { current ->
                    current.copy(
                        devices = current.devices?.filterNot { it.id == deviceId },
                        directoryConfirmedAt =
                            if (current.devices != null) snapshotClock.markNow()
                            else current.directoryConfirmedAt,
                        directoryRefreshing = false,
                        directoryStartedAt = null,
                        presenceByHostId = current.presenceByHostId - removedHostIds,
                        updatingDeviceVersions = current.updatingDeviceVersions - deviceId,
                    )
                }
                onDirectoryMutated()
                deleted = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportIfSessionFailure(error)
                val http = error as? ApiFailure.Http
                if (http?.status == 409 && http.code == "REVOCATION_PENDING") {
                    emitFeedback(RemoteDeviceFeedbackKind.RevocationPending)
                } else {
                    emitFeedback(RemoteDeviceFeedbackKind.DeleteFailed)
                }
            } finally {
                mutableState.update {
                    it.copy(pendingDeleteDeviceIds = it.pendingDeleteDeviceIds - deviceId)
                }
                onResult(deleted)
            }
        }
    }

    fun requestRemoteUpdate(deviceId: String) {
        if (!authorized()) return
        val state = mutableState.value
        if (deviceId in state.updateInFlightDeviceIds) return
        val device = state.deviceById(deviceId) ?: return
        val software = device.software ?: return
        if (!device.canManage || !software.supportsRemoteUpdate) return
        mutableState.update {
            it.copy(updateInFlightDeviceIds = it.updateInFlightDeviceIds + deviceId)
        }
        viewModelScope.launch {
            try {
                service.updateDevice(deviceId, software.version)
                mutableState.update { current ->
                    current.copy(
                        updatingDeviceVersions =
                            current.updatingDeviceVersions + (deviceId to software.version),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportIfSessionFailure(error)
                val http = error as? ApiFailure.Http
                if (http?.status == 409) {
                    refreshDirectoryAfterMutation()
                    emitFeedback(RemoteDeviceFeedbackKind.UpdateOffline)
                } else {
                    emitFeedback(RemoteDeviceFeedbackKind.UpdateUnconfirmed)
                }
            } finally {
                mutableState.update {
                    it.copy(updateInFlightDeviceIds = it.updateInFlightDeviceIds - deviceId)
                }
            }
        }
    }

    private fun handleRealtimeInvalidation(invalidation: RemoteDeviceRealtimeInvalidation) {
        if (invalidation.remoteDevices) {
            mutableState.update { it.copy(directoryConfirmedAt = null) }
            if (canLoad()) {
                refreshDirectory()
            }
        } else if (invalidation.resync && canLoad()) {
            refreshDirectory()
        }
        if ((invalidation.resync || invalidation.cloudUsage) && canLoad() && catalogOpen) {
            refreshCloudUsage()
        }
    }

    private fun expireStaleSnapshotsOnEntry(enteringCatalog: Boolean) {
        mutableState.update { current ->
            val keepDirectory = current.directoryConfirmedAt.isFreshMemorySnapshot()
            val keepCloud = !enteringCatalog || current.cloudConfirmedAt.isFreshMemorySnapshot()
            current.copy(
                devices = if (keepDirectory) current.devices else null,
                directoryConfirmedAt = if (keepDirectory) current.directoryConfirmedAt else null,
                directoryFailure = if (keepDirectory) current.directoryFailure else null,
                directoryFailureRound = if (keepDirectory) current.directoryFailureRound else null,
                presenceByHostId = if (keepDirectory) current.presenceByHostId else emptyMap(),
                releases = if (keepDirectory) current.releases else null,
                orgMembers = if (keepDirectory) current.orgMembers else null,
                orgMembersFailed = if (keepDirectory) current.orgMembersFailed else false,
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

    private fun cancelOrgMembersRead() {
        val active = orgMembersJob
        orgMembersJob = null
        active?.cancel()
        mutableState.update { it.copy(orgMembersLoading = false) }
    }

    private fun cancelStaleDirectoryRead() {
        directoryPendingRefresh = false
        val active = directoryJob
        directoryJob = null
        active?.cancel()
    }

    private fun cancelCloudRead() {
        cloudPendingRefresh = false
        val active = cloudJob
        cloudJob = null
        active?.cancel()
        mutableState.update { it.copy(cloudRefreshing = false, cloudStartedAt = null) }
    }

    private fun cancelActiveReads() {
        cancelStaleDirectoryRead()
        cloudPendingRefresh = false
        val activeCloud = cloudJob
        cloudJob = null
        activeCloud?.cancel()
        releasesJob?.cancel()
        releasesJob = null
        presenceJobs.values.forEach { it.cancel() }
        presenceJobs.clear()
        probedHostsThisVisit.clear()
        mutableState.update {
            it.copy(
                directoryRefreshing = false,
                directoryStartedAt = null,
                cloudRefreshing = false,
                cloudStartedAt = null,
                presenceByHostId =
                    it.presenceByHostId.filterValues { presence ->
                        presence.state != RemoteDeviceHostLiveState.Checking
                    },
            )
        }
    }

    private fun refreshDirectoryAfterMutation(invalidateIfClosed: Boolean = true) {
        if (canLoad()) {
            cancelStaleDirectoryRead()
            refreshDirectory()
        } else if (invalidateIfClosed) {
            mutableState.update { it.copy(directoryConfirmedAt = null) }
        }
    }

    private fun refreshDirectory() {
        if (!canLoad()) return
        if (directoryJob?.isActive == true) {
            directoryPendingRefresh = true
            return
        }
        directoryPendingRefresh = false
        val startedAt = markContentReadStart(snapshotClock)
        mutableState.update {
            it.copy(
                directoryRefreshing = true,
                directoryStartedAt = it.directoryStartedAt ?: startedAt,
                directoryFailure = if (it.devices == null) null else it.directoryFailure,
            )
        }
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val devices = readWithBoundedRetry({ canLoad() }) { service.listDevices() }
                    if (!canLoad() || directoryJob !== coroutineContext[Job]) return@launch
                    applyConfirmedDevices(devices)
                    if (canLoad()) {
                        if (catalogOpen) {
                            refreshOwnedHostPresences(devices)
                        } else {
                            val selected = selectedDeviceId?.let { id ->
                                devices.firstOrNull { it.id == id }
                            }
                            if (selected != null && !selected.sharedWithMe) {
                                refreshDeviceHostPresences(selected, force = true)
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reportIfSessionFailure(error)
                    if (directoryJob !== coroutineContext[Job]) return@launch
                    val failure =
                        if (error.isWorkspaceSessionFailure() || error.isAccessDeniedFailure()) {
                            RemoteDeviceReadFailure.Unavailable
                        } else {
                            RemoteDeviceReadFailure.Transient
                        }
                    val clearData = failure == RemoteDeviceReadFailure.Unavailable
                    if (clearData) {
                        cancelOrgMembersRead()
                        releasesJob?.cancel()
                        releasesJob = null
                        presenceJobs.values.forEach { it.cancel() }
                        presenceJobs.clear()
                        probedHostsThisVisit.clear()
                    }
                    mutableState.update { current ->
                        current.copy(
                            devices = if (clearData) null else current.devices,
                            directoryConfirmedAt =
                                if (clearData) null else current.directoryConfirmedAt,
                            directoryRefreshing = false,
                            directoryStartedAt = null,
                            directoryFailure = failure,
                            directoryFailureRound = nextPaneFeedbackOrder(),
                            presenceByHostId =
                                if (clearData) emptyMap() else current.presenceByHostId,
                            releases = if (clearData) null else current.releases,
                            orgMembers = if (clearData) null else current.orgMembers,
                            orgMembersFailed = if (clearData) false else current.orgMembersFailed,
                            updatingDeviceVersions =
                                if (clearData) emptyMap() else current.updatingDeviceVersions,
                        )
                    }
                } finally {
                    if (directoryJob === coroutineContext[Job]) {
                        directoryJob = null
                        val rerun = directoryPendingRefresh && canLoad()
                        directoryPendingRefresh = false
                        if (rerun) {
                            refreshDirectory()
                        }
                    }
                }
            }
        directoryJob = job
        job.start()
    }

    private fun applyConfirmedDevices(devices: List<RemoteDeviceItem>) {
        val ownedHostIds =
            devices
                .asSequence()
                .filterNot { it.sharedWithMe }
                .flatMap { it.connections.asSequence() }
                .mapTo(mutableSetOf()) { it.id }
        probedHostsThisVisit.retainAll(ownedHostIds)
        val byId = devices.associateBy { it.id }
        mutableState.update { current ->
            val retainedUpdating =
                current.updatingDeviceVersions.filter { (id, requestedVersion) ->
                    val currentVersion = byId[id]?.software?.version
                    currentVersion != null && currentVersion == requestedVersion
                }
            current.copy(
                devices = devices,
                directoryConfirmedAt = snapshotClock.markNow(),
                directoryRefreshing = false,
                directoryStartedAt = null,
                directoryFailure = null,
                directoryFailureRound = null,
                presenceByHostId = current.presenceByHostId.filterKeys { it in ownedHostIds },
                updatingDeviceVersions = retainedUpdating,
            )
        }
    }

    private fun refreshOwnedHostPresences(devices: List<RemoteDeviceItem>) {
        if (!canLoad()) return
        val ownedHosts =
            devices
                .asSequence()
                .filterNot { it.sharedWithMe }
                .flatMap { it.connections.asSequence() }
                .distinctBy { it.id }
                .toList()
        val validIds = ownedHosts.mapTo(mutableSetOf()) { it.id }
        val staleIds = presenceJobs.keys - validIds
        staleIds.forEach { presenceJobs.remove(it)?.cancel() }
        probedHostsThisVisit.retainAll(validIds)
        for (connection in ownedHosts) {
            launchHostPresenceProbe(connection)
        }
    }

    private fun refreshDeviceHostPresences(device: RemoteDeviceItem, force: Boolean) {
        if (!canLoad() || device.sharedWithMe) return
        for (connection in device.connections) {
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
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reportIfSessionFailure(error)
                    if (!canLoad() || presenceJobs[connection.id] !== coroutineContext[Job]) {
                        return@launch
                    }
                    mutableState.update { current ->
                        current.copy(
                            presenceByHostId =
                                current.presenceByHostId +
                                    (connection.id to
                                        RemoteDeviceHostPresence(
                                            state = RemoteDeviceHostLiveState.Unavailable,
                                            lastSeenAt = connection.lastSeenAt,
                                        )),
                        )
                    }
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
        if (!canLoad()) return
        if (mutableState.value.releases != null || releasesJob?.isActive == true) return
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val releases = readWithBoundedRetry({ canLoad() }) { service.releases() }
                    if (!canLoad() || releasesJob !== coroutineContext[Job]) return@launch
                    mutableState.update { it.copy(releases = releases) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reportIfSessionFailure(error)
                    // Releases are optional enhancement metadata; leave version badge read-only.
                } finally {
                    if (releasesJob === coroutineContext[Job]) {
                        releasesJob = null
                    }
                }
            }
        releasesJob = job
        job.start()
    }

    private fun refreshCloudUsage() {
        if (!canLoad() || !catalogOpen) return
        if (cloudJob?.isActive == true) {
            cloudPendingRefresh = true
            return
        }
        cloudPendingRefresh = false
        val startedAt = markContentReadStart(snapshotClock)
        mutableState.update {
            it.copy(
                cloudRefreshing = true,
                cloudStartedAt = it.cloudStartedAt ?: startedAt,
                cloudFailed = if (it.cloudUsage == null) false else it.cloudFailed,
            )
        }
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val usage =
                        readWithBoundedRetry({ canLoad() && catalogOpen }) {
                            service.cloudComputersUsage()
                        }
                    if (!canLoad() || !catalogOpen || cloudJob !== coroutineContext[Job]) {
                        return@launch
                    }
                    mutableState.update {
                        it.copy(
                            cloudUsage = usage,
                            cloudConfirmedAt = snapshotClock.markNow(),
                            cloudRefreshing = false,
                            cloudStartedAt = null,
                            cloudFailed = false,
                            cloudFailureRound = null,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reportIfSessionFailure(error)
                    if (cloudJob !== coroutineContext[Job]) return@launch
                    val clearData =
                        error.isWorkspaceSessionFailure() || error.isAccessDeniedFailure()
                    mutableState.update { current ->
                        current.copy(
                            cloudUsage = if (clearData) null else current.cloudUsage,
                            cloudConfirmedAt = if (clearData) null else current.cloudConfirmedAt,
                            cloudRefreshing = false,
                            cloudStartedAt = null,
                            cloudFailed = true,
                            cloudFailureRound = nextPaneFeedbackOrder(),
                        )
                    }
                } finally {
                    if (cloudJob === coroutineContext[Job]) {
                        cloudJob = null
                        val rerun = cloudPendingRefresh && canLoad() && catalogOpen
                        cloudPendingRefresh = false
                        if (rerun) {
                            refreshCloudUsage()
                        }
                    }
                }
            }
        cloudJob = job
        job.start()
    }

    private fun emitFeedback(kind: RemoteDeviceFeedbackKind) {
        mutableState.update { current ->
            current.copy(detailFeedback = current.detailFeedback + FeedbackReceipt(kind))
        }
    }

    private fun reportIfSessionFailure(error: Exception) {
        if (error.isWorkspaceSessionFailure()) {
            onSessionFailure(error)
        }
    }
}
