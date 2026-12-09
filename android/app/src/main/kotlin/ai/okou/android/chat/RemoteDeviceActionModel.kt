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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
        CheckingFollowup,
        ContinuationFailed,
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
                phase == Phase.ContinuationFailed &&
                    !granted &&
                    (device != null || directoryStatus == DirectoryStatus.Ready) -> Phase.Ready
                else -> phase
            }
        }
    }

    private val continuation = ChatActionContinuation(composer)
    private val mutable =
        MutableStateFlow(Snapshot(entries = recoveredEntries.associateBy { it.request.key }))
    private var directoryInvalidated = false
    private val visible = VisibleConversationCards<RemoteDeviceRequest>()
    internal val state = mutable.asStateFlow()

    internal fun recoveryEntries(): List<Entry> =
        mutable.value.entries.values.mapNotNull { entry ->
            when (entry.phase) {
                Phase.Approving -> entry.copy(phase = Phase.ApprovalUnconfirmed)
                Phase.Continuing,
                Phase.CheckingFollowup -> entry.copy(phase = Phase.ContinuationFailed)
                Phase.ApprovalUnconfirmed,
                Phase.ContinuationFailed,
                Phase.Continued,
                Phase.Cancelled -> entry
                else -> null
            }
        }

    init {
        viewModelScope.launch {
            directoryChanges.collect {
                if (visible.keys.isNotEmpty()) invalidateDirectory()
            }
        }
    }

    internal fun activate(request: RemoteDeviceRequest) {
        val firstVisibleCard = visible.keys.isEmpty()
        if (!visible.enter(request)) return
        if (firstVisibleCard && mutable.value.requestPhase(request) != Phase.Unavailable)
            invalidateDirectory()
        prepare(request)
    }

    internal fun deactivate(request: RemoteDeviceRequest) = visible.leave(request)

    internal fun prepare(request: RemoteDeviceRequest) {
        val phase = mutable.value.requestPhase(request)
        if (phase == Phase.Unavailable) return
        if (mutable.value.directoryStatus == DirectoryStatus.Initial) refreshDirectory()
        val checking =
            when (phase) {
                Phase.Initial,
                Phase.Ready,
                Phase.CheckFailed -> Phase.Checking
                Phase.ContinuationFailed -> Phase.CheckingFollowup
                else -> return
            }
        if (request.callbackPrompt == null) {
            setPhase(request, Phase.Ready)
            return
        }
        val hadGrant = checking == Phase.CheckingFollowup
        setPhase(request, checking)
        viewModelScope.launch {
            val resolved =
                try {
                    val recorded =
                        readWithBoundedRetry({ viewModelScope.isActive }) {
                            continuation.isRecorded(request.threadId, request.actionId)
                        }
                    if (recorded) Phase.Continued
                    else if (hadGrant) Phase.ContinuationFailed else Phase.Ready
                } catch (failure: ApiFailure) {
                    reportSessionFailure(failure)
                    if (hadGrant) Phase.ContinuationFailed else Phase.CheckFailed
                }
            setPhase(request, resolved)
            if (hadGrant && resolved == Phase.Continued) onContinuationAccepted(request.threadId)
        }
    }

    private fun invalidateDirectory() {
        if (mutable.value.directoryStatus == DirectoryStatus.Loading) directoryInvalidated = true
        else refreshDirectory()
    }

    internal fun refreshDirectory() {
        if (mutable.value.directoryStatus == DirectoryStatus.Loading) return
        val previousDevices = mutable.value.devices
        mutable.update { it.copy(directoryStatus = DirectoryStatus.Loading) }
        viewModelScope.launch {
            try {
                val directory =
                    readWithBoundedRetry({ viewModelScope.isActive }) {
                        remoteDevices.remoteDeviceDirectory()
                    }
                mutable.update {
                    it.copy(
                        devices =
                            if (it.devices === previousDevices)
                                directory.devices.associateBy { device ->
                                    device.id
                                }
                            else it.devices,
                        directoryStatus = DirectoryStatus.Ready,
                    )
                }
            } catch (failure: ApiFailure) {
                reportSessionFailure(failure)
                mutable.update { it.copy(directoryStatus = DirectoryStatus.Failed) }
            }
            if (directoryInvalidated) {
                directoryInvalidated = false
                if (viewModelScope.isActive && visible.keys.isNotEmpty()) refreshDirectory()
            }
        }
    }

    internal fun allow(request: RemoteDeviceRequest) {
        val snapshot = mutable.value
        if (
            !snapshot.phase(request).canRequestGrant ||
                snapshot.devices[request.deviceId] == null ||
                snapshot.directoryStatus == DirectoryStatus.Loading
        )
            return
        setPhase(request, Phase.CheckingBeforeApproval)
        viewModelScope.launch {
            if (request.callbackPrompt != null) {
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
            // Directory readback may have confirmed a grant while the receipt was in flight.
            val beforeGrant = mutable.value
            if (
                beforeGrant.devices[request.deviceId]?.hasActiveAccess(Clock.System.now()) ==
                    true || beforeGrant.directoryStatus == DirectoryStatus.Loading
            ) {
                setPhase(request, Phase.Ready)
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
                mutable.update { current ->
                    val device = current.devices[confirmed.id] ?: return@update current
                    current.copy(
                        devices =
                            current.devices +
                                (confirmed.id to
                                    device.copy(
                                        displayName = confirmed.displayName,
                                        accessAllowed = confirmed.accessAllowed,
                                        accessExpiresAt = confirmed.accessExpiresAt,
                                    )),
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
                        else -> Phase.ApprovalUnconfirmed
                    }
                setPhase(request, phase)
                reportSessionFailure(failure)
                return@launch
            }
            if (request.callbackPrompt == null) {
                setPhase(request, Phase.Ready)
            } else {
                setPhase(request, Phase.Continuing)
                continueChat(request, request.callbackPrompt)
            }
        }
    }

    internal fun cancel(request: RemoteDeviceRequest) {
        val phase = mutable.value.phase(request)
        if (phase.canRequestGrant || phase == Phase.CheckFailed) {
            setPhase(request, Phase.Cancelled)
        }
    }

    internal fun retryFollowup(request: RemoteDeviceRequest) {
        val prompt = request.callbackPrompt ?: return
        if (mutable.value.phase(request) != Phase.ContinuationFailed) return
        setPhase(request, Phase.Continuing)
        viewModelScope.launch { continueChat(request, prompt) }
    }

    private suspend fun continueChat(request: RemoteDeviceRequest, prompt: String) {
        val accepted =
            try {
                continuation.send(request.threadId, request.actionId, prompt)
            } catch (failure: ApiFailure) {
                setPhase(request, Phase.ContinuationFailed)
                reportSessionFailure(failure)
                return
            }
        setPhase(request, if (accepted) Phase.Continued else Phase.ContinuationFailed)
        if (accepted) onContinuationAccepted(request.threadId)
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
    val expiry = accessExpiresAt ?: return true
    return runCatching { Instant.parse(expiry) > now }.getOrDefault(false)
}
