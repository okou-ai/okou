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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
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

@OptIn(ExperimentalCoroutinesApi::class)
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
        withChildScope { scope ->
            val store1 = AndroidPushStore.create(scope, { "install-uuid-1" }) { file }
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
        }

        withChildScope { scope ->
            val store2 = AndroidPushStore.create(scope, { "should-not-replace" }) { file }
            val restored = store2.read()
            assertEquals("install-uuid-1", restored.installationId)
            assertEquals(2L, restored.revision)
            assertEquals("fcm-token-1", restored.confirmed?.fcmToken)
            val (id3, rev3) = store2.nextMutation()
            assertEquals("install-uuid-1", id3)
            assertEquals(3L, rev3)
        }

        val corruptFile = temporary.newFolder().resolve("corrupt.preferences_pb")
        corruptFile.writeBytes(byteArrayOf(0xFF.toByte(), 0x00, 0x7F, 0x13))
        withChildScope { scope ->
            val store3 = AndroidPushStore.create(scope, { "recovered-uuid" }) { corruptFile }
            assertEquals(AndroidPushRecord(), store3.read())
            val (recoveredId, recoveredRev) = store3.nextMutation()
            assertEquals("recovered-uuid", recoveredId)
            assertEquals(1L, recoveredRev)
        }
    }

    @Test
    fun registersDeduplicatesReRegistersOnNewTokenAndAccountSwitch() = runTest {
        val auth = defaultAuth()
        val service = RecordingPushService()
        var channelCalls = 0
        val (_, registrar) =
            createRegistrar(
                auth = auth,
                service = service,
                installId = "install-1",
                fileName = "push-registrar.preferences_pb",
                ensureChannel = { channelCalls++ },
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
        val service = RecordingPushService()
        var enabled = false
        var available = true
        val (store, registrar) =
            createRegistrar(
                service = service,
                installId = "install-2",
                fileName = "push-disabled.preferences_pb",
                applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID,
                notificationsEnabled = { enabled },
                tokenProvider =
                    object : PushTokenProvider {
                        override suspend fun isAvailable() = available

                        override suspend fun fetchToken() = PushTokenResult.Available("token-1")
                    },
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
        val service = RecordingPushService()
        val (_, registrar) =
            createRegistrar(
                service = service,
                installId = "install-3",
                fileName = "push-nongms.preferences_pb",
                applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID,
                tokenProvider = { PushTokenResult.Unavailable },
            )

        registrar.syncNow()
        assertEquals(PushRegistrationState.Unavailable, registrar.state.value)
        assertTrue(service.registered.isEmpty())
        assertTrue(service.unregistered.isEmpty())
    }

    @Test
    fun handles409ConflictAnd400TokenRejectionCleanly() = runTest {
        val service = RecordingPushService()
        var enabled = true
        var providerCalls = 0
        val (store, registrar) =
            createRegistrar(
                service = service,
                installId = "install-4",
                fileName = "push-409.preferences_pb",
                notificationsEnabled = { enabled },
                tokenProvider = { PushTokenResult.Available("token-${++providerCalls}") },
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
        val diagnostics = PushDiagnostics(auth, backgroundScope)
        val (store, registrar) =
            createRegistrar(
                auth = auth,
                service = service,
                installId = "install-auth",
                fileName = "push-auth-errors.preferences_pb",
                tokenProvider = { PushTokenResult.Available("token") },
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
        var renewed = 0
        withCanonicalServer(
            setupAuth = {
                tokenAction = { "stale-jwt" }
                renewTokenAction = {
                    renewed++
                    "fresh-jwt"
                }
            },
        ) { server, auth, service, _ ->
            server.enqueue(unauthorizedResponse())
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))

            val session = checkNotNull(auth.state.value.session)
            service.register(session, registerRequest(1L, "fcm-tok"))
            service.unregister(session, UnregisterAndroidPushRequest(testInstallUuid, 2L))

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
            service.register(session, registerRequest(3L, "fcm-tok-2"))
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
                service.register(session, registerRequest(4L, "fcm-tok-3"))
            }
            assertTrue(rejected.exceptionOrNull() is ApiFailure.Unauthenticated)
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun queuedSyncDoesNotConfirmBindingAfterSessionSignsOut() = runTest {
        val auth = defaultAuth()
        val service = RecordingPushService()
        val registerStarted = CompletableDeferred<Unit>()
        val releaseRegister = CompletableDeferred<Unit>()
        service.registerAction = { _, _ ->
            registerStarted.complete(Unit)
            releaseRegister.await()
        }
        val (store, registrar) =
            createRegistrar(
                auth = auth,
                service = service,
                installId = "install-race",
                fileName = "push-race.preferences_pb",
                tokenProvider = { PushTokenResult.Available("tok-race") },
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
        val service = RecordingPushService()
        var enabled = true
        val postEntered = CompletableDeferred<Unit>()
        val releasePost = CompletableDeferred<Unit>()
        service.registerAction = { _, _ ->
            postEntered.complete(Unit)
            releasePost.await()
        }
        val (_, registrar) =
            createRegistrar(
                service = service,
                installId = "install-coalesce",
                fileName = "push-coalesce.preferences_pb",
                notificationsEnabled = { enabled },
                tokenProvider = { PushTokenResult.Available("tok-1") },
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
            val service = RecordingPushService()
            val storeFile = temporary.newFolder().resolve("push-nongms-13.preferences_pb")
            withChildScope { scope ->
                val store = AndroidPushStore.create(scope, { "install-nongms" }) { storeFile }
                val nonGmsProvider =
                    object : PushTokenProvider {
                        override suspend fun isAvailable(): Boolean = false

                        override suspend fun fetchToken(): PushTokenResult =
                            PushTokenResult.Unavailable
                    }
                val registrar =
                    AndroidPushRegistrar(
                        authentication = defaultAuth(),
                        store = store,
                        service = service,
                        tokenProvider = nonGmsProvider,
                        apiOrigin = "https://api.okou.ai",
                        applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID,
                        notificationsEnabled = { false },
                        ensureChannel = {},
                        scope = scope,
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
            }

            withChildScope { scope ->
                val reopened = AndroidPushStore.create(scope) { storeFile }
                assertTrue(reopened.hasPromptedPermission())
            }
        }

    @Test
    fun canonicalServiceReconcilesNotificationsAndRenewsOn401() = runTest {
        var renewed = 0
        withCanonicalServer(
            setupAuth = {
                tokenAction = { "stale-jwt" }
                renewTokenAction = {
                    renewed++
                    "fresh-jwt"
                }
            },
        ) { server, auth, service, _ ->
            server.enqueue(unauthorizedResponse())
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"removeIdentifiers":["run-1:completed"]}"""),
            )
            val session = checkNotNull(auth.state.value.session)
            val response = service.reconcile(session, reconcileRequest())
            assertEquals(1, renewed)
            assertEquals(listOf("run-1:completed"), response.removeIdentifiers)
            for (expectedAuth in listOf("Bearer stale-jwt", "Bearer fresh-jwt")) {
                val req = server.requireRequest()
                assertEquals("POST", req.method)
                assertEquals("/api/android-notifications/reconcile", req.path)
                assertEquals(expectedAuth, req.getHeader("Authorization"))
            }
        }
    }

    @Test
    fun sharedCanonicalServiceAllowsSignOutUnregisterWhileReconcileIsInFlight() = runBlocking {
        val reconcileEntered = CountDownLatch(1)
        val releaseReconcile = CountDownLatch(1)
        val unregisterAuthHeader = AtomicReference<String?>()
        val unregisterReceived = CountDownLatch(1)
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.path) {
                        "/api/android-notifications/reconcile" -> {
                            reconcileEntered.countDown()
                            releaseReconcile.await(5, TimeUnit.SECONDS)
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
        withCanonicalServer(
            dispatcher = dispatcher,
            setupAuth = { sessionTokenAction = { _, sessionId -> "jwt-$sessionId" } },
        ) { _, auth, service, origin ->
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
                        service.reconcile(session, reconcileRequest())
                    }
                assertTrue(reconcileEntered.await(5, TimeUnit.SECONDS))

                // Sign-out unregister must not wait behind the slow in-flight reconcile call.
                registrar.unregisterForSignOut(session)
                assertTrue(unregisterReceived.await(2, TimeUnit.SECONDS))
                assertEquals("Bearer jwt-sess-a", unregisterAuthHeader.get())
                assertNull(store.read().confirmed)

                releaseReconcile.countDown()
                inFlightReconcile.join()
            } finally {
                releaseReconcile.countDown()
                scopeJob.cancelAndJoin()
            }
        }
    }

    private fun defaultAuth() =
        FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))

    private suspend fun TestScope.withChildScope(block: suspend (CoroutineScope) -> Unit) {
        val job = SupervisorJob(backgroundScope.coroutineContext[Job])
        val scope = CoroutineScope(backgroundScope.coroutineContext + job)
        try {
            block(scope)
        } finally {
            job.cancelAndJoin()
        }
    }

    private fun TestScope.createRegistrar(
        auth: FakePushAuthentication = defaultAuth(),
        service: AndroidPushService = RecordingPushService(),
        installId: String = "install-1",
        fileName: String = "push.preferences_pb",
        tokenProvider: PushTokenProvider = PushTokenProvider {
            PushTokenResult.Available("token-1")
        },
        applicationId: RegisterAndroidPushRequestApplicationId =
            RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
        notificationsEnabled: () -> Boolean = { true },
        ensureChannel: () -> Unit = {},
        diagnostics: PushDiagnostics? = null,
    ): Pair<AndroidPushStore, AndroidPushRegistrar> {
        val storeFile = temporary.newFolder().resolve(fileName)
        val store = AndroidPushStore.create(backgroundScope, { installId }) { storeFile }
        val registrar =
            AndroidPushRegistrar(
                authentication = auth,
                store = store,
                service = service,
                tokenProvider = tokenProvider,
                apiOrigin = "https://api.okou.ai",
                applicationId = applicationId,
                notificationsEnabled = notificationsEnabled,
                ensureChannel = ensureChannel,
                scope = backgroundScope,
                diagnostics = diagnostics,
            )
        return store to registrar
    }

    private suspend fun withCanonicalServer(
        dispatcher: Dispatcher? = null,
        setupAuth: FakePushAuthentication.() -> Unit = {},
        block:
            suspend (
                MockWebServer,
                FakePushAuthentication,
                CanonicalAndroidPushService,
                String,
            ) -> Unit,
    ) {
        val server = MockWebServer()
        if (dispatcher != null) server.dispatcher = dispatcher
        server.start()
        val origin = server.url("/").toString().trimEnd('/')
        val auth = defaultAuth().apply(setupAuth)
        val service =
            CanonicalAndroidPushService(
                origin,
                auth,
                appVersion = TEST_PUSH_APP_VERSION,
                allowLoopbackCleartext = true,
            )
        try {
            block(server, auth, service, origin)
        } finally {
            service.close()
            server.shutdown()
        }
    }

    private fun unauthorizedResponse() =
        MockResponse().setResponseCode(401).setBody("""{"error":{"code":"UNAUTHORIZED"}}""")

    private fun registerRequest(revision: Long, fcmToken: String) =
        RegisterAndroidPushRequest(
            installationId = testInstallUuid,
            revision = revision,
            fcmToken = fcmToken,
            applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
        )

    private fun reconcileRequest() =
        ReconcileAndroidNotificationsRequest(
            notifications =
                listOf(
                    ReconcileAndroidNotificationsRequestNotificationsItem(
                        identifier = "run-1:completed",
                        threadId = testInstallUuid,
                        runId = "22222222-2222-4222-8222-222222222222",
                    ),
                ),
        )

    private companion object {
        const val testInstallUuid = "11111111-1111-4111-8111-111111111111"
    }
}
