package ai.okou.android.push

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.WorkspaceTokenProvider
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

                    override suspend fun token(): String? = readSessionToken {
                        authentication.token(it)
                    }

                    override suspend fun renew(rejectedToken: String): String? = renewal.withLock {
                        token()?.takeIf { it != rejectedToken }
                            ?: readSessionToken { authentication.renewToken(it) }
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

    private suspend fun withTargetSession(session: NativeSession, block: suspend () -> Unit) {
        callMutex.withLock {
            val target = session.userId to session.sessionId
            activeTarget.set(target)
            try {
                block()
            } finally {
                activeTarget.compareAndSet(target, null)
            }
        }
    }

    private suspend fun readSessionToken(fetch: suspend (NativeSession) -> String?): String? {
        val current = matchingLiveSession() ?: return null
        return try {
            fetch(current)
        } catch (error: ApiFailure.Unauthenticated) {
            // ClerkAuthentication fences token reads by workspaceId; retry once if the same
            // authenticated session merely switched workspaces while fetching a token.
            val rebound =
                matchingLiveSession()?.takeIf { it.workspaceId != current.workspaceId }
                    ?: throw error
            fetch(rebound)
        }
    }

    private fun matchingLiveSession(): NativeSession? {
        val (userId, sessionId) = activeTarget.get() ?: return null
        val snapshot = authentication.state.value
        val session = snapshot.session ?: return null
        if (!snapshot.initialized || snapshot.failed || !snapshot.complete || !session.active) {
            return null
        }
        return session.takeIf { it.userId == userId && it.sessionId == sessionId }
    }

    override fun close() {
        if (clientLazy.isInitialized()) clientLazy.value.close()
    }
}
