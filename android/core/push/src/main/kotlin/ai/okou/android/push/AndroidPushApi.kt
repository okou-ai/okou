package ai.okou.android.push

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.push.PushApi
import ai.okou.android.api.generated.push.ReconcileAndroidNotificationsRequest
import ai.okou.android.api.generated.push.ReconcileAndroidNotificationsRequestNotificationsItem
import ai.okou.android.api.generated.push.RegisterAndroidPushRequest
import ai.okou.android.api.generated.push.RegisterAndroidPushRequestApplicationId
import ai.okou.android.api.generated.push.UnregisterAndroidPushRequest
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.NativeSession
import java.io.Closeable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl

@Serializable
enum class PushApplicationId {
    @SerialName("ai.okou.android") AI_OKOU_ANDROID,
    @SerialName("ai.okou.android.debug") AI_OKOU_ANDROID_DEBUG,
}

data class PushRegistrationRequest(
    val installationId: String,
    val revision: Long,
    val fcmToken: String,
    val applicationId: PushApplicationId,
)

data class PushUnregistrationRequest(
    val installationId: String,
    val revision: Long,
)

data class PushNotificationReconcileItem(
    val identifier: String,
    val threadId: String,
    val runId: String,
)

data class PushNotificationReconcileRequest(
    val notifications: List<PushNotificationReconcileItem>,
)

data class PushNotificationReconcileResponse(
    val removeIdentifiers: List<String>,
)

interface AndroidPushService : Closeable {
    suspend fun register(session: NativeSession, request: PushRegistrationRequest)

    suspend fun unregister(session: NativeSession, request: PushUnregistrationRequest)

    suspend fun reconcile(
        session: NativeSession,
        request: PushNotificationReconcileRequest,
    ): PushNotificationReconcileResponse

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
    private val appVersion: String,
    private val onUpdateRequired: (RequiredUpdate) -> Unit = {},
    private val allowLoopbackCleartext: Boolean = false,
) : AndroidPushService {
    private val lock = Any()
    private var closed = false
    private var transport: ApiTransport? = null
    private var service: ApiTransport.Service<PushApi>? = null

    private fun requireClient(): Pair<ApiTransport, ApiTransport.Service<PushApi>> =
        synchronized(lock) {
            check(!closed) { "API owner has closed" }
            val activeTransport =
                transport
                    ?: ApiTransport(
                            origin = apiOrigin.toHttpUrl(),
                            tokens =
                                object : WorkspaceTokenProvider {
                                    private val renewal = Mutex()

                                    override suspend fun token(): String? {
                                        val target =
                                            currentCoroutineContext()[PushTargetSession]
                                                ?: return null
                                        return authentication.sessionToken(
                                            target.userId,
                                            target.sessionId,
                                        )
                                    }

                                    override suspend fun renew(rejectedToken: String): String? =
                                        renewal.withLock {
                                            token()?.takeIf { it != rejectedToken }
                                                ?: currentCoroutineContext()[PushTargetSession]
                                                    ?.let { target ->
                                                        authentication.renewSessionToken(
                                                            target.userId,
                                                            target.sessionId,
                                                        )
                                                    }
                                        }
                                },
                            version = appVersion,
                            onUpdateRequired = onUpdateRequired,
                            allowLoopbackCleartext = allowLoopbackCleartext,
                        )
                        .also { transport = it }
            val activeService =
                service ?: activeTransport.createService<PushApi>().also { service = it }
            activeTransport to activeService
        }

    override suspend fun register(session: NativeSession, request: PushRegistrationRequest) {
        withTargetSession(session) {
            val (activeTransport, activeService) = requireClient()
            activeTransport.sendWrite(
                activeService,
                success = 204,
                renewOnUnauthorized = true,
            ) {
                registerAndroidPush(it, request.toWire())
            }
        }
    }

    override suspend fun unregister(session: NativeSession, request: PushUnregistrationRequest) {
        withTargetSession(session) {
            val (activeTransport, activeService) = requireClient()
            activeTransport.sendWrite(
                activeService,
                success = 204,
                renewOnUnauthorized = true,
            ) {
                unregisterAndroidPush(it, request.toWire())
            }
        }
    }

    override suspend fun reconcile(
        session: NativeSession,
        request: PushNotificationReconcileRequest,
    ): PushNotificationReconcileResponse =
        withTargetSession(session) {
            val (activeTransport, activeService) = requireClient()
            val response =
                activeTransport
                    .sendWrite(
                        activeService,
                        success = 200,
                        renewOnUnauthorized = true,
                    ) {
                        reconcileAndroidNotifications(it, request.toWire())
                    }
                    .body() ?: throw ApiFailure.IncompatibleResponse()
            PushNotificationReconcileResponse(response.removeIdentifiers)
        }

    private suspend fun <T> withTargetSession(session: NativeSession, block: suspend () -> T): T =
        withContext(PushTargetSession(session.userId, session.sessionId)) { block() }

    override fun close() {
        val activeTransport =
            synchronized(lock) {
                if (closed) return
                closed = true
                transport.also {
                    transport = null
                    service = null
                }
            }
        activeTransport?.close()
    }
}

private fun PushApplicationId.toWire(): RegisterAndroidPushRequestApplicationId =
    when (this) {
        PushApplicationId.AI_OKOU_ANDROID -> RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID
        PushApplicationId.AI_OKOU_ANDROID_DEBUG ->
            RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG
    }

private fun PushRegistrationRequest.toWire(): RegisterAndroidPushRequest =
    RegisterAndroidPushRequest(
        installationId = installationId,
        revision = revision,
        fcmToken = fcmToken,
        applicationId = applicationId.toWire(),
    )

private fun PushUnregistrationRequest.toWire(): UnregisterAndroidPushRequest =
    UnregisterAndroidPushRequest(
        installationId = installationId,
        revision = revision,
    )

private fun PushNotificationReconcileRequest.toWire(): ReconcileAndroidNotificationsRequest =
    ReconcileAndroidNotificationsRequest(
        notifications =
            notifications.map { item ->
                ReconcileAndroidNotificationsRequestNotificationsItem(
                    identifier = item.identifier,
                    threadId = item.threadId,
                    runId = item.runId,
                )
            },
    )
