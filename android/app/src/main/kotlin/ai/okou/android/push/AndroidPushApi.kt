package ai.okou.android.push

import ai.okou.android.api.ApiClient
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ReconcileAndroidNotificationsRequest
import ai.okou.android.api.generated.ReconcileAndroidNotificationsResponse
import ai.okou.android.api.generated.RegisterAndroidPushRequest
import ai.okou.android.api.generated.UnregisterAndroidPushRequest
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.NativeSession
import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl

interface AndroidPushService : Closeable {
    suspend fun register(session: NativeSession, request: RegisterAndroidPushRequest)

    suspend fun unregister(session: NativeSession, request: UnregisterAndroidPushRequest)

    suspend fun reconcile(
        session: NativeSession,
        request: ReconcileAndroidNotificationsRequest,
    ): ReconcileAndroidNotificationsResponse = ReconcileAndroidNotificationsResponse(emptyList())

    override fun close() = Unit
}

/**
 * Session-scoped canonical transport for Android push registration routes. Survives workspace
 * switches and remains usable on entry screens and background token rotations.
 */
internal class CanonicalAndroidPushService(
    private val apiOrigin: String,
    private val authentication: Authentication,
    private val onUpdateRequired: (RequiredUpdate) -> Unit = {},
) : AndroidPushService {
    private val callMutex = Mutex()
    private val activeTarget = AtomicReference<Pair<String, String>?>(null)

    private val clientLazy = lazy {
        ApiClient(
            origin = apiOrigin.toHttpUrl(),
            tokens =
                object : WorkspaceTokenProvider {
                    private val renewal = Mutex()

                    override suspend fun token(): String? {
                        val (userId, sessionId) = activeTarget.get() ?: return null
                        return authentication.sessionToken(userId, sessionId)
                    }

                    override suspend fun renew(rejectedToken: String): String? = renewal.withLock {
                        token()?.takeIf { it != rejectedToken }
                            ?: activeTarget.get()?.let { (userId, sessionId) ->
                                authentication.renewSessionToken(userId, sessionId)
                            }
                    }
                },
            onUpdateRequired = onUpdateRequired,
        )
    }

    override suspend fun register(session: NativeSession, request: RegisterAndroidPushRequest) {
        withTargetSession(session) { clientLazy.value.registerAndroidPush(request) }
    }

    override suspend fun unregister(session: NativeSession, request: UnregisterAndroidPushRequest) {
        withTargetSession(session) { clientLazy.value.unregisterAndroidPush(request) }
    }

    override suspend fun reconcile(
        session: NativeSession,
        request: ReconcileAndroidNotificationsRequest,
    ): ReconcileAndroidNotificationsResponse =
        withTargetSession(session) { clientLazy.value.reconcileAndroidNotifications(request) }

    private suspend fun <T> withTargetSession(session: NativeSession, block: suspend () -> T): T =
        callMutex.withLock {
            val target = session.userId to session.sessionId
            activeTarget.set(target)
            try {
                block()
            } finally {
                activeTarget.compareAndSet(target, null)
            }
        }

    override fun close() {
        if (clientLazy.isInitialized()) clientLazy.value.close()
    }
}
