package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.remotedevices.RemoteDeviceDuration
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

data class RemoteBatchItem(
    val deviceId: String,
    val service: RemoteDeviceService,
    val reason: String,
    val operations: List<RemoteDeviceService>,
)

data class RemoteBatch(val encoded: String, val items: List<RemoteBatchItem>)

data class RemoteDeviceRequest(
    val threadId: String,
    val deviceId: String,
    val actionId: String,
    val reason: String,
    val callbackPrompt: String?,
    val service: RemoteDeviceService? = null,
    val batch: RemoteBatch? = null,
) {
    val key: Pair<String, String>
        get() = threadId to actionId
}

class RemoteDeviceActionModel(
    private val remoteDevices: RemoteDeviceActionService,
    private val continuation: ConversationActionContinuation,
    private val scope: CoroutineScope,
    private val onContinuationAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val batchEnabled: suspend () -> Boolean,
    private val clock: Clock = Clock.System,
    private val onDirectoryChanged: () -> Unit = {},
) {
    enum class DirectoryStatus {
        Initial,
        Loading,
        Ready,
        Failed,
    }

    enum class ApprovalState {
        Idle,
        Submitting,
        Failed,
        Cancelled,
        Unavailable,
    }

    enum class Status {
        Ready,
        Approving,
        ApprovalFailed,
        Allowed,
        Cancelled,
        Unavailable;

        val canRequestGrant: Boolean
            get() = this == Ready || this == ApprovalFailed
    }

    enum class BatchCardAction {
        Review,
        Approving,
        Continue,
        Sending,
    }

    data class CardState(
        val status: Status,
        val directoryStatus: DirectoryStatus,
        val deviceName: String?,
        val unifiedAccess: Boolean,
        val available: Boolean,
        val durations: List<RemoteDeviceDuration> = emptyList(),
        val selectedDuration: RemoteDeviceDuration = RemoteDeviceDuration.HOUR_1,
        val names: Map<String, String> = emptyMap(),
        val granted: Set<RemoteBatchItem> = emptySet(),
        val followup: FollowupState = FollowupState.Idle,
        val hasLoadedDirectory: Boolean = false,
        val hasCallbackPrompt: Boolean = false,
    ) {
        val directoryFailed: Boolean
            get() =
                !followup.isReceipt &&
                    followup != FollowupState.Sending &&
                    (status.canRequestGrant || status == Status.Allowed) &&
                    directoryStatus == DirectoryStatus.Failed

        val canAllow: Boolean
            get() =
                available &&
                    followup == FollowupState.Idle &&
                    status.canRequestGrant &&
                    directoryStatus == DirectoryStatus.Ready

        val canCancel: Boolean
            get() = followup == FollowupState.Idle && status.canRequestGrant && hasLoadedDirectory

        val canContinue: Boolean
            get() =
                hasCallbackPrompt &&
                    status == Status.Allowed &&
                    followup.canSend &&
                    directoryStatus == DirectoryStatus.Ready

        val batchCardAction: BatchCardAction?
            get() =
                when {
                    status == Status.Approving -> BatchCardAction.Approving
                    status.canRequestGrant && hasLoadedDirectory -> BatchCardAction.Review
                    status == Status.Allowed && !followup.isReceipt && hasCallbackPrompt ->
                        if (followup == FollowupState.Sending) BatchCardAction.Sending
                        else BatchCardAction.Continue
                    else -> null
                }

        val batchCardActionBusy: Boolean
            get() =
                batchCardAction == BatchCardAction.Approving ||
                    batchCardAction == BatchCardAction.Sending

        val batchCardActionEnabled: Boolean
            get() =
                when (batchCardAction) {
                    BatchCardAction.Review -> true
                    BatchCardAction.Continue -> canContinue
                    BatchCardAction.Approving,
                    BatchCardAction.Sending,
                    null -> false
                }
    }

    data class Entry(
        val request: RemoteDeviceRequest,
        val approval: ApprovalState = ApprovalState.Idle,
        val followup: FollowupState = FollowupState.Idle,
        val chosenDuration: RemoteDeviceDuration = RemoteDeviceDuration.HOUR_1,
    )

    data class Snapshot(
        val devices: Map<String, RemoteDeviceDirectoryEntry> = emptyMap(),
        val directoryStatus: DirectoryStatus = DirectoryStatus.Initial,
        val evaluatedAt: Instant = Instant.DISTANT_PAST,
        val entries: Map<Pair<String, String>, Entry> = emptyMap(),
        val lastPublishedEpoch: Long = 0L,
        val batchesEnabled: Boolean? = null,
        val batchSwitchStatus: DirectoryStatus = DirectoryStatus.Initial,
    ) {
        fun entryFor(request: RemoteDeviceRequest): Entry? =
            entries[request.key]?.takeIf { it.request == request }

        fun isPermanentlyUnavailable(request: RemoteDeviceRequest): Boolean =
            entries[request.key]?.let {
                it.request != request || it.approval == ApprovalState.Unavailable
            } == true
    }

    private val mutable = MutableStateFlow(Snapshot(evaluatedAt = clock.now()))
    private val directoryEpoch = AtomicLong(0L)
    private val visible = VisibleConversationCards<RemoteDeviceRequest>()
    private val retained = ConversationCardTracker<Pair<String, String>>(scope)
    private val directoryReads = ConversationCardTracker<Unit>(scope)
    private val batchSwitchReads = ConversationCardTracker<Unit>(scope)
    val state = mutable.asStateFlow()

    fun currentState(request: RemoteDeviceRequest, now: Instant = clock.now()): CardState =
        project(
            request,
            mutable.value,
            continuation.recorded(request.threadId, request.actionId),
            now,
        )

    fun observe(request: RemoteDeviceRequest): Flow<CardState> {
        val receipts = continuation.observeRecorded(request.threadId, request.actionId)
        return (receipts?.let {
                combine(mutable, it) { snap, rec ->
                    project(request, snap, rec, maxOf(snap.evaluatedAt, clock.now()))
                }
            }
                ?: mutable.map {
                    project(
                        request,
                        it,
                        continuation.recorded(request.threadId, request.actionId),
                        maxOf(it.evaluatedAt, clock.now()),
                    )
                })
            .distinctUntilChanged()
    }

    fun onDirectoryInvalidated() {
        if (hasVisibleRequest()) refreshDirectory()
        if (hasVisibleBatchRequest()) refreshBatchSwitch()
    }

    fun activate(request: RemoteDeviceRequest) {
        val firstVisibleCard = !hasVisibleRequest()
        val firstBatch = request.batch != null && !hasVisibleBatchRequest()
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
            refreshDirectory()
        }
        if (
            request.batch != null &&
                (firstBatch ||
                    (snapshot.batchSwitchStatus == DirectoryStatus.Initial &&
                        !batchSwitchReads.hasJob(Unit)))
        ) {
            refreshBatchSwitch()
        }
        if (snapshot.entryFor(request) == null) updateEntry(request) { it }
    }

    fun deactivate(request: RemoteDeviceRequest) {
        visible.leave(request)
        if (!hasVisibleRequest()) {
            directoryReads.cancel(Unit)
            mutable.update { snapshot ->
                if (snapshot.directoryStatus != DirectoryStatus.Loading) snapshot
                else snapshot.copy(directoryStatus = DirectoryStatus.Initial)
            }
        }
        if (!hasVisibleBatchRequest()) {
            batchSwitchReads.cancel(Unit)
            mutable.update { snapshot ->
                if (snapshot.batchSwitchStatus != DirectoryStatus.Loading) snapshot
                else snapshot.copy(batchSwitchStatus = DirectoryStatus.Initial)
            }
        }
        pruneInactive(request.key)
    }

    private fun hasVisibleRequest(): Boolean =
        visible.keys.any { !mutable.value.isPermanentlyUnavailable(it) }

    private fun hasVisibleBatchRequest(): Boolean =
        visible.keys.any { it.batch != null && !mutable.value.isPermanentlyUnavailable(it) }

    private fun refreshDirectory() {
        if (!scope.isActive) return
        var accessDenied = false
        directoryReads.launchCoalesced(
            key = Unit,
            shouldContinue = { !accessDenied && hasVisibleRequest() },
        ) {
            mutable.update { it.copy(directoryStatus = DirectoryStatus.Loading) }
            val epoch = directoryEpoch.incrementAndGet()
            var clearCached = false
            val directory =
                try {
                    readWithBoundedRetry({ scope.isActive && hasVisibleRequest() }) {
                        remoteDevices.remoteDeviceDirectory()
                    }
                } catch (failure: ApiFailure) {
                    ensureActive()
                    clearCached =
                        failure.isAccessDeniedFailure() || failure.isWorkspaceSessionFailure()
                    if (clearCached) {
                        accessDenied = true
                        directoryReads.clearPending(Unit)
                    }
                    reportSessionFailure(failure)
                    null
                }
            ensureActive()
            val readAgain =
                !clearCached && isActive && directoryReads.hasPending(Unit) && hasVisibleRequest()
            val now = clock.now()
            mutable.update { snapshot ->
                val current = epoch >= snapshot.lastPublishedEpoch
                val devices =
                    when {
                        !current -> snapshot.devices
                        clearCached -> emptyMap()
                        directory != null -> directory.devices.associateBy { it.id }
                        else -> snapshot.devices
                    }
                val nextEpoch =
                    if ((directory != null || clearCached) && current) epoch
                    else snapshot.lastPublishedEpoch
                val status =
                    when {
                        readAgain -> DirectoryStatus.Loading
                        !hasVisibleRequest() && current -> DirectoryStatus.Initial
                        directory == null && current -> DirectoryStatus.Failed
                        else -> DirectoryStatus.Ready
                    }
                snapshot.copy(
                    devices = devices,
                    directoryStatus = status,
                    evaluatedAt = maxOf(snapshot.evaluatedAt, now),
                    lastPublishedEpoch = nextEpoch,
                )
            }
        }
    }

    private fun refreshBatchSwitch() {
        if (!scope.isActive) return
        var accessDenied = false
        batchSwitchReads.launchCoalesced(
            key = Unit,
            shouldContinue = { !accessDenied && hasVisibleBatchRequest() },
        ) {
            mutable.update { it.copy(batchSwitchStatus = DirectoryStatus.Loading) }
            var clearCached = false
            val enabled =
                try {
                    readWithBoundedRetry({ scope.isActive && hasVisibleBatchRequest() }) {
                        batchEnabled()
                    }
                } catch (failure: ApiFailure) {
                    ensureActive()
                    clearCached =
                        failure.isAccessDeniedFailure() || failure.isWorkspaceSessionFailure()
                    if (clearCached) {
                        accessDenied = true
                        batchSwitchReads.clearPending(Unit)
                    }
                    reportSessionFailure(failure)
                    null
                }
            ensureActive()
            val readAgain =
                !clearCached &&
                    isActive &&
                    batchSwitchReads.hasPending(Unit) &&
                    hasVisibleBatchRequest()
            mutable.update { snapshot ->
                val status =
                    when {
                        readAgain -> DirectoryStatus.Loading
                        !hasVisibleBatchRequest() -> DirectoryStatus.Initial
                        enabled == null -> DirectoryStatus.Failed
                        else -> DirectoryStatus.Ready
                    }
                snapshot.copy(
                    batchesEnabled = if (clearCached) null else enabled ?: snapshot.batchesEnabled,
                    batchSwitchStatus = status,
                )
            }
        }
    }

    private suspend fun refreshDirectoryNow(): Map<String, RemoteDeviceDirectoryEntry> {
        val epoch = directoryEpoch.incrementAndGet()
        val fetched =
            try {
                readWithBoundedRetry({ scope.isActive }) { remoteDevices.remoteDeviceDirectory() }
                    .devices
                    .associateBy { it.id }
            } catch (failure: ApiFailure) {
                if (failure.isAccessDeniedFailure() || failure.isWorkspaceSessionFailure()) {
                    directoryReads.clearPending(Unit)
                    mutable.update { snapshot ->
                        if (epoch < snapshot.lastPublishedEpoch) return@update snapshot
                        snapshot.copy(
                            devices = emptyMap(),
                            directoryStatus = DirectoryStatus.Failed,
                            lastPublishedEpoch = epoch,
                        )
                    }
                }
                throw failure
            }
        val now = clock.now()
        mutable.update { snapshot ->
            if (epoch < snapshot.lastPublishedEpoch) return@update snapshot
            val loading =
                directoryReads.hasJob(Unit) && snapshot.directoryStatus == DirectoryStatus.Loading
            snapshot.copy(
                devices = fetched,
                directoryStatus = if (loading) DirectoryStatus.Loading else DirectoryStatus.Ready,
                evaluatedAt = maxOf(snapshot.evaluatedAt, now),
                lastPublishedEpoch = epoch,
            )
        }
        return mutable.value.devices
    }

    fun selectDuration(request: RemoteDeviceRequest, duration: RemoteDeviceDuration) {
        val current = currentState(request, advanceClock())
        if (!current.canAllow || duration !in current.durations) return
        updateEntry(request) { it.copy(chosenDuration = duration) }
    }

    fun clearChosenDuration(request: RemoteDeviceRequest) {
        val existing = mutable.value.entryFor(request) ?: return
        if (existing.chosenDuration != RemoteDeviceDuration.HOUR_1) {
            updateEntry(request) { it.copy(chosenDuration = RemoteDeviceDuration.HOUR_1) }
        }
    }

    fun continueAccess(request: RemoteDeviceRequest) {
        val prompt = request.callbackPrompt ?: return
        if (currentState(request, advanceClock()).canContinue) {
            startFollowup(request, prompt)
        }
    }

    fun allow(
        request: RemoteDeviceRequest,
        duration: RemoteDeviceDuration = RemoteDeviceDuration.HOUR_1,
    ) {
        val current = currentState(request, advanceClock())
        if (current.status == Status.Allowed) {
            continueAccess(request)
            return
        }
        if (!current.canAllow || duration !in current.durations) return
        val device = mutable.value.devices[request.deviceId] ?: return
        val target = device.approvalTarget(request.service)
        retained.launchExclusive(
            key = request.key,
            onStarted = { updateEntry(request) { it.copy(approval = ApprovalState.Submitting) } },
            onFinally = { pruneInactive(request.key) },
        ) {
            if (publishRecorded(request)) return@launchExclusive
            try {
                if (target != null) {
                    remoteDevices.approveRemoteDeviceService(
                        request.deviceId,
                        target,
                        request.threadId,
                        duration,
                        request.takeIf { it.batch != null },
                    )
                    onDirectoryChanged()
                    val freshDevices =
                        try {
                            refreshDirectoryNow()
                        } catch (readFailure: ApiFailure) {
                            val clearCached =
                                readFailure.isAccessDeniedFailure() ||
                                    readFailure.isWorkspaceSessionFailure()
                            if (!clearCached) {
                                if (directoryReads.hasJob(Unit) && hasVisibleRequest()) {
                                    directoryReads.requestPending(Unit)
                                } else {
                                    mutable.update {
                                        it.copy(directoryStatus = DirectoryStatus.Failed)
                                    }
                                }
                            }
                            if (!publishRecorded(request)) {
                                updateEntry(request) { it.copy(approval = ApprovalState.Idle) }
                            }
                            reportSessionFailure(readFailure)
                            return@launchExclusive
                        }
                    if (
                        request.batch?.items?.all {
                            freshDevices[it.deviceId]?.hasActiveAccess(it.service, clock.now()) ==
                                true
                        }
                            ?: (freshDevices[request.deviceId]?.hasActiveAccess(
                                request.service,
                                clock.now(),
                            ) == true)
                    ) {
                        settleGrant(request)
                    } else if (!publishRecorded(request)) {
                        updateEntry(request) { it.copy(approval = ApprovalState.Idle) }
                    }
                    return@launchExclusive
                }
                val confirmed =
                    remoteDevices.approveRemoteConnection(request.threadId, request.deviceId)
                if (confirmed.id != request.deviceId || !confirmed.accessAllowed) {
                    throw ApiFailure.IncompatibleResponse()
                }
                val epoch = directoryEpoch.incrementAndGet()
                val now = clock.now()
                mutable.update { snapshot ->
                    val existing = snapshot.devices[confirmed.id] ?: return@update snapshot
                    val updated =
                        existing.copy(
                            displayName = confirmed.displayName,
                            accessAllowed = confirmed.accessAllowed,
                            accessExpiresAt = confirmed.accessExpiresAt,
                        )
                    snapshot.copy(
                        devices = snapshot.devices + (confirmed.id to updated),
                        evaluatedAt = maxOf(snapshot.evaluatedAt, now),
                        lastPublishedEpoch = maxOf(snapshot.lastPublishedEpoch, epoch),
                    )
                }
                onDirectoryChanged()
                settleGrant(request)
            } catch (cancelled: CancellationException) {
                if (
                    mutable.value.entries[request.key]?.approval == ApprovalState.Submitting &&
                        !publishRecorded(request)
                ) {
                    updateEntry(request) { it.copy(approval = ApprovalState.Idle) }
                }
                throw cancelled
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

    private suspend fun settleGrant(request: RemoteDeviceRequest) {
        val prompt = request.callbackPrompt
        when {
            prompt == null ->
                updateEntry(request) {
                    it.copy(
                        approval = ApprovalState.Idle,
                        chosenDuration = RemoteDeviceDuration.HOUR_1,
                    )
                }
            publishRecorded(request) -> Unit
            else -> sendFollowup(request, prompt)
        }
    }

    fun cancel(request: RemoteDeviceRequest) {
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
        retained.launchExclusive(
            key = request.key,
            onStarted = {
                updateEntry(request) {
                    it.copy(approval = ApprovalState.Idle, followup = FollowupState.Sending)
                }
            },
            onFinally = { pruneInactive(request.key) },
        ) {
            sendFollowup(request, prompt, alreadyMarkedSending = true)
        }
    }

    private suspend fun sendFollowup(
        request: RemoteDeviceRequest,
        prompt: String,
        alreadyMarkedSending: Boolean = false,
    ) {
        if (!alreadyMarkedSending) {
            updateEntry(request) {
                it.copy(approval = ApprovalState.Idle, followup = FollowupState.Sending)
            }
        }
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

    private fun updateEntry(request: RemoteDeviceRequest, transform: (Entry) -> Entry) {
        mutable.update { snapshot ->
            val existing = snapshot.entries[request.key]
            if (existing != null && existing.request != request) return@update snapshot
            val updated = transform(existing ?: Entry(request))
            val normalized =
                if (
                    updated.approval == ApprovalState.Cancelled ||
                        updated.approval == ApprovalState.Unavailable ||
                        updated.followup != FollowupState.Idle
                ) {
                    updated.copy(chosenDuration = RemoteDeviceDuration.HOUR_1)
                } else {
                    updated
                }
            snapshot.copy(entries = snapshot.entries + (request.key to normalized))
        }
        pruneInactive(request.key)
    }

    private fun pruneInactive(key: Pair<String, String>) {
        val snapshot = mutable.value
        val entry = snapshot.entries[key] ?: return
        if (visible.keys.any { it.key == key }) return
        if (
            retained.hasJob(key) ||
                entry.approval == ApprovalState.Submitting ||
                entry.followup == FollowupState.Sending
        ) {
            retained.markActive(key)
            return
        }
        val retain =
            entry.approval == ApprovalState.Cancelled ||
                entry.approval == ApprovalState.Failed ||
                entry.approval == ApprovalState.Unavailable ||
                entry.followup == FollowupState.Failed ||
                entry.followup.isReceipt ||
                entry.chosenDuration != RemoteDeviceDuration.HOUR_1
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
        val items = request.batch?.items.orEmpty()
        val granted =
            items
                .filter { snapshot.devices[it.deviceId]?.hasActiveAccess(it.service, now) == true }
                .toSet()
        val cardDirectoryStatus =
            if (request.batch == null) snapshot.directoryStatus
            else
                when {
                    snapshot.directoryStatus == DirectoryStatus.Loading ||
                        snapshot.batchSwitchStatus == DirectoryStatus.Loading ->
                        DirectoryStatus.Loading
                    snapshot.directoryStatus == DirectoryStatus.Failed ||
                        snapshot.batchSwitchStatus == DirectoryStatus.Failed ->
                        DirectoryStatus.Failed
                    snapshot.directoryStatus == DirectoryStatus.Ready &&
                        snapshot.batchSwitchStatus == DirectoryStatus.Ready -> DirectoryStatus.Ready
                    else -> DirectoryStatus.Initial
                }
        val batchCapabilityLoaded = request.batch == null || snapshot.batchesEnabled != null
        val hasLoadedDirectory =
            batchCapabilityLoaded &&
                (device?.displayName != null || snapshot.directoryStatus == DirectoryStatus.Ready)
        val activeAccess = policy?.isActiveAt(now) == true && granted.size == items.size
        val pending =
            if (items.isEmpty()) listOfNotNull(device)
            else (items - granted).mapNotNull { snapshot.devices[it.deviceId] }
        val durations =
            if (device?.services == null) listOf(RemoteDeviceDuration.HOUR_1)
            else
                RemoteDeviceDuration.entries.filter { duration ->
                    pending.all { host ->
                        duration in RemoteDeviceDuration.availableFor(host.accessDurations)
                    }
                }
        val available =
            (request.batch == null || snapshot.batchesEnabled == true) &&
                policy != null &&
                items.all { item ->
                    val host = snapshot.devices[item.deviceId]
                    host != null && host.policyStatus(item.service) != null && host.matches(item)
                } &&
                (activeAccess || durations.isNotEmpty())
        val unifiedAccess =
            !conflicting && request.service == null && device?.isUnifiedAccess() == true
        val approval = existing?.approval ?: ApprovalState.Idle
        val rawFollowup = existing?.followup ?: FollowupState.Idle
        val reconciledFollowup =
            if (request.callbackPrompt != null) rawFollowup.reconcile(recorded) else rawFollowup
        val effectiveFollowup =
            when {
                conflicting || approval == ApprovalState.Unavailable -> FollowupState.Idle
                approval == ApprovalState.Submitting -> FollowupState.Idle
                reconciledFollowup == FollowupState.Sending || reconciledFollowup.isReceipt ->
                    reconciledFollowup
                approval == ApprovalState.Cancelled -> FollowupState.Idle
                activeAccess && reconciledFollowup == FollowupState.Failed -> FollowupState.Failed
                else -> FollowupState.Idle
            }
        val status =
            when {
                conflicting || approval == ApprovalState.Unavailable -> Status.Unavailable
                approval == ApprovalState.Submitting -> Status.Approving
                effectiveFollowup == FollowupState.Sending || effectiveFollowup.isReceipt ->
                    Status.Allowed
                approval == ApprovalState.Cancelled -> Status.Cancelled
                cardDirectoryStatus == DirectoryStatus.Ready && !available -> Status.Unavailable
                activeAccess && batchCapabilityLoaded -> Status.Allowed
                approval == ApprovalState.Failed -> Status.ApprovalFailed
                else -> Status.Ready
            }
        return CardState(
            status = status,
            directoryStatus = cardDirectoryStatus,
            deviceName = device?.displayName,
            unifiedAccess = unifiedAccess,
            available = available && durations.isNotEmpty(),
            durations = durations,
            selectedDuration =
                if (conflicting) RemoteDeviceDuration.HOUR_1
                else existing?.chosenDuration ?: RemoteDeviceDuration.HOUR_1,
            granted = granted,
            names =
                items
                    .mapNotNull { item ->
                        snapshot.devices[item.deviceId]?.let { it.id to it.displayName }
                    }
                    .toMap(),
            followup = effectiveFollowup,
            hasLoadedDirectory = hasLoadedDirectory,
            hasCallbackPrompt = request.callbackPrompt != null,
        )
    }
}

private data class PolicyStatus(val allowed: Boolean, val expiresAt: Instant?) {
    fun isActiveAt(now: Instant): Boolean = allowed && (expiresAt == null || expiresAt > now)
}

private fun RemoteDeviceDirectoryEntry.isUnifiedAccess(): Boolean =
    services?.isNotEmpty() == true && unifiedAccess == true && batchAccess != true

private fun RemoteDeviceDirectoryEntry.policyStatus(service: RemoteDeviceService?): PolicyStatus? {
    val list =
        services
            ?: return if (service == null) {
                PolicyStatus(accessAllowed, parseExpiry(accessExpiresAt))
            } else null
    if (service == RemoteDeviceService.CONTROL || (service == null && batchAccess == true)) {
        val control = list.filter { it.service != RemoteDevicePolicyService.FORWARD }
        if (
            control.isEmpty() ||
                control.any { it.action == RemoteDevicePolicyAction.DENY } ||
                resourcePolicy?.action == RemoteDevicePolicyAction.DENY
        )
            return null
        val resources = resourcePolicy
        val allowed =
            control.all { it.action == RemoteDevicePolicyAction.ALLOW } &&
                (resources == null || resources.action == RemoteDevicePolicyAction.ALLOW)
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
            list.any { it.action == RemoteDevicePolicyAction.DENY } ||
                resources?.action == RemoteDevicePolicyAction.DENY
        ) {
            return null
        }
        val allAllowed =
            list.all { it.action == RemoteDevicePolicyAction.ALLOW } &&
                (resources == null || resources.action == RemoteDevicePolicyAction.ALLOW)
        if (!allAllowed) return PolicyStatus(allowed = false, expiresAt = null)
        val expiry =
            (list.mapNotNull { parseExpiry(it.expiresAt) } +
                    listOfNotNull(parseExpiry(resources?.expiresAt)))
                .minOrNull()
        return PolicyStatus(allowed = true, expiresAt = expiry)
    }
    val target = service ?: return null
    return if (target == RemoteDeviceService.RESOURCES) {
        val policy =
            resourcePolicy?.takeIf { it.action != RemoteDevicePolicyAction.DENY } ?: return null
        PolicyStatus(policy.action == RemoteDevicePolicyAction.ALLOW, parseExpiry(policy.expiresAt))
    } else {
        val wire =
            when (target) {
                RemoteDeviceService.EXEC -> RemoteDevicePolicyService.EXEC
                RemoteDeviceService.FS -> RemoteDevicePolicyService.FS
                RemoteDeviceService.NETWORK,
                RemoteDeviceService.FORWARD -> RemoteDevicePolicyService.FORWARD
                RemoteDeviceService.CONTROL -> return null
                RemoteDeviceService.DESKTOP -> RemoteDevicePolicyService.DESKTOP
                RemoteDeviceService.RESOURCES -> return null
            }
        val policy =
            list.find { it.service == wire }?.takeIf { it.action != RemoteDevicePolicyAction.DENY }
                ?: return null
        PolicyStatus(policy.action == RemoteDevicePolicyAction.ALLOW, parseExpiry(policy.expiresAt))
    }
}

private fun RemoteDeviceDirectoryEntry.hasActiveAccess(
    service: RemoteDeviceService?,
    now: Instant,
): Boolean = policyStatus(service)?.isActiveAt(now) == true

private fun RemoteDeviceDirectoryEntry.approvalTarget(
    service: RemoteDeviceService?,
): RemoteDeviceAccessTarget? =
    when {
        services == null -> null
        service == RemoteDeviceService.NETWORK -> RemoteDeviceAccessTarget.FORWARD
        service == RemoteDeviceService.CONTROL || (service == null && batchAccess == true) ->
            RemoteDeviceAccessTarget.CONTROL
        isUnifiedAccess() -> RemoteDeviceAccessTarget.MAC
        else -> service?.toAccessTarget()
    }

private fun parseExpiry(value: String?): Instant? = value?.let {
    runCatching { Instant.parse(it) }.getOrNull() ?: Instant.DISTANT_PAST
}

private fun RemoteDeviceDirectoryEntry.matches(item: RemoteBatchItem): Boolean {
    val names = services.orEmpty().map { it.service.name }.toMutableSet()
    if (resourcePolicy != null) names.add("RESOURCES")
    val scope = names.filter { (it == "FORWARD") == (item.service == RemoteDeviceService.NETWORK) }
    return scope.toSet() == item.operations.map { it.name }.toSet()
}
