package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.RemoteDevice
import ai.okou.android.api.generated.RemoteDeviceDirectory
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItem
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

interface RemoteDeviceActionService {
    suspend fun remoteDeviceDirectory(): RemoteDeviceDirectory

    suspend fun approveRemoteDevice(threadId: String, deviceId: String): RemoteDevice
}

internal data class RemoteDeviceRequest(
    val threadId: String,
    val deviceId: String,
    val actionId: String,
    val reason: String,
    val callbackPrompt: String?,
) {
    val key: Pair<String, String>
        get() = threadId to actionId
}

class RemoteDeviceActionModel
internal constructor(
    private val remoteDevices: RemoteDeviceActionService,
    composer: ChatComposerService,
    directoryChanges: Flow<Unit>,
    private val onContinuationAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    recoveredEntries: List<Entry> = emptyList(),
    private val clock: Clock = Clock.System,
) : ViewModel() {
    internal enum class Phase {
        Initial,
        Checking,
        CheckFailed,
        Ready,
        CheckingBeforeApproval,
        Approving,
        ApprovalFailed,
        ApprovalUnconfirmed,
        Allowed,
        Continuing,
        FollowupUnconfirmed,
        Continued,
        Cancelled,
        Unavailable;

        val canRequestGrant: Boolean
            get() = this == Ready || this == ApprovalFailed

        val isSubmittingApproval: Boolean
            get() = this == CheckingBeforeApproval || this == Approving
    }

    internal enum class DirectoryStatus {
        Initial,
        Loading,
        Ready,
        Failed,
    }

    internal data class Entry(val request: RemoteDeviceRequest, val phase: Phase)

    internal data class Snapshot(
        val devices: Map<String, RemoteDeviceDirectoryDevicesItem> = emptyMap(),
        val directoryStatus: DirectoryStatus = DirectoryStatus.Initial,
        val entries: Map<Pair<String, String>, Entry> = emptyMap(),
    ) {
        fun requestPhase(request: RemoteDeviceRequest): Phase {
            val entry = entries[request.key] ?: return Phase.Initial
            return if (entry.request == request) entry.phase else Phase.Unavailable
        }

        fun phase(request: RemoteDeviceRequest, now: Instant = Clock.System.now()): Phase {
            val phase = requestPhase(request)
            val device = devices[request.deviceId]
            val granted = device?.hasActiveAccess(now) == true
            return when {
                (phase.canRequestGrant || phase == Phase.ApprovalUnconfirmed) && granted ->
                    Phase.Allowed
                else -> phase
            }
        }
    }

    private val continuation = ChatActionContinuation(composer)
    private val mutable =
        MutableStateFlow(Snapshot(entries = recoveredEntries.associateBy { it.request.key }))
    private var directoryInvalidated = false
    private var grantRevision = 0L
    private var expiry: Job? = null
    private val visible = VisibleConversationCards<RemoteDeviceRequest>()
    internal val state = mutable.asStateFlow()

    internal fun recoveryEntries(): List<Entry> =
        mutable.value.entries.values.mapNotNull { entry ->
            when (entry.phase) {
                Phase.Approving -> entry.copy(phase = Phase.ApprovalUnconfirmed)
                Phase.Continuing -> entry.copy(phase = Phase.FollowupUnconfirmed)
                Phase.ApprovalUnconfirmed,
                Phase.FollowupUnconfirmed,
                Phase.Continued,
                Phase.Cancelled -> entry
                else -> null
            }
        }

    init {
        viewModelScope.launch {
            directoryChanges.collect {
                if (visible.keys.isNotEmpty()) {
                    invalidateDirectory()
                    for (request in visible.keys) {
                        when (mutable.value.requestPhase(request)) {
                            Phase.CheckFailed,
                            Phase.FollowupUnconfirmed -> prepare(request)
                            else -> Unit
                        }
                    }
                }
            }
        }
    }

    internal fun activate(request: RemoteDeviceRequest) {
        if (mutable.value.requestPhase(request) == Phase.Unavailable) return
        val firstVisibleCard =
            visible.keys.none { mutable.value.requestPhase(it) != Phase.Unavailable }
        if (!visible.enter(request)) return
        if (firstVisibleCard) invalidateDirectory()
        updateExpiry()
        prepare(request)
    }

    internal fun deactivate(request: RemoteDeviceRequest) {
        visible.leave(request)
        updateExpiry()
    }

    private fun prepare(request: RemoteDeviceRequest) {
        val phase = mutable.value.requestPhase(request)
        if (phase == Phase.Unavailable) return
        if (mutable.value.directoryStatus == DirectoryStatus.Initial) refreshDirectory()
        val prompt = request.callbackPrompt
        if (phase == Phase.FollowupUnconfirmed && prompt != null) {
            setPhase(request, Phase.Continuing)
            viewModelScope.launch { continueChat(request, prompt, recheckGrant = true) }
            return
        }
        if (phase !in setOf(Phase.Initial, Phase.Ready, Phase.CheckFailed)) return
        if (prompt == null) {
            setPhase(request, Phase.Ready)
            return
        }
        setPhase(request, Phase.Checking)
        viewModelScope.launch {
            val resolved =
                try {
                    val recorded =
                        readWithBoundedRetry({ viewModelScope.isActive }) {
                            continuation.isRecorded(request.threadId, request.actionId)
                        }
                    if (recorded) Phase.Continued else Phase.Ready
                } catch (failure: ApiFailure) {
                    reportSessionFailure(failure)
                    Phase.CheckFailed
                }
            setPhase(request, resolved)
        }
    }

    private fun invalidateDirectory() {
        if (mutable.value.directoryStatus == DirectoryStatus.Loading) directoryInvalidated = true
        else refreshDirectory()
    }

    private fun refreshDirectory() {
        if (mutable.value.directoryStatus == DirectoryStatus.Loading) return
        mutable.update { it.copy(directoryStatus = DirectoryStatus.Loading) }
        viewModelScope.launch {
            do {
                val revision = grantRevision
                val directory =
                    try {
                        readWithBoundedRetry({ viewModelScope.isActive }) {
                            remoteDevices.remoteDeviceDirectory()
                        }
                    } catch (failure: ApiFailure) {
                        reportSessionFailure(failure)
                        null
                    }
                val readAgain = directoryInvalidated && visible.keys.isNotEmpty()
                directoryInvalidated = false
                val status =
                    when {
                        readAgain -> DirectoryStatus.Loading
                        directory == null -> DirectoryStatus.Failed
                        else -> DirectoryStatus.Ready
                    }
                val devices =
                    directory
                        ?.devices
                        ?.associateBy { it.id }
                        .takeIf {
                            revision == grantRevision
                        }
                publishDirectory(devices ?: mutable.value.devices, status)
            } while (readAgain && viewModelScope.isActive)
        }
    }

    private fun publishDirectory(
        devices: Map<String, RemoteDeviceDirectoryDevicesItem>,
        status: DirectoryStatus,
    ) {
        val now = clock.now()
        mutable.update { snapshot ->
            val resolved = buildMap {
                for ((key, entry) in snapshot.entries) {
                    if (
                        entry.phase == Phase.ApprovalUnconfirmed &&
                            devices[entry.request.deviceId]?.hasActiveAccess(now) == true
                    ) {
                        put(key, entry.copy(phase = Phase.Ready))
                    }
                }
            }
            snapshot.copy(
                devices = devices,
                directoryStatus = status,
                entries = if (resolved.isEmpty()) snapshot.entries else snapshot.entries + resolved,
            )
        }
        updateExpiry()
    }

    private fun updateExpiry() {
        expiry?.cancel()
        expiry = null
        val now = clock.now()
        val snapshot = mutable.value
        val deadline =
            visible.keys
                .asSequence()
                .filter { snapshot.requestPhase(it) != Phase.Unavailable }
                .mapNotNull { snapshot.devices[it.deviceId]?.activeExpiry() }
                .filter { it > now }
                .minOrNull() ?: return
        expiry = viewModelScope.launch {
            delay(deadline - now)
            expiry = null
            val elapsed = clock.now()
            val state = mutable.value
            val expired =
                state.devices.filterValues {
                    it.activeExpiry()?.let { time -> time <= elapsed } == true
                }
            val devices =
                state.devices +
                    expired.mapValues { (_, device) ->
                        device.copy(accessAllowed = false)
                    }
            publishDirectory(devices, state.directoryStatus)
        }
    }

    internal fun continueAccess(request: RemoteDeviceRequest) {
        val prompt = request.callbackPrompt ?: return
        val snapshot = mutable.value
        if (
            snapshot.directoryStatus != DirectoryStatus.Ready ||
                snapshot.phase(request, clock.now()) != Phase.Allowed
        )
            return
        setPhase(request, Phase.Continuing)
        viewModelScope.launch { continueChat(request, prompt, recheckGrant = true) }
    }

    internal fun allow(request: RemoteDeviceRequest) {
        val snapshot = mutable.value
        val phase = snapshot.phase(request, clock.now())
        if (phase == Phase.Allowed) {
            continueAccess(request)
            return
        }
        if (
            !phase.canRequestGrant ||
                snapshot.devices[request.deviceId] == null ||
                snapshot.directoryStatus != DirectoryStatus.Ready
        )
            return
        val prompt = request.callbackPrompt
        setPhase(request, Phase.CheckingBeforeApproval)
        viewModelScope.launch {
            if (prompt != null) {
                try {
                    if (continuation.isRecorded(request.threadId, request.actionId)) {
                        setPhase(request, Phase.Continued)
                        return@launch
                    }
                } catch (failure: ApiFailure) {
                    setPhase(request, Phase.CheckFailed)
                    reportSessionFailure(failure)
                    return@launch
                }
            }
            val beforeGrant = state.first { it.directoryStatus != DirectoryStatus.Loading }
            val device = beforeGrant.devices[request.deviceId]
            if (beforeGrant.directoryStatus != DirectoryStatus.Ready || device == null) {
                setPhase(request, phase)
                return@launch
            }
            if (device.hasActiveAccess(clock.now())) {
                if (prompt == null) setPhase(request, Phase.Ready)
                else {
                    setPhase(request, Phase.Continuing)
                    continueChat(request, prompt, recheckGrant = true)
                }
                return@launch
            }
            setPhase(request, Phase.Approving)
            try {
                val confirmed =
                    remoteDevices.approveRemoteDevice(request.threadId, request.deviceId)
                if (confirmed.id != request.deviceId || !confirmed.accessAllowed) {
                    throw ApiFailure.IncompatibleResponse()
                }
                val directory = mutable.value
                val currentDevice = directory.devices[confirmed.id]
                if (currentDevice != null) {
                    grantRevision++
                    publishDirectory(
                        directory.devices +
                            (confirmed.id to
                                currentDevice.copy(
                                    displayName = confirmed.displayName,
                                    accessAllowed = confirmed.accessAllowed,
                                    accessExpiresAt = confirmed.accessExpiresAt,
                                )),
                        directory.directoryStatus,
                    )
                }
                if (
                    visible.keys.isNotEmpty() &&
                        (directory.directoryStatus == DirectoryStatus.Loading ||
                            directory.devices !== beforeGrant.devices)
                )
                    invalidateDirectory()
            } catch (failure: ApiFailure) {
                val phase =
                    when {
                        failure is ApiFailure.Http && failure.status in setOf(400, 403, 404) ->
                            Phase.Unavailable
                        failure.canRetryUnexecutedWrite() || failure.definitivelyRejectedWrite() ->
                            Phase.ApprovalFailed
                        mutable.value.devices[request.deviceId]?.hasActiveAccess(clock.now()) ==
                            true -> Phase.Ready
                        else -> Phase.ApprovalUnconfirmed
                    }
                setPhase(request, phase)
                reportSessionFailure(failure)
                return@launch
            }
            if (prompt == null) {
                setPhase(request, Phase.Ready)
            } else {
                setPhase(request, Phase.Continuing)
                continueChat(request, prompt, recheckGrant = false)
            }
        }
    }

    internal fun cancel(request: RemoteDeviceRequest) {
        val phase = mutable.value.phase(request, clock.now())
        if (phase.canRequestGrant || phase == Phase.CheckFailed) {
            setPhase(request, Phase.Cancelled)
        }
    }

    private suspend fun continueChat(
        request: RemoteDeviceRequest,
        prompt: String,
        recheckGrant: Boolean,
    ) {
        val delivery =
            try {
                continuation.sendAutomatically(
                    request.threadId,
                    request.actionId,
                    prompt,
                    visible,
                    request,
                    recheck = recheckGrant,
                ) {
                    remoteDevices.remoteDeviceDirectory().devices.any {
                        it.id == request.deviceId && it.hasActiveAccess(clock.now())
                    }
                }
            } catch (failure: ApiFailure) {
                setPhase(request, Phase.FollowupUnconfirmed)
                reportSessionFailure(failure)
                return
            }
        when (delivery) {
            FollowupDelivery.Sent -> {
                setPhase(request, Phase.Continued)
                onContinuationAccepted(request.threadId)
            }
            FollowupDelivery.Unconfirmed -> setPhase(request, Phase.FollowupUnconfirmed)
            FollowupDelivery.PrerequisiteLost -> {
                setPhase(request, Phase.Ready)
                if (request in visible.keys) invalidateDirectory()
            }
        }
    }

    private fun setPhase(request: RemoteDeviceRequest, phase: Phase) {
        mutable.update { it.copy(entries = it.entries + (request.key to Entry(request, phase))) }
    }

    private fun reportSessionFailure(failure: ApiFailure) {
        if (failure.isWorkspaceSessionFailure()) onSessionFailure(failure)
    }
}

private fun RemoteDeviceDirectoryDevicesItem.hasActiveAccess(now: Instant): Boolean {
    if (!accessAllowed) return false
    if (accessExpiresAt == null) return true
    return activeExpiry()?.let { it > now } == true
}

private fun RemoteDeviceDirectoryDevicesItem.activeExpiry(): Instant? =
    accessExpiresAt?.takeIf { accessAllowed }?.let { runCatching { Instant.parse(it) }.getOrNull() }
