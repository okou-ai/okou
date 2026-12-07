package ai.okou.android.push

import ai.okou.android.api.generated.ReconcileAndroidNotificationsRequest
import ai.okou.android.api.generated.ReconcileAndroidNotificationsRequestNotificationsItem
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import android.app.NotificationManager
import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ActiveChatNotification(
    val tag: String,
    val userId: String?,
    val threadId: String?,
    val runId: String?,
)

interface ActiveNotificationTray {
    fun activeChatNotifications(): List<ActiveChatNotification>

    fun cancel(tags: Collection<String>)

    fun cancelAllChatNotifications()
}

internal class SystemActiveNotificationTray(context: Context) : ActiveNotificationTray {
    private val appContext = context.applicationContext

    private fun manager(): NotificationManager? =
        appContext.getSystemService(NotificationManager::class.java)

    override fun activeChatNotifications(): List<ActiveChatNotification> {
        val manager = manager() ?: return emptyList()
        val active =
            try {
                manager.activeNotifications
            } catch (_: RuntimeException) {
                return emptyList()
            }
        return active.mapNotNull { statusBarNotification ->
            if (statusBarNotification.id != PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN) {
                return@mapNotNull null
            }
            val tag =
                statusBarNotification.tag?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val extras = statusBarNotification.notification?.extras
            ActiveChatNotification(
                tag = tag,
                userId = extras?.getString(PushNotificationRenderer.EXTRA_USER_ID),
                threadId = extras?.getString(PushNotificationRenderer.EXTRA_THREAD_ID),
                runId = extras?.getString(PushNotificationRenderer.EXTRA_RUN_ID),
            )
        }
    }

    override fun cancel(tags: Collection<String>) {
        if (tags.isEmpty()) return
        val manager = manager() ?: return
        for (tag in tags) {
            try {
                manager.cancel(tag, PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN)
            } catch (_: RuntimeException) {
                // Best-effort cancellation on OEM NotificationManager quirks.
            }
        }
    }

    override fun cancelAllChatNotifications() {
        val manager = manager() ?: return
        val active =
            try {
                manager.activeNotifications
            } catch (_: RuntimeException) {
                return
            }
        for (statusBarNotification in active) {
            if (statusBarNotification.id != PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN) {
                continue
            }
            try {
                manager.cancel(statusBarNotification.tag, statusBarNotification.id)
            } catch (_: RuntimeException) {
                // Best-effort cancellation.
            }
        }
    }
}

private data class ReconcileAuthKey(
    val initialized: Boolean,
    val failed: Boolean,
    val complete: Boolean,
    val userId: String?,
    val sessionId: String?,
    val active: Boolean,
)

private fun AuthenticationState.reconcileKey(): ReconcileAuthKey =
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
    private val tray: ActiveNotificationTray,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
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
                    if (!snapshot.initialized || snapshot.failed) return@collect
                    val session = snapshot.session
                    if (session == null) {
                        clearAllLocal()
                    } else {
                        clearOutsideUser(session.userId)
                        if (snapshot.complete && session.active) {
                            requestReconcile(debounceMillis = 0L, cancelInFlight = true)
                        } else {
                            cancelPendingWork()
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

    suspend fun clearAllLocal() {
        cancelPendingWork()
        withContext(ioDispatcher) { tray.cancelAllChatNotifications() }
    }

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

    private suspend fun clearOutsideUser(activeUserId: String) {
        withContext(ioDispatcher) {
            val staleTags =
                tray
                    .activeChatNotifications()
                    .filter { it.userId != null && it.userId != activeUserId }
                    .map { it.tag }
            if (staleTags.isNotEmpty()) tray.cancel(staleTags)
        }
    }

    internal suspend fun reconcileNow() {
        reconcileMutex.withLock {
            val snapshot = authentication.state.value
            if (!snapshot.initialized || snapshot.failed || !snapshot.complete) return
            val session = snapshot.session?.takeIf { it.active } ?: return

            val active = withContext(ioDispatcher) { tray.activeChatNotifications() }
            if (active.isEmpty()) return

            val foreignTags =
                active.filter { it.userId != null && it.userId != session.userId }.map { it.tag }
            if (foreignTags.isNotEmpty()) {
                withContext(ioDispatcher) { tray.cancel(foreignTags) }
            }

            val candidates = active.filter { item ->
                item.userId == session.userId &&
                    item.tag.length in 1..MAX_NOTIFICATION_IDENTIFIER_LENGTH &&
                    item.threadId != null &&
                    PushUuidPattern.matches(item.threadId) &&
                    item.runId != null &&
                    PushUuidPattern.matches(item.runId)
            }
            if (candidates.isEmpty()) return

            for (batch in candidates.chunked(MAX_RECONCILE_BATCH_SIZE)) {
                val liveBefore = authentication.state.value.session
                if (
                    liveBefore == null ||
                        !liveBefore.active ||
                        liveBefore.userId != session.userId ||
                        liveBefore.sessionId != session.sessionId
                ) {
                    return
                }
                val request =
                    ReconcileAndroidNotificationsRequest(
                        notifications =
                            batch.map { item ->
                                ReconcileAndroidNotificationsRequestNotificationsItem(
                                    identifier = item.tag,
                                    threadId = checkNotNull(item.threadId),
                                    runId = checkNotNull(item.runId),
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
                val liveAfter = authentication.state.value.session
                if (
                    liveAfter == null ||
                        !liveAfter.active ||
                        liveAfter.userId != session.userId ||
                        liveAfter.sessionId != session.sessionId
                ) {
                    return
                }
                val submittedTags = batch.mapTo(HashSet(batch.size)) { it.tag }
                val toRemove = response.removeIdentifiers.filter { it in submittedTags }.distinct()
                if (toRemove.isNotEmpty()) {
                    withContext(ioDispatcher) { tray.cancel(toRemove) }
                }
            }
        }
    }

    internal companion object {
        const val MAX_RECONCILE_BATCH_SIZE = 500
        const val ABLY_RECONCILE_DEBOUNCE_MILLIS = 350L
    }
}
