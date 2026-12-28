package ai.okou.android.push

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.NativeSession
import android.util.Log
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface PushRegistrationState {
    data object Idle : PushRegistrationState

    data object PermissionDenied : PushRegistrationState

    data object Unavailable : PushRegistrationState

    data class Registered(val installationId: String, val revision: Long) : PushRegistrationState

    data object TransientFailure : PushRegistrationState
}

/**
 * Application-owned coordinator for FCM token registration, OS permission reconciliation, and
 * session-fenced Sign Out teardown.
 */
class AndroidPushRegistrar(
    private val authentication: Authentication,
    private val updatesRequired: StateFlow<Boolean?>,
    private val store: AndroidPushStore,
    private val service: AndroidPushService,
    private val tokenProvider: PushTokenProvider,
    private val apiOrigin: String,
    private val applicationId: PushApplicationId?,
    private val notificationsEnabled: () -> Boolean,
    private val ensureChannel: () -> Unit,
    private val scope: CoroutineScope,
    private val signOutTimeoutMillis: Long = 5_000L,
    private val authWaitTimeoutMillis: Long = 5_000L,
    private val diagnostics: PushDiagnostics? = null,
) {
    private val started = AtomicBoolean(false)
    private val operationMutex = Mutex()
    private val jobLock = Any()
    private var syncJob: Job? = null
    private var resyncRequested = false
    private var signingOutSession: Pair<String, String>? = null
    private val latestToken = AtomicReference<String?>(null)

    private val mutableState = MutableStateFlow<PushRegistrationState>(PushRegistrationState.Idle)
    val state: StateFlow<PushRegistrationState> = mutableState.asStateFlow()

    private val mutablePermissionPrompted = MutableStateFlow(false)
    val permissionPrompted: StateFlow<Boolean> = mutablePermissionPrompted.asStateFlow()
    private val permissionAction = Mutex()

    private val mutablePushAvailable = MutableStateFlow(applicationId != null)
    val pushAvailable: StateFlow<Boolean> = mutablePushAvailable.asStateFlow()

    fun notificationsEnabledNow(): Boolean = notificationsEnabled()

    suspend fun isPushAvailable(): Boolean {
        if (applicationId == null || mutableState.value is PushRegistrationState.Unavailable) {
            mutablePushAvailable.value = false
            return false
        }
        val available = tokenProvider.isAvailable()
        mutablePushAvailable.value = available
        return available
    }

    suspend fun hasPromptedPermission(): Boolean = permissionAction.withLock {
        readPermissionPrompted()
    }

    private suspend fun readPermissionPrompted(): Boolean =
        mutablePermissionPrompted.value ||
            store.hasPromptedPermission().also { prompted ->
                if (prompted) mutablePermissionPrompted.value = true
            }

    suspend fun requestPermission(
        userInitiated: Boolean,
        launchIfEligible: (previouslyPrompted: Boolean) -> Boolean,
    ): Boolean = permissionAction.withLock {
        if (readPermissionPrompted()) return@withLock userInitiated && launchIfEligible(true)
        val caller = currentCoroutineContext()
        // Recording and presenting are separate operations. Release the reservation if the
        // Activity stopped while DataStore was writing, including when its caller was
        // cancelled.
        withContext(NonCancellable) {
            val reserved = store.setPermissionPrompted(true)
            if (!reserved && !userInitiated) return@withContext false
            var launched = false
            try {
                launched =
                    caller.isActive && launchIfEligible(!reserved && readPermissionPrompted())
                launched
            } finally {
                if (launched) mutablePermissionPrompted.value = true
                else if (reserved) store.setPermissionPrompted(false)
            }
        }
    }

    fun onPermissionResult() {
        requestSync(cancelInFlight = false)
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            authentication.pushSessions(updatesRequired).collect { (_, required) ->
                if (required == false) requestSync(cancelInFlight = true) else cancelPendingSync()
            }
        }
    }

    fun onForeground() {
        requestSync(cancelInFlight = false)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun onNewToken(token: String) {
        if (token.isBlank() || updatesRequired.value == true) return
        latestToken.set(token)
        // FCM keeps the process alive for this callback. Wait here so restoring the session
        // cannot cancel the wait by replacing the registration worker.
        withTimeoutOrNull(authWaitTimeoutMillis) {
            updatesRequired
                .filterNotNull()
                .mapLatest { required -> if (required) null else authentication.awaitInitialized() }
                .first()
        }
        var worker = requestSync(cancelInFlight = true)
        while (worker != null) {
            worker.join()
            if (!worker.isCancelled) return
            worker = synchronized(jobLock) { syncJob?.takeIf { it.isActive } }
        }
    }

    private fun cancelPendingSync(signingOut: NativeSession? = null) {
        val previous =
            synchronized(jobLock) {
                if (signingOut != null)
                    signingOutSession = signingOut.userId to signingOut.sessionId
                resyncRequested = false
                syncJob.also { syncJob = null }
            }
        previous?.cancel()
    }

    /**
     * Best-effort bounded unregister fenced ahead of [Authentication.signOut]. Cancels any
     * in-flight registration sync so the incremented [revision] cannot be overtaken by an earlier
     * POST, while never trapping offline users from signing out.
     */
    suspend fun unregisterForSignOut(session: NativeSession) {
        cancelPendingSync(signingOut = session)
        withTimeoutOrNull(signOutTimeoutMillis) {
            operationMutex.withLock {
                if (unregisterIfBound(session)) mutableState.value = PushRegistrationState.Idle
            }
        }
    }

    fun onSignOutAborted(session: NativeSession) {
        val cleared =
            synchronized(jobLock) {
                if (signingOutSession == (session.userId to session.sessionId)) {
                    signingOutSession = null
                    true
                } else {
                    false
                }
            }
        if (cleared) requestSync(cancelInFlight = false)
    }

    private fun requestSync(cancelInFlight: Boolean): Job? {
        val previous: Job?
        val active: Job
        synchronized(jobLock) {
            if (updatesRequired.value != false) return null
            val current = syncJob
            if (!cancelInFlight && current?.isActive == true) {
                resyncRequested = true
                return current
            }
            resyncRequested = false
            previous = current
            active = createSyncLoop()
            syncJob = active
            active.start()
        }
        previous?.cancel()
        return active
    }

    private fun createSyncLoop(): Job {
        lateinit var launched: Job
        launched =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    while (true) {
                        syncNow()
                        val repeat =
                            synchronized(jobLock) {
                                if (syncJob !== launched) {
                                    false
                                } else if (resyncRequested) {
                                    resyncRequested = false
                                    true
                                } else {
                                    syncJob = null
                                    false
                                }
                            }
                        if (!repeat) break
                    }
                } finally {
                    synchronized(jobLock) {
                        if (syncJob === launched) {
                            syncJob = null
                            resyncRequested = false
                        }
                    }
                }
            }
        return launched
    }

    suspend fun syncNow() {
        operationMutex.withLock {
            if (updatesRequired.value != false) return
            // Read the live auth snapshot after acquiring the mutex so a queued sync cannot act on
            // a session that already signed out or switched accounts.
            val snapshot = authentication.state.value
            val snapshotKey = snapshot.pushSessionKey()
            if (!snapshot.initialized || snapshot.failed) return
            val session = snapshot.session
            val activeTarget = session?.let { it.userId to it.sessionId }
            val fencedForSignOut =
                synchronized(jobLock) {
                    if (signingOutSession != null && signingOutSession != activeTarget) {
                        signingOutSession = null
                    }
                    activeTarget != null && signingOutSession == activeTarget
                }
            if (fencedForSignOut) return
            if (session == null || !snapshot.complete || !session.active) {
                store.clearBindingsOutsideSession(apiOrigin, session?.userId, session?.sessionId)
                mutableState.value = PushRegistrationState.Idle
                return
            }

            syncActiveSession(session, snapshotKey)
            if (
                updatesRequired.value == false &&
                    authentication.state.value.pushSessionKey() == snapshotKey
            ) {
                diagnostics?.recordRegistration(session, mutableState.value)
            }
        }
    }

    private suspend fun syncActiveSession(session: NativeSession, snapshotKey: PushSessionKey) {
        store.clearBindingsOutsideSession(apiOrigin, session.userId, session.sessionId)
        ensureChannel()

        val targetApplicationId = applicationId
        val available = targetApplicationId != null && tokenProvider.isAvailable()
        if (updatesRequired.value != false) return
        mutablePushAvailable.value = available
        if (targetApplicationId != null && !notificationsEnabled()) {
            val _ = unregisterIfBound(session)
            if (updatesRequired.value != false) return
            mutableState.value =
                if (available) PushRegistrationState.PermissionDenied
                else PushRegistrationState.Unavailable
            return
        }
        if (!available) {
            mutableState.value = PushRegistrationState.Unavailable
            return
        }

        val token = resolveToken() ?: return
        val record = store.read()
        if (updatesRequired.value != false) return
        val confirmed = record.confirmed
        if (
            confirmed != null &&
                record.installationId != null &&
                confirmed.revision == record.revision &&
                confirmed.apiOrigin == apiOrigin &&
                confirmed.userId == session.userId &&
                confirmed.sessionId == session.sessionId &&
                confirmed.applicationId == targetApplicationId &&
                confirmed.fcmToken == token
        ) {
            mutableState.value =
                PushRegistrationState.Registered(record.installationId, confirmed.revision)
            return
        }

        val (installationId, revision) =
            try {
                store.nextMutation(
                    AttemptedPushSession(apiOrigin, session.userId, session.sessionId),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                mutableState.value = PushRegistrationState.TransientFailure
                return
            }

        try {
            if (updatesRequired.value != false) return
            service.register(
                session,
                PushRegistrationRequest(
                    installationId = installationId,
                    revision = revision,
                    fcmToken = token,
                    applicationId = targetApplicationId,
                ),
            )
            if (updatesRequired.value != false) return
            if (authentication.state.value.pushSessionKey() != snapshotKey) {
                if (authentication.state.value.session == null) {
                    mutableState.value = PushRegistrationState.Idle
                }
                return
            }
            store.confirmRegistration(
                ConfirmedPushBinding(
                    apiOrigin = apiOrigin,
                    userId = session.userId,
                    sessionId = session.sessionId,
                    applicationId = targetApplicationId,
                    fcmToken = token,
                    revision = revision,
                ),
            )
            mutableState.value = PushRegistrationState.Registered(installationId, revision)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (updatesRequired.value != false) return
            val status = (error as? ApiFailure.Http)?.status
            when (status) {
                400 -> latestToken.compareAndSet(token, null)
                409 -> Log.w(TAG, "Push registration revision conflict")
            }
            val authorizationFailure = error.isAccessDeniedFailure()
            mutableState.value =
                if (
                    authorizationFailure &&
                        authentication.state.value.pushSessionKey() != snapshotKey
                )
                    PushRegistrationState.Idle
                else PushRegistrationState.TransientFailure
        }
    }

    private suspend fun unregisterIfBound(session: NativeSession): Boolean {
        val record = store.read()
        if (
            updatesRequired.value != false ||
                !record.hasRegistrationFor(apiOrigin, session.userId, session.sessionId)
        ) {
            return false
        }
        val (installationId, revision) =
            try {
                store.nextMutation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                return false
            }
        if (updatesRequired.value != false) return false
        try {
            service.unregister(session, PushUnregistrationRequest(installationId, revision))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiFailure.Http) {
            if (error.status != 409) return false
        } catch (_: Exception) {
            // Keep attempted/confirmed state so a later foreground sync retries DELETE.
            return false
        }
        store.clearBindingForSession(apiOrigin, session.userId, session.sessionId, revision)
        return true
    }

    private suspend fun resolveToken(): String? {
        val cached = latestToken.get()?.takeIf { it.isNotBlank() }
        if (cached != null) return cached
        return when (val result = tokenProvider.fetchToken()) {
            is PushTokenResult.Available ->
                latestToken.updateAndGet { current ->
                    current?.takeIf { it.isNotBlank() } ?: result.token
                }
            PushTokenResult.Unavailable -> {
                mutablePushAvailable.value = false
                mutableState.value = PushRegistrationState.Unavailable
                null
            }
            PushTokenResult.TransientFailure -> {
                mutableState.value = PushRegistrationState.TransientFailure
                null
            }
        }
    }

    private companion object {
        const val TAG = "AndroidPushRegistrar"
    }
}

private fun AndroidPushRecord.hasRegistrationFor(
    apiOrigin: String,
    userId: String,
    sessionId: String,
): Boolean {
    val matchesConfirmed =
        confirmed != null &&
            confirmed.apiOrigin == apiOrigin &&
            confirmed.userId == userId &&
            confirmed.sessionId == sessionId
    val matchesAttempted =
        attempted != null &&
            attempted.apiOrigin == apiOrigin &&
            attempted.userId == userId &&
            attempted.sessionId == sessionId
    return matchesConfirmed || matchesAttempted
}
