package ai.okou.android.push

import ai.okou.android.api.generated.ReconcileAndroidNotificationsRequest
import ai.okou.android.api.generated.ReconcileAndroidNotificationsRequestNotificationsItem
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.service.notification.StatusBarNotification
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

    fun cancelAllChatNotifications(canCancel: () -> Boolean)
}

internal class SystemActiveNotificationTray(context: Context) : ActiveNotificationTray {
    private val appContext = context.applicationContext

    private fun manager(): NotificationManager? =
        appContext.getSystemService(NotificationManager::class.java)

    private fun NotificationManager.activeChatRuns(): List<StatusBarNotification> =
        try {
            activeNotifications.filter { entry ->
                entry.id == PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN &&
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        entry.notification.channelId ==
                            PushNotificationRenderer.CHANNEL_ID_CHAT_RUNS
                    } else {
                        entry.tag != null &&
                            entry.notification.extras?.getString(
                                PushNotificationRenderer.EXTRA_NOTIFICATION_ID,
                            ) == entry.tag
                    }
            }
        } catch (_: RuntimeException) {
            emptyList()
        }

    override fun activeChatNotifications(): List<ActiveChatNotification> {
        val manager = manager() ?: return emptyList()
        return manager.activeChatRuns().mapNotNull { statusBarNotification ->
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

    override fun cancelAllChatNotifications(canCancel: () -> Boolean) {
        val manager = manager() ?: return
        val active = manager.activeChatRuns()
        if (!canCancel()) return
        for (statusBarNotification in active) {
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
                    val session = snapshot.session
                    when {
                        !snapshot.initialized || snapshot.failed -> cancelPendingWork()
                        session == null -> clearAllLocal(snapshot.reconcileKey())
                        snapshot.complete && session.active ->
                            requestReconcile(debounceMillis = 0L, cancelInFlight = true)
                        else -> {
                            cancelPendingWork()
                            clearOutsideUser(snapshot.reconcileKey())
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

    suspend fun clearAllLocal() = clearAllLocal(authentication.state.value.reconcileKey())

    private suspend fun clearAllLocal(authKey: ReconcileAuthKey) {
        cancelPendingWork()
        withContext(ioDispatcher) {
            tray.cancelAllChatNotifications { authentication.state.value.reconcileKey() == authKey }
        }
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

    private suspend fun clearOutsideUser(authKey: ReconcileAuthKey) {
        withContext(ioDispatcher) {
            if (authentication.state.value.reconcileKey() != authKey) return@withContext
            val staleTags =
                tray.activeChatNotifications().filter { it.userId != authKey.userId }.map { it.tag }
            cancelIfCurrent(authKey, staleTags)
        }
    }

    private fun cancelIfCurrent(authKey: ReconcileAuthKey, tags: Collection<String>) {
        if (tags.isNotEmpty() && authentication.state.value.reconcileKey() == authKey) {
            tray.cancel(tags)
        }
    }

    internal suspend fun reconcileNow() {
        reconcileMutex.withLock {
            val snapshot = authentication.state.value
            if (!snapshot.initialized || snapshot.failed || !snapshot.complete) return
            val session = snapshot.session?.takeIf { it.active } ?: return
            val authKey = snapshot.reconcileKey()

            val active = withContext(ioDispatcher) { tray.activeChatNotifications() }
            if (active.isEmpty() || authentication.state.value.reconcileKey() != authKey) return

            val foreignTags = active.filter { it.userId != session.userId }.map { it.tag }
            if (foreignTags.isNotEmpty()) {
                withContext(ioDispatcher) { cancelIfCurrent(authKey, foreignTags) }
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
                if (authentication.state.value.reconcileKey() != authKey) return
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
                if (authentication.state.value.reconcileKey() != authKey) return
                val submittedTags = batch.mapTo(HashSet(batch.size)) { it.tag }
                val toRemove = response.removeIdentifiers.filter { it in submittedTags }.distinct()
                if (toRemove.isNotEmpty()) {
                    withContext(ioDispatcher) { cancelIfCurrent(authKey, toRemove) }
                }
            }
        }
    }

    internal companion object {
        const val MAX_RECONCILE_BATCH_SIZE = 500
        const val ABLY_RECONCILE_DEBOUNCE_MILLIS = 350L
    }
}
