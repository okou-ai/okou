package ai.okou.android.push

import ai.okou.android.auth.Authentication
import ai.okou.android.auth.NativeSession
import ai.okou.android.chat.isStrictUuid
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Application-owned coordinator that reconciles active status-bar chat notifications against the
 * server's read cursors and clears prior-account tray notifications locally on sign-out or account
 * switch.
 */
class AndroidNotificationReconciler(
    private val authentication: Authentication,
    private val service: AndroidPushService,
    private val tray: AndroidNotificationTray,
    private val scope: CoroutineScope,
    private val updatesRequired: StateFlow<Boolean?>,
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
            authentication.pushSessions(updatesRequired).collect { (snapshot, required) ->
                val session = snapshot.session
                when {
                    !snapshot.initialized || snapshot.failed -> cancelPendingWork()
                    required != false || !snapshot.complete || session?.active != true -> {
                        cancelPendingWork()
                        tray.clearOutsideSession(snapshot)
                    }
                    else -> requestReconcile(debounceMillis = 0L, cancelInFlight = true)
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

    suspend fun clearSession(session: NativeSession) = tray.clearSession(session)

    fun requestReconcile(debounceMillis: Long = 0L, cancelInFlight: Boolean = false): Job? {
        val delayMs = debounceMillis.coerceAtLeast(0L)
        val previous: Job?
        val active: Job
        synchronized(jobLock) {
            if (updatesRequired.value != false) return null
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
            if (updatesRequired.value != false) return
            val snapshot = authentication.state.value
            if (!snapshot.initialized || snapshot.failed || !snapshot.complete) return
            val session = snapshot.session?.takeIf { it.active } ?: return
            val authKey = snapshot.pushSessionKey()
            fun current() =
                updatesRequired.value == false &&
                    authentication.state.value.pushSessionKey() == authKey

            val candidates =
                tray.snapshot(session).filter { item ->
                    item.notificationId.length in 1..MAX_NOTIFICATION_IDENTIFIER_LENGTH &&
                        isStrictUuid(item.threadId) &&
                        isStrictUuid(item.runId)
                }
            if (candidates.isEmpty()) return

            for (batch in candidates.chunked(MAX_RECONCILE_BATCH_SIZE)) {
                if (!current()) return
                val request =
                    PushNotificationReconcileRequest(
                        notifications =
                            batch.map { item ->
                                PushNotificationReconcileItem(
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
                if (!current()) return
                val toRemove = response.removeIdentifiers.toHashSet()
                if (toRemove.isNotEmpty()) {
                    tray.removeReconciled(session, batch.filter { it.notificationId in toRemove })
                }
            }
        }
    }

    companion object {
        const val MAX_RECONCILE_BATCH_SIZE = 500
        const val ABLY_RECONCILE_DEBOUNCE_MILLIS = 350L
    }
}
