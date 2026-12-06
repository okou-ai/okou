package ai.okou.android.push

import ai.okou.android.OkouApplication
import android.content.Context
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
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
            handleRunNotification(this@OkouFirebaseMessagingService, app, payload)
        }
    }

    internal companion object {
        const val NEW_TOKEN_TIMEOUT_MS = 10_000L
        const val AUTH_READY_TIMEOUT_MS = 8_000L
        const val PREFETCH_TIMEOUT_MS = 3_000L

        internal suspend fun handleRunNotification(
            context: Context,
            app: OkouApplication,
            payload: AndroidPushPayload,
            authReadyTimeoutMillis: Long = AUTH_READY_TIMEOUT_MS,
            prefetchTimeoutMillis: Long = PREFETCH_TIMEOUT_MS,
            renderNotification: (Context, AndroidPushPayload) -> Boolean =
                PushNotificationRenderer::showRunNotification,
        ): Boolean {
            app.authentication.initialize()
            val auth =
                withTimeoutOrNull(authReadyTimeoutMillis) {
                    app.authentication.state.first { it.initialized || it.failed }
                } ?: return false
            val session = auth.session
            if (
                !auth.initialized ||
                    auth.failed ||
                    !auth.complete ||
                    session == null ||
                    !session.active ||
                    session.userId != payload.userId
            ) {
                return false
            }
            if (app.pushForeground.shouldSuppress(payload.userId, payload.workspaceId)) {
                return false
            }
            val posted = renderNotification(context, payload)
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
