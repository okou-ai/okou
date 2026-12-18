package ai.okou.android.push

import ai.okou.android.auth.Authentication
import android.content.Intent
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

interface PushMessagingHost {
    val authentication: Authentication
    val pushRegistrar: AndroidPushRegistrar
    val pushDiagnostics: PushDiagnostics
    val notificationTray: AndroidNotificationTray
    val pushForeground: PushForegroundTracker

    suspend fun onRunNotificationReceived(payload: AndroidPushPayload) {}
}

class OkouFirebaseMessagingService : FirebaseMessagingService() {
    // FCM 26.0.2 has one worker per service but shares an unsynchronized message ID queue.
    // Remove this override once the SDK includes firebase/firebase-android-sdk#8790.
    override fun handleIntent(intent: Intent) {
        dispatchLock.lock()
        try {
            super.handleIntent(intent)
        } finally {
            // Duplicates and failed dispatches can skip the callbacks entirely.
            releaseDispatchLock()
        }
    }

    // Firebase finishes deduplication before calling us synchronously on the same worker.
    // Let other instances receive messages while Okou waits for authentication or network IO.
    private fun releaseDispatchLock() {
        if (dispatchLock.isHeldByCurrentThread) dispatchLock.unlock()
    }

    // Default FCM token callback; v1 onRegistered() requires opt-in manifest metadata.
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onNewToken(token: String) {
        releaseDispatchLock()
        if (token.isBlank()) return
        val app = application as? PushMessagingHost ?: return
        runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(NEW_TOKEN_TIMEOUT_MS) { app.pushRegistrar.onNewToken(token) }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        releaseDispatchLock()
        val payload =
            AndroidPushPayloadParser.parse(message.data[AndroidPushPayloadParser.DATA_KEY])
                ?: return
        val app = application as? PushMessagingHost ?: return
        runBlocking(Dispatchers.IO) {
            handleRunNotification(app, payload)
        }
    }

    internal companion object {
        private val dispatchLock = ReentrantLock()

        const val NEW_TOKEN_TIMEOUT_MS = 10_000L
        const val AUTH_READY_TIMEOUT_MS = 8_000L
        const val PREFETCH_TIMEOUT_MS = 3_000L

        internal suspend fun handleRunNotification(
            app: PushMessagingHost,
            payload: AndroidPushPayload,
            authReadyTimeoutMillis: Long = AUTH_READY_TIMEOUT_MS,
            prefetchTimeoutMillis: Long = PREFETCH_TIMEOUT_MS,
        ): Boolean {
            val recordReceipt = app.pushDiagnostics.beginReceipt()
            val auth =
                withTimeoutOrNull(authReadyTimeoutMillis) { app.authentication.awaitInitialized() }
                    ?: return false
            val result = app.notificationTray.post(payload)
            auth.session?.let { recordReceipt(it, result) }
            if (
                result == NotificationPostResult.SessionRejected ||
                    result == NotificationPostResult.ForegroundSuppressed
            )
                return false
            val posted = result == NotificationPostResult.Posted
            withTimeoutOrNull(prefetchTimeoutMillis) {
                try {
                    app.onRunNotificationReceived(payload)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Best-effort widget refresh must never fail notification handling.
                }
            }
            val warmThread =
                app.pushForeground.warmerFor(payload.userId, payload.workspaceId) ?: return posted
            withTimeoutOrNull(prefetchTimeoutMillis) {
                try {
                    warmThread(payload.threadId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Best-effort cache warm must never fail notification handling.
                }
            }
            return posted
        }
    }
}
