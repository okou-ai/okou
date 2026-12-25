package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.OkouJson
import android.content.Context
import android.os.Build
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class AndroidNodeHostStatus {
    Idle,
    Starting,
    Connecting,
    Online,
    Offline,
    Paused,
    Stopping,
    Error,
}

sealed interface AndroidNodeHostError {
    data object QuotaReached : AndroidNodeHostError

    data class UpgradeRequired(val minimumSupportedVersion: String?) : AndroidNodeHostError

    data object Authentication : AndroidNodeHostError

    data object PermissionDenied : AndroidNodeHostError

    data object ConnectionInvalid : AndroidNodeHostError

    data object InvalidTransport : AndroidNodeHostError

    data object Network : AndroidNodeHostError

    data object Unavailable : AndroidNodeHostError
}

data class AndroidNodeHostState(
    val status: AndroidNodeHostStatus = AndroidNodeHostStatus.Idle,
    val hostId: String? = null,
    val activeSessions: Int = 0,
    val error: AndroidNodeHostError? = null,
)

data class EmbeddedHostIdentityResult(
    val handle: Long,
    val registration: AndroidHostTransportRegistration,
)

data class EmbeddedHostStartParams(
    val installationId: String,
    val nodeId: String,
    val channel: String,
    val relayUrls: List<String>,
    val relayToken: String?,
    val relayOnly: Boolean,
    val ticketKeys: List<AndroidHostTicketKey>,
)

data class EmbeddedHostStarted(
    val handle: Long,
    val registration: AndroidHostTransportRegistration,
)

sealed interface EmbeddedHostEvent {
    data object AddressChanged : EmbeddedHostEvent

    data object RefreshCredentials : EmbeddedHostEvent

    data object Ready : EmbeddedHostEvent

    data object Offline : EmbeddedHostEvent

    data object AccessChanged : EmbeddedHostEvent

    data class ActiveSessions(val count: Int) : EmbeddedHostEvent

    data class RealtimeToken(val replyId: Long) : EmbeddedHostEvent

    data class Access(val replyId: Long) : EmbeddedHostEvent

    data class TicketKeys(val replyId: Long) : EmbeddedHostEvent
}

interface EmbeddedNodeHostEngine {
    suspend fun createIdentity(installationId: String): EmbeddedHostIdentityResult

    suspend fun startHost(
        identityHandle: Long,
        params: EmbeddedHostStartParams,
    ): EmbeddedHostStarted

    suspend fun registration(
        hostHandle: Long,
        installationId: String,
    ): AndroidHostTransportRegistration

    suspend fun configureRelays(
        hostHandle: Long,
        relayUrls: List<String>,
        relayToken: String?,
    ): Boolean

    suspend fun nextEvent(hostHandle: Long): EmbeddedHostEvent?

    fun reply(hostHandle: Long, replyId: Long, payload: ByteArray?)

    fun watchNetworkChanges(hostHandle: Long): AutoCloseable

    suspend fun close(handle: Long)

    fun discard(handle: Long)
}

internal class NativeEmbeddedNodeHostEngine(private val contextProvider: () -> Context) :
    EmbeddedNodeHostEngine {
    private fun ensureInstalled() {
        NodeTransport.install(contextProvider())
    }

    override suspend fun createIdentity(installationId: String): EmbeddedHostIdentityResult {
        ensureInstalled()
        val reply = nodeCall { createHostIdentity(installationId.encodeToByteArray()) }
        return try {
            val bytes = reply.bytes ?: throw IOException("Missing host identity registration")
            EmbeddedHostIdentityResult(
                handle = reply.handle,
                registration = OkouJson.decodeFromString(bytes.decodeToString()),
            )
        } catch (error: Throwable) {
            if (reply.handle > 0L) NodeTransport.discard(reply.handle)
            throw error
        }
    }

    override suspend fun startHost(
        identityHandle: Long,
        params: EmbeddedHostStartParams,
    ): EmbeddedHostStarted {
        ensureInstalled()
        val config = encodeStartHostConfig(params)
        val reply = nodeCall { startHost(identityHandle, config) }
        return try {
            val bytes = reply.bytes ?: throw IOException("Missing initial host registration")
            EmbeddedHostStarted(
                handle = reply.handle,
                registration = OkouJson.decodeFromString(bytes.decodeToString()),
            )
        } catch (error: Throwable) {
            if (reply.handle > 0L) NodeTransport.discard(reply.handle)
            throw error
        }
    }

    override suspend fun registration(
        hostHandle: Long,
        installationId: String,
    ): AndroidHostTransportRegistration {
        val reply = nodeCall { hostRegistration(hostHandle, installationId.encodeToByteArray()) }
        val bytes = reply.bytes ?: throw IOException("Missing refreshed host registration")
        return OkouJson.decodeFromString(bytes.decodeToString())
    }

    override suspend fun configureRelays(
        hostHandle: Long,
        relayUrls: List<String>,
        relayToken: String?,
    ): Boolean {
        val config = encodeConfigureRelaysConfig(relayUrls, relayToken)
        val reply = nodeCall { hostConfigureRelays(hostHandle, config) }
        val bytes = reply.bytes ?: throw IOException("Missing configureRelays reply")
        return parseConfigureRelaysChanged(bytes)
    }

    override suspend fun nextEvent(hostHandle: Long): EmbeddedHostEvent? {
        val reply = nodeCall { hostNextEvent(hostHandle) }
        val bytes = reply.bytes ?: return null
        return parseHostEventJson(bytes)
    }

    override fun reply(hostHandle: Long, replyId: Long, payload: ByteArray?) {
        NodeTransport.replyToHost(hostHandle, replyId, payload)
    }

    override fun watchNetworkChanges(hostHandle: Long): AutoCloseable =
        NodeTransport.watchNetworkChanges(hostHandle)

    override suspend fun close(handle: Long) {
        closeNode(handle)
    }

    override fun discard(handle: Long) {
        NodeTransport.discard(handle)
    }
}

data class AndroidHostDeviceInfo(
    val hostName: String,
    val appVersion: String,
    val osVersion: String,
)

/**
 * Reports the last visible window leaving, excluding rotation and in-app activity switches. The
 * workspace stops sessions that have no active foreground service.
 */
class AppHostVisibilityTracker {
    private var visibleWindows = 0
    private val listeners = linkedSetOf<() -> Unit>()

    @Synchronized
    fun attach(onBackgrounded: () -> Unit): AutoCloseable {
        listeners += onBackgrounded
        return AutoCloseable {
            synchronized(this) { listeners -= onBackgrounded }
        }
    }

    @Synchronized
    fun windowStarted() {
        visibleWindows++
    }

    fun windowStopped(changingConfigurations: Boolean) {
        val snapshot =
            synchronized(this) {
                if (visibleWindows > 0) visibleWindows--
                if (visibleWindows == 0 && !changingConfigurations) listeners.toList() else null
            }
        snapshot?.forEach { it() }
    }
}

/**
 * Lazy workspace-scoped controller for the embedded Android Node host. Creates zero native handles,
 * files, endpoints, or network requests until [start] is explicitly invoked.
 */
class AndroidNodeHostController(
    private val api: AndroidNodeHostApi,
    private val engine: EmbeddedNodeHostEngine,
    private val identityStore: AndroidHostIdentityStore,
    private val deviceInfo: () -> AndroidHostDeviceInfo,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private data class ActiveHost(
        val hostHandle: Long,
        val hostId: String,
        val connectionGeneration: Long,
        val installationId: String,
        val deviceInfo: AndroidHostDeviceInfo,
        val networkWatcher: AutoCloseable,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lifecycleMutex = Mutex()
    private val stateLock = Any()
    private val mutableState = MutableStateFlow(AndroidNodeHostState())
    val state: StateFlow<AndroidNodeHostState> = mutableState.asStateFlow()

    private var closed = false
    private var generation = 0L
    private var terminatingGeneration = 0L
    private val activeHost = AtomicReference<ActiveHost?>(null)
    private val pendingIdentityHandle = AtomicLong(0L)
    @Volatile private var lastKnownHostId: String? = null
    private var sessionJob: Job? = null

    /** Timers and notification ownership end with the same workspace as the native host. */
    internal fun launchControl(block: suspend () -> Unit): Job =
        scope.launch(Dispatchers.Main.immediate) { block() }

    /**
     * Look up a saved link when Computers opens, without allocating an installation or endpoint.
     */
    internal suspend fun restoreLink() {
        lifecycleMutex.withLock {
            if (mutableState.value.status != AndroidNodeHostStatus.Idle || lastKnownHostId != null)
                return
            val id = withContext(dispatcher) { identityStore.read()?.hostId } ?: return
            synchronized(stateLock) {
                if (closed) return
                lastKnownHostId = id
                mutableState.value = AndroidNodeHostState(hostId = id)
            }
        }
    }

    suspend fun start(relayOnly: Boolean = false) {
        lifecycleMutex.withLock {
            val currentGeneration =
                synchronized(stateLock) {
                    if (closed || isSessionActive(mutableState.value.status)) return
                    generation += 1
                    mutableState.value =
                        AndroidNodeHostState(
                            status = AndroidNodeHostStatus.Starting,
                            hostId = lastKnownHostId,
                            activeSessions = 0,
                            error = null,
                        )
                    generation
                }
            sessionJob = scope.launch {
                runSession(currentGeneration = currentGeneration, relayOnly = relayOnly)
            }
        }
    }

    suspend fun pause() {
        stopInternal(
            targetStatus = AndroidNodeHostStatus.Paused,
            error = null,
            onlyWhenActive = true,
        )
    }

    suspend fun stop() {
        stopInternal(targetStatus = AndroidNodeHostStatus.Idle, error = null)
    }

    /**
     * Non-blocking entry for Activity visibility callbacks; no-op when host is idle, paused, or in
     * a terminal error state.
     */
    fun requestBackgroundStop() {
        val status =
            synchronized(stateLock) {
                if (closed) return
                mutableState.value.status
            }
        if (!isSessionActive(status) && status != AndroidNodeHostStatus.Stopping) return
        scope.launch { onAppBackgrounded() }
    }

    suspend fun onAppBackgrounded() {
        stopInternal(
            targetStatus = AndroidNodeHostStatus.Idle,
            error = null,
            onlyWhenActive = true,
        )
    }

    suspend fun unlink() {
        lifecycleMutex.withLock {
            val stoppingHostId = activeHost.get()?.hostId ?: lastKnownHostId
            val retired =
                synchronized(stateLock) {
                    if (closed) return
                    generation += 1
                    mutableState.value =
                        AndroidNodeHostState(
                            status = AndroidNodeHostStatus.Stopping,
                            hostId = stoppingHostId,
                            activeSessions = 0,
                            error = null,
                        )
                    generation
                }
            val job = detachSessionJobLocked()
            val prevHost = detachActiveHost()
            val prevIdentity = takePendingIdentity()
            var finalized = false
            try {
                withContext(NonCancellable) {
                    if (prevIdentity != 0L) engine.close(prevIdentity)
                    if (prevHost != null) engine.close(prevHost.hostHandle)
                    job?.join()
                }
                if (!isCurrent(retired)) return
                val hostId =
                    prevHost?.hostId
                        ?: lastKnownHostId
                        ?: try {
                            withContext(dispatcher) { identityStore.read()?.hostId }
                        } catch (_: CorruptAndroidHostIdentityException) {
                            // Corrupt local identity has no recoverable hostId; let explicit
                            // unlink clear the broken file so the user can re-link.
                            null
                        } catch (error: IOException) {
                            publishStateIfCurrent(
                                retired,
                                AndroidNodeHostState(
                                    status = AndroidNodeHostStatus.Error,
                                    hostId = null,
                                    activeSessions = 0,
                                    error = mapError(error),
                                ),
                            )
                            finalized = true
                            return
                        }
                if (!isCurrent(retired)) return
                if (hostId != null) {
                    try {
                        api.deleteHost(hostId)
                    } catch (error: ApiFailure.Http) {
                        if (error.status != 404) {
                            publishStateIfCurrent(
                                retired,
                                AndroidNodeHostState(
                                    status = AndroidNodeHostStatus.Error,
                                    hostId = hostId,
                                    activeSessions = 0,
                                    error = mapError(error),
                                ),
                            )
                            finalized = true
                            return
                        }
                    } catch (error: ApiFailure) {
                        publishStateIfCurrent(
                            retired,
                            AndroidNodeHostState(
                                status = AndroidNodeHostStatus.Error,
                                hostId = hostId,
                                activeSessions = 0,
                                error = mapError(error),
                            ),
                        )
                        finalized = true
                        return
                    } catch (error: IllegalStateException) {
                        // CanonicalWorkspaceSession.close() closes ApiTransport concurrently.
                        if (!isCurrent(retired)) return
                        throw error
                    }
                }
                if (!isCurrent(retired)) return
                withContext(NonCancellable + dispatcher) {
                    lastKnownHostId = null
                    try {
                        identityStore.clear()
                    } catch (error: IOException) {
                        publishStateIfCurrent(
                            retired,
                            AndroidNodeHostState(
                                status = AndroidNodeHostStatus.Error,
                                hostId = null,
                                activeSessions = 0,
                                error = mapError(error),
                            ),
                        )
                        finalized = true
                        return@withContext
                    }
                    publishStateIfCurrent(
                        retired,
                        AndroidNodeHostState(status = AndroidNodeHostStatus.Idle),
                    )
                    finalized = true
                }
            } finally {
                if (!finalized) {
                    publishStateIfCurrent(
                        retired,
                        AndroidNodeHostState(
                            status = AndroidNodeHostStatus.Idle,
                            hostId = prevHost?.hostId ?: lastKnownHostId,
                            activeSessions = 0,
                            error = null,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Safe to call synchronously on Main during sign-out or workspace switch. Immediately retires
     * the active generation, cancels coroutines, and schedules local Rust shutdown without blocking
     * the caller.
     */
    fun close() {
        val closedNow =
            synchronized(stateLock) {
                if (closed) return@synchronized false
                closed = true
                generation += 1
                mutableState.value = AndroidNodeHostState(status = AndroidNodeHostStatus.Idle)
                true
            }
        if (!closedNow) return
        val host = detachActiveHost()
        val identity = takePendingIdentity()
        if (identity != 0L) engine.discard(identity)
        if (host != null) engine.discard(host.hostHandle)
        lastKnownHostId = null
        scope.cancel()
    }

    private suspend fun stopInternal(
        targetStatus: AndroidNodeHostStatus,
        error: AndroidNodeHostError?,
        onlyWhenActive: Boolean = false,
    ) {
        val removed = lifecycleMutex.withLock {
            val stoppingHostId = activeHost.get()?.hostId ?: lastKnownHostId
            val retired =
                synchronized(stateLock) {
                    if (closed) return
                    if (onlyWhenActive && !isSessionActive(mutableState.value.status)) return
                    generation += 1
                    mutableState.value =
                        AndroidNodeHostState(
                            status = AndroidNodeHostStatus.Stopping,
                            hostId = stoppingHostId,
                            activeSessions = 0,
                            error = error,
                        )
                    generation
                }
            val job = detachSessionJobLocked()
            val prevHost = detachActiveHost()
            val prevIdentity = takePendingIdentity()
            withContext(NonCancellable) {
                // Local stop MUST finish before server notification; a failed network call
                // can never extend local access.
                if (prevIdentity != 0L) engine.close(prevIdentity)
                if (prevHost != null) engine.close(prevHost.hostHandle)
                job?.join()
                publishStateIfCurrent(
                    retired,
                    AndroidNodeHostState(
                        status = targetStatus,
                        hostId = prevHost?.hostId ?: lastKnownHostId,
                        activeSessions = 0,
                        error = error,
                    ),
                )
                prevHost?.takeIf { isCurrent(retired) }
            }
        }
        if (removed != null) {
            withContext(NonCancellable) {
                bestEffortUnregister(removed.hostId, removed.connectionGeneration)
            }
        }
    }

    private suspend fun runSession(currentGeneration: Long, relayOnly: Boolean) {
        var ownedIdentityHandle = 0L
        var pendingUnregister: Pair<String, Long>? = null
        try {
            val stored = withContext(dispatcher) { identityStore.getOrCreateInstallationId() }
            if (stored.hostId != null && lastKnownHostId == null) {
                lastKnownHostId = stored.hostId
            }
            if (!isCurrent(currentGeneration)) return

            val info = deviceInfo()
            val ticketKeys = api.fetchTicketKeys()
            if (!isCurrent(currentGeneration)) return

            val identity = engine.createIdentity(stored.installationId)
            ownedIdentityHandle = identity.handle
            pendingIdentityHandle.set(ownedIdentityHandle)
            if (!isCurrent(currentGeneration)) return

            val registered =
                api.register(
                    installationId = stored.installationId,
                    hostName = info.hostName,
                    appVersion = info.appVersion,
                    osVersion = info.osVersion,
                    transport = identity.registration,
                )
            pendingUnregister = registered.hostId to registered.connectionGeneration
            // Registration has consumed a slot even if Stop won the race. Stop and Unlink
            // join this job before publishing or clearing the link. Neither can revive it.
            withContext(NonCancellable + dispatcher) {
                synchronized(stateLock) {
                    if (closed) return@withContext
                    lastKnownHostId = registered.hostId
                }
                identityStore.updateHostId(stored.installationId, registered.hostId)
            }
            if (!isCurrent(currentGeneration)) return

            // Atomically claim only this generation's identity handle before moving it into Rust.
            val claimed = pendingIdentityHandle.compareAndSet(ownedIdentityHandle, 0L)
            val identityToConsume = if (claimed) ownedIdentityHandle else 0L
            ownedIdentityHandle = 0L
            if (identityToConsume == 0L || !isCurrent(currentGeneration)) {
                if (identityToConsume != 0L) {
                    withContext(NonCancellable) { engine.close(identityToConsume) }
                }
                return
            }
            val started =
                try {
                    engine.startHost(
                        identityHandle = identityToConsume,
                        params =
                            EmbeddedHostStartParams(
                                installationId = stored.installationId,
                                nodeId = registered.hostId,
                                channel = registered.v3Channel,
                                relayUrls = registered.relayUrls,
                                relayToken = registered.relayToken,
                                relayOnly = relayOnly,
                                ticketKeys = ticketKeys,
                            ),
                    )
                } catch (error: Throwable) {
                    withContext(NonCancellable) {
                        // Safe no-op in Rust if take_host_identity already consumed the handle;
                        // frees it if startHost was cancelled before Rust ran.
                        engine.close(identityToConsume)
                    }
                    throw error
                }

            if (!isCurrent(currentGeneration)) {
                withContext(NonCancellable) { engine.close(started.handle) }
                return
            }

            val watcher =
                try {
                    engine.watchNetworkChanges(started.handle)
                } catch (error: Throwable) {
                    withContext(NonCancellable) { engine.close(started.handle) }
                    throw error
                }
            val host =
                ActiveHost(
                    hostHandle = started.handle,
                    hostId = registered.hostId,
                    connectionGeneration = registered.connectionGeneration,
                    installationId = stored.installationId,
                    deviceInfo = info,
                    networkWatcher = watcher,
                )
            activeHost.set(host)
            val published =
                publishStateIfCurrent(
                    currentGeneration,
                    AndroidNodeHostState(
                        status = AndroidNodeHostStatus.Connecting,
                        hostId = host.hostId,
                        activeSessions = 0,
                        error = null,
                    ),
                )
            if (!published) {
                val retiredHost = detachActiveHost()
                if (retiredHost != null) {
                    withContext(NonCancellable) { engine.close(retiredHost.hostHandle) }
                } else {
                    pendingUnregister = null
                }
                return
            }
            pendingUnregister = null

            // Enter the event loop immediately so Rust's Ably realtime-token request is answered
            // concurrently with the initial bound-route state sync.
            driveEventLoop(
                currentGeneration = currentGeneration,
                host = host,
                initialRegistration = started.registration,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!isSessionRunning(currentGeneration)) return
            requestSessionTermination(currentGeneration, mapError(error))
        } finally {
            val identityToClose =
                if (
                    ownedIdentityHandle != 0L &&
                        pendingIdentityHandle.compareAndSet(ownedIdentityHandle, 0L)
                ) {
                    ownedIdentityHandle
                } else {
                    0L
                }
            val unregisterTarget = pendingUnregister
            if (identityToClose != 0L || unregisterTarget != null) {
                withContext(NonCancellable) {
                    if (identityToClose != 0L) engine.close(identityToClose)
                    if (unregisterTarget != null) {
                        bestEffortUnregister(unregisterTarget.first, unregisterTarget.second)
                    }
                }
            }
        }
    }

    private suspend fun driveEventLoop(
        currentGeneration: Long,
        host: ActiveHost,
        initialRegistration: AndroidHostTransportRegistration,
    ) {
        coroutineScope {
            val desiredSync = AtomicLong(1L)
            val syncedVersion = AtomicLong(0L)
            val syncTrigger = Channel<Unit>(Channel.CONFLATED)
            val syncWorker = launch {
                var pendingInitial: AndroidHostTransportRegistration? = initialRegistration
                while (currentCoroutineContext().isActive && isSessionRunning(currentGeneration)) {
                    var attempt = 0
                    while (
                        currentCoroutineContext().isActive &&
                            isSessionRunning(currentGeneration) &&
                            syncedVersion.get() < desiredSync.get()
                    ) {
                        val targetVersion = desiredSync.get()
                        val initial = pendingInitial
                        pendingInitial = null
                        val synced =
                            synchronizeStateOnce(
                                currentGeneration = currentGeneration,
                                host = host,
                                initialRegistration = initial,
                            )
                        if (synced) {
                            syncedVersion.set(targetVersion)
                            attempt = 0
                            continue
                        }
                        if (!isSessionRunning(currentGeneration)) return@launch
                        if (desiredSync.get() != targetVersion) {
                            attempt = 0
                            continue
                        }
                        if (attempt >= SYNC_RETRY_DELAYS_MS.size) break
                        val delayMs = SYNC_RETRY_DELAYS_MS[attempt++]
                        val wake = withTimeoutOrNull(delayMs) { syncTrigger.receiveCatching() }
                        if (wake != null && wake.isClosed) return@launch
                        if (desiredSync.get() != targetVersion) {
                            attempt = 0
                        }
                    }
                    if (!isSessionRunning(currentGeneration)) break
                    if (syncTrigger.receiveCatching().isClosed) break
                }
            }
            try {
                while (currentCoroutineContext().isActive && isSessionRunning(currentGeneration)) {
                    val event = engine.nextEvent(host.hostHandle)
                    if (event == null) {
                        if (isSessionRunning(currentGeneration)) {
                            requestSessionTermination(
                                currentGeneration,
                                AndroidNodeHostError.Network,
                            )
                        }
                        break
                    }
                    if (!isSessionRunning(currentGeneration)) break
                    when (event) {
                        EmbeddedHostEvent.Ready -> {
                            updateStateIfCurrent(currentGeneration) {
                                it.copy(status = AndroidNodeHostStatus.Online, error = null)
                            }
                            if (syncedVersion.get() < desiredSync.get()) {
                                syncTrigger.trySend(Unit)
                            }
                        }
                        EmbeddedHostEvent.Offline -> {
                            updateStateIfCurrent(currentGeneration) {
                                it.copy(status = AndroidNodeHostStatus.Offline)
                            }
                        }
                        EmbeddedHostEvent.AccessChanged -> {
                            // Rust v3_presence requests fresh access versions on demand via Access
                            // event.
                        }
                        is EmbeddedHostEvent.ActiveSessions -> {
                            updateStateIfCurrent(currentGeneration) {
                                it.copy(activeSessions = event.count)
                            }
                        }
                        EmbeddedHostEvent.AddressChanged,
                        EmbeddedHostEvent.RefreshCredentials -> {
                            desiredSync.incrementAndGet()
                            syncTrigger.trySend(Unit)
                        }
                        is EmbeddedHostEvent.RealtimeToken -> {
                            launch { handleRealtimeToken(currentGeneration, host, event.replyId) }
                        }
                        is EmbeddedHostEvent.Access -> {
                            launch { handleV3Access(currentGeneration, host, event.replyId) }
                        }
                        is EmbeddedHostEvent.TicketKeys -> {
                            launch { handleTicketKeys(currentGeneration, host, event.replyId) }
                        }
                    }
                }
            } finally {
                syncTrigger.close()
                syncWorker.cancel()
            }
        }
    }

    private suspend fun synchronizeStateOnce(
        currentGeneration: Long,
        host: ActiveHost,
        initialRegistration: AndroidHostTransportRegistration?,
    ): Boolean {
        try {
            val transport =
                initialRegistration ?: engine.registration(host.hostHandle, host.installationId)
            if (!isSessionRunning(currentGeneration)) return true
            val synced =
                api.syncState(
                    hostId = host.hostId,
                    connectionGeneration = host.connectionGeneration,
                    installationId = host.installationId,
                    hostName = host.deviceInfo.hostName,
                    appVersion = host.deviceInfo.appVersion,
                    osVersion = host.deviceInfo.osVersion,
                    transport = transport,
                )
            if (!isSessionRunning(currentGeneration)) return true
            if (synced.relayUrls.isNotEmpty()) {
                val changed =
                    engine.configureRelays(host.hostHandle, synced.relayUrls, synced.relayToken)
                if (changed && isSessionRunning(currentGeneration)) {
                    val refreshed = engine.registration(host.hostHandle, host.installationId)
                    if (!isSessionRunning(currentGeneration)) return true
                    api.syncState(
                        hostId = host.hostId,
                        connectionGeneration = host.connectionGeneration,
                        installationId = host.installationId,
                        hostName = host.deviceInfo.hostName,
                        appVersion = host.deviceInfo.appVersion,
                        osVersion = host.deviceInfo.osVersion,
                        transport = refreshed,
                    )
                }
            }
            return true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!isSessionRunning(currentGeneration)) return true
            if (isTerminalAuthorityFailure(error)) {
                requestSessionTermination(currentGeneration, mapError(error))
                return true
            }
            return false
        }
    }

    private suspend fun handleRealtimeToken(
        currentGeneration: Long,
        host: ActiveHost,
        replyId: Long,
    ) {
        var replied = false
        try {
            val payload = api.realtimeToken(host.hostId, host.connectionGeneration)
            if (isSessionRunning(currentGeneration)) {
                engine.reply(host.hostHandle, replyId, payload)
                replied = true
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (isCurrent(currentGeneration)) {
                if (isTerminalAuthorityFailure(error)) {
                    requestSessionTermination(currentGeneration, mapError(error))
                }
                engine.reply(host.hostHandle, replyId, null)
                replied = true
            }
        } finally {
            if (!replied && isCurrent(currentGeneration)) {
                engine.reply(host.hostHandle, replyId, null)
            }
        }
    }

    private suspend fun handleV3Access(currentGeneration: Long, host: ActiveHost, replyId: Long) {
        var replied = false
        try {
            val payload = api.v3Access(host.hostId, host.connectionGeneration)
            if (isSessionRunning(currentGeneration)) {
                engine.reply(host.hostHandle, replyId, payload)
                replied = true
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (isCurrent(currentGeneration)) {
                if (isTerminalAuthorityFailure(error)) {
                    requestSessionTermination(currentGeneration, mapError(error))
                }
                engine.reply(host.hostHandle, replyId, null)
                replied = true
            }
        } finally {
            if (!replied && isCurrent(currentGeneration)) {
                engine.reply(host.hostHandle, replyId, null)
            }
        }
    }

    private suspend fun handleTicketKeys(currentGeneration: Long, host: ActiveHost, replyId: Long) {
        var replied = false
        try {
            val keys = api.fetchTicketKeys()
            if (isSessionRunning(currentGeneration)) {
                engine.reply(host.hostHandle, replyId, encodeTicketKeysForRust(keys))
                replied = true
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (isCurrent(currentGeneration)) {
                if (isTerminalAuthorityFailure(error)) {
                    requestSessionTermination(currentGeneration, mapError(error))
                }
                engine.reply(host.hostHandle, replyId, null)
                replied = true
            }
        } finally {
            if (!replied && isCurrent(currentGeneration)) {
                engine.reply(host.hostHandle, replyId, null)
            }
        }
    }

    private fun requestSessionTermination(
        expectedGeneration: Long,
        error: AndroidNodeHostError,
    ) {
        val shouldLaunch =
            synchronized(stateLock) {
                if (
                    closed ||
                        generation != expectedGeneration ||
                        terminatingGeneration == expectedGeneration
                ) {
                    return@synchronized false
                }
                terminatingGeneration = expectedGeneration
                true
            }
        if (!shouldLaunch) return
        scope.launch { terminateFromSession(expectedGeneration, error) }
    }

    private suspend fun terminateFromSession(
        expectedGeneration: Long,
        error: AndroidNodeHostError,
    ) {
        withContext(NonCancellable) {
            var hostToUnregister: ActiveHost? = null
            lifecycleMutex.withLock {
                val retired =
                    synchronized(stateLock) {
                        if (closed || generation != expectedGeneration) return@withLock
                        generation += 1
                        generation
                    }
                val existingJob = detachSessionJobLocked()
                val hostToClose = detachActiveHost()
                val identityToClose = takePendingIdentity()
                if (identityToClose != 0L) engine.close(identityToClose)
                if (hostToClose != null) engine.close(hostToClose.hostHandle)
                existingJob?.join()
                hostToUnregister = hostToClose
                publishStateIfCurrent(
                    retired,
                    AndroidNodeHostState(
                        status = AndroidNodeHostStatus.Error,
                        hostId = hostToClose?.hostId ?: lastKnownHostId,
                        activeSessions = 0,
                        error = error,
                    ),
                )
            }
            val unregistered = hostToUnregister
            if (unregistered != null) {
                bestEffortUnregister(unregistered.hostId, unregistered.connectionGeneration)
            }
        }
    }

    private suspend fun bestEffortUnregister(hostId: String, connectionGeneration: Long) {
        withTimeoutOrNull(UNREGISTER_TIMEOUT_MS) {
            try {
                api.unregister(hostId, connectionGeneration)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Local shutdown has already taken effect; network errors never extend access.
            }
        }
    }

    private fun detachSessionJobLocked(): Job? {
        val job = sessionJob
        sessionJob = null
        job?.cancel()
        return job
    }

    private fun isSessionActive(status: AndroidNodeHostStatus): Boolean =
        status == AndroidNodeHostStatus.Starting ||
            status == AndroidNodeHostStatus.Connecting ||
            status == AndroidNodeHostStatus.Online ||
            status == AndroidNodeHostStatus.Offline

    private fun detachActiveHost(): ActiveHost? {
        val host = activeHost.getAndSet(null)
        host?.networkWatcher?.close()
        return host
    }

    private fun takePendingIdentity(): Long = pendingIdentityHandle.getAndSet(0L)

    private fun isCurrent(expectedGeneration: Long): Boolean =
        synchronized(stateLock) { !closed && generation == expectedGeneration }

    private fun isSessionRunning(expectedGeneration: Long): Boolean =
        synchronized(stateLock) {
            !closed &&
                generation == expectedGeneration &&
                terminatingGeneration != expectedGeneration
        }

    private fun publishStateIfCurrent(
        expectedGeneration: Long,
        next: AndroidNodeHostState,
    ): Boolean =
        synchronized(stateLock) {
            if (closed || generation != expectedGeneration) return@synchronized false
            mutableState.value = next
            true
        }

    private fun updateStateIfCurrent(
        expectedGeneration: Long,
        transform: (AndroidNodeHostState) -> AndroidNodeHostState,
    ) {
        synchronized(stateLock) {
            if (
                closed ||
                    generation != expectedGeneration ||
                    terminatingGeneration == expectedGeneration
            ) {
                return
            }
            mutableState.value = transform(mutableState.value)
        }
    }

    private fun isTerminalAuthorityFailure(error: Throwable): Boolean =
        when (error) {
            is ApiFailure.UpdateRequired,
            is ApiFailure.Unauthenticated -> true
            is ApiFailure.Http ->
                error.status in setOf(401, 403, 409, 426) &&
                    error.code != INVALID_IROH_TRANSPORT_CODE
            else -> false
        }

    private fun mapError(error: Throwable): AndroidNodeHostError =
        when (error) {
            is ApiFailure.UpdateRequired ->
                AndroidNodeHostError.UpgradeRequired(error.requirement.minimumSupportedVersion)
            is ApiFailure.Unauthenticated -> AndroidNodeHostError.Authentication
            is ApiFailure.Http ->
                when (error.status) {
                    401 -> AndroidNodeHostError.Authentication
                    403 ->
                        when (error.code) {
                            COMPUTER_LIMIT_REACHED_CODE -> AndroidNodeHostError.QuotaReached
                            INVALID_IROH_TRANSPORT_CODE -> AndroidNodeHostError.InvalidTransport
                            else -> AndroidNodeHostError.PermissionDenied
                        }
                    404 -> AndroidNodeHostError.Unavailable
                    409 -> AndroidNodeHostError.ConnectionInvalid
                    426 -> AndroidNodeHostError.UpgradeRequired(null)
                    else -> AndroidNodeHostError.Network
                }
            else -> AndroidNodeHostError.Network
        }

    companion object {
        private const val UNREGISTER_TIMEOUT_MS = 5_000L
        private val SYNC_RETRY_DELAYS_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L)
        private const val COMPUTER_LIMIT_REACHED_CODE = "COMPUTER_LIMIT_REACHED"
        private const val INVALID_IROH_TRANSPORT_CODE = "INVALID_IROH_TRANSPORT"

        fun create(
            contextProvider: () -> Context,
            transport: ApiTransport,
            workspaceStorageKey: String,
            dispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): AndroidNodeHostController =
            AndroidNodeHostController(
                api = CanonicalAndroidNodeHostApi(transport),
                engine = NativeEmbeddedNodeHostEngine(contextProvider),
                identityStore =
                    FileAndroidHostIdentityStore(
                        directoryProvider = {
                            File(contextProvider().noBackupFilesDir, "android-node-host")
                        },
                        workspaceStorageKey = workspaceStorageKey,
                    ),
                deviceInfo = {
                    val model =
                        Build.MODEL?.trim()?.takeIf { it.isNotEmpty() }?.take(253) ?: "Android"
                    val release = Build.VERSION.RELEASE?.trim()?.takeIf { it.isNotEmpty() } ?: ""
                    val osVersion =
                        (if (release.isNotEmpty()) "Android $release" else "Android").take(128)
                    AndroidHostDeviceInfo(
                        hostName = model,
                        appVersion = transport.version,
                        osVersion = osVersion,
                    )
                },
                dispatcher = dispatcher,
            )
    }
}
