package ai.okou.android.push

import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.*
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidPushRegistrarTest {
    private val service = RecordingPushService()

    @get:Rule val temporary = TemporaryFolder()

    private class RecordingPushService : FakeAndroidPushService() {
        val registered = mutableListOf<Pair<NativeSession, PushRegistrationRequest>>()
        val unregistered = mutableListOf<Pair<NativeSession, PushUnregistrationRequest>>()
        var registerAction: suspend (NativeSession, PushRegistrationRequest) -> Unit = { _, _ -> }
        var unregisterAction: suspend (NativeSession, PushUnregistrationRequest) -> Unit = { _, _ ->
        }

        override suspend fun register(session: NativeSession, request: PushRegistrationRequest) {
            registered += session to request
            registerAction(session, request)
        }

        override suspend fun unregister(
            session: NativeSession,
            request: PushUnregistrationRequest,
        ) {
            unregistered += session to request
            unregisterAction(session, request)
        }

        fun holdRegister(
            afterRelease: () -> Unit = {},
        ): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            registerAction = { _, _ ->
                entered.complete(Unit)
                release.await()
                afterRelease()
            }
            return entered to release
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
                    applicationId = PushApplicationId.AI_OKOU_ANDROID_DEBUG,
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
        var channelCalls = 0
        val (_, registrar) = createRegistrar(auth, service, ensureChannel = { channelCalls++ })

        registrar.syncNow()
        assertEquals(1L, service.registered.single().second.revision)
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
        var enabled = false
        var available = true
        val (store, registrar) =
            createRegistrar(
                service = service,
                installId = "install-2",
                applicationId = PushApplicationId.AI_OKOU_ANDROID,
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
        assertEquals(1L, service.registered.single().second.revision)

        // Revocation still unregisters the existing binding if Play Services is now unavailable.
        enabled = false
        available = false
        registrar.syncNow()
        assertEquals("install-2", service.unregistered.single().second.installationId)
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
        val (_, registrar) =
            createRegistrar(
                service = service,
                installId = "install-3",
                applicationId = PushApplicationId.AI_OKOU_ANDROID,
                tokenProvider = { PushTokenResult.Unavailable },
            )

        registrar.syncNow()
        assertEquals(PushRegistrationState.Unavailable, registrar.state.value)
        assertTrue(service.registered.isEmpty())
        assertTrue(service.unregistered.isEmpty())
    }

    @Test
    fun handles409ConflictAnd400TokenRejectionCleanly() = runTest {
        var enabled = true
        var providerCalls = 0
        val (store, registrar) =
            createRegistrar(
                service = service,
                installId = "install-4",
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
        assertEquals(2L, service.unregistered.single().second.revision)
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
        val active = testPushAuthState("user-a", "sess-a")
        val auth = FakePushAuthentication(active)
        val diagnostics = PushDiagnostics(auth, backgroundScope)
        val (store, registrar) =
            createRegistrar(
                auth = auth,
                service = service,
                installId = "install-auth",
                tokenProvider = { PushTokenResult.Available("token") },
                diagnostics = diagnostics,
            )
        for (code in listOf(401, 403)) {
            auth.state.value = active
            val failure = ApiFailure.Http(code, null, null, null)
            service.registerAction = { _, _ -> throw failure }
            registrar.syncNow()
            assertEquals(PushRegistrationState.TransientFailure, registrar.state.value)
            val actualOutcome = diagnostics.snapshots.first().registration?.outcome
            assertEquals(PushRegistrationOutcome.Failed, actualOutcome)

            val (started, release) = service.holdRegister { throw failure }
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
    fun queuedSyncDoesNotConfirmBindingAfterSessionSignsOut() = runTest {
        val auth = defaultAuth()
        val (registerStarted, releaseRegister) = service.holdRegister()
        val (store, registrar) =
            createRegistrar(
                auth = auth,
                service = service,
                installId = "install-race",
                tokenProvider = { PushTokenResult.Available("tok-race") },
            )

        val job = launch { registrar.syncNow() }
        registerStarted.await()
        // Session signs out while POST is in flight.
        auth.state.value = AuthenticationState(initialized = true)
        releaseRegister.complete(Unit)
        job.join()

        assertNull(store.read().confirmed)
        assertEquals(PushRegistrationState.Idle, registrar.state.value)
    }

    @Test
    fun tokenCallbackWaitsForPlayDecisionRestoredSessionAndRegistration() = runTest {
        val required = MutableStateFlow<Boolean?>(null)
        val auth = FakePushAuthentication(AuthenticationState())
        val (store, registrar) = createRegistrar(auth, service, updatesRequired = required)
        val (entered, release) = service.holdRegister()
        registrar.start()
        val callback = backgroundScope.launch { registrar.onNewToken("rotated") }
        runCurrent()
        assertTrue(callback.isActive)
        assertEquals(0L, store.read().revision)

        required.value = false
        runCurrent()
        assertTrue(callback.isActive)
        assertTrue(service.registered.isEmpty())

        auth.state.value = testPushAuthState()
        runCurrent()
        assertTrue(entered.isCompleted)
        assertTrue(callback.isActive)
        assertEquals("rotated", service.registered.single().second.fcmToken)
        release.complete(Unit)
        runCurrent()
        assertTrue(callback.isCompleted)
        assertEquals("rotated", store.read().confirmed?.fcmToken)
    }

    @Test
    fun tokenCallbackWaitsForTheReplacementRegistrationOnAccountSwitch() = runTest {
        val auth = defaultAuth()
        val (store, registrar) = createRegistrar(auth, service)
        registrar.start()
        runCurrent()
        val (entered, release) = service.holdRegister()
        val callback = backgroundScope.launch { registrar.onNewToken("rotated") }
        runCurrent()
        assertTrue(entered.isCompleted)

        auth.state.value = testPushAuthState("user-b", "sess-b")
        runCurrent()
        assertEquals("user-b", service.registered.last().first.userId)
        assertTrue(callback.isActive)
        release.complete(Unit)
        runCurrent()
        assertTrue(callback.isCompleted)
        val confirmed = checkNotNull(store.read().confirmed)
        assertEquals("user-b", confirmed.userId)
        assertEquals("rotated", confirmed.fcmToken)
    }

    @Test
    fun requiredUpdateEndsTokenCallbackWhileAuthenticationIsPending() = runTest {
        val required = MutableStateFlow(false)
        val auth = FakePushAuthentication(AuthenticationState())
        val (store, registrar) = createRegistrar(auth, service, updatesRequired = required)
        registrar.start()
        runCurrent()
        val callback = backgroundScope.launch { registrar.onNewToken("rotated") }
        runCurrent()
        assertTrue(callback.isActive)

        required.value = true
        runCurrent()
        assertTrue(callback.isCompleted)
        auth.state.value = testPushAuthState()
        runCurrent()
        assertTrue(service.registered.isEmpty())
        assertEquals(0L, store.read().revision)
    }

    @Test
    fun requiredUpdateCancelsRegistrationAndDiscardsPendingAndNewSyncs() = runTest {
        val required = MutableStateFlow<Boolean?>(null)
        val auth = defaultAuth()
        val (store, registrar) = createRegistrar(auth, service, updatesRequired = required)
        val cancelled = CompletableDeferred<Unit>()
        service.registerAction = { _, _ ->
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }

        registrar.start()
        registrar.onForeground()
        runCurrent()
        assertEquals(0L, store.read().revision)

        required.value = false
        runCurrent()
        assertEquals(1L, service.registered.single().second.revision)
        registrar.onForeground()
        required.value = true
        runCurrent()
        assertTrue(cancelled.isCompleted)

        auth.state.value = testPushAuthState("user-b", "sess-b")
        registrar.onPermissionResult()
        registrar.onForeground()
        registrar.onNewToken("rotated")
        registrar.syncNow()
        runCurrent()
        val record = store.read()
        assertEquals(1L, record.revision)
        assertNull(record.confirmed)
        assertEquals(1, service.registered.size)
    }

    @Test
    fun updateRequiredBeforeRegistrationReturnsPreventsConfirmation() = runTest {
        val required = MutableStateFlow(false)
        val (store, registrar) = createRegistrar(service = service, updatesRequired = required)
        service.registerAction = { _, _ -> required.value = true }

        registrar.syncNow()

        assertEquals(1L, store.read().revision)
        assertNull(store.read().confirmed)
        assertEquals(PushRegistrationState.Idle, registrar.state.value)
    }

    @Test
    fun onForegroundCoalescesInFlightRegistrationWithoutCancellingOrDoublePosting() = runTest {
        var enabled = true
        val (postEntered, releasePost) = service.holdRegister()
        val (_, registrar) =
            createRegistrar(
                service = service,
                installId = "install-coalesce",
                notificationsEnabled = { enabled },
                tokenProvider = { PushTokenResult.Available("tok-1") },
            )

        registrar.start()
        postEntered.await()
        // Activity resume arrives while initial cold-start POST is still in flight.
        registrar.onForeground()
        releasePost.complete(Unit)
        runCurrent()

        assertEquals(1L, service.registered.single().second.revision)
        val expected = PushRegistrationState.Registered("install-coalesce", 1L)
        assertEquals(expected, registrar.state.value)

        // If OS notifications were revoked while a rotated-token POST was in flight, the coalesced
        // foreground pass reconciles to DELETE once the in-flight POST completes.
        val (secondEntered, releaseSecond) = service.holdRegister()
        val rotateJob = launch { registrar.onNewToken("tok-2") }
        secondEntered.await()
        enabled = false
        registrar.onForeground()
        releaseSecond.complete(Unit)
        rotateJob.join()
        runCurrent()

        assertEquals(2, service.registered.size)
        assertEquals(3L, service.unregistered.single().second.revision)
        assertEquals(PushRegistrationState.PermissionDenied, registrar.state.value)
    }

    @Test
    fun nonGmsAndroid13ReportsUnavailableBeforePermissionCheckAndPreservesPermissionPrompted() =
        runTest {
            val storeFile = temporary.newFolder().resolve("push-nongms-13.preferences_pb")
            withChildScope { scope ->
                val nonGmsProvider =
                    object : PushTokenProvider {
                        override suspend fun isAvailable(): Boolean = false

                        override suspend fun fetchToken(): PushTokenResult =
                            PushTokenResult.Unavailable
                    }
                val (store, registrar) =
                    createRegistrar(
                        service = service,
                        installId = "install-nongms",
                        storeFile = storeFile,
                        scope = scope,
                        tokenProvider = nonGmsProvider,
                        applicationId = PushApplicationId.AI_OKOU_ANDROID,
                        notificationsEnabled = { false },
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
                assertTrue(AndroidPushStore.create(scope) { storeFile }.hasPromptedPermission())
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
            try {
                val storeFile = temporary.newFolder().resolve("push-shared-service.preferences_pb")
                val store = AndroidPushStore.create(scope, { "install-shared" }) { storeFile }
                val registrar =
                    testPushRegistrar(
                        authentication = auth,
                        store = store,
                        scope = scope,
                        service = service,
                        tokenProvider = { PushTokenResult.Available("fcm-shared") },
                        apiOrigin = origin,
                        applicationId = PushApplicationId.AI_OKOU_ANDROID,
                    )
                val session = checkNotNull(auth.state.value.session)
                registrar.syncNow()
                assertTrue(registrar.state.value is PushRegistrationState.Registered)

                val inFlightReconcile =
                    scope.launch(Dispatchers.IO) {
                        service.reconcile(session, testReconcileRequest())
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
                try {
                    releaseReconcile.countDown()
                } finally {
                    withContext(NonCancellable) { scopeJob.cancelAndJoin() }
                }
            }
        }
    }

    private fun defaultAuth() = FakePushAuthentication(testPushAuthState("user-a", "sess-a"))

    private suspend fun TestScope.withChildScope(block: suspend (CoroutineScope) -> Unit) {
        val job = SupervisorJob(backgroundScope.coroutineContext[Job])
        val scope = CoroutineScope(backgroundScope.coroutineContext + job)
        try {
            block(scope)
        } finally {
            withContext(NonCancellable) { job.cancelAndJoin() }
        }
    }

    private fun TestScope.createRegistrar(
        auth: FakePushAuthentication = defaultAuth(),
        service: AndroidPushService = RecordingPushService(),
        installId: String = "install-1",
        storeFile: File = temporary.newFolder().resolve("push.preferences_pb"),
        scope: CoroutineScope = backgroundScope,
        tokenProvider: PushTokenProvider = PushTokenProvider {
            PushTokenResult.Available("token-1")
        },
        applicationId: PushApplicationId = PushApplicationId.AI_OKOU_ANDROID_DEBUG,
        notificationsEnabled: () -> Boolean = { true },
        ensureChannel: () -> Unit = {},
        diagnostics: PushDiagnostics? = null,
        updatesRequired: StateFlow<Boolean?> = MutableStateFlow(false),
    ): Pair<AndroidPushStore, AndroidPushRegistrar> {
        val store = AndroidPushStore.create(scope, { installId }) { storeFile }
        val registrar =
            testPushRegistrar(
                authentication = auth,
                store = store,
                scope = scope,
                service = service,
                tokenProvider = tokenProvider,
                applicationId = applicationId,
                notificationsEnabled = notificationsEnabled,
                ensureChannel = ensureChannel,
                diagnostics = diagnostics,
                updatesRequired = updatesRequired,
            )
        return store to registrar
    }
}
