package ai.okou.android.push

import ai.okou.android.api.generated.ReconcileAndroidNotificationsRequest
import ai.okou.android.api.generated.ReconcileAndroidNotificationsResponse
import ai.okou.android.api.generated.RegisterAndroidPushRequest
import ai.okou.android.api.generated.UnregisterAndroidPushRequest
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.NativeSession
import ai.okou.android.auth.WorkspaceMembership
import android.app.Activity
import android.app.Application
import android.content.Intent
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

internal const val TEST_PUSH_APP_VERSION = "1.2.3"

internal fun testPushAuthState(
    user: String = "user-a",
    session: String = "session-a",
    workspace: String? = "org-a",
): AuthenticationState =
    AuthenticationState(
        initialized = true,
        session = NativeSession(user, session, workspace, active = true),
        complete = true,
    )

internal class FakePushAuthentication(initial: AuthenticationState = testPushAuthState()) :
    Authentication {
    override val state = MutableStateFlow(initial)
    var initializeAction: () -> Unit = {}
    var tokenAction: suspend (NativeSession) -> String? = { "test-token" }
    var renewTokenAction: suspend (NativeSession) -> String? = { tokenAction(it) }
    var sessionTokenAction: suspend (String, String) -> String? = { userId, sessionId ->
        super.sessionToken(userId, sessionId)
    }
    var renewSessionTokenAction: suspend (String, String) -> String? = { userId, sessionId ->
        super.renewSessionToken(userId, sessionId)
    }

    override fun initialize() = initializeAction()

    override suspend fun refresh(expected: NativeSession): MembershipAccess? = null

    override suspend fun memberships(expected: NativeSession): List<WorkspaceMembership> =
        emptyList()

    override suspend fun selectWorkspace(expected: NativeSession, workspaceId: String) = Unit

    override suspend fun token(expected: NativeSession): String? = tokenAction(expected)

    override suspend fun renewToken(expected: NativeSession): String? = renewTokenAction(expected)

    override suspend fun sessionToken(userId: String, sessionId: String): String? =
        sessionTokenAction(userId, sessionId)

    override suspend fun renewSessionToken(userId: String, sessionId: String): String? =
        renewSessionTokenAction(userId, sessionId)

    override suspend fun signOut() {
        state.value = AuthenticationState(initialized = true)
    }
}

internal open class FakeAndroidPushService : AndroidPushService {
    override suspend fun register(session: NativeSession, request: RegisterAndroidPushRequest) =
        Unit

    override suspend fun unregister(session: NativeSession, request: UnregisterAndroidPushRequest) =
        Unit

    override suspend fun reconcile(
        session: NativeSession,
        request: ReconcileAndroidNotificationsRequest,
    ): ReconcileAndroidNotificationsResponse = ReconcileAndroidNotificationsResponse(emptyList())
}

internal fun MockWebServer.requireRequest(): RecordedRequest =
    checkNotNull(takeRequest(5, TimeUnit.SECONDS)) {
        "Expected another HTTP request within 5 seconds (received $requestCount in total)"
    }

class TestPushHostApplication : Application(), PushMessagingHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal val fakeAuthentication = FakePushAuthentication()
    override val authentication: Authentication
        get() = fakeAuthentication

    override val pushForeground = PushForegroundTracker()
    override val pushDiagnostics by lazy { PushDiagnostics(authentication, scope) }
    override val notificationTray by lazy {
        AndroidNotificationTray(
            authentication,
            SystemNotificationTrayStore(this) { Intent(it, Activity::class.java) },
            pushForeground,
        )
    }
    private val defaultRegistrar by lazy {
        AndroidPushRegistrar(
            authentication = authentication,
            store =
                AndroidPushStore.create(scope) {
                    noBackupFilesDir.resolve("test-push-${UUID.randomUUID()}.preferences_pb")
                },
            service = FakeAndroidPushService(),
            tokenProvider = { PushTokenResult.Unavailable },
            apiOrigin = "https://api.okou.ai",
            applicationId = null,
            notificationsEnabled = { false },
            ensureChannel = {},
            scope = scope,
        )
    }
    var pushRegistrarOverride: AndroidPushRegistrar? = null
    override val pushRegistrar: AndroidPushRegistrar
        get() = pushRegistrarOverride ?: defaultRegistrar

    var onRunNotificationHook: suspend (AndroidPushPayload) -> Unit = {}

    override suspend fun onRunNotificationReceived(payload: AndroidPushPayload) {
        onRunNotificationHook(payload)
    }

    override fun onTerminate() {
        pushRegistrarOverride = null
        onRunNotificationHook = {}
        scope.cancel()
        super.onTerminate()
    }
}
