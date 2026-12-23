package ai.okou.android.push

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
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

internal const val TEST_PUSH_APP_VERSION = "1.2.3"
internal const val TEST_PUSH_INSTALL_UUID = "11111111-1111-4111-8111-111111111111"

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

    override suspend fun signOut(expected: NativeSession) {
        state.value = AuthenticationState(initialized = true)
    }
}

internal open class FakeAndroidPushService : AndroidPushService {
    override suspend fun register(session: NativeSession, request: PushRegistrationRequest) = Unit

    override suspend fun unregister(session: NativeSession, request: PushUnregistrationRequest) =
        Unit

    override suspend fun reconcile(
        session: NativeSession,
        request: PushNotificationReconcileRequest,
    ): PushNotificationReconcileResponse = PushNotificationReconcileResponse(emptyList())
}

internal fun MockWebServer.requireRequest(): RecordedRequest =
    checkNotNull(takeRequest(5, TimeUnit.SECONDS)) {
        "Expected another HTTP request within 5 seconds (received $requestCount in total)"
    }

internal fun samplePushPayload(
    userId: String = "user-a",
    workspaceId: String = "org-a",
    threadId: String = "thread-1",
    runId: String = "run-1",
    status: AndroidPushRunStatus = AndroidPushRunStatus.Completed,
    notificationId: String = "$runId:${status.wireValue}",
    body: String = "Your run completed.",
): AndroidPushPayload =
    AndroidPushPayload(
        version = 1,
        userId = userId,
        workspaceId = workspaceId,
        threadId = threadId,
        runId = runId,
        status = status,
        notificationId = notificationId,
        title = "Okou",
        body = body,
    )

internal fun testPushRegistrar(
    authentication: Authentication,
    store: AndroidPushStore,
    scope: CoroutineScope,
    service: AndroidPushService = FakeAndroidPushService(),
    tokenProvider: PushTokenProvider = PushTokenProvider { PushTokenResult.Available("token-1") },
    apiOrigin: String = "https://api.okou.ai",
    applicationId: PushApplicationId? = PushApplicationId.AI_OKOU_ANDROID_DEBUG,
    notificationsEnabled: () -> Boolean = { true },
    ensureChannel: () -> Unit = {},
    diagnostics: PushDiagnostics? = null,
): AndroidPushRegistrar =
    AndroidPushRegistrar(
        authentication = authentication,
        store = store,
        service = service,
        tokenProvider = tokenProvider,
        apiOrigin = apiOrigin,
        applicationId = applicationId,
        notificationsEnabled = notificationsEnabled,
        ensureChannel = ensureChannel,
        scope = scope,
        diagnostics = diagnostics,
    )

internal fun testReconcileRequest() =
    PushNotificationReconcileRequest(
        notifications =
            listOf(
                PushNotificationReconcileItem(
                    identifier = "run-1:completed",
                    threadId = TEST_PUSH_INSTALL_UUID,
                    runId = "22222222-2222-4222-8222-222222222222",
                ),
            ),
    )

internal suspend fun withCanonicalServer(
    dispatcher: Dispatcher? = null,
    setupAuth: FakePushAuthentication.() -> Unit = {},
    block:
        suspend (
            MockWebServer,
            FakePushAuthentication,
            CanonicalAndroidPushService,
            String,
        ) -> Unit,
): Unit =
    MockWebServer().use { server ->
        if (dispatcher != null) server.dispatcher = dispatcher
        server.start()
        val origin = server.url("/").toString().trimEnd('/')
        val auth =
            FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a")).apply(setupAuth)
        CanonicalAndroidPushService(
                origin,
                auth,
                appVersion = TEST_PUSH_APP_VERSION,
                allowLoopbackCleartext = true,
            )
            .use { service -> block(server, auth, service, origin) }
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
        testPushRegistrar(
            authentication = authentication,
            store =
                AndroidPushStore.create(scope) {
                    noBackupFilesDir.resolve("test-push-${UUID.randomUUID()}.preferences_pb")
                },
            scope = scope,
            tokenProvider = { PushTokenResult.Unavailable },
            applicationId = null,
            notificationsEnabled = { false },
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
