package ai.okou.android.web

import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.AuthenticationState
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
import android.webkit.WebView
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class AuthenticatedWebSessionCleanupTest {
    @get:Rule val temporary = TemporaryFolder()

    @After
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    private class RecordingProfileBackend : AuthenticatedWebProfileBackend {
        val cleared = mutableListOf<Pair<String, Boolean>>()

        override fun attachProfile(webView: WebView, profileName: String): Boolean = true

        override suspend fun clearProfileStorage(profileName: String, deleteIfUnused: Boolean) {
            cleared.add(profileName to deleteIfUnused)
        }
    }

    @Test
    fun sessionModelSignOutAndAccountChangeClearIsolatedWebProfile() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val backend = RecordingProfileBackend()
        val profileStore =
            AuthenticatedWebProfileStore(
                dataStore =
                    PreferenceDataStoreFactory.create(scope = backgroundScope) {
                        temporary.newFolder().resolve("auth-web.preferences_pb")
                    },
                backend = backend,
                scope = backgroundScope,
            )
        val ownerA = AuthenticatedWebOwner("https://api.okou.ai", "user-a", "org-a")
        val ownerB = AuthenticatedWebOwner("https://api.okou.ai", "user-b", "org-b")
        profileStore.recordAuthenticatedOwner(ownerA)

        val auth = TestAuthentication(testAuthenticationState("user-a", "sess-a", "org-a"))
        auth.signOutAction = { auth.state.value = AuthenticationState(initialized = true) }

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
                                authenticatedWebProfileStore = profileStore,
                            )
                        }
                    },
                )[SessionModel::class.java]

            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertTrue(backend.cleared.isEmpty())

            // Explicit sign-out clears the isolated profile and persisted owner.
            model.signOut(model.uiState.value.generation)
            runCurrent()
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
            assertTrue(backend.cleared.any { it == (AUTHENTICATED_WEB_PROFILE_NAME to true) })
            assertEquals(AuthenticatedWebLoadMode.TransferSso, profileStore.prepareForOpen(ownerA))

            // Signing in as user-b while persisted owner was stale user-a reconciles and clears.
            val clearCountBeforeSignInB = backend.cleared.size
            profileStore.recordAuthenticatedOwner(ownerA)
            auth.state.value = testAuthenticationState("user-b", "sess-b", "org-b")
            runCurrent()
            assertTrue(backend.cleared.size > clearCountBeforeSignInB)

            // Direct account replacement from user-b to user-c also clears via reconcile.
            val clearCountBeforeReplace = backend.cleared.size
            profileStore.recordAuthenticatedOwner(ownerB)
            auth.state.value = testAuthenticationState("user-c", "sess-c", "org-c")
            runCurrent()
            assertTrue(backend.cleared.size > clearCountBeforeReplace)
            assertEquals(AuthenticatedWebLoadMode.TransferSso, profileStore.prepareForOpen(ownerB))
        } finally {
            viewModelStore.clear()
        }
    }
}
