package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RemoteDeviceService
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.RemoteDevice
import ai.okou.android.api.generated.RemoteDeviceDirectory
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItem
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicyAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemService
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

interface RemoteDeviceActionService {
    suspend fun remoteDeviceDirectory(): RemoteDeviceDirectory

    suspend fun approveRemoteConnection(threadId: String, deviceId: String): RemoteDevice

    suspend fun approveRemoteDeviceService(
        deviceId: String,
        service: RemoteDeviceService,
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
    history: StateFlow<ConversationUiState>? = null,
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
        FollowupRefused,
        FollowupRejected,
        FollowupRevoked,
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
            if (
                directoryStatus == DirectoryStatus.Ready &&
                    (phase.canRequestGrant || phase == Phase.CheckFailed) &&
                    device?.isAvailableFor(request.service) != true
            ) {
                return Phase.Unavailable
            }
            val granted = device?.hasActiveAccess(request.service, now) == true
            return when {
                (phase.canRequestGrant || phase == Phase.ApprovalUnconfirmed) && granted ->
                    Phase.Allowed
                else -> phase
            }
        }
    }

    private val continuation = ChatActionContinuation(composer, history)
    private val mutable =
        MutableStateFlow(Snapshot(entries = recoveredEntries.associateBy { it.request.key }))
    private var directoryInvalidated = false
    private var refreshReceipts = false
    private val checkAgain = mutableSetOf<RemoteDeviceRequest>()
    private var grantRevision = 0L
    private var expiry: Job? = null
    private val visible = VisibleConversationCards<RemoteDeviceRequest>()
    private val recent = RecentConversationEntries<Pair<String, String>>()
    internal val state = mutable.asStateFlow()

    internal fun recoveryEntries(): List<Entry> =
        mutable.value.entries.values.mapNotNull { entry ->
            when (entry.phase) {
                Phase.Approving -> entry.copy(phase = Phase.ApprovalUnconfirmed)
                Phase.Continuing -> entry.copy(phase = Phase.FollowupUnconfirmed)
                Phase.ApprovalUnconfirmed,
                Phase.FollowupUnconfirmed,
                Phase.FollowupRefused,
                Phase.FollowupRejected,
                Phase.FollowupRevoked,
                Phase.Continued,
                Phase.Cancelled -> entry
                else -> null
            }
        }

    init {
        for (entry in recoveredEntries) pruneInactive(entry.request.key)
        viewModelScope.launch {
            directoryChanges.collect {
                if (hasVisibleRequest()) {
                    refreshReceipts = true
                    invalidateDirectory()
                    for (request in visible.keys) {
                        if (mutable.value.requestPhase(request) == Phase.FollowupUnconfirmed)
                            prepare(request)
                    }
                }
            }
        }
        viewModelScope.launch {
            // A callback can be persisted after the grant's only directory notification.
            var matches = emptySet<RemoteDeviceRequest>()
            history?.collect { state ->
                if (visible.keys.isEmpty()) {
                    matches = emptySet()
                    return@collect
                }
                val previous = matches
                matches =
                    visible.keys.filterTo(mutableSetOf()) {
                        it.callbackPrompt != null &&
                            it.threadId == state.thread?.id &&
                            state.transcript?.persistedIds?.contains(it.actionId) == true
                    }
                for (request in matches) {
                    if (request !in previous) checkReceipt(request)
                }
            }
        }
    }

    internal fun activate(request: RemoteDeviceRequest) {
        val firstVisibleCard = !hasVisibleRequest()
        if (!visible.enter(request)) return
        recent.remove(request.key)
        val phase = mutable.value.requestPhase(request)
        if (phase == Phase.Unavailable) return
        if (firstVisibleCard) invalidateDirectory()
        updateExpiry()
        // The directory owns the check when it confirms a previously uncertain grant.
        if (phase != Phase.ApprovalUnconfirmed) prepare(request)
    }

    internal fun deactivate(request: RemoteDeviceRequest) {
        visible.leave(request)
        updateExpiry()
        pruneInactive(request.key)
    }

    private fun hasVisibleRequest(): Boolean {
        val snapshot = mutable.value
        return visible.keys.any { snapshot.requestPhase(it) != Phase.Unavailable }
    }

    // An explicit Allow can still be waiting for the directory after the card leaves.
    private fun needsDirectory(): Boolean =
        hasVisibleRequest() || mutable.value.entries.values.any { it.phase.isSubmittingApproval }

    private fun prepare(request: RemoteDeviceRequest) {
        val phase = mutable.value.requestPhase(request)
        if (phase == Phase.Unavailable) return
        if (mutable.value.directoryStatus == DirectoryStatus.Initial) refreshDirectory()
        val prompt = request.callbackPrompt
        if (phase == Phase.FollowupUnconfirmed && prompt != null) {
            startFollowup(request, prompt, recheckGrant = true)
            return
        }
        if (prompt == null && phase == Phase.Initial) {
            setPhase(request, Phase.Ready)
            return
        }
        checkReceipt(request)
    }

    private fun checkReceipt(request: RemoteDeviceRequest) {
        if (request.callbackPrompt == null) return
        val phase = mutable.value.requestPhase(request)
        when (phase) {
            Phase.Checking -> {
                checkAgain.add(request)
                return
            }
            Phase.Initial,
            Phase.Ready,
            Phase.CheckFailed,
            Phase.ApprovalFailed -> Unit
            else -> return
        }
        setPhase(request, Phase.Checking)
        viewModelScope.launch {
            var resolved: Phase
            do {
                resolved =
                    try {
                        readWithBoundedRetry({ viewModelScope.isActive }) {
                            if (request !in visible.keys) return@readWithBoundedRetry phase
                            continuation.receipt(request.threadId, request.actionId)?.phase()
                                ?: if (phase == Phase.ApprovalFailed) phase else Phase.Ready
                        }
                    } catch (failure: ApiFailure) {
                        reportSessionFailure(failure)
                        Phase.CheckFailed
                    }
            } while (
                checkAgain.remove(request) &&
                    resolved != Phase.Continued &&
                    resolved != Phase.FollowupRejected &&
                    resolved != Phase.FollowupRevoked &&
                    request in visible.keys
            )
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
                            if (needsDirectory()) remoteDevices.remoteDeviceDirectory() else null
                        }
                    } catch (failure: ApiFailure) {
                        reportSessionFailure(failure)
                        null
                    }
                val readAgain = directoryInvalidated && hasVisibleRequest()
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
                if (!readAgain && refreshReceipts) refreshVisibleReceipts()
            } while (readAgain && viewModelScope.isActive)
        }
    }

    private fun refreshVisibleReceipts() {
        refreshReceipts = false
        val snapshot = mutable.value
        val now = clock.now()
        for (request in visible.keys) {
            if (
                snapshot.requestPhase(request) == Phase.CheckFailed ||
                    snapshot.directoryStatus == DirectoryStatus.Failed ||
                    snapshot.devices[request.deviceId]?.hasActiveAccess(request.service, now) ==
                        true
            )
                checkReceipt(request)
        }
    }

    // The grant and the result of a local approval can arrive in either order.
    // A pending directory refresh already checks all visible grants after its last read.
    private fun checkConfirmedApproval(request: RemoteDeviceRequest) {
        if (
            !refreshReceipts &&
                request in visible.keys &&
                mutable.value.phase(request, clock.now()) == Phase.Allowed
        )
            checkReceipt(request)
    }

    private fun publishDirectory(
        devices: Map<String, RemoteDeviceDirectoryDevicesItem>,
        status: DirectoryStatus,
    ) {
        val now = clock.now()
        val snapshot = mutable.value
        val resolved = buildMap {
            for ((key, entry) in snapshot.entries) {
                if (
                    entry.phase == Phase.ApprovalUnconfirmed &&
                        devices[entry.request.deviceId]?.hasActiveAccess(
                            entry.request.service,
                            now,
                        ) == true
                ) {
                    put(key, entry.copy(phase = Phase.Ready))
                }
            }
        }
        mutable.value =
            snapshot.copy(
                devices = devices,
                directoryStatus = status,
                entries = if (resolved.isEmpty()) snapshot.entries else snapshot.entries + resolved,
            )
        for ((key, entry) in resolved) {
            pruneInactive(key)
            checkConfirmedApproval(entry.request)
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
                .mapNotNull { snapshot.devices[it.deviceId]?.activeExpiry(it.service) }
                .filter { it > now }
                .minOrNull() ?: return
        expiry = viewModelScope.launch {
            delay(deadline - now)
            expiry = null
            val elapsed = clock.now()
            val state = mutable.value
            val devices =
                state.devices.mapValues { (_, device) -> device.withExpiredGrantsCleared(elapsed) }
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
        startFollowup(request, prompt, recheckGrant = true)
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
                snapshot.devices[request.deviceId]?.isAvailableFor(request.service) != true ||
                snapshot.directoryStatus != DirectoryStatus.Ready
        )
            return
        val prompt = request.callbackPrompt
        setPhase(request, Phase.CheckingBeforeApproval)
        val actionId = request.actionId.takeIf { prompt != null }
        continuation.launchWithReceipt(viewModelScope, request.threadId, actionId) { input ->
            try {
                input?.receipt()?.let {
                    setPhase(request, it.phase())
                    return@launchWithReceipt
                }
            } catch (failure: ApiFailure) {
                setPhase(request, Phase.CheckFailed)
                reportSessionFailure(failure)
                return@launchWithReceipt
            }
            val beforeGrant = state.first { it.directoryStatus != DirectoryStatus.Loading }
            input?.capture()?.let {
                setPhase(request, it.phase())
                return@launchWithReceipt
            }
            val device = beforeGrant.devices[request.deviceId]
            if (
                beforeGrant.directoryStatus != DirectoryStatus.Ready ||
                    device?.isAvailableFor(request.service) != true
            ) {
                setPhase(request, phase)
                return@launchWithReceipt
            }
            if (device.hasActiveAccess(request.service, clock.now())) {
                if (prompt == null) setPhase(request, Phase.Ready)
                else startFollowup(request, prompt, recheckGrant = true)
                return@launchWithReceipt
            }
            setPhase(request, Phase.Approving)
            val service = request.service
            try {
                if (service != null) {
                    remoteDevices.approveRemoteDeviceService(
                        request.deviceId,
                        service,
                        request.threadId,
                    )
                    val directory = mutable.value
                    val currentDevice = directory.devices[request.deviceId]
                    if (currentDevice != null) {
                        grantRevision++
                        publishDirectory(
                            directory.devices +
                                (request.deviceId to
                                    currentDevice.withApprovedService(
                                        service,
                                        (clock.now() + 1.hours).toString(),
                                    )),
                            directory.directoryStatus,
                        )
                    }
                    if (hasVisibleRequest()) invalidateDirectory()
                } else {
                    val confirmed =
                        remoteDevices.approveRemoteConnection(request.threadId, request.deviceId)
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
                        hasVisibleRequest() &&
                            (directory.directoryStatus == DirectoryStatus.Loading ||
                                directory.devices !== beforeGrant.devices)
                    )
                        invalidateDirectory()
                }
            } catch (failure: ApiFailure) {
                if (service != null && failure is ApiFailure.Http && failure.status == 404) {
                    reconcileServiceApprovalNotFound(request, service, input)
                    return@launchWithReceipt
                }
                val failurePhase =
                    when {
                        failure is ApiFailure.Http && failure.status in setOf(400, 403, 404) ->
                            Phase.Unavailable
                        failure.canRetryUnexecutedWrite() || failure.definitivelyRejectedWrite() ->
                            Phase.ApprovalFailed
                        mutable.value.devices[request.deviceId]?.hasActiveAccess(
                            request.service,
                            clock.now(),
                        ) == true -> Phase.Ready
                        else -> Phase.ApprovalUnconfirmed
                    }
                setPhase(request, failurePhase)
                reportSessionFailure(failure)
                checkConfirmedApproval(request)
                return@launchWithReceipt
            }
            val recorded = input?.capture()
            when {
                prompt == null -> setPhase(request, Phase.Ready)
                recorded != null -> setPhase(request, recorded.phase())
                else -> startFollowup(request, prompt, recheckGrant = false)
            }
        }
    }

    private suspend fun reconcileServiceApprovalNotFound(
        request: RemoteDeviceRequest,
        service: RemoteDeviceService,
        input: ChatActionContinuation.Input?,
    ) {
        // HTTP 404 proves the service approval write did not execute, so leave Approving before
        // reconciling against the directory to avoid persisting ApprovalUnconfirmed on reauth.
        setPhase(request, Phase.CheckingBeforeApproval)
        val freshDirectory =
            try {
                readWithBoundedRetry({ viewModelScope.isActive }) {
                    remoteDevices.remoteDeviceDirectory()
                }
            } catch (readFailure: ApiFailure) {
                setPhase(request, Phase.ApprovalFailed)
                reportSessionFailure(readFailure)
                return
            }
        val freshDevices = freshDirectory.devices.associateBy { it.id }
        val freshDevice = freshDevices[request.deviceId]
        val currentStatus = mutable.value.directoryStatus
        grantRevision++
        publishDirectory(
            freshDevices,
            if (currentStatus == DirectoryStatus.Loading) currentStatus else DirectoryStatus.Ready,
        )
        if (currentStatus == DirectoryStatus.Loading && hasVisibleRequest()) {
            invalidateDirectory()
        }
        val prompt = request.callbackPrompt
        if (freshDevice?.hasActiveAccess(service, clock.now()) == true) {
            val recorded = input?.capture()
            when {
                prompt == null -> setPhase(request, Phase.Ready)
                recorded != null -> setPhase(request, recorded.phase())
                else -> startFollowup(request, prompt, recheckGrant = true)
            }
            return
        }
        if (freshDevice?.isAvailableFor(service) != true) {
            setPhase(request, Phase.Ready)
            return
        }
        setPhase(request, Phase.Unavailable)
    }

    internal fun cancel(request: RemoteDeviceRequest) {
        val phase = mutable.value.phase(request, clock.now())
        if (phase.canRequestGrant || phase == Phase.CheckFailed) {
            setPhase(request, Phase.Cancelled)
        }
    }

    private fun startFollowup(request: RemoteDeviceRequest, prompt: String, recheckGrant: Boolean) {
        setPhase(request, Phase.Continuing)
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
                setPhase(request, Phase.FollowupUnconfirmed)
                reportSessionFailure(failure)
                return
            }
        setPhase(request, delivery.phase())
        if (delivery == FollowupDelivery.Sent) onContinuationAccepted(request.threadId)
        if (delivery == FollowupDelivery.PrerequisiteLost && request in visible.keys)
            invalidateDirectory()
    }

    private fun FollowupDelivery.phase() =
        when (this) {
            FollowupDelivery.Sent -> Phase.Continued
            FollowupDelivery.Refused -> Phase.FollowupRefused
            FollowupDelivery.Rejected -> Phase.FollowupRejected
            FollowupDelivery.Revoked -> Phase.FollowupRevoked
            FollowupDelivery.Unconfirmed -> Phase.FollowupUnconfirmed
            FollowupDelivery.PrerequisiteLost -> Phase.Ready
        }

    private fun setPhase(request: RemoteDeviceRequest, phase: Phase) {
        mutable.update { it.copy(entries = it.entries + (request.key to Entry(request, phase))) }
        pruneInactive(request.key)
    }

    private fun pruneInactive(key: Pair<String, String>) {
        val snapshot = mutable.value
        val entry = snapshot.entries[key] ?: return
        if (visible.keys.any { it.key == key }) return
        val retain =
            when (entry.phase) {
                Phase.Checking,
                Phase.CheckingBeforeApproval,
                Phase.Approving,
                Phase.Continuing,
                Phase.ApprovalUnconfirmed,
                Phase.FollowupUnconfirmed -> {
                    recent.remove(key)
                    return
                }
                Phase.Allowed,
                Phase.FollowupRefused,
                Phase.FollowupRejected,
                Phase.FollowupRevoked,
                Phase.Continued,
                Phase.Cancelled,
                Phase.Unavailable -> true
                Phase.Initial,
                Phase.CheckFailed,
                Phase.Ready,
                Phase.ApprovalFailed -> false
            }
        val evicted = recent.keyToEvict(key, retain) ?: return
        mutable.value = snapshot.copy(entries = snapshot.entries - evicted)
    }

    private fun reportSessionFailure(failure: ApiFailure) {
        if (failure.isWorkspaceSessionFailure()) onSessionFailure(failure)
    }
}

private data class ResolvedServicePolicy(
    val allow: Boolean,
    val deny: Boolean,
    val expiresAt: String?,
)

private fun RemoteDeviceService.toWireService():
    RemoteDeviceDirectoryDevicesItemServicesItemService? =
    when (this) {
        RemoteDeviceService.EXEC -> RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC
        RemoteDeviceService.FS -> RemoteDeviceDirectoryDevicesItemServicesItemService.FS
        RemoteDeviceService.FORWARD -> RemoteDeviceDirectoryDevicesItemServicesItemService.FORWARD
        RemoteDeviceService.DESKTOP -> RemoteDeviceDirectoryDevicesItemServicesItemService.DESKTOP
        RemoteDeviceService.RESOURCES -> null
    }

private fun RemoteDeviceDirectoryDevicesItem.policyFor(
    service: RemoteDeviceService,
): ResolvedServicePolicy? {
    val policies = services ?: return null
    if (service == RemoteDeviceService.RESOURCES) {
        val policy = resourcePolicy ?: return null
        return ResolvedServicePolicy(
            allow = policy.action == RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW,
            deny = policy.action == RemoteDeviceDirectoryDevicesItemResourcePolicyAction.DENY,
            expiresAt = policy.expiresAt,
        )
    }
    val wireService = service.toWireService() ?: return null
    val policy = policies.find { it.service == wireService } ?: return null
    return ResolvedServicePolicy(
        allow = policy.action == RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
        deny = policy.action == RemoteDeviceDirectoryDevicesItemServicesItemAction.DENY,
        expiresAt = policy.expiresAt,
    )
}

internal fun RemoteDeviceDirectoryDevicesItem.isAvailableFor(
    service: RemoteDeviceService?,
): Boolean {
    if (services == null) return service == null
    if (service == null) return false
    val policy = policyFor(service) ?: return false
    return !policy.deny
}

private fun RemoteDeviceDirectoryDevicesItem.hasActiveAccess(
    service: RemoteDeviceService?,
    now: Instant,
): Boolean {
    if (!isAvailableFor(service)) return false
    if (services != null) {
        val policy = service?.let(::policyFor) ?: return false
        if (!policy.allow) return false
        val expiresAt = policy.expiresAt ?: return true
        return parseInstant(expiresAt)?.let { it > now } == true
    }
    if (!accessAllowed) return false
    if (accessExpiresAt == null) return true
    return activeExpiry(null)?.let { it > now } == true
}

private fun RemoteDeviceDirectoryDevicesItem.activeExpiry(
    service: RemoteDeviceService?,
): Instant? {
    if (services != null) {
        val policy = service?.let(::policyFor) ?: return null
        if (!policy.allow) return null
        return policy.expiresAt?.let(::parseInstant)
    }
    if (service != null) return null
    return accessExpiresAt?.takeIf { accessAllowed }?.let(::parseInstant)
}

private fun RemoteDeviceDirectoryDevicesItem.withApprovedService(
    service: RemoteDeviceService,
    expiresAt: String,
): RemoteDeviceDirectoryDevicesItem {
    val current = services ?: return this
    if (service == RemoteDeviceService.RESOURCES) {
        val policy = resourcePolicy ?: return this
        return copy(
            resourcePolicy =
                policy.copy(
                    action = RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW,
                    expiresAt = expiresAt,
                ),
        )
    }
    val wireService = service.toWireService() ?: return this
    var updated = false
    val next = current.map { policy ->
        if (policy.service == wireService) {
            updated = true
            policy.copy(
                action = RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                expiresAt = expiresAt,
            )
        } else {
            policy
        }
    }
    return if (updated) copy(services = next) else this
}

private fun RemoteDeviceDirectoryDevicesItem.withExpiredGrantsCleared(
    elapsed: Instant,
): RemoteDeviceDirectoryDevicesItem {
    var changed = false
    val nextAccessAllowed =
        if (accessAllowed && accessExpiresAt?.let(::parseInstant)?.let { it <= elapsed } == true) {
            changed = true
            false
        } else {
            accessAllowed
        }
    val nextServices = services?.map { policy ->
        if (
            policy.action == RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW &&
                policy.expiresAt?.let(::parseInstant)?.let { it <= elapsed } == true
        ) {
            changed = true
            policy.copy(
                action = RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                expiresAt = null,
            )
        } else {
            policy
        }
    }
    val nextResourcePolicy = resourcePolicy?.let { policy ->
        if (
            services != null &&
                policy.action == RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW &&
                policy.expiresAt?.let(::parseInstant)?.let { it <= elapsed } == true
        ) {
            changed = true
            policy.copy(
                action = RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK,
                expiresAt = null,
            )
        } else {
            policy
        }
    }
    return if (changed)
        copy(
            accessAllowed = nextAccessAllowed,
            services = nextServices,
            resourcePolicy = nextResourcePolicy,
        )
    else this
}

private fun parseInstant(value: String): Instant? = runCatching { Instant.parse(value) }.getOrNull()
