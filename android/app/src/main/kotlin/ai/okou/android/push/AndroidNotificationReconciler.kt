package ai.okou.android.push

import ai.okou.android.api.generated.ReconcileAndroidNotificationsRequest
import ai.okou.android.api.generated.ReconcileAndroidNotificationsRequestNotificationsItem
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.NativeSession
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class ReconcileAuthKey(
    val initialized: Boolean,
    val failed: Boolean,
    val complete: Boolean,
    val userId: String?,
    val sessionId: String?,
    val active: Boolean,
)

internal fun AuthenticationState.reconcileKey(): ReconcileAuthKey =
    ReconcileAuthKey(
        initialized = initialized,
        failed = failed,
        complete = complete,
        userId = session?.userId,
        sessionId = session?.sessionId,
        active = session?.active == true,
    )

/**
 * Application-owned coordinator that reconciles active status-bar chat notifications against the
 * server's read cursors and clears prior-account tray notifications locally on sign-out or account
 * switch.
 */
class AndroidNotificationReconciler
internal constructor(
    private val authentication: Authentication,
    private val service: AndroidPushService,
    private val tray: AndroidNotificationTray,
    private val scope: CoroutineScope,
) {
    private val started = AtomicBoolean(false)
    private val reconcileMutex = Mutex()
    private val jobLock = Any()
    private var workerJob: Job? = null
    private var waitingDelayMillis: Long? = null
    private var inFlight = false
    private var nextRequestedDelayMillis: Long? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            authentication.state
                .distinctUntilChangedBy(AuthenticationState::reconcileKey)
                .collect { snapshot ->
                    val session = snapshot.session
                    when {
                        !snapshot.initialized || snapshot.failed -> cancelPendingWork()
                        snapshot.complete && session?.active == true ->
                            requestReconcile(debounceMillis = 0L, cancelInFlight = true)
                        else -> {
                            cancelPendingWork()
                            tray.clearOutsideSession(snapshot)
                        }
                    }
                }
        }
    }

    private fun cancelPendingWork() {
        val previous =
            synchronized(jobLock) {
                waitingDelayMillis = null
                inFlight = false
                nextRequestedDelayMillis = null
                workerJob.also { workerJob = null }
            }
        previous?.cancel()
    }

    internal suspend fun clearSession(session: NativeSession) = tray.clearSession(session)

    fun requestReconcile(debounceMillis: Long = 0L, cancelInFlight: Boolean = false): Job {
        val delayMs = debounceMillis.coerceAtLeast(0L)
        val previous: Job?
        val active: Job
        synchronized(jobLock) {
            val current = workerJob
            if (!cancelInFlight && current?.isActive == true) {
                if (inFlight) {
                    val existing = nextRequestedDelayMillis
                    nextRequestedDelayMillis =
                        if (existing == null) delayMs else minOf(existing, delayMs)
                    return current
                }
                val currentWait = waitingDelayMillis
                if (currentWait != null && delayMs >= currentWait) {
                    return current
                }
            }
            previous = current
            waitingDelayMillis = delayMs
            inFlight = false
            nextRequestedDelayMillis = null
            active = createWorker(delayMs)
            workerJob = active
            active.start()
        }
        previous?.cancel()
        return active
    }

    private fun createWorker(initialDelayMillis: Long): Job {
        lateinit var launched: Job
        launched =
            scope.launch(start = CoroutineStart.LAZY) {
                var delayMs = initialDelayMillis
                try {
                    while (true) {
                        if (delayMs > 0L) delay(delayMs)
                        synchronized(jobLock) {
                            if (workerJob !== launched) return@launch
                            waitingDelayMillis = null
                            inFlight = true
                        }
                        reconcileNow()
                        val nextDelay =
                            synchronized(jobLock) {
                                if (workerJob !== launched) {
                                    null
                                } else {
                                    inFlight = false
                                    val requested = nextRequestedDelayMillis
                                    nextRequestedDelayMillis = null
                                    if (requested != null) {
                                        waitingDelayMillis = requested
                                        requested
                                    } else {
                                        workerJob = null
                                        null
                                    }
                                }
                            } ?: break
                        delayMs = nextDelay
                    }
                } finally {
                    synchronized(jobLock) {
                        if (workerJob === launched) {
                            workerJob = null
                            waitingDelayMillis = null
                            inFlight = false
                            nextRequestedDelayMillis = null
                        }
                    }
                }
            }
        return launched
    }

    internal suspend fun reconcileNow() {
        reconcileMutex.withLock {
            val snapshot = authentication.state.value
            if (!snapshot.initialized || snapshot.failed || !snapshot.complete) return
            val session = snapshot.session?.takeIf { it.active } ?: return
            val authKey = snapshot.reconcileKey()

            val candidates =
                tray.snapshot(session).filter { item ->
                    item.notificationId.length in 1..MAX_NOTIFICATION_IDENTIFIER_LENGTH &&
                        PushUuidPattern.matches(item.threadId) &&
                        PushUuidPattern.matches(item.runId)
                }
            if (candidates.isEmpty()) return

            for (batch in candidates.chunked(MAX_RECONCILE_BATCH_SIZE)) {
                if (authentication.state.value.reconcileKey() != authKey) return
                val request =
                    ReconcileAndroidNotificationsRequest(
                        notifications =
                            batch.map { item ->
                                ReconcileAndroidNotificationsRequestNotificationsItem(
                                    identifier = item.notificationId,
                                    threadId = item.threadId,
                                    runId = item.runId,
                                )
                            },
                    )
                val response =
                    try {
                        service.reconcile(session, request)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        return
                    }
                if (authentication.state.value.reconcileKey() != authKey) return
                val toRemove = response.removeIdentifiers.toHashSet()
                if (toRemove.isNotEmpty()) {
                    tray.removeReconciled(session, batch.filter { it.notificationId in toRemove })
                }
            }
        }
    }

    internal companion object {
        const val MAX_RECONCILE_BATCH_SIZE = 500
        const val ABLY_RECONCILE_DEBOUNCE_MILLIS = 350L
    }
}
