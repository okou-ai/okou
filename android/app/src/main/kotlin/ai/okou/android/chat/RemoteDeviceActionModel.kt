package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RemoteDeviceAccessTarget
import ai.okou.android.api.RemoteDeviceService
import ai.okou.android.api.generated.RemoteDevice
import ai.okou.android.api.generated.RemoteDeviceDirectory
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItem as DirectoryDevice
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicyAction as ResourceAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemAction as ServiceAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemService as WireService
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

interface RemoteDeviceActionService {
    suspend fun remoteDeviceDirectory(): RemoteDeviceDirectory

    suspend fun approveRemoteConnection(threadId: String, deviceId: String): RemoteDevice

    suspend fun approveRemoteDeviceService(
        deviceId: String,
        target: RemoteDeviceAccessTarget,
        threadId: String,
    )
}

internal data class RemoteDeviceRequest(
    val threadId: String,
    val deviceId: String,
    val actionId: String,
    val reason: String,
    val callbackPrompt: String?,
    val service: RemoteDeviceService? = null,
) {
    val key: Pair<String, String>
        get() = threadId to actionId
}

class RemoteDeviceActionModel
internal constructor(
    private val remoteDevices: RemoteDeviceActionService,
    composer: ChatComposerService,
    private val scope: CoroutineScope,
    private val onContinuationAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val clock: Clock = Clock.System,
    private val history: StateFlow<ConversationUiState>? = null,
) {
    internal enum class DirectoryStatus {
        Initial,
        Loading,
        Ready,
        Failed,
    }

    internal enum class ApprovalState {
        Idle,
        Submitting,
        Failed,
        Cancelled,
        Unavailable,
    }

    internal enum class Status {
        Ready,
        Approving,
        ApprovalFailed,
        Allowed,
        Continuing,
        FollowupFailed,
        FollowupRejected,
        FollowupRevoked,
        Continued,
        Cancelled,
        Unavailable;

        val canRequestGrant: Boolean
            get() = this == Ready || this == ApprovalFailed
    }

    internal data class CardState(
        val status: Status,
        val directoryStatus: DirectoryStatus,
        val deviceName: String?,
        val unifiedAccess: Boolean,
        val available: Boolean,
    ) {
        val directoryFailed: Boolean
            get() =
                (status.canRequestGrant ||
                    status == Status.Allowed ||
                    status == Status.FollowupFailed) && directoryStatus == DirectoryStatus.Failed

        val canAllow: Boolean
            get() = available && status.canRequestGrant && directoryStatus == DirectoryStatus.Ready

        val canCancel: Boolean
            get() =
                status.canRequestGrant &&
                    (deviceName != null ||
                        directoryStatus == DirectoryStatus.Ready ||
                        directoryStatus == DirectoryStatus.Failed)

        val canContinue: Boolean
            get() =
                (status == Status.Allowed || status == Status.FollowupFailed) &&
                    directoryStatus == DirectoryStatus.Ready
    }

    internal data class Entry(
        val request: RemoteDeviceRequest,
        val approval: ApprovalState = ApprovalState.Idle,
        val followup: FollowupState = FollowupState.Idle,
    )

    internal data class Snapshot(
        val devices: Map<String, DirectoryDevice> = emptyMap(),
        val directoryStatus: DirectoryStatus = DirectoryStatus.Initial,
        val evaluatedAt: Instant = Instant.DISTANT_PAST,
        val entries: Map<Pair<String, String>, Entry> = emptyMap(),
    ) {
        fun entryFor(request: RemoteDeviceRequest): Entry? =
            entries[request.key]?.takeIf { it.request == request }

        fun isPermanentlyUnavailable(request: RemoteDeviceRequest): Boolean =
            entries[request.key]?.let {
                it.request != request || it.approval == ApprovalState.Unavailable
            } == true
    }

    private val continuation = ChatActionContinuation(composer, history)
    private val mutable = MutableStateFlow(Snapshot(evaluatedAt = clock.now()))
    private var directoryEpoch = 0L
    private var lastPublishedEpoch = 0L
    private val visible = VisibleConversationCards<RemoteDeviceRequest>()
    private val retained = ConversationCardTracker<Pair<String, String>>(scope)
    private val directoryReads = ConversationCardTracker<Unit>(scope)
    internal val state = mutable.asStateFlow()

    internal fun currentState(request: RemoteDeviceRequest, now: Instant = clock.now()): CardState =
        project(
            request,
            mutable.value,
            continuation.recorded(request.threadId, request.actionId),
            now,
        )

    internal fun observe(request: RemoteDeviceRequest): Flow<CardState> {
        val receipts =
            history
                ?.map { continuation.recorded(request.threadId, request.actionId, it) }
                ?.distinctUntilChanged()
        return (receipts?.let {
                combine(mutable, it) { snap, rec ->
                    project(request, snap, rec, maxOf(snap.evaluatedAt, clock.now()))
                }
            }
                ?: mutable.map {
                    project(request, it, recorded = null, maxOf(it.evaluatedAt, clock.now()))
                })
            .distinctUntilChanged()
    }

    internal fun onChatChanges(changes: ChatChanges) {
        if (!changes.resync && !changes.remoteDevices) return
        if (!hasVisibleRequest()) return
        invalidateDirectory()
    }

    internal fun activate(request: RemoteDeviceRequest) {
        val firstVisibleCard = !hasVisibleRequest()
        if (!visible.enter(request)) return
        retained.markActive(request.key)
        advanceClock()
        val snapshot = mutable.value
        if (snapshot.isPermanentlyUnavailable(request)) return
        if (
            firstVisibleCard ||
                (snapshot.directoryStatus == DirectoryStatus.Initial &&
                    !directoryReads.hasJob(Unit))
        ) {
            invalidateDirectory()
        }
        if (snapshot.entryFor(request) == null) updateEntry(request) { it }
    }

    internal fun deactivate(request: RemoteDeviceRequest) {
        visible.leave(request)
        pruneInactive(request.key)
    }

    private fun hasVisibleRequest(): Boolean =
        visible.keys.any { !mutable.value.isPermanentlyUnavailable(it) }

    private fun invalidateDirectory() {
        refreshDirectory()
    }

    private fun refreshDirectory() {
        if (!scope.isActive) return
        directoryReads.launchCoalesced(
            key = Unit,
            shouldContinue = { hasVisibleRequest() },
        ) {
            mutable.update { it.copy(directoryStatus = DirectoryStatus.Loading) }
            val epoch = ++directoryEpoch
            var skipped = false
            val directory =
                try {
                    readWithBoundedRetry({ scope.isActive }) {
                        if (hasVisibleRequest()) {
                            remoteDevices.remoteDeviceDirectory()
                        } else {
                            skipped = true
                            null
                        }
                    }
                } catch (failure: ApiFailure) {
                    reportSessionFailure(failure)
                    null
                }
            val readAgain = isActive && directoryReads.hasPending(Unit) && hasVisibleRequest()
            val current = epoch >= lastPublishedEpoch
            val devices =
                if (directory != null && current) {
                    lastPublishedEpoch = epoch
                    directory.devices.associateBy { it.id }
                } else mutable.value.devices
            val status =
                when {
                    readAgain -> DirectoryStatus.Loading
                    skipped && current -> DirectoryStatus.Initial
                    directory == null && current -> DirectoryStatus.Failed
                    else -> DirectoryStatus.Ready
                }
            publishDirectory(devices, status)
        }
    }

    private suspend fun refreshDirectoryNow(): Map<String, DirectoryDevice> {
        val epoch = ++directoryEpoch
        val devices =
            readWithBoundedRetry({ scope.isActive }) { remoteDevices.remoteDeviceDirectory() }
                .devices
                .associateBy { it.id }
        if (epoch < lastPublishedEpoch) return mutable.value.devices
        lastPublishedEpoch = epoch
        val loading =
            directoryReads.hasJob(Unit) && mutable.value.directoryStatus == DirectoryStatus.Loading
        publishDirectory(devices, if (loading) DirectoryStatus.Loading else DirectoryStatus.Ready)
        return devices
    }

    private fun publishDirectory(devices: Map<String, DirectoryDevice>, status: DirectoryStatus) {
        val now = clock.now()
        mutable.update { snapshot ->
            snapshot.copy(
                devices = devices,
                directoryStatus = status,
                evaluatedAt = maxOf(snapshot.evaluatedAt, now),
            )
        }
    }

    internal fun continueAccess(request: RemoteDeviceRequest) {
        val prompt = request.callbackPrompt ?: return
        if (currentState(request, advanceClock()).canContinue) {
            startFollowup(request, prompt)
        }
    }

    internal fun allow(request: RemoteDeviceRequest) {
        val current = currentState(request, advanceClock())
        if (current.status == Status.Allowed || current.status == Status.FollowupFailed) {
            continueAccess(request)
            return
        }
        if (!current.canAllow) return
        val device = mutable.value.devices[request.deviceId] ?: return
        val target = device.approvalTarget(request.service)
        updateEntry(request) { it.copy(approval = ApprovalState.Submitting) }
        scope.launch {
            if (publishRecorded(request)) return@launch
            try {
                if (target != null) {
                    remoteDevices.approveRemoteDeviceService(
                        request.deviceId,
                        target,
                        request.threadId,
                    )
                    val freshDevices =
                        try {
                            refreshDirectoryNow()
                        } catch (readFailure: ApiFailure) {
                            if (directoryReads.hasJob(Unit) && hasVisibleRequest()) {
                                directoryReads.requestPending(Unit)
                            } else {
                                mutable.update { it.copy(directoryStatus = DirectoryStatus.Failed) }
                            }
                            if (!publishRecorded(request)) {
                                updateEntry(request) { it.copy(approval = ApprovalState.Idle) }
                            }
                            reportSessionFailure(readFailure)
                            return@launch
                        }
                    if (
                        freshDevices[request.deviceId]?.hasActiveAccess(
                            request.service,
                            clock.now(),
                        ) == true
                    ) {
                        settleGrant(request)
                    } else if (!publishRecorded(request)) {
                        updateEntry(request) { it.copy(approval = ApprovalState.Idle) }
                    }
                    return@launch
                }
                val confirmed =
                    remoteDevices.approveRemoteConnection(request.threadId, request.deviceId)
                if (confirmed.id != request.deviceId || !confirmed.accessAllowed) {
                    throw ApiFailure.IncompatibleResponse()
                }
                val now = clock.now()
                mutable.update { snapshot ->
                    val existing = snapshot.devices[confirmed.id] ?: return@update snapshot
                    lastPublishedEpoch = ++directoryEpoch
                    val updated =
                        existing.copy(
                            displayName = confirmed.displayName,
                            accessAllowed = confirmed.accessAllowed,
                            accessExpiresAt = confirmed.accessExpiresAt,
                        )
                    snapshot.copy(
                        devices = snapshot.devices + (confirmed.id to updated),
                        evaluatedAt = maxOf(snapshot.evaluatedAt, now),
                    )
                }
                settleGrant(request)
            } catch (failure: ApiFailure) {
                if (!publishRecorded(request)) {
                    val httpStatus = (failure as? ApiFailure.Http)?.status
                    val next =
                        if (httpStatus == 400 || httpStatus == 403 || httpStatus == 404) {
                            ApprovalState.Unavailable
                        } else {
                            ApprovalState.Failed
                        }
                    updateEntry(request) { it.copy(approval = next) }
                }
                reportSessionFailure(failure)
            }
        }
    }

    private fun publishRecorded(request: RemoteDeviceRequest): Boolean {
        val recorded =
            request.callbackPrompt?.let {
                continuation.recorded(request.threadId, request.actionId)
            } ?: return false
        updateEntry(request) {
            it.copy(approval = ApprovalState.Idle, followup = it.followup.reconcile(recorded))
        }
        return true
    }

    private fun settleGrant(request: RemoteDeviceRequest) {
        val prompt = request.callbackPrompt
        when {
            prompt == null -> updateEntry(request) { it.copy(approval = ApprovalState.Idle) }
            publishRecorded(request) -> Unit
            else -> startFollowup(request, prompt)
        }
    }

    internal fun cancel(request: RemoteDeviceRequest) {
        if (currentState(request, advanceClock()).canCancel) {
            updateEntry(request) { it.copy(approval = ApprovalState.Cancelled) }
        }
    }

    private fun advanceClock(): Instant {
        val now = clock.now()
        mutable.update { snapshot ->
            if (now > snapshot.evaluatedAt) snapshot.copy(evaluatedAt = now) else snapshot
        }
        return maxOf(now, mutable.value.evaluatedAt)
    }

    private fun startFollowup(request: RemoteDeviceRequest, prompt: String) {
        updateEntry(request) {
            it.copy(approval = ApprovalState.Idle, followup = FollowupState.Sending)
        }
        scope.launch {
            try {
                val delivery = continuation.send(request.threadId, request.actionId, prompt)
                updateEntry(request) { it.copy(followup = delivery.toFollowupState()) }
                if (delivery == FollowupDelivery.Sent) onContinuationAccepted(request.threadId)
            } catch (failure: ApiFailure) {
                if (!publishRecorded(request)) {
                    updateEntry(request) { it.copy(followup = FollowupState.Failed) }
                }
                reportSessionFailure(failure)
            }
        }
    }

    private fun updateEntry(request: RemoteDeviceRequest, transform: (Entry) -> Entry) {
        mutable.update { snapshot ->
            val existing = snapshot.entries[request.key]
            if (existing != null && existing.request != request) return@update snapshot
            snapshot.copy(
                entries = snapshot.entries + (request.key to transform(existing ?: Entry(request))),
            )
        }
        pruneInactive(request.key)
    }

    private fun pruneInactive(key: Pair<String, String>) {
        val snapshot = mutable.value
        val entry = snapshot.entries[key] ?: return
        if (visible.keys.any { it.key == key }) return
        if (entry.approval == ApprovalState.Submitting || entry.followup == FollowupState.Sending) {
            retained.markActive(key)
            return
        }
        val retain =
            entry.approval == ApprovalState.Cancelled ||
                entry.approval == ApprovalState.Failed ||
                entry.approval == ApprovalState.Unavailable ||
                entry.followup == FollowupState.Failed ||
                entry.followup.isReceipt
        val evicted = retained.keyToEvict(key, retain) ?: return
        mutable.update { it.copy(entries = it.entries - evicted) }
    }

    private fun reportSessionFailure(failure: ApiFailure) {
        if (failure.isWorkspaceSessionFailure()) onSessionFailure(failure)
    }

    private fun project(
        request: RemoteDeviceRequest,
        snapshot: Snapshot,
        recorded: FollowupDelivery?,
        now: Instant,
    ): CardState {
        val device = snapshot.devices[request.deviceId]
        val existing = snapshot.entries[request.key]
        val conflicting = existing != null && existing.request != request
        val policy = if (conflicting) null else device?.policyStatus(request.service)
        val available = policy != null
        val activeAccess = policy?.isActiveAt(now) == true
        val unifiedAccess =
            !conflicting && request.service == null && device?.isUnifiedAccess() == true
        val approval = existing?.approval ?: ApprovalState.Idle
        val rawFollowup = existing?.followup ?: FollowupState.Idle
        val followup =
            if (request.callbackPrompt != null) rawFollowup.reconcile(recorded) else rawFollowup
        val status =
            when {
                conflicting || approval == ApprovalState.Unavailable -> Status.Unavailable
                approval == ApprovalState.Submitting -> Status.Approving
                followup == FollowupState.Sending -> Status.Continuing
                followup == FollowupState.Sent -> Status.Continued
                followup == FollowupState.Rejected -> Status.FollowupRejected
                followup == FollowupState.Revoked -> Status.FollowupRevoked
                approval == ApprovalState.Cancelled -> Status.Cancelled
                snapshot.directoryStatus == DirectoryStatus.Ready && !available ->
                    Status.Unavailable
                activeAccess && followup == FollowupState.Failed -> Status.FollowupFailed
                activeAccess -> Status.Allowed
                approval == ApprovalState.Failed -> Status.ApprovalFailed
                else -> Status.Ready
            }
        return CardState(
            status,
            snapshot.directoryStatus,
            device?.displayName,
            unifiedAccess,
            available,
        )
    }
}

private data class PolicyStatus(val allowed: Boolean, val expiresAt: Instant?) {
    fun isActiveAt(now: Instant): Boolean = allowed && (expiresAt == null || expiresAt > now)
}

private fun DirectoryDevice.isUnifiedAccess(): Boolean =
    services?.isNotEmpty() == true && unifiedAccess == true

private fun DirectoryDevice.policyStatus(service: RemoteDeviceService?): PolicyStatus? {
    val list =
        services
            ?: return if (service == null) {
                PolicyStatus(accessAllowed, parseExpiry(accessExpiresAt))
            } else null
    if (service == RemoteDeviceService.CONTROL || (service == null && batchAccess == true)) {
        val control = list.filter { it.service != WireService.FORWARD }
        if (
            control.isEmpty() ||
                control.any { it.action == ServiceAction.DENY } ||
                resourcePolicy?.action == ResourceAction.DENY
        )
            return null
        val resources = resourcePolicy
        val allowed =
            control.all { it.action == ServiceAction.ALLOW } &&
                (resources == null || resources.action == ResourceAction.ALLOW)
        val deadline =
            (control.mapNotNull { parseExpiry(it.expiresAt) } +
                    listOfNotNull(parseExpiry(resources?.expiresAt)))
                .minOrNull()
        return PolicyStatus(allowed, if (allowed) deadline else null)
    }
    if (unifiedAccess == true && batchAccess != true && service != RemoteDeviceService.NETWORK) {
        if (service != null || list.isEmpty()) return null
        val resources = resourcePolicy
        if (
            list.any { it.action == ServiceAction.DENY } || resources?.action == ResourceAction.DENY
        ) {
            return null
        }
        val allAllowed =
            list.all { it.action == ServiceAction.ALLOW } &&
                (resources == null || resources.action == ResourceAction.ALLOW)
        if (!allAllowed) return PolicyStatus(allowed = false, expiresAt = null)
        val expiry =
            (list.mapNotNull { parseExpiry(it.expiresAt) } +
                    listOfNotNull(parseExpiry(resources?.expiresAt)))
                .minOrNull()
        return PolicyStatus(allowed = true, expiresAt = expiry)
    }
    val target = service ?: return null
    return if (target == RemoteDeviceService.RESOURCES) {
        val policy = resourcePolicy?.takeIf { it.action != ResourceAction.DENY } ?: return null
        PolicyStatus(policy.action == ResourceAction.ALLOW, parseExpiry(policy.expiresAt))
    } else {
        val wire =
            when (target) {
                RemoteDeviceService.EXEC -> WireService.EXEC
                RemoteDeviceService.FS -> WireService.FS
                RemoteDeviceService.NETWORK,
                RemoteDeviceService.FORWARD -> WireService.FORWARD
                RemoteDeviceService.CONTROL -> return null
                RemoteDeviceService.DESKTOP -> WireService.DESKTOP
                RemoteDeviceService.RESOURCES -> return null
            }
        val policy =
            list.find { it.service == wire }?.takeIf { it.action != ServiceAction.DENY }
                ?: return null
        PolicyStatus(policy.action == ServiceAction.ALLOW, parseExpiry(policy.expiresAt))
    }
}

private fun DirectoryDevice.hasActiveAccess(service: RemoteDeviceService?, now: Instant): Boolean =
    policyStatus(service)?.isActiveAt(now) == true

private fun DirectoryDevice.approvalTarget(
    service: RemoteDeviceService?,
): RemoteDeviceAccessTarget? =
    when {
        services == null -> null
        service == RemoteDeviceService.NETWORK -> RemoteDeviceAccessTarget.FORWARD
        service == RemoteDeviceService.CONTROL || (service == null && batchAccess == true) ->
            RemoteDeviceAccessTarget.CONTROL
        isUnifiedAccess() && batchAccess != true -> RemoteDeviceAccessTarget.MAC
        else -> service?.toAccessTarget()
    }

private fun parseExpiry(value: String?): Instant? = value?.let {
    runCatching { Instant.parse(it) }.getOrNull() ?: Instant.DISTANT_PAST
}
