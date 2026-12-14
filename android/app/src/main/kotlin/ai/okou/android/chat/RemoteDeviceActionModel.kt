package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RemoteDeviceAccessTarget
import ai.okou.android.api.RemoteDeviceService
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.RemoteDevice
import ai.okou.android.api.generated.RemoteDeviceDirectory
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItem as DirectoryDevice
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicyAction as ResourceAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemAction as ServiceAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemService as WireService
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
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
    directoryChanges: Flow<Unit>,
    private val onContinuationAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    recoveredEntries: List<Entry> = emptyList(),
    private val clock: Clock = Clock.System,
    private val history: StateFlow<ConversationUiState>? = null,
) : ViewModel() {
    internal enum class DirectoryStatus {
        Initial,
        Loading,
        Ready,
        Failed,
    }

    internal enum class ApprovalState {
        Idle,
        Preflight,
        Writing,
        Failed,
        Unconfirmed,
        Cancelled,
        Unavailable;

        val isSubmitting: Boolean
            get() = this == Preflight || this == Writing

        val isPending: Boolean
            get() = isSubmitting || this == Unconfirmed
    }

    internal enum class Status {
        Checking,
        CheckFailed,
        Ready,
        Approving,
        ApprovalFailed,
        ApprovalUnconfirmed,
        Allowed,
        Continuing,
        FollowupUnconfirmed,
        FollowupRefused,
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
                (status.canRequestGrant || status == Status.Allowed) &&
                    directoryStatus == DirectoryStatus.Failed

        val canAllow: Boolean
            get() = available && status.canRequestGrant && directoryStatus == DirectoryStatus.Ready

        val canCancel: Boolean
            get() = status == Status.CheckFailed || status.canRequestGrant

        val canContinue: Boolean
            get() = status == Status.Allowed && directoryStatus == DirectoryStatus.Ready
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
    private val mutable =
        MutableStateFlow(
            Snapshot(
                evaluatedAt = clock.now(),
                entries = recoveredEntries.associateBy { it.request.key },
            ),
        )
    private var directoryInvalidated = false
    private var refreshReceipts = false
    private val checkAgain = mutableSetOf<RemoteDeviceRequest>()
    private var directoryEpoch = 0L
    private var lastPublishedEpoch = 0L
    private var expiry: Job? = null
    private val visible = VisibleConversationCards<RemoteDeviceRequest>()
    private val recent = RecentConversationEntries<Pair<String, String>>()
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

    internal fun recoveryEntries(): List<Entry> =
        mutable.value.entries.values.mapNotNull { entry ->
            val approval =
                when (entry.approval) {
                    ApprovalState.Writing -> ApprovalState.Unconfirmed
                    ApprovalState.Unconfirmed,
                    ApprovalState.Cancelled -> entry.approval
                    else -> ApprovalState.Idle
                }
            val followup =
                if (entry.followup.needsRecovery) entry.followup.toRecovery()
                else FollowupState.Idle
            if (approval == ApprovalState.Idle && followup == FollowupState.Idle) null
            else entry.copy(approval = approval, followup = followup)
        }

    init {
        for (entry in recoveredEntries) pruneInactive(entry.request.key)
        viewModelScope.launch {
            directoryChanges.collect {
                if (!hasVisibleRequest()) return@collect
                refreshReceipts = true
                invalidateDirectory()
                val snapshot = mutable.value
                for (request in visible.keys) {
                    if (snapshot.entryFor(request)?.followup == FollowupState.Unconfirmed) {
                        prepare(request)
                    }
                }
            }
        }
        viewModelScope.launch {
            // A callback can be persisted after the grant's only directory notification.
            var matches = emptySet<RemoteDeviceRequest>()
            history?.collect { ui ->
                val next =
                    if (visible.keys.isEmpty()) emptySet()
                    else
                        visible.keys.filterTo(mutableSetOf()) {
                            it.callbackPrompt != null &&
                                it.threadId == ui.thread?.id &&
                                ui.transcript?.persistedIds?.contains(it.actionId) == true
                        }
                for (request in next) if (request !in matches) checkReceipt(request)
                matches = next
            }
        }
    }

    internal fun activate(request: RemoteDeviceRequest) {
        val firstVisibleCard = !hasVisibleRequest()
        if (!visible.enter(request)) return
        recent.remove(request.key)
        val snapshot = mutable.value
        if (snapshot.isPermanentlyUnavailable(request)) return
        if (firstVisibleCard) invalidateDirectory()
        updateExpiry()
        // The directory owns the check when it confirms a previously uncertain grant.
        if (snapshot.entryFor(request)?.approval != ApprovalState.Unconfirmed) prepare(request)
    }

    internal fun deactivate(request: RemoteDeviceRequest) {
        visible.leave(request)
        updateExpiry()
        pruneInactive(request.key)
    }

    private fun hasVisibleRequest(): Boolean =
        visible.keys.any { !mutable.value.isPermanentlyUnavailable(it) }

    // An explicit Allow can still be waiting for the directory after the card leaves.
    private fun needsDirectory(): Boolean =
        hasVisibleRequest() || mutable.value.entries.values.any { it.approval.isSubmitting }

    private fun prepare(request: RemoteDeviceRequest) {
        val snapshot = mutable.value
        if (snapshot.isPermanentlyUnavailable(request)) return
        if (snapshot.directoryStatus == DirectoryStatus.Initial) refreshDirectory()
        val entry = snapshot.entryFor(request)
        val prompt = request.callbackPrompt
        when {
            entry?.followup == FollowupState.Unconfirmed && prompt != null ->
                startFollowup(request, prompt, recheckGrant = true)
            prompt == null -> if (entry == null) updateEntry(request) { it }
            else -> checkReceipt(request)
        }
    }

    private fun checkReceipt(request: RemoteDeviceRequest) {
        val snapshot = mutable.value
        if (request.callbackPrompt == null || snapshot.isPermanentlyUnavailable(request)) return
        val entry = snapshot.entryFor(request)
        val approval = entry?.approval ?: ApprovalState.Idle
        if (approval != ApprovalState.Idle && approval != ApprovalState.Failed) return
        val followup = entry?.followup ?: FollowupState.Idle
        if (followup == FollowupState.Checking) {
            checkAgain.add(request)
            return
        }
        if (!followup.canCheckReceipt) return
        updateEntry(request) { it.copy(followup = FollowupState.Checking) }
        viewModelScope.launch {
            var resolved: FollowupState
            do {
                resolved =
                    try {
                        readWithBoundedRetry({ viewModelScope.isActive }) {
                            if (request !in visible.keys) return@readWithBoundedRetry followup
                            continuation
                                .receipt(request.threadId, request.actionId)
                                ?.toFollowupState() ?: FollowupState.Ready
                        }
                    } catch (failure: ApiFailure) {
                        reportSessionFailure(failure)
                        FollowupState.CheckFailed
                    }
            } while (
                checkAgain.remove(request) &&
                    resolved != FollowupState.Sent &&
                    !resolved.isFinalReceipt &&
                    request in visible.keys
            )
            updateEntry(request) { it.copy(followup = resolved) }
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
                val epoch = ++directoryEpoch
                var skipped = false
                val directory =
                    try {
                        readWithBoundedRetry({ viewModelScope.isActive }) {
                            if (needsDirectory()) {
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
                val readAgain = directoryInvalidated && hasVisibleRequest()
                directoryInvalidated = false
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
                if (!readAgain && refreshReceipts) refreshVisibleReceipts()
            } while (readAgain && viewModelScope.isActive)
        }
    }

    private suspend fun refreshDirectoryNow(): Map<String, DirectoryDevice> {
        val epoch = ++directoryEpoch
        val devices =
            readWithBoundedRetry({ viewModelScope.isActive }) {
                    remoteDevices.remoteDeviceDirectory()
                }
                .devices
                .associateBy { it.id }
        if (epoch < lastPublishedEpoch) return mutable.value.devices
        lastPublishedEpoch = epoch
        val loading = mutable.value.directoryStatus == DirectoryStatus.Loading
        publishDirectory(devices, if (loading) DirectoryStatus.Loading else DirectoryStatus.Ready)
        if (loading && hasVisibleRequest()) directoryInvalidated = true
        return devices
    }

    private fun refreshVisibleReceipts() {
        refreshReceipts = false
        val snapshot = mutable.value
        val now = clock.now()
        for (request in visible.keys) {
            if (
                snapshot.entryFor(request)?.followup == FollowupState.CheckFailed ||
                    snapshot.directoryStatus == DirectoryStatus.Failed ||
                    snapshot.devices[request.deviceId]?.hasActiveAccess(request.service, now) ==
                        true
            ) {
                checkReceipt(request)
            }
        }
    }

    private fun publishDirectory(devices: Map<String, DirectoryDevice>, status: DirectoryStatus) {
        val now = clock.now()
        val snapshot = mutable.value
        val resolved =
            snapshot.entries
                .filterValues { entry ->
                    entry.approval == ApprovalState.Unconfirmed &&
                        devices[entry.request.deviceId]?.hasActiveAccess(
                            entry.request.service,
                            now,
                        ) == true
                }
                .mapValues { (_, entry) -> entry.copy(approval = ApprovalState.Idle) }
        mutable.value =
            snapshot.copy(
                devices = devices,
                directoryStatus = status,
                evaluatedAt = maxOf(snapshot.evaluatedAt, now),
                entries = if (resolved.isEmpty()) snapshot.entries else snapshot.entries + resolved,
            )
        for ((key, entry) in resolved) {
            pruneInactive(key)
            if (!refreshReceipts && entry.request in visible.keys) checkReceipt(entry.request)
        }
        updateExpiry()
    }

    private fun updateExpiry() {
        expiry?.cancel()
        expiry = null
        val now = clock.now()
        if (now > mutable.value.evaluatedAt) mutable.update { it.copy(evaluatedAt = now) }
        val snapshot = mutable.value
        val deadline =
            visible.keys
                .asSequence()
                .filter { !snapshot.isPermanentlyUnavailable(it) }
                .mapNotNull { req ->
                    snapshot.devices[req.deviceId]
                        ?.policyStatus(req.service)
                        ?.takeIf { it.isActiveAt(now) }
                        ?.expiresAt
                }
                .filter { it > now }
                .minOrNull() ?: return
        expiry = viewModelScope.launch {
            delay(deadline - now)
            expiry = null
            updateExpiry()
        }
    }

    internal fun continueAccess(request: RemoteDeviceRequest) {
        val prompt = request.callbackPrompt ?: return
        if (currentState(request, clock.now()).canContinue) {
            startFollowup(request, prompt, recheckGrant = true)
        }
    }

    internal fun allow(request: RemoteDeviceRequest) {
        val current = currentState(request, clock.now())
        if (current.status == Status.Allowed) {
            continueAccess(request)
            return
        }
        if (!current.canAllow) return
        val previousApproval = mutable.value.entryFor(request)?.approval ?: ApprovalState.Idle
        updateEntry(request) { it.copy(approval = ApprovalState.Preflight) }
        continuation.launchWithReceipt(
            viewModelScope,
            request.threadId,
            request.actionId.takeIf { request.callbackPrompt != null },
        ) { input ->
            val receipt =
                try {
                    input?.receipt()
                } catch (failure: ApiFailure) {
                    updateEntry(request) {
                        it.copy(approval = ApprovalState.Idle, followup = FollowupState.CheckFailed)
                    }
                    reportSessionFailure(failure)
                    return@launchWithReceipt
                }
            val beforeGrant =
                if (receipt == null) mutable.first { it.directoryStatus != DirectoryStatus.Loading }
                else null
            val recorded = receipt ?: input?.capture()
            if (recorded != null || beforeGrant == null) {
                if (recorded != null) {
                    updateEntry(request) {
                        it.copy(
                            approval = ApprovalState.Idle,
                            followup = recorded.toFollowupState(),
                        )
                    }
                }
                return@launchWithReceipt
            }
            val device = beforeGrant.devices[request.deviceId]
            val policy =
                if (beforeGrant.directoryStatus == DirectoryStatus.Ready) {
                    device?.policyStatus(request.service)
                } else null
            if (device == null || policy == null) {
                updateEntry(request) { it.copy(approval = previousApproval) }
                return@launchWithReceipt
            }
            if (policy.isActiveAt(clock.now())) {
                settleGrant(request, input, recheckGrant = true)
                return@launchWithReceipt
            }
            val target = device.approvalTarget(request.service)
            updateEntry(request) { it.copy(approval = ApprovalState.Writing) }
            try {
                if (target != null) {
                    remoteDevices.approveRemoteDeviceService(
                        request.deviceId,
                        target,
                        request.threadId,
                    )
                    reconcileServiceApproval(request, input, notFound = false)
                    return@launchWithReceipt
                }
                val confirmed =
                    remoteDevices.approveRemoteConnection(request.threadId, request.deviceId)
                if (confirmed.id != request.deviceId || !confirmed.accessAllowed) {
                    throw ApiFailure.IncompatibleResponse()
                }
                val snapshot = mutable.value
                snapshot.devices[confirmed.id]?.let { existing ->
                    lastPublishedEpoch = ++directoryEpoch
                    val updated =
                        existing.copy(
                            displayName = confirmed.displayName,
                            accessAllowed = confirmed.accessAllowed,
                            accessExpiresAt = confirmed.accessExpiresAt,
                        )
                    publishDirectory(
                        snapshot.devices + (confirmed.id to updated),
                        snapshot.directoryStatus,
                    )
                }
                if (
                    hasVisibleRequest() &&
                        (snapshot.directoryStatus != DirectoryStatus.Ready ||
                            snapshot.devices !== beforeGrant.devices)
                ) {
                    invalidateDirectory()
                }
            } catch (failure: ApiFailure) {
                if (target != null && failure is ApiFailure.Http && failure.status == 404) {
                    reconcileServiceApproval(request, input, notFound = true)
                    return@launchWithReceipt
                }
                val httpStatus = (failure as? ApiFailure.Http)?.status
                val active =
                    mutable.value.devices[request.deviceId]?.hasActiveAccess(
                        request.service,
                        clock.now(),
                    ) == true
                val nextApproval =
                    when {
                        httpStatus == 400 || httpStatus == 403 || httpStatus == 404 ->
                            ApprovalState.Unavailable
                        failure.canRetryUnexecutedWrite() || failure.definitivelyRejectedWrite() ->
                            ApprovalState.Failed
                        active -> ApprovalState.Idle
                        else -> ApprovalState.Unconfirmed
                    }
                updateEntry(request) { it.copy(approval = nextApproval) }
                reportSessionFailure(failure)
                if (
                    nextApproval == ApprovalState.Idle &&
                        !refreshReceipts &&
                        request in visible.keys
                ) {
                    checkReceipt(request)
                }
                return@launchWithReceipt
            }
            settleGrant(request, input, recheckGrant = false)
        }
    }

    private suspend fun reconcileServiceApproval(
        request: RemoteDeviceRequest,
        input: ChatActionContinuation.Input?,
        notFound: Boolean,
    ) {
        // Leave Writing before reading the directory so reauth never persists ApprovalUnconfirmed
        // after a confirmed 204 or non-executing 404.
        updateEntry(request) { it.copy(approval = ApprovalState.Preflight) }
        val freshDevices =
            try {
                refreshDirectoryNow()
            } catch (readFailure: ApiFailure) {
                if (!notFound) {
                    if (mutable.value.directoryStatus == DirectoryStatus.Loading) {
                        if (hasVisibleRequest()) directoryInvalidated = true
                    } else {
                        mutable.update { it.copy(directoryStatus = DirectoryStatus.Failed) }
                    }
                }
                val recorded = input?.capture()
                updateEntry(request) {
                    if (recorded != null) {
                        it.copy(
                            approval = ApprovalState.Idle,
                            followup = recorded.toFollowupState(),
                        )
                    } else {
                        it.copy(
                            approval = if (notFound) ApprovalState.Failed else ApprovalState.Idle,
                            followup =
                                if (!notFound && request.callbackPrompt != null) {
                                    FollowupState.Unconfirmed
                                } else it.followup,
                        )
                    }
                }
                reportSessionFailure(readFailure)
                return
            }
        val policy = freshDevices[request.deviceId]?.policyStatus(request.service)
        val recorded = input?.capture()
        when {
            recorded != null ->
                updateEntry(request) {
                    it.copy(approval = ApprovalState.Idle, followup = recorded.toFollowupState())
                }
            policy?.isActiveAt(clock.now()) == true ->
                settleGrant(request, input, recheckGrant = notFound)
            else -> {
                val next =
                    if (notFound && policy != null) ApprovalState.Unavailable
                    else ApprovalState.Idle
                updateEntry(request) { it.copy(approval = next) }
            }
        }
    }

    private fun settleGrant(
        request: RemoteDeviceRequest,
        input: ChatActionContinuation.Input?,
        recheckGrant: Boolean,
    ) {
        val prompt = request.callbackPrompt
        val recorded = input?.capture()
        when {
            prompt == null -> updateEntry(request) { it.copy(approval = ApprovalState.Idle) }
            recorded != null ->
                updateEntry(request) {
                    it.copy(approval = ApprovalState.Idle, followup = recorded.toFollowupState())
                }
            else -> startFollowup(request, prompt, recheckGrant)
        }
    }

    internal fun cancel(request: RemoteDeviceRequest) {
        if (currentState(request, clock.now()).canCancel) {
            updateEntry(request) { it.copy(approval = ApprovalState.Cancelled) }
        }
    }

    private fun startFollowup(request: RemoteDeviceRequest, prompt: String, recheckGrant: Boolean) {
        updateEntry(request) {
            it.copy(approval = ApprovalState.Idle, followup = FollowupState.Sending)
        }
        viewModelScope.launch { continueChat(request, prompt, recheckGrant) }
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
                        it.id == request.deviceId &&
                            it.hasActiveAccess(request.service, clock.now())
                    }
                }
            } catch (failure: ApiFailure) {
                updateEntry(request) { it.copy(followup = FollowupState.Unconfirmed) }
                reportSessionFailure(failure)
                return
            }
        updateEntry(request) { it.copy(followup = delivery.toFollowupState()) }
        if (delivery == FollowupDelivery.Sent) onContinuationAccepted(request.threadId)
        if (delivery == FollowupDelivery.PrerequisiteLost && request in visible.keys) {
            invalidateDirectory()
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
        if (entry.approval.isPending || entry.followup.isPending) {
            recent.remove(key)
            return
        }
        val retain =
            entry.approval == ApprovalState.Cancelled ||
                entry.approval == ApprovalState.Unavailable ||
                entry.followup.isSettled
        val evicted = recent.keyToEvict(key, retain) ?: return
        mutable.value = snapshot.copy(entries = snapshot.entries - evicted)
    }

    private fun reportSessionFailure(failure: ApiFailure) {
        if (failure.isWorkspaceSessionFailure()) onSessionFailure(failure)
    }

    private fun project(
        request: RemoteDeviceRequest,
        snapshot: Snapshot,
        recorded: FollowupDelivery?,
        now: Instant = snapshot.evaluatedAt,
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
                approval.isSubmitting -> Status.Approving
                followup == FollowupState.Sending -> Status.Continuing
                followup == FollowupState.Unconfirmed -> Status.FollowupUnconfirmed
                followup == FollowupState.Sent -> Status.Continued
                followup == FollowupState.Refused -> Status.FollowupRefused
                followup == FollowupState.Rejected -> Status.FollowupRejected
                followup == FollowupState.Revoked -> Status.FollowupRevoked
                approval == ApprovalState.Cancelled -> Status.Cancelled
                approval == ApprovalState.Unconfirmed ->
                    if (activeAccess) Status.Allowed else Status.ApprovalUnconfirmed
                followup == FollowupState.Checking ||
                    request.callbackPrompt != null && followup == FollowupState.Idle ->
                    Status.Checking
                snapshot.directoryStatus == DirectoryStatus.Ready && !available ->
                    Status.Unavailable
                followup == FollowupState.CheckFailed -> Status.CheckFailed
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
    if (unifiedAccess == true) {
        if (service != null || list.isEmpty()) return null
        val resources = resourcePolicy
        if (
            list.any { it.action == ServiceAction.DENY } ||
                resources?.action == ResourceAction.DENY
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
                RemoteDeviceService.FORWARD -> WireService.FORWARD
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
        isUnifiedAccess() -> RemoteDeviceAccessTarget.MAC
        else -> service?.toAccessTarget()
    }

private fun parseExpiry(value: String?): Instant? = value?.let {
    runCatching { Instant.parse(it) }.getOrNull() ?: Instant.DISTANT_PAST
}
