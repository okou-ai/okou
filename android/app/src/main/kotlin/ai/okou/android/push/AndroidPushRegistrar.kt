package ai.okou.android.push

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.RegisterAndroidPushRequest
import ai.okou.android.api.generated.RegisterAndroidPushRequestApplicationId
import ai.okou.android.api.generated.UnregisterAndroidPushRequest
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.NativeSession
import android.util.Log
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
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

private data class PushAuthKey(
    val initialized: Boolean,
    val failed: Boolean,
    val complete: Boolean,
    val userId: String?,
    val sessionId: String?,
    val active: Boolean,
)

private fun AuthenticationState.pushKey(): PushAuthKey =
    PushAuthKey(
        initialized = initialized,
        failed = failed,
        complete = complete,
        userId = session?.userId,
        sessionId = session?.sessionId,
        active = session?.active == true,
    )

/**
 * Application-owned coordinator for FCM token registration, OS permission reconciliation, and
 * session-fenced Sign Out teardown.
 */
class AndroidPushRegistrar
internal constructor(
    private val authentication: Authentication,
    private val store: AndroidPushStore,
    private val service: AndroidPushService,
    private val tokenProvider: PushTokenProvider,
    private val apiOrigin: String,
    private val applicationId: RegisterAndroidPushRequestApplicationId?,
    private val notificationsEnabled: () -> Boolean,
    private val ensureChannel: () -> Unit,
    private val scope: CoroutineScope,
    private val signOutTimeoutMillis: Long = 5_000L,
    private val authWaitTimeoutMillis: Long = 5_000L,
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
            authentication.state.distinctUntilChangedBy(AuthenticationState::pushKey).collect {
                requestSync(cancelInFlight = true)
            }
        }
    }

    fun onForeground() {
        requestSync(cancelInFlight = false)
    }

    suspend fun onNewToken(token: String) {
        if (token.isBlank()) return
        latestToken.set(token)
        withTimeoutOrNull(authWaitTimeoutMillis) { authentication.awaitInitialized() }
        requestSync(cancelInFlight = true).join()
    }

    /**
     * Best-effort bounded unregister fenced ahead of [Authentication.signOut]. Cancels any
     * in-flight registration sync so the incremented [revision] cannot be overtaken by an earlier
     * POST, while never trapping offline users from signing out.
     */
    suspend fun unregisterForSignOut(session: NativeSession) {
        val target = session.userId to session.sessionId
        val previous =
            synchronized(jobLock) {
                signingOutSession = target
                resyncRequested = false
                syncJob.also { syncJob = null }
            }
        previous?.cancel()
        withTimeoutOrNull(signOutTimeoutMillis) {
            operationMutex.withLock {
                val record = store.read()
                if (!record.hasRegistrationFor(apiOrigin, session.userId, session.sessionId)) {
                    return@withLock
                }
                val (installationId, revision) =
                    try {
                        store.nextMutation()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: IOException) {
                        return@withLock
                    }
                try {
                    service.unregister(
                        session,
                        UnregisterAndroidPushRequest(installationId, revision),
                    )
                    store.clearBindingForSession(
                        apiOrigin,
                        session.userId,
                        session.sessionId,
                        revision,
                    )
                    mutableState.value = PushRegistrationState.Idle
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: ApiFailure.Http) {
                    if (error.status == 409) {
                        store.clearBindingForSession(
                            apiOrigin,
                            session.userId,
                            session.sessionId,
                            revision,
                        )
                        mutableState.value = PushRegistrationState.Idle
                    }
                } catch (_: Exception) {
                    // Server-side Clerk session validation and local userId checks remain active.
                }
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

    private fun requestSync(cancelInFlight: Boolean): Job {
        val previous: Job?
        val active: Job
        synchronized(jobLock) {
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

    internal suspend fun syncNow() {
        operationMutex.withLock {
            // Read the live auth snapshot after acquiring the mutex so a queued sync cannot act on
            // a session that already signed out or switched accounts.
            val snapshot = authentication.state.value
            val snapshotKey = snapshot.pushKey()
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

            store.clearBindingsOutsideSession(apiOrigin, session.userId, session.sessionId)
            ensureChannel()

            val targetApplicationId = applicationId
            val available = targetApplicationId != null && tokenProvider.isAvailable()
            mutablePushAvailable.value = available
            if (targetApplicationId != null && !notificationsEnabled()) {
                unregisterWhenDisabled(session)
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
                service.register(
                    session,
                    RegisterAndroidPushRequest(
                        installationId = installationId,
                        revision = revision,
                        fcmToken = token,
                        applicationId = targetApplicationId,
                    ),
                )
                if (authentication.state.value.pushKey() != snapshotKey) {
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
            } catch (_: ApiFailure.Unauthenticated) {
                mutableState.value =
                    if (authentication.state.value.pushKey() == snapshotKey)
                        PushRegistrationState.TransientFailure
                    else PushRegistrationState.Idle
            } catch (error: ApiFailure.Http) {
                when (error.status) {
                    400 -> {
                        latestToken.compareAndSet(token, null)
                        mutableState.value = PushRegistrationState.TransientFailure
                    }
                    401,
                    403 -> mutableState.value = PushRegistrationState.Idle
                    409 -> {
                        Log.w(TAG, "Push registration revision conflict")
                        mutableState.value = PushRegistrationState.TransientFailure
                    }
                    else -> mutableState.value = PushRegistrationState.TransientFailure
                }
            } catch (_: Exception) {
                mutableState.value = PushRegistrationState.TransientFailure
            }
        }
    }

    private suspend fun unregisterWhenDisabled(session: NativeSession) {
        val record = store.read()
        if (!record.hasRegistrationFor(apiOrigin, session.userId, session.sessionId)) {
            return
        }
        val (installationId, revision) =
            try {
                store.nextMutation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                return
            }
        try {
            service.unregister(session, UnregisterAndroidPushRequest(installationId, revision))
            store.clearBindingForSession(apiOrigin, session.userId, session.sessionId, revision)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiFailure.Http) {
            if (error.status == 409) {
                store.clearBindingForSession(apiOrigin, session.userId, session.sessionId, revision)
            }
        } catch (_: Exception) {
            // Keep attempted/confirmed state so a later foreground sync retries DELETE.
        }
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
