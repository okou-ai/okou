package ai.okou.android.push

import ai.okou.android.OkouApplication
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class OkouFirebaseMessagingService : FirebaseMessagingService() {
    // Default FCM token callback; v1 onRegistered() requires opt-in manifest metadata.
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onNewToken(token: String) {
        if (token.isBlank()) return
        val app = application as? OkouApplication ?: return
        runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(NEW_TOKEN_TIMEOUT_MS) { app.pushRegistrar.onNewToken(token) }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val payload =
            AndroidPushPayloadParser.parse(message.data[AndroidPushPayloadParser.DATA_KEY])
                ?: return
        val app = application as? OkouApplication ?: return
        runBlocking(Dispatchers.IO) {
            handleRunNotification(app, payload)
        }
    }

    internal companion object {
        const val NEW_TOKEN_TIMEOUT_MS = 10_000L
        const val AUTH_READY_TIMEOUT_MS = 8_000L
        const val PREFETCH_TIMEOUT_MS = 3_000L

        internal suspend fun handleRunNotification(
            app: OkouApplication,
            payload: AndroidPushPayload,
            authReadyTimeoutMillis: Long = AUTH_READY_TIMEOUT_MS,
            prefetchTimeoutMillis: Long = PREFETCH_TIMEOUT_MS,
        ): Boolean {
            val receivedAt = System.currentTimeMillis()
            val auth =
                withTimeoutOrNull(authReadyTimeoutMillis) { app.authentication.awaitInitialized() }
                    ?: return false
            val result = app.notificationTray.post(payload)
            auth.session?.let { app.pushDiagnostics.recordReceipt(it, receivedAt, result) }
            if (
                result == NotificationPostResult.SessionRejected ||
                    result == NotificationPostResult.ForegroundSuppressed
            )
                return false
            val posted = result == NotificationPostResult.Posted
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
