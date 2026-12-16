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
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl

interface AndroidPushService : Closeable {
    suspend fun register(session: NativeSession, request: RegisterAndroidPushRequest)

    suspend fun unregister(session: NativeSession, request: UnregisterAndroidPushRequest)

    suspend fun reconcile(
        session: NativeSession,
        request: ReconcileAndroidNotificationsRequest,
    ): ReconcileAndroidNotificationsResponse

    override fun close() = Unit
}

private class PushTargetSession(val userId: String, val sessionId: String) :
    AbstractCoroutineContextElement(PushTargetSession) {
    companion object Key : CoroutineContext.Key<PushTargetSession>
}

/**
 * Session-scoped canonical transport for Android push registration routes. Survives workspace
 * switches and remains usable on entry screens and background token rotations.
 */
class CanonicalAndroidPushService(
    private val apiOrigin: String,
    private val authentication: Authentication,
    appVersion: String,
    private val onUpdateRequired: (RequiredUpdate) -> Unit = {},
    private val allowLoopbackCleartext: Boolean = false,
) : AndroidPushService {
    private val clientLazy = lazy {
        ApiClient(
            origin = apiOrigin.toHttpUrl(),
            tokens =
                object : WorkspaceTokenProvider {
                    private val renewal = Mutex()

                    override suspend fun token(): String? {
                        val target = currentCoroutineContext()[PushTargetSession] ?: return null
                        return authentication.sessionToken(target.userId, target.sessionId)
                    }

                    override suspend fun renew(rejectedToken: String): String? = renewal.withLock {
                        token()?.takeIf { it != rejectedToken }
                            ?: currentCoroutineContext()[PushTargetSession]?.let { target ->
                                authentication.renewSessionToken(target.userId, target.sessionId)
                            }
                    }
                },
            version = appVersion,
            onUpdateRequired = onUpdateRequired,
            allowLoopbackCleartext = allowLoopbackCleartext,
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
        withContext(PushTargetSession(session.userId, session.sessionId)) { block() }

    override fun close() {
        if (clientLazy.isInitialized()) clientLazy.value.close()
    }
}
