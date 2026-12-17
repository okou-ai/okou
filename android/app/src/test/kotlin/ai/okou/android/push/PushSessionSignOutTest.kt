package ai.okou.android.push

import ai.okou.android.TestAndroidPushService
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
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
@Config(sdk = [35], application = TestOkouApplication::class)
class PushSessionSignOutTest {
    @get:Rule val temporary = TemporaryFolder()

    @After
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    private class RecordingPushService : TestAndroidPushService() {
        val registered = mutableListOf<Pair<NativeSession, RegisterAndroidPushRequest>>()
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
            unregisterAction(session, request)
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

        service.unregisterAction = { _, req -> events += "delete:${req.revision}" }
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
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertTrue(foreground.shouldSuppress("user-a", "org-a"))
            assertNotNull(foreground.warmerFor("user-a", "org-a"))

            // Hold Clerk sign-out open after DELETE completes: while signingOut is true,
            // foreground suppression and warmers are detached, and concurrent onForeground /
            // onNewToken calls must not re-register over the sign-out DELETE tombstone.
            val signOutEntered = CompletableDeferred<Unit>()
            val releaseSignOut = CompletableDeferred<Unit>()
            auth.signOutAction = {
                events += "auth-signout"
                signOutEntered.complete(Unit)
                releaseSignOut.await()
                auth.state.value = AuthenticationState(initialized = true)
            }
            model.signOut(model.uiState.value.generation)
            runCurrent()
            assertTrue(signOutEntered.isCompleted)
            assertTrue(model.uiState.value.signingOut)
            assertFalse(foreground.shouldSuppress("user-a", "org-a"))
            assertNull(foreground.warmerFor("user-a", "org-a"))

            model.foregroundChanged(true)
            registrar.onNewToken("tok-during-signout")
            runCurrent()
            assertEquals(1, service.registered.size)

            releaseSignOut.complete(Unit)
            runCurrent()
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
            assertEquals(listOf("delete:2", "auth-signout"), events)
            assertNull(store.read().confirmed)

            // Re-sign in and test rejected Clerk sign-out: registration and foreground
            // suppression recover when the session stays active.
            auth.state.value = testAuthenticationState("user-b", "sess-b", "org-b")
            runCurrent()
            assertEquals("user-b", model.uiState.value.ready?.identity?.userId)
            assertTrue(foreground.shouldSuppress("user-b", "org-b"))
            registrar.syncNow()
            assertEquals(3L, service.registered.last().second.revision)
            service.registerAction = { _, _ -> }
            // Even when the sign-out DELETE loses its HTTP response (leaving confirmed.revision = 3
            // behind store.revision = 4), a rejected Clerk sign-out must re-POST at revision 5.
            service.unregisterAction = { _, _ ->
                throw ApiFailure.Network(IOException("lost signout delete response"))
            }
            auth.signOutAction = { throw IllegalStateException("clerk signout rejected") }
            model.signOut(model.uiState.value.generation)
            runCurrent()
            assertFalse(model.uiState.value.signingOut)
            assertNotNull(model.uiState.value.entryFailure)
            assertTrue(foreground.shouldSuppress("user-b", "org-b"))
            assertNotNull(foreground.warmerFor("user-b", "org-b"))
            assertEquals(
                PushRegistrationState.Registered("install-signout", 5L),
                registrar.state.value,
            )
            assertEquals(5L, service.registered.last().second.revision)

            // An in-flight onNewToken POST is cancelled immediately when Sign Out starts so it
            // cannot hold operationMutex past signOutTimeoutMillis.
            val rotatePostEntered = CompletableDeferred<Unit>()
            service.registerAction = { _, _ ->
                rotatePostEntered.complete(Unit)
                delay(10_000L)
            }
            val rotateInFlight = launch { registrar.onNewToken("tok-hanging-rotate") }
            runCurrent()
            assertTrue(rotatePostEntered.isCompleted)
            val signOutDeleteRevisions = mutableListOf<Long>()
            service.unregisterAction = { _, req -> signOutDeleteRevisions += req.revision }
            auth.signOutAction = { throw IllegalStateException("keep session for offline check") }
            model.signOut(model.uiState.value.generation)
            runCurrent()
            assertTrue(rotateInFlight.isCompleted)
            assertEquals(listOf(7L), signOutDeleteRevisions)

            // Offline/hanging DELETE times out cleanly without trapping Sign Out.
            service.registerAction = { _, _ -> }
            val hangingDelete = CompletableDeferred<Unit>()
            service.unregisterAction = { _, _ ->
                hangingDelete.complete(Unit)
                delay(10_000L)
                throw ApiFailure.Network(IOException("offline"))
            }
            auth.signOutAction = { auth.state.value = AuthenticationState(initialized = true) }
            model.signOut(model.uiState.value.generation)
            runCurrent()
            assertTrue(hangingDelete.isCompleted)
            assertTrue(model.uiState.value.signingOut)
            advanceTimeBy(1_500L)
            runCurrent()
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)

            // A workspace stuck in SessionStage.Unavailable must not suppress foreground banners.
            auth.refreshAction = { throw ApiFailure.IncompatibleResponse() }
            auth.state.value = testAuthenticationState("user-c", "sess-c", "org-a")
            runCurrent()
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
            assertFalse(foreground.shouldSuppress("user-c", "org-a"))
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
