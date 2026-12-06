package ai.okou.android.push

import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.RegisterAndroidPushRequest
import ai.okou.android.api.generated.RegisterAndroidPushRequestApplicationId
import ai.okou.android.api.generated.UnregisterAndroidPushRequest
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.NativeSession
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.WorkspaceSessionFactory
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ProjectExpansionStore
import ai.okou.android.chat.RunControlOwners
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.preferences.MemberPreferencesCache
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.testAuthenticationState
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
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
@Config(sdk = [35], application = TestOkouApplication::class)
class AndroidPushRegistrarTest {
    @get:Rule val temporary = TemporaryFolder()

    private class RecordingPushService : AndroidPushService {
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
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
            scope1.cancel()
        }

        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
            scope2.cancel()
        }
    }

    @Test
    fun registersDeduplicatesReRegistersOnNewTokenAndAccountSwitch() = runTest {
        val auth = TestAuthentication(testAuthenticationState("user-a", "sess-a", "org-a"))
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
        auth.state.value = testAuthenticationState("user-a", "sess-a", "org-b")
        registrar.syncNow()
        assertEquals(1, service.registered.size)

        // Rotated token triggers POST with strictly higher revision.
        registrar.onNewToken("token-2")
        assertEquals(2, service.registered.size)
        assertEquals(2L, service.registered[1].second.revision)
        assertEquals("token-2", service.registered[1].second.fcmToken)
        assertEquals(PushRegistrationState.Registered("install-1", 2L), registrar.state.value)

        // Account/session change rebinds installationId with incremented revision.
        auth.state.value = testAuthenticationState("user-b", "sess-b", "org-b")
        registrar.syncNow()
        assertEquals(3, service.registered.size)
        assertEquals(3L, service.registered[2].second.revision)
        assertEquals("user-b", service.registered[2].first.userId)
        assertEquals("sess-b", service.registered[2].first.sessionId)
    }

    @Test
    fun unregistersWhenOsNotificationsDisabledAndSkipsDeleteWhenNeverRegistered() = runTest {
        val auth = TestAuthentication(testAuthenticationState("user-a", "sess-a", "org-a"))
        val service = RecordingPushService()
        val storeFile = temporary.newFolder().resolve("push-disabled.preferences_pb")
        val store = AndroidPushStore.create(backgroundScope, { "install-2" }) { storeFile }
        var enabled = false
        val registrar =
            AndroidPushRegistrar(
                authentication = auth,
                store = store,
                service = service,
                tokenProvider = { PushTokenResult.Available("token-1") },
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

        // Revoke notifications at OS level -> sends DELETE at revision 2 and clears binding.
        enabled = false
        registrar.syncNow()
        assertEquals(1, service.unregistered.size)
        assertEquals("install-2", service.unregistered[0].second.installationId)
        assertEquals(2L, service.unregistered[0].second.revision)
        assertEquals(PushRegistrationState.PermissionDenied, registrar.state.value)
        assertNull(store.read().confirmed)

        // Repeated sync while disabled does not send duplicate DELETEs.
        registrar.syncNow()
        assertEquals(1, service.unregistered.size)
    }

    @Test
    fun nonGmsDevicesDegradeGracefullyWithoutCrashesOrNetworkCalls() = runTest {
        val auth = TestAuthentication(testAuthenticationState("user-a", "sess-a", "org-a"))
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
    fun handles409ConflictCleanlyOnDeleteAndPost() = runTest {
        val auth = TestAuthentication(testAuthenticationState("user-a", "sess-a", "org-a"))
        val service = RecordingPushService()
        val storeFile = temporary.newFolder().resolve("push-409.preferences_pb")
        val store = AndroidPushStore.create(backgroundScope, { "install-4" }) { storeFile }
        var enabled = true
        val registrar =
            AndroidPushRegistrar(
                authentication = auth,
                store = store,
                service = service,
                tokenProvider = { PushTokenResult.Available("token-1") },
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
    }

    @Test
    fun canonicalServiceRenewsTokenOn401AndSendsRegisterAndUnregisterRequests() = runTest {
        val server = MockWebServer()
        server.start()
        val origin = server.url("/").toString().trimEnd('/')
        val auth = TestAuthentication(testAuthenticationState("user-a", "sess-a", "org-a"))
        var renewed = 0
        auth.tokenAction = { "stale-jwt" }
        auth.renewTokenAction = {
            renewed++
            "fresh-jwt"
        }
        val service = CanonicalAndroidPushService(origin, auth)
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
            val first = server.takeRequest()
            assertEquals("POST", first.method)
            assertEquals("/api/android-push-registrations", first.path)
            assertEquals("Bearer stale-jwt", first.getHeader("Authorization"))

            val second = server.takeRequest()
            assertEquals("POST", second.method)
            assertEquals("Bearer fresh-jwt", second.getHeader("Authorization"))
            assertTrue(
                second.body.readUtf8().contains(""""applicationId":"ai.okou.android.debug""""),
            )

            val third = server.takeRequest()
            assertEquals("DELETE", third.method)
            assertEquals("/api/android-push-registrations", third.path)
            assertTrue(third.body.readUtf8().contains(""""revision":2"""))
        } finally {
            service.close()
            server.shutdown()
        }
    }

    @Test
    fun sessionModelSignOutFencesDeleteBeforeAuthSignOutAndDoesNotTrapOfflineUsers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val events = mutableListOf<String>()
        val auth = TestAuthentication(testAuthenticationState("user-a", "sess-a", "org-a"))
        val service = RecordingPushService()
        val storeFile = temporary.newFolder().resolve("push-signout.preferences_pb")
        val store = AndroidPushStore.create(backgroundScope, { "install-signout" }) { storeFile }
        val foreground = PushForegroundTracker()
        val registrar =
            AndroidPushRegistrar(
                authentication = auth,
                store = store,
                service = service,
                tokenProvider = { PushTokenResult.Available("tok-a") },
                apiOrigin = "https://api.okou.ai",
                applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID,
                notificationsEnabled = { true },
                ensureChannel = {},
                scope = backgroundScope,
                signOutTimeoutMillis = 1_000L,
            )
        registrar.syncNow()
        assertEquals(1, service.registered.size)

        val deleteStarted = CompletableDeferred<Unit>()
        service.unregisterAction = { _, req ->
            events += "delete:${req.revision}"
            deleteStarted.complete(Unit)
        }
        auth.signOutAction = {
            events += "auth-signout"
            auth.state.value = AuthenticationState(initialized = true)
        }

        val viewModelStore = ViewModelStore()
        val appContext = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val cache = ChatCacheStore(appContext, temporary.newFolder(), dispatcher)
        val drafts = PersonalInstructionsDraftStore(appContext, temporary.newFolder(), dispatcher)
        val journal = ComposerJournalStore(appContext, temporary.newFolder(), dispatcher)
        val prefsCache = MemberPreferencesCache({ temporary.newFolder() }, dispatcher)
        val expansion =
            ProjectExpansionStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    temporary.newFolder().resolve("expansion.preferences_pb")
                },
            )
        val defaultModel =
            DefaultModelStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    temporary.newFolder().resolve("default-model.preferences_pb")
                },
                backgroundScope,
            )
        try {
            val model =
                ViewModelProvider(
                    viewModelStore,
                    viewModelFactory {
                        initializer {
                            SessionModel(
                                auth,
                                WorkspaceSessionFactory { identity, tokens ->
                                    appContext.createWorkspaceSession(identity, tokens)
                                },
                                "https://api.okou.ai",
                                cache,
                                drafts,
                                journal,
                                RunControlOwners(),
                                prefsCache,
                                expansion,
                                defaultModel,
                                dispatcher,
                                pushRegistrar = registrar,
                                pushForeground = foreground,
                            )
                        }
                    },
                )[SessionModel::class.java]

            model.foregroundChanged(true)
            runCurrent()
            assertTrue(foreground.shouldSuppress("user-a", "org-a"))

            model.signOut(model.uiState.value.generation)
            runCurrent()
            assertEquals(listOf("delete:2", "auth-signout"), events)
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
            assertNull(store.read().confirmed)

            // Re-sign in and test offline/hanging DELETE timeout: Sign Out must still complete.
            auth.state.value = testAuthenticationState("user-b", "sess-b", "org-b")
            runCurrent()
            registrar.syncNow()
            assertEquals(3L, service.registered.last().second.revision)
            service.unregisterAction = { _, _ ->
                delay(10_000L)
                throw ApiFailure.Network(IOException("offline"))
            }
            model.signOut(model.uiState.value.generation)
            runCurrent()
            advanceTimeBy(1_500L)
            runCurrent()
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
        } finally {
            viewModelStore.clear()
            cache.close()
            drafts.close()
            journal.close()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
