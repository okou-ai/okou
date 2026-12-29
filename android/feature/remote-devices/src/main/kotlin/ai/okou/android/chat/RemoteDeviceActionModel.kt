package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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

    internal val deviceIds = batch?.items?.map { it.deviceId }?.toSet() ?: setOf(deviceId)
}

class RemoteDeviceActionModel(
    private val remoteDevices: RemoteDeviceActionService,
    private val continuation: ConversationActionContinuation,
    private val scope: CoroutineScope,
    private val onContinuationAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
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

    data class GrantChoice(
        val request: RemoteDeviceRequest,
        val target: RemoteDeviceAccessTarget?,
        val duration: RemoteDeviceDuration,
    )

    data class CardState(
        val status: Status,
        val directoryStatus: DirectoryStatus,
        val deviceName: String?,
        val unifiedAccess: Boolean,
        val available: Boolean,
        val choice: GrantChoice,
        val durations: List<RemoteDeviceDuration> = emptyList(),
        val names: Map<String, String> = emptyMap(),
        val granted: Set<RemoteBatchItem> = emptySet(),
        val offlineDeviceIds: Set<String> = emptySet(),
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

        val canSelectDuration: Boolean
            get() =
                available &&
                    followup == FollowupState.Idle &&
                    status.canRequestGrant &&
                    directoryStatus == DirectoryStatus.Ready

        val canAllow: Boolean
            get() = canSelectDuration && choice.duration in durations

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
        val hostStates: Map<String, RemoteDeviceHostLiveState> = emptyMap(),
        val directoryStatus: DirectoryStatus = DirectoryStatus.Initial,
        val evaluatedAt: Instant = Instant.DISTANT_PAST,
        val entries: Map<Pair<String, String>, Entry> = emptyMap(),
        val lastPublishedEpoch: Long = 0L,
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
    private var invalidatedThrough = 0L
    private var activeDirectoryReadEpoch: Long? = null
    private val visible = VisibleConversationCards<RemoteDeviceRequest>()
    private val retained = ConversationCardTracker<Pair<String, String>>(scope)
    private val directoryRead =
        CoalescedRead(
            scope = scope,
            canRead = ::hasVisibleRequest,
            onStart = { mutable.update { it.copy(directoryStatus = DirectoryStatus.Loading) } },
            read = {
                activeDirectoryReadEpoch = directoryEpoch.incrementAndGet()
                remoteDevices.remoteDeviceDirectory()
            },
            onSuccess = { publishDirectory(it) },
            // A superseded 403 cannot discard changes queued after a newer grant.
            isAccessDenied = { error ->
                error.isAuthorizationLostFailure() &&
                    checkNotNull(activeDirectoryReadEpoch) >= mutable.value.lastPublishedEpoch
            },
            onFailure = { error, denied ->
                if (error !is ApiFailure) throw error
                publishDirectory(null, clearCached = denied)
                reportSessionFailure(error)
            },
            onFinish = ::finishDirectoryRead,
        )
    private val presenceReads = ConversationCardTracker<String>(scope)
    private var lastVisibleHosts = emptySet<String>()
    val state = mutable.asStateFlow()

    fun currentState(request: RemoteDeviceRequest, now: Instant = clock.now()): CardState {
        val recorded = continuation.recorded(request.threadId, request.actionId)
        return project(request, mutable.value, recorded, now).state
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(request: RemoteDeviceRequest): Flow<CardState> {
        val receipts = continuation.observeRecorded(request.threadId, request.actionId)
        val updates =
            receipts?.let { combine(mutable, it, ::Pair) }
                ?: mutable.map { it to continuation.recorded(request.threadId, request.actionId) }
        return updates
            .transformLatest { (snapshot, recorded) ->
                // A renewal can move the deadline without changing the visible card.
                while (true) {
                    val now = maxOf(snapshot.evaluatedAt, clock.now())
                    val (card, expiry) = project(request, snapshot, recorded, now)
                    emit(card)
                    if (expiry == null) break
                    delay(expiry - clock.now())
                }
            }
            .distinctUntilChanged()
    }

    fun onDirectoryInvalidated() {
        // A paused approval can outlive the last visible card, when refresh skips the read.
        invalidatedThrough = directoryEpoch.get()
        mutable.update {
            if (it.directoryStatus == DirectoryStatus.Ready)
                it.copy(directoryStatus = DirectoryStatus.Initial)
            else it
        }
        directoryRead.refresh()
    }

    fun activate(request: RemoteDeviceRequest) {
        val firstVisibleCard = !hasVisibleRequest()
        if (!visible.enter(request)) return
        retained.markActive(request.key)
        advanceClock()
        val snapshot = mutable.value
        if (snapshot.isPermanentlyUnavailable(request)) return
        if (firstVisibleCard || snapshot.directoryStatus == DirectoryStatus.Initial) {
            directoryRead.join()
        } else if (snapshot.directoryStatus == DirectoryStatus.Ready) {
            syncHostPresence()
        }
        if (snapshot.entryFor(request) == null) updateEntry(request) { it }
    }

    fun deactivate(request: RemoteDeviceRequest) {
        visible.leave(request)
        syncHostPresence()
        if (!hasVisibleRequest()) directoryRead.cancel()
        pruneInactive(request.key)
    }

    private fun hasVisibleRequest(): Boolean = visible.any {
        !mutable.value.isPermanentlyUnavailable(it)
    }

    private fun syncHostPresence(refresh: Boolean = false) {
        val snapshot = mutable.value
        val ready = snapshot.directoryStatus == DirectoryStatus.Ready
        val previous = snapshot.hostStates
        val visibleHosts = buildSet {
            for (request in visible.keys) {
                if (snapshot.isPermanentlyUnavailable(request)) continue
                for (id in request.deviceIds) {
                    addAll(snapshot.devices[id]?.ownedDesktopHostIds.orEmpty())
                }
            }
            // While replacing the directory, scrolling may release hosts but cannot add stale ones.
            if (!ready) retainAll(previous.keys)
        }
        // Retaining a result for a pending approval must not skip the next visibility check.
        val needed =
            when {
                !ready -> emptySet()
                refresh -> visibleHosts
                else -> visibleHosts - lastVisibleHosts
            }
        lastVisibleHosts = visibleHosts
        // A paused approval still needs its existing presence checks, but starts no new ones.
        val hosts = buildSet {
            addAll(visibleHosts)
            for (entry in snapshot.entries.values) {
                if (entry.approval != ApprovalState.Submitting) continue
                for (id in entry.request.deviceIds) {
                    snapshot.devices[id]?.ownedDesktopHostIds?.filterTo(this) { it in previous }
                }
            }
        }
        val removed = previous.keys - hosts
        if (removed.isEmpty() && needed.isEmpty()) return
        removed.forEach { presenceReads.cancel(it) }
        // Keep a confirmed result during a refresh until the replacement read settles.
        mutable.update { current ->
            current.copy(
                hostStates =
                    hosts.associateWith { previous[it] ?: RemoteDeviceHostLiveState.Checking },
            )
        }
        for (hostId in needed) {
            presenceReads.cancel(hostId)
            presenceReads.launchExclusive(hostId) {
                val state =
                    try {
                        remoteDevices.hostPresence(hostId)
                    } catch (failure: ApiFailure) {
                        ensureActive()
                        reportSessionFailure(failure)
                        RemoteDeviceHostLiveState.Unavailable
                    }
                ensureActive()
                mutable.update { it.copy(hostStates = it.hostStates + (hostId to state)) }
            }
        }
    }

    private fun publishDirectory(
        directory: RemoteDeviceDirectorySnapshot?,
        clearCached: Boolean = false,
    ) {
        val epoch = checkNotNull(activeDirectoryReadEpoch)
        val now = clock.now()
        mutable.update { snapshot ->
            if (epoch < snapshot.lastPublishedEpoch) return@update snapshot
            snapshot.copy(
                devices =
                    when {
                        clearCached -> emptyMap()
                        directory != null -> directory.devices.associateBy { it.id }
                        else -> snapshot.devices
                    },
                // Keep grants disabled across an in-flight invalidation and its follow-up.
                directoryStatus =
                    if (directory == null) DirectoryStatus.Failed else DirectoryStatus.Loading,
                evaluatedAt = maxOf(snapshot.evaluatedAt, now),
                lastPublishedEpoch = epoch,
            )
        }
    }

    private fun finishDirectoryRead() {
        val epoch = activeDirectoryReadEpoch
        activeDirectoryReadEpoch = null
        val visible = scope.isActive && hasVisibleRequest()
        mutable.update { snapshot ->
            if (snapshot.directoryStatus != DirectoryStatus.Loading) return@update snapshot
            // Cancellation also finishes the burst. Only a published result can enable grants.
            val ready = visible && epoch != null && snapshot.lastPublishedEpoch >= epoch
            snapshot.copy(
                directoryStatus = if (ready) DirectoryStatus.Ready else DirectoryStatus.Initial,
            )
        }
        // A concurrent grant can supersede the directory but not the host change.
        if (visible) syncHostPresence(refresh = true)
    }

    private suspend fun refreshDirectoryNow(): Map<String, RemoteDeviceDirectoryEntry>? {
        var epoch = 0L
        val fetched =
            try {
                readWithBoundedRetry({ scope.isActive }) {
                        // A retry starts after any background refresh issued during backoff.
                        epoch = directoryEpoch.incrementAndGet()
                        remoteDevices.remoteDeviceDirectory()
                    }
                    .devices
                    .associateBy { it.id }
            } catch (failure: ApiFailure) {
                currentCoroutineContext().ensureActive()
                val clearCached = failure.isAuthorizationLostFailure()
                val backgroundActive = directoryRead.running && hasVisibleRequest()
                val olderBackgroundActive = activeDirectoryReadEpoch.let {
                    it != null && it < epoch
                }
                val updated = mutable.updateAndGet { snapshot ->
                    when {
                        epoch < snapshot.lastPublishedEpoch -> snapshot
                        clearCached ->
                            snapshot.copy(
                                devices = emptyMap(),
                                directoryStatus = DirectoryStatus.Failed,
                                lastPublishedEpoch = epoch,
                            )
                        backgroundActive -> snapshot
                        else ->
                            snapshot.copy(
                                directoryStatus = DirectoryStatus.Failed,
                                lastPublishedEpoch = epoch,
                            )
                    }
                }
                if (clearCached && updated.lastPublishedEpoch == epoch) {
                    if (olderBackgroundActive) directoryRead.cancel()
                    syncHostPresence()
                } else if (olderBackgroundActive && epoch >= updated.lastPublishedEpoch) {
                    directoryRead.refresh()
                }
                reportSessionFailure(failure)
                val supersededReady =
                    !clearCached &&
                        epoch < updated.lastPublishedEpoch &&
                        updated.directoryStatus != DirectoryStatus.Failed
                return if (supersededReady) updated.devices else null
            }
        currentCoroutineContext().ensureActive()
        val now = clock.now()
        val updated = mutable.updateAndGet { snapshot ->
            if (epoch < snapshot.lastPublishedEpoch) return@updateAndGet snapshot
            val loading =
                directoryRead.running && snapshot.directoryStatus == DirectoryStatus.Loading
            snapshot.copy(
                devices = fetched,
                // An older read can reconcile this write but cannot authorize another one.
                directoryStatus =
                    when {
                        loading -> DirectoryStatus.Loading
                        epoch <= invalidatedThrough -> DirectoryStatus.Initial
                        else -> DirectoryStatus.Ready
                    },
                evaluatedAt = maxOf(snapshot.evaluatedAt, now),
                lastPublishedEpoch = epoch,
            )
        }
        if (updated.lastPublishedEpoch == epoch) syncHostPresence(refresh = true)
        return updated.devices.takeIf { updated.directoryStatus != DirectoryStatus.Failed }
    }

    fun selectDuration(request: RemoteDeviceRequest, duration: RemoteDeviceDuration) {
        val current = currentState(request, advanceClock())
        if (!current.canSelectDuration || duration !in current.durations) return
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
        if (!currentState(request, advanceClock()).canContinue) return
        launchAction(
            request,
            start = { it.copy(approval = ApprovalState.Idle, followup = FollowupState.Sending) },
        ) {
            sendFollowup(request, prompt, alreadyMarkedSending = true)
        }
    }

    private fun isCurrent(choice: GrantChoice, submitting: Boolean): Boolean {
        val request = choice.request
        val snapshot = mutable.value
        val entry = snapshot.entryFor(request) ?: return false
        if (submitting && entry.approval != ApprovalState.Submitting) return false
        val recorded = continuation.recorded(request.threadId, request.actionId)
        val now = maxOf(snapshot.evaluatedAt, clock.now())
        val card = project(request, snapshot, recorded, now, ignoreSubmitting = submitting).state
        return card.canAllow && card.choice == choice
    }

    fun allow(choice: GrantChoice) {
        if (choice.request !in visible) return
        advanceClock()
        if (!isCurrent(choice, submitting = false)) return
        val (request, target, duration) = choice
        fun requireCurrent() {
            if (!isCurrent(choice, submitting = true)) {
                throw CancellationException("Computer approval no longer available")
            }
        }
        launchAction(request, start = { it.copy(approval = ApprovalState.Submitting) }) {
            try {
                if (target != null) {
                    remoteDevices.approveRemoteDeviceService(
                        request.deviceId,
                        target,
                        request.threadId,
                        duration,
                        request.takeIf { it.batch != null },
                        ::requireCurrent,
                    )
                    onDirectoryChanged()
                    val freshDevices = refreshDirectoryNow()
                    if (freshDevices != null && hasActiveGrant(request, freshDevices)) {
                        settleGrant(request)
                    } else if (!publishRecorded(request)) {
                        updateEntry(request) { it.copy(approval = ApprovalState.Idle) }
                    }
                    return@launchAction
                }
                val confirmed =
                    remoteDevices.approveRemoteConnection(
                        request.threadId,
                        request.deviceId,
                        ::requireCurrent,
                    )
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

    private fun launchAction(
        request: RemoteDeviceRequest,
        start: (Entry) -> Entry,
        work: suspend () -> Unit,
    ) {
        retained.launchExclusive(
            key = request.key,
            onStarted = { updateEntry(request, start) },
            onFinally = {
                pruneInactive(request.key)
                if (request !in visible) syncHostPresence()
            },
        ) {
            val receipts = watchReceipts(request)
            try {
                if (!publishRecorded(request)) work()
            } finally {
                receipts?.cancel()
            }
        }
    }

    // Switching chats replaces the transcript even while a grant or follow-up is pending.
    private fun CoroutineScope.watchReceipts(request: RemoteDeviceRequest): Job? {
        if (request.callbackPrompt == null) return null
        val source = continuation.observeRecorded(request.threadId, request.actionId) ?: return null
        return launch(start = CoroutineStart.UNDISPATCHED) {
            source.collect { delivery ->
                if (delivery != null) {
                    updateEntry(request) { it.copy(followup = it.followup.reconcile(delivery)) }
                }
            }
        }
    }

    private fun hasActiveGrant(
        request: RemoteDeviceRequest,
        devices: Map<String, RemoteDeviceDirectoryEntry>,
    ): Boolean {
        val now = clock.now()
        val items = request.batch?.items
        return if (items != null) {
            items.all { devices[it.deviceId]?.hasActiveAccess(it.service, now) == true }
        } else {
            devices[request.deviceId]?.hasActiveAccess(request.service, now) == true
        }
    }

    private fun publishRecorded(request: RemoteDeviceRequest): Boolean {
        if (request.callbackPrompt == null) return false
        val entry = checkNotNull(mutable.value.entryFor(request))
        val recorded = continuation.recorded(request.threadId, request.actionId)
        val followup = entry.followup.reconcile(recorded)
        if (!followup.isReceipt) return false
        updateEntry(request) { it.copy(approval = ApprovalState.Idle, followup = followup) }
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
            val followup =
                checkNotNull(mutable.value.entryFor(request)).followup.reconcile(delivery)
            updateEntry(request) { it.copy(followup = followup) }
            if (followup == FollowupState.Sent) onContinuationAccepted(request.threadId)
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
            // A failed follow-up can outlive access. Keep the new choice when review reopens.
            val normalized =
                if (
                    updated.approval == ApprovalState.Cancelled ||
                        updated.approval == ApprovalState.Unavailable ||
                        (updated.approval != ApprovalState.Submitting && !updated.followup.canSend)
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
        if (visible.any { it.key == key }) return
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

    private data class Projection(val state: CardState, val nextExpiry: Instant?)

    private fun project(
        request: RemoteDeviceRequest,
        snapshot: Snapshot,
        recorded: FollowupDelivery?,
        now: Instant,
        ignoreSubmitting: Boolean = false,
    ): Projection {
        val device = snapshot.devices[request.deviceId]
        val existing = snapshot.entries[request.key]
        val conflicting = existing != null && existing.request != request
        val policy = if (conflicting) null else device?.policyStatus(request.service)
        val activePolicy = policy?.takeIf { it.isActiveAt(now) }
        var nextExpiry = activePolicy?.expiresAt
        val items = request.batch?.items.orEmpty()
        val granted = mutableSetOf<RemoteBatchItem>()
        var batchAvailable = true
        for (item in items) {
            val host = snapshot.devices[item.deviceId]
            val grant = host?.policyStatus(item.service)
            if (grant == null || !host.matches(item)) batchAvailable = false
            if (grant?.isActiveAt(now) != true) continue
            granted += item
            val expiry = grant.expiresAt ?: continue
            if (nextExpiry == null || expiry < nextExpiry) nextExpiry = expiry
        }
        val hasLoadedDirectory =
            device?.displayName != null || snapshot.directoryStatus == DirectoryStatus.Ready
        val activeAccess = activePolicy != null && granted.size == items.size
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
        val available = policy != null && batchAvailable && (activeAccess || durations.isNotEmpty())
        val unifiedAccess =
            !conflicting && request.service == null && device?.isUnifiedAccess() == true
        val approval = existing?.approval ?: ApprovalState.Idle
        // A dispatch check needs the underlying grant and receipt even while Allow is disabled.
        val submitting = approval == ApprovalState.Submitting && !ignoreSubmitting
        val rawFollowup = existing?.followup ?: FollowupState.Idle
        val reconciledFollowup =
            if (request.callbackPrompt != null) rawFollowup.reconcile(recorded) else rawFollowup
        val effectiveFollowup =
            when {
                conflicting || approval == ApprovalState.Unavailable -> FollowupState.Idle
                submitting -> FollowupState.Idle
                reconciledFollowup == FollowupState.Sending || reconciledFollowup.isReceipt ->
                    reconciledFollowup
                approval == ApprovalState.Cancelled -> FollowupState.Idle
                activeAccess && reconciledFollowup == FollowupState.Failed -> FollowupState.Failed
                else -> FollowupState.Idle
            }
        val status =
            when {
                conflicting || approval == ApprovalState.Unavailable -> Status.Unavailable
                submitting -> Status.Approving
                effectiveFollowup == FollowupState.Sending || effectiveFollowup.isReceipt ->
                    Status.Allowed
                approval == ApprovalState.Cancelled -> Status.Cancelled
                snapshot.directoryStatus == DirectoryStatus.Ready && !available ->
                    Status.Unavailable
                activeAccess -> Status.Allowed
                approval == ApprovalState.Failed -> Status.ApprovalFailed
                else -> Status.Ready
            }
        // A receipt can arrive while the card still shows an in-flight approval.
        if (
            reconciledFollowup.isReceipt ||
                status == Status.Cancelled ||
                status == Status.Unavailable
        ) {
            nextExpiry = null
        }
        val offlineDeviceIds =
            if (status.canRequestGrant) {
                request.deviceIds.filterTo(mutableSetOf()) { id ->
                    val hosts = snapshot.devices[id]?.ownedDesktopHostIds.orEmpty()
                    hosts.isNotEmpty() &&
                        hosts.all { snapshot.hostStates[it] == RemoteDeviceHostLiveState.Offline }
                }
            } else emptySet()
        val card =
            CardState(
                status = status,
                directoryStatus = snapshot.directoryStatus,
                deviceName = device?.displayName,
                unifiedAccess = unifiedAccess,
                available = available && durations.isNotEmpty() && offlineDeviceIds.isEmpty(),
                offlineDeviceIds = offlineDeviceIds,
                choice =
                    GrantChoice(
                        request,
                        device?.approvalTarget(request.service),
                        if (conflicting) RemoteDeviceDuration.HOUR_1
                        else existing?.chosenDuration ?: RemoteDeviceDuration.HOUR_1,
                    ),
                durations = durations,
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
        return Projection(card, nextExpiry)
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
    Instant.parseOrNull(it) ?: Instant.DISTANT_PAST
}

private fun RemoteDeviceDirectoryEntry.matches(item: RemoteBatchItem): Boolean {
    val names = services.orEmpty().map { it.service.name }.toMutableSet()
    if (resourcePolicy != null) names.add("RESOURCES")
    val scope = names.filter { (it == "FORWARD") == (item.service == RemoteDeviceService.NETWORK) }
    return scope.toSet() == item.operations.map { it.name }.toSet()
}
