package ai.okou.android.push

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.api.generated.ReconcileAndroidNotificationsRequest
import ai.okou.android.api.generated.ReconcileAndroidNotificationsRequestNotificationsItem
import ai.okou.android.api.generated.RegisterAndroidPushRequest
import ai.okou.android.api.generated.RegisterAndroidPushRequestApplicationId
import ai.okou.android.api.generated.UnregisterAndroidPushRequest
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.NativeSession
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidPushRegistrarTest {
    @get:Rule val temporary = TemporaryFolder()

    private class RecordingPushService : FakeAndroidPushService() {
        val registered = mutableListOf<Pair<NativeSession, RegisterAndroidPushRequest>>()
        val unregistered = mutableListOf<Pair<NativeSession, UnregisterAndroidPushRequest>>()
        var registerAction: suspend (NativeSession, RegisterAndroidPushRequest) -> Unit = { _, _ ->
        }
        var unregisterAction: suspend (NativeSession, UnregisterAndroidPushRequest) -> Unit =
            { _, _ ->
            }

        override suspend fun register(session: NativeSession, request: RegisterAndroidPushRequest) {
            registered += session to request
            registerAction(session, request)
        }

        override suspend fun unregister(
            session: NativeSession,
            request: UnregisterAndroidPushRequest,
        ) {
            unregistered += session to request
            unregisterAction(session, request)
        }
    }

    @Test
    fun storePersistsInstallationIdAndMonotonicRevisionAcrossReopen() = runTest {
        val file = temporary.newFolder().resolve("push.preferences_pb")
        val job1 = SupervisorJob(backgroundScope.coroutineContext[Job])
        val scope1 = CoroutineScope(backgroundScope.coroutineContext + job1)
        try {
            val store1 = AndroidPushStore.create(scope1, { "install-uuid-1" }) { file }
            val (id1, rev1) =
                store1.nextMutation(AttemptedPushSession("https://api.okou.ai", "user-a", "sess-a"))
            assertEquals("install-uuid-1", id1)
            assertEquals(1L, rev1)
            store1.confirmRegistration(
                ConfirmedPushBinding(
                    apiOrigin = "https://api.okou.ai",
                    userId = "user-a",
                    sessionId = "sess-a",
                    applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
                    fcmToken = "fcm-token-1",
                    revision = rev1,
                ),
            )
            val (id2, rev2) = store1.nextMutation()
            assertEquals("install-uuid-1", id2)
            assertEquals(2L, rev2)
        } finally {
            job1.cancelAndJoin()
        }

        val job2 = SupervisorJob(backgroundScope.coroutineContext[Job])
        val scope2 = CoroutineScope(backgroundScope.coroutineContext + job2)
        try {
            val store2 = AndroidPushStore.create(scope2, { "should-not-replace" }) { file }
            val restored = store2.read()
            assertEquals("install-uuid-1", restored.installationId)
            assertEquals(2L, restored.revision)
            assertEquals("fcm-token-1", restored.confirmed?.fcmToken)
            val (id3, rev3) = store2.nextMutation()
            assertEquals("install-uuid-1", id3)
            assertEquals(3L, rev3)
        } finally {
            job2.cancelAndJoin()
        }

        val corruptFile = temporary.newFolder().resolve("corrupt.preferences_pb")
        corruptFile.writeBytes(byteArrayOf(0xFF.toByte(), 0x00, 0x7F, 0x13))
        val job3 = SupervisorJob(backgroundScope.coroutineContext[Job])
        val scope3 = CoroutineScope(backgroundScope.coroutineContext + job3)
        try {
            val store3 = AndroidPushStore.create(scope3, { "recovered-uuid" }) { corruptFile }
            assertEquals(AndroidPushRecord(), store3.read())
            val (recoveredId, recoveredRev) = store3.nextMutation()
            assertEquals("recovered-uuid", recoveredId)
            assertEquals(1L, recoveredRev)
        } finally {
            job3.cancelAndJoin()
        }
    }

    @Test
    fun registersDeduplicatesReRegistersOnNewTokenAndAccountSwitch() = runTest {
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val service = RecordingPushService()
        val storeFile = temporary.newFolder().resolve("push-registrar.preferences_pb")
        val store = AndroidPushStore.create(backgroundScope, { "install-1" }) { storeFile }
        var channelCalls = 0
        val registrar =
            AndroidPushRegistrar(
                authentication = auth,
                store = store,
                service = service,
                tokenProvider = { PushTokenResult.Available("token-1") },
                apiOrigin = "https://api.okou.ai",
                applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
                notificationsEnabled = { true },
                ensureChannel = { channelCalls++ },
                scope = backgroundScope,
            )

        registrar.syncNow()
        assertEquals(1, service.registered.size)
        assertEquals(1L, service.registered[0].second.revision)
        assertEquals("token-1", service.registered[0].second.fcmToken)
        assertEquals(PushRegistrationState.Registered("install-1", 1L), registrar.state.value)
        assertEquals(1, channelCalls)

        // Same session + workspace switch + foreground should deduplicate without a second POST.
        auth.state.value = testPushAuthState("user-a", "sess-a", "org-b")
        registrar.syncNow()
        assertEquals(1, service.registered.size)

        // Rotated token triggers POST with strictly higher revision.
        registrar.onNewToken("token-2")
        assertEquals(2, service.registered.size)
        assertEquals(2L, service.registered[1].second.revision)
        assertEquals("token-2", service.registered[1].second.fcmToken)
        assertEquals(PushRegistrationState.Registered("install-1", 2L), registrar.state.value)

        // Account/session change rebinds installationId with incremented revision.
        auth.state.value = testPushAuthState("user-b", "sess-b", "org-b")
        registrar.syncNow()
        assertEquals(3, service.registered.size)
        assertEquals(3L, service.registered[2].second.revision)
        assertEquals("user-b", service.registered[2].first.userId)
        assertEquals("sess-b", service.registered[2].first.sessionId)
    }

    @Test
    fun unregistersWhenOsNotificationsDisabledAndSkipsDeleteWhenNeverRegistered() = runTest {
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val service = RecordingPushService()
        val storeFile = temporary.newFolder().resolve("push-disabled.preferences_pb")
        val store = AndroidPushStore.create(backgroundScope, { "install-2" }) { storeFile }
        var enabled = false
        var available = true
        val registrar =
            AndroidPushRegistrar(
                authentication = auth,
                store = store,
                service = service,
                tokenProvider =
                    object : PushTokenProvider {
                        override suspend fun isAvailable() = available

                        override suspend fun fetchToken() = PushTokenResult.Available("token-1")
                    },
                apiOrigin = "https://api.okou.ai",
                applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID,
                notificationsEnabled = { enabled },
                ensureChannel = {},
                scope = backgroundScope,
            )

        // Never registered -> no DELETE call.
        registrar.syncNow()
        assertTrue(service.registered.isEmpty())
        assertTrue(service.unregistered.isEmpty())
        assertEquals(PushRegistrationState.PermissionDenied, registrar.state.value)

        // Enable notifications -> registers at revision 1.
        enabled = true
        registrar.syncNow()
        assertEquals(1, service.registered.size)
        assertEquals(1L, service.registered[0].second.revision)

        // Revocation still unregisters the existing binding if Play Services is now unavailable.
        enabled = false
        available = false
        registrar.syncNow()
        assertEquals(1, service.unregistered.size)
        assertEquals("install-2", service.unregistered[0].second.installationId)
        assertEquals(2L, service.unregistered[0].second.revision)
        assertEquals(PushRegistrationState.Unavailable, registrar.state.value)
        assertNull(store.read().confirmed)

        // Repeated sync while disabled does not send duplicate DELETEs.
        registrar.syncNow()
        assertEquals(1, service.unregistered.size)

        // If a later DELETE loses its response after advancing revision on disk, re-enabling
        // notifications must not trust the older confirmed revision and must POST again.
        enabled = true
        available = true
        registrar.syncNow()
        assertEquals(3L, service.registered.last().second.revision)

        enabled = false
        service.unregisterAction = { _, _ -> throw ApiFailure.Network(IOException("lost 204")) }
        registrar.syncNow()
        assertEquals(2, service.unregistered.size)
        assertEquals(4L, service.unregistered.last().second.revision)
        assertEquals(3L, store.read().confirmed?.revision)
        assertEquals(4L, store.read().revision)

        enabled = true
        registrar.syncNow()
        assertEquals(5L, service.registered.last().second.revision)
        assertEquals(PushRegistrationState.Registered("install-2", 5L), registrar.state.value)
    }

    @Test
    fun nonGmsDevicesDegradeGracefullyWithoutCrashesOrNetworkCalls() = runTest {
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val service = RecordingPushService()
        val storeFile = temporary.newFolder().resolve("push-nongms.preferences_pb")
        val store = AndroidPushStore.create(backgroundScope, { "install-3" }) { storeFile }
        val registrar =
            AndroidPushRegistrar(
                authentication = auth,
                store = store,
                service = service,
                tokenProvider = { PushTokenResult.Unavailable },
                apiOrigin = "https://api.okou.ai",
                applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID,
                notificationsEnabled = { true },
                ensureChannel = {},
                scope = backgroundScope,
            )

        registrar.syncNow()
        assertEquals(PushRegistrationState.Unavailable, registrar.state.value)
        assertTrue(service.registered.isEmpty())
        assertTrue(service.unregistered.isEmpty())
    }

    @Test
    fun handles409ConflictAnd400TokenRejectionCleanly() = runTest {
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val service = RecordingPushService()
        val storeFile = temporary.newFolder().resolve("push-409.preferences_pb")
        val store = AndroidPushStore.create(backgroundScope, { "install-4" }) { storeFile }
        var enabled = true
        var providerCalls = 0
        val registrar =
            AndroidPushRegistrar(
                authentication = auth,
                store = store,
                service = service,
                tokenProvider = {
                    providerCalls++
                    PushTokenResult.Available("token-$providerCalls")
                },
                apiOrigin = "https://api.okou.ai",
                applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
                notificationsEnabled = { enabled },
                ensureChannel = {},
                scope = backgroundScope,
            )

        service.registerAction = { _, _ -> throw ApiFailure.Http(409, "CONFLICT", null, null) }
        registrar.syncNow()
        assertEquals(PushRegistrationState.TransientFailure, registrar.state.value)
        assertNull(store.read().confirmed)
        assertNotNull(store.read().attempted)

        // Disabling notifications sends DELETE (even after uncertain/conflicting POST), and 409
        // clears local binding cleanly.
        enabled = false
        service.unregisterAction = { _, _ -> throw ApiFailure.Http(409, "CONFLICT", null, null) }
        registrar.syncNow()
        assertEquals(1, service.unregistered.size)
        assertEquals(2L, service.unregistered[0].second.revision)
        assertEquals(PushRegistrationState.PermissionDenied, registrar.state.value)
        assertNull(store.read().attempted)

        // HTTP 400 clears the cached FCM token so the next sync fetches a fresh token from
        // PushTokenProvider instead of resending the rejected token.
        enabled = true
        service.registerAction = { _, _ -> throw ApiFailure.Http(400, "BAD_REQUEST", null, null) }
        registrar.syncNow()
        assertEquals(PushRegistrationState.TransientFailure, registrar.state.value)
        assertEquals(1, providerCalls)

        service.registerAction = { _, _ -> }
        registrar.syncNow()
        assertEquals(2, providerCalls)
        assertEquals("token-2", service.registered.last().second.fcmToken)
        assertEquals(PushRegistrationState.Registered("install-4", 4L), registrar.state.value)
    }

    @Test
    fun authorizationErrorsReportFailureOnlyForTheActiveRegistrationSession() = runTest {
        val active = testPushAuthState("user-a", "sess-a", "org-a")
        val auth = FakePushAuthentication(active)
        val service = RecordingPushService()
        val storeFile = temporary.newFolder().resolve("push-auth-errors.preferences_pb")
        val store = AndroidPushStore.create(backgroundScope, { "install-auth" }) { storeFile }
        val diagnostics = PushDiagnostics(auth, backgroundScope)
        val registrar =
            AndroidPushRegistrar(
                authentication = auth,
                store = store,
                service = service,
                tokenProvider = { PushTokenResult.Available("token") },
                apiOrigin = "https://api.okou.ai",
                applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
                notificationsEnabled = { true },
                ensureChannel = {},
                scope = backgroundScope,
                diagnostics = diagnostics,
            )
        for (code in listOf(401, 403)) {
            auth.state.value = active
            val failure = ApiFailure.Http(code, null, null, null)
            service.registerAction = { _, _ -> throw failure }
            registrar.syncNow()
            assertEquals(PushRegistrationState.TransientFailure, registrar.state.value)
            assertEquals(
                PushRegistrationOutcome.Failed,
                diagnostics.snapshots.first().registration?.outcome,
            )

            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            service.registerAction = { _, _ ->
                started.complete(Unit)
                release.await()
                throw failure
            }
            val registration = launch { registrar.syncNow() }
            started.await()
            auth.state.value = AuthenticationState(initialized = true)
            release.complete(Unit)
            registration.join()
            assertEquals(PushRegistrationState.Idle, registrar.state.value)
            assertNull(diagnostics.snapshots.first().registration)
        }
        assertNull(store.read().confirmed)
    }

    @Test
    fun canonicalServiceRenewsTokenOn401AndSendsRegisterAndUnregisterRequests() = runTest {
        val server = MockWebServer()
        server.start()
        val origin = server.url("/").toString().trimEnd('/')
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        var renewed = 0
        auth.tokenAction = { "stale-jwt" }
        auth.renewTokenAction = {
            renewed++
            "fresh-jwt"
        }
        val service =
            CanonicalAndroidPushService(
                origin,
                auth,
                appVersion = TEST_PUSH_APP_VERSION,
                allowLoopbackCleartext = true,
            )
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(401)
                    .setBody("""{"error":{"code":"UNAUTHORIZED"}}"""),
            )
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))

            val session = checkNotNull(auth.state.value.session)
            service.register(
                session,
                RegisterAndroidPushRequest(
                    installationId = "11111111-1111-4111-8111-111111111111",
                    revision = 1L,
                    fcmToken = "fcm-tok",
                    applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
                ),
            )
            service.unregister(
                session,
                UnregisterAndroidPushRequest(
                    installationId = "11111111-1111-4111-8111-111111111111",
                    revision = 2L,
                ),
            )

            assertEquals(1, renewed)
            val first = server.requireRequest()
            assertEquals("POST", first.method)
            assertEquals("/api/android-push-registrations", first.path)
            assertEquals(TEST_PUSH_APP_VERSION, first.getHeader(ApiHeaders.VERSION_HEADER))
            assertEquals("Bearer stale-jwt", first.getHeader("Authorization"))

            val second = server.requireRequest()
            assertEquals("POST", second.method)
            assertEquals("Bearer fresh-jwt", second.getHeader("Authorization"))
            assertTrue(
                second.body.readUtf8().contains(""""applicationId":"ai.okou.android.debug""""),
            )

            val third = server.requireRequest()
            assertEquals("DELETE", third.method)
            assertEquals("/api/android-push-registrations", third.path)
            assertTrue(third.body.readUtf8().contains(""""revision":2"""))

            // Session-scoped token acquisition resolves by (userId, sessionId) even when the
            // active workspace switches before or during token minting, while rejecting a
            // replaced session before issuing HTTP traffic.
            server.enqueue(MockResponse().setResponseCode(204))
            var sessionTokenCalls = 0
            auth.state.value = testPushAuthState("user-a", "sess-a", "org-b")
            auth.sessionTokenAction = { userId, sessionId ->
                sessionTokenCalls++
                assertEquals("user-a", userId)
                assertEquals("sess-a", sessionId)
                auth.state.value = testPushAuthState("user-a", "sess-a", "org-c")
                "session-jwt"
            }
            service.register(
                session,
                RegisterAndroidPushRequest(
                    installationId = "11111111-1111-4111-8111-111111111111",
                    revision = 3L,
                    fcmToken = "fcm-tok-2",
                    applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
                ),
            )
            assertEquals(1, sessionTokenCalls)
            val fourth = server.requireRequest()
            assertEquals("POST", fourth.method)
            assertEquals("Bearer session-jwt", fourth.getHeader("Authorization"))

            auth.sessionTokenAction = { u, s ->
                auth.state.value.session
                    ?.takeIf { it.userId == u && it.sessionId == s && it.active }
                    ?.let { "unexpected-jwt" }
            }
            auth.state.value = testPushAuthState("user-b", "sess-b", "org-c")
            val rejected = runCatching {
                service.register(
                    session,
                    RegisterAndroidPushRequest(
                        installationId = "11111111-1111-4111-8111-111111111111",
                        revision = 4L,
                        fcmToken = "fcm-tok-3",
                        applicationId =
                            RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
                    ),
                )
            }
            assertTrue(rejected.exceptionOrNull() is ApiFailure.Unauthenticated)
            assertEquals(4, server.requestCount)
        } finally {
            service.close()
            server.shutdown()
        }
    }

    @Test
    fun queuedSyncDoesNotConfirmBindingAfterSessionSignsOut() = runTest {
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val service = RecordingPushService()
        val storeFile = temporary.newFolder().resolve("push-race.preferences_pb")
        val store = AndroidPushStore.create(backgroundScope, { "install-race" }) { storeFile }
        val registerStarted = CompletableDeferred<Unit>()
        val releaseRegister = CompletableDeferred<Unit>()
        service.registerAction = { _, _ ->
            registerStarted.complete(Unit)
            releaseRegister.await()
        }
        val registrar =
            AndroidPushRegistrar(
                authentication = auth,
                store = store,
                service = service,
                tokenProvider = { PushTokenResult.Available("tok-race") },
                apiOrigin = "https://api.okou.ai",
                applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
                notificationsEnabled = { true },
                ensureChannel = {},
                scope = backgroundScope,
            )

        val job = launch { registrar.syncNow() }
        registerStarted.await()
        // Session signs out while POST is in flight.
        auth.state.value = AuthenticationState(initialized = true, session = null, complete = false)
        releaseRegister.complete(Unit)
        job.join()

        assertNull(store.read().confirmed)
        assertEquals(PushRegistrationState.Idle, registrar.state.value)
    }

    @Test
    fun onForegroundCoalescesInFlightRegistrationWithoutCancellingOrDoublePosting() = runTest {
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val service = RecordingPushService()
        val storeFile = temporary.newFolder().resolve("push-coalesce.preferences_pb")
        val store = AndroidPushStore.create(backgroundScope, { "install-coalesce" }) { storeFile }
        var enabled = true
        val postEntered = CompletableDeferred<Unit>()
        val releasePost = CompletableDeferred<Unit>()
        service.registerAction = { _, _ ->
            postEntered.complete(Unit)
            releasePost.await()
        }
        val registrar =
            AndroidPushRegistrar(
                authentication = auth,
                store = store,
                service = service,
                tokenProvider = { PushTokenResult.Available("tok-1") },
                apiOrigin = "https://api.okou.ai",
                applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
                notificationsEnabled = { enabled },
                ensureChannel = {},
                scope = backgroundScope,
            )

        registrar.start()
        postEntered.await()
        // Activity resume arrives while initial cold-start POST is still in flight.
        registrar.onForeground()
        releasePost.complete(Unit)
        runCurrent()

        assertEquals(1, service.registered.size)
        assertEquals(1L, service.registered[0].second.revision)
        assertEquals(
            PushRegistrationState.Registered("install-coalesce", 1L),
            registrar.state.value,
        )

        // If OS notifications were revoked while a rotated-token POST was in flight, the coalesced
        // foreground pass reconciles to DELETE once the in-flight POST completes.
        val secondEntered = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        service.registerAction = { _, _ ->
            secondEntered.complete(Unit)
            releaseSecond.await()
        }
        val rotateJob = launch { registrar.onNewToken("tok-2") }
        secondEntered.await()
        enabled = false
        registrar.onForeground()
        releaseSecond.complete(Unit)
        rotateJob.join()
        runCurrent()

        assertEquals(2, service.registered.size)
        assertEquals(1, service.unregistered.size)
        assertEquals(3L, service.unregistered[0].second.revision)
        assertEquals(PushRegistrationState.PermissionDenied, registrar.state.value)
    }

    @Test
    fun nonGmsAndroid13ReportsUnavailableBeforePermissionCheckAndPreservesPermissionPrompted() =
        runTest {
            val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
            val service = RecordingPushService()
            val storeFile = temporary.newFolder().resolve("push-nongms-13.preferences_pb")
            val job1 = SupervisorJob(backgroundScope.coroutineContext[Job])
            val scope1 = CoroutineScope(backgroundScope.coroutineContext + job1)
            try {
                val store = AndroidPushStore.create(scope1, { "install-nongms" }) { storeFile }
                val nonGmsProvider =
                    object : PushTokenProvider {
                        override suspend fun isAvailable(): Boolean = false

                        override suspend fun fetchToken(): PushTokenResult =
                            PushTokenResult.Unavailable
                    }
                val registrar =
                    AndroidPushRegistrar(
                        authentication = auth,
                        store = store,
                        service = service,
                        tokenProvider = nonGmsProvider,
                        apiOrigin = "https://api.okou.ai",
                        applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID,
                        notificationsEnabled = { false },
                        ensureChannel = {},
                        scope = scope1,
                    )

                registrar.syncNow()
                assertEquals(PushRegistrationState.Unavailable, registrar.state.value)
                assertFalse(registrar.isPushAvailable())
                assertTrue(service.registered.isEmpty())
                assertTrue(service.unregistered.isEmpty())

                assertFalse(registrar.hasPromptedPermission())
                assertFalse(registrar.requestPermission(userInitiated = false) { false })
                assertFalse(store.hasPromptedPermission())
                assertTrue(registrar.requestPermission(userInitiated = false) { true })
                assertFalse(
                    registrar.requestPermission(userInitiated = false) {
                        error("Duplicate prompt")
                    },
                )
                assertTrue(registrar.permissionPrompted.value)
                store.clearBindingsOutsideSession("https://api.okou.ai", null, null)
                assertTrue(store.hasPromptedPermission())
            } finally {
                job1.cancelAndJoin()
            }

            val job2 = SupervisorJob(backgroundScope.coroutineContext[Job])
            val scope2 = CoroutineScope(backgroundScope.coroutineContext + job2)
            try {
                val reopened = AndroidPushStore.create(scope2) { storeFile }
                assertTrue(reopened.hasPromptedPermission())
            } finally {
                job2.cancelAndJoin()
            }
        }

    @Test
    fun canonicalServiceReconcilesNotificationsAndRenewsOn401() = runTest {
        val server = MockWebServer()
        server.start()
        val origin = server.url("/").toString().trimEnd('/')
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        var renewed = 0
        auth.tokenAction = { "stale-jwt" }
        auth.renewTokenAction = {
            renewed++
            "fresh-jwt"
        }
        val service =
            CanonicalAndroidPushService(
                origin,
                auth,
                appVersion = TEST_PUSH_APP_VERSION,
                allowLoopbackCleartext = true,
            )
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(401)
                    .setBody("""{"error":{"code":"UNAUTHORIZED"}}"""),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"removeIdentifiers":["run-1:completed"]}"""),
            )
            val session = checkNotNull(auth.state.value.session)
            val response =
                service.reconcile(
                    session,
                    ReconcileAndroidNotificationsRequest(
                        notifications =
                            listOf(
                                ReconcileAndroidNotificationsRequestNotificationsItem(
                                    identifier = "run-1:completed",
                                    threadId = "11111111-1111-4111-8111-111111111111",
                                    runId = "22222222-2222-4222-8222-222222222222",
                                ),
                            ),
                    ),
                )
            assertEquals(1, renewed)
            assertEquals(listOf("run-1:completed"), response.removeIdentifiers)
            val first = server.requireRequest()
            assertEquals("POST", first.method)
            assertEquals("/api/android-notifications/reconcile", first.path)
            assertEquals("Bearer stale-jwt", first.getHeader("Authorization"))
            val second = server.requireRequest()
            assertEquals("POST", second.method)
            assertEquals("/api/android-notifications/reconcile", second.path)
            assertEquals("Bearer fresh-jwt", second.getHeader("Authorization"))
        } finally {
            service.close()
            server.shutdown()
        }
    }

    @Test
    fun sharedCanonicalServiceAllowsSignOutUnregisterWhileReconcileIsInFlight() = runBlocking {
        val reconcileEntered = java.util.concurrent.CountDownLatch(1)
        val releaseReconcile = java.util.concurrent.CountDownLatch(1)
        val unregisterAuthHeader = java.util.concurrent.atomic.AtomicReference<String?>()
        val unregisterReceived = java.util.concurrent.CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.path) {
                        "/api/android-notifications/reconcile" -> {
                            reconcileEntered.countDown()
                            releaseReconcile.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            MockResponse()
                                .setResponseCode(200)
                                .setBody("""{"removeIdentifiers":[]}""")
                        }
                        "/api/android-push-registrations" -> {
                            if (request.method == "DELETE") {
                                unregisterAuthHeader.set(request.getHeader("Authorization"))
                                unregisterReceived.countDown()
                            }
                            MockResponse().setResponseCode(204)
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
            }
        server.start()
        val origin = server.url("/").toString().trimEnd('/')
        val auth =
            FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a")).apply {
                sessionTokenAction = { _, sessionId -> "jwt-$sessionId" }
            }
        val service =
            CanonicalAndroidPushService(
                origin,
                auth,
                appVersion = TEST_PUSH_APP_VERSION,
                allowLoopbackCleartext = true,
            )
        val scopeJob = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Default + scopeJob)
        val storeFile = temporary.newFolder().resolve("push-shared-service.preferences_pb")
        val store = AndroidPushStore.create(scope, { "install-shared" }) { storeFile }
        val registrar =
            AndroidPushRegistrar(
                authentication = auth,
                store = store,
                service = service,
                tokenProvider = { PushTokenResult.Available("fcm-shared") },
                apiOrigin = origin,
                applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID,
                notificationsEnabled = { true },
                ensureChannel = {},
                scope = scope,
            )
        try {
            val session = checkNotNull(auth.state.value.session)
            registrar.syncNow()
            assertTrue(registrar.state.value is PushRegistrationState.Registered)

            val inFlightReconcile =
                scope.launch(Dispatchers.IO) {
                    service.reconcile(
                        session,
                        ReconcileAndroidNotificationsRequest(
                            notifications =
                                listOf(
                                    ReconcileAndroidNotificationsRequestNotificationsItem(
                                        identifier = "run-1:completed",
                                        threadId = "11111111-1111-4111-8111-111111111111",
                                        runId = "22222222-2222-4222-8222-222222222222",
                                    ),
                                ),
                        ),
                    )
                }
            assertTrue(reconcileEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // Sign-out unregister must not wait behind the slow in-flight reconcile call.
            registrar.unregisterForSignOut(session)
            assertTrue(unregisterReceived.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("Bearer jwt-sess-a", unregisterAuthHeader.get())
            assertNull(store.read().confirmed)

            releaseReconcile.countDown()
            inFlightReconcile.join()
        } finally {
            releaseReconcile.countDown()
            scopeJob.cancelAndJoin()
            service.close()
            server.shutdown()
        }
    }
}
