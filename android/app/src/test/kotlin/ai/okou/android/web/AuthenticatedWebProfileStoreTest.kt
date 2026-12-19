package ai.okou.android.web

import android.webkit.WebView
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AuthenticatedWebProfileStoreTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private class RecordingProfileBackend : AuthenticatedWebProfileBackend {
        val cleared = mutableListOf<Pair<String, Boolean>>()
        val attached = mutableListOf<String>()

        override fun attachProfile(webView: WebView, profileName: String): Boolean {
            attached.add(profileName)
            return true
        }

        override suspend fun clearProfileStorage(profileName: String, deleteIfUnused: Boolean) {
            cleared.add(profileName to deleteIfUnused)
        }
    }

    private fun createStore(
        file: File,
        backend: RecordingProfileBackend,
        scope: TestScope,
    ): AuthenticatedWebProfileStore {
        val dataStore = PreferenceDataStoreFactory.create(scope = scope.backgroundScope) { file }
        return AuthenticatedWebProfileStore(
            dataStore = dataStore,
            backend = backend,
            scope = scope.backgroundScope,
        )
    }

    private suspend fun withStore(
        file: File,
        backend: RecordingProfileBackend,
        exercise: suspend (AuthenticatedWebProfileStore) -> Unit,
    ) = coroutineScope {
        val job = Job(coroutineContext[Job])
        val storeScope = CoroutineScope(coroutineContext + job)
        val store =
            AuthenticatedWebProfileStore(
                dataStore = PreferenceDataStoreFactory.create(scope = storeScope) { file },
                backend = backend,
                scope = storeScope,
            )
        try {
            exercise(store)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun firstOpenClearsOrphanedProfileAndMatchingOwnerReusesSession() = runTest {
        val file = File(tempFolder.root, "auth-web-reuse.preferences_pb")
        val backend = RecordingProfileBackend()
        val store = createStore(file, backend, this)
        val owner = AuthenticatedWebOwner("https://api.okou.ai", "user-1", "org-a")

        assertEquals(AuthenticatedWebLoadMode.TransferSso, store.prepareForOpen(owner))
        assertEquals(listOf(AUTHENTICATED_WEB_PROFILE_NAME to false), backend.cleared)

        store.recordAuthenticatedOwner(owner)
        assertEquals(AuthenticatedWebLoadMode.ReuseSession, store.prepareForOpen(owner))
        assertEquals(listOf(AUTHENTICATED_WEB_PROFILE_NAME to false), backend.cleared)
    }

    @Test
    fun workspaceSwitchTriggersFreshSsoWithoutClearingCookies() = runTest {
        val file = File(tempFolder.root, "auth-web-workspace.preferences_pb")
        val backend = RecordingProfileBackend()
        val store = createStore(file, backend, this)
        val orgA = AuthenticatedWebOwner("https://api.okou.ai", "user-1", "org-a")
        val orgB = AuthenticatedWebOwner("https://api.okou.ai", "user-1", "org-b")

        store.recordAuthenticatedOwner(orgA)
        assertEquals(AuthenticatedWebLoadMode.TransferSso, store.prepareForOpen(orgB))
        assertTrue(backend.cleared.isEmpty())

        store.recordAuthenticatedOwner(orgB)
        assertEquals(AuthenticatedWebLoadMode.ReuseSession, store.prepareForOpen(orgB))
    }

    @Test
    fun interruptedWorkspaceSwitchDoesNotReusePreviousWorkspaceSession() = runTest {
        val file = File(tempFolder.root, "auth-web-workspace-interrupted.preferences_pb")
        val backend = RecordingProfileBackend()
        val store = createStore(file, backend, this)
        val orgA = AuthenticatedWebOwner("https://api.okou.ai", "user-1", "org-a")
        val orgB = AuthenticatedWebOwner("https://api.okou.ai", "user-1", "org-b")

        store.recordAuthenticatedOwner(orgA)
        assertEquals(AuthenticatedWebLoadMode.TransferSso, store.prepareForOpen(orgB))
        assertTrue(backend.cleared.isEmpty())

        // Closing mid-transfer before recordAuthenticatedOwner(orgB) leaves the active WebView
        // workspace unknown; returning to orgA must re-transfer rather than reuse orgB's session.
        assertEquals(AuthenticatedWebLoadMode.TransferSso, store.prepareForOpen(orgA))
        assertEquals(listOf(AUTHENTICATED_WEB_PROFILE_NAME to false), backend.cleared)
    }

    @Test
    fun accountOrOriginMismatchClearsProfileBeforeOpenAcrossStoreReopen() = runTest {
        val file = File(tempFolder.root, "auth-web-mismatch.preferences_pb")
        val firstBackend = RecordingProfileBackend()
        withStore(file, firstBackend) { firstStore ->
            firstStore.recordAuthenticatedOwner(
                AuthenticatedWebOwner("https://api.okou.ai", "user-1", "org-a"),
            )
        }

        // Simulate process death mid-sign-out followed by a different user opening WebView.
        val secondBackend = RecordingProfileBackend()
        withStore(file, secondBackend) { secondStore ->
            val user2 = AuthenticatedWebOwner("https://api.okou.ai", "user-2", "org-x")
            assertEquals(AuthenticatedWebLoadMode.TransferSso, secondStore.prepareForOpen(user2))
            assertEquals(listOf(AUTHENTICATED_WEB_PROFILE_NAME to false), secondBackend.cleared)

            // Origin change for same userId also wipes isolated profile before loading.
            secondStore.recordAuthenticatedOwner(user2)
            val stagingUser2 =
                AuthenticatedWebOwner("https://staging-api.omby.ai", "user-2", "org-x")
            assertEquals(
                AuthenticatedWebLoadMode.TransferSso,
                secondStore.prepareForOpen(stagingUser2),
            )
            assertEquals(
                listOf(
                    AUTHENTICATED_WEB_PROFILE_NAME to false,
                    AUTHENTICATED_WEB_PROFILE_NAME to false,
                ),
                secondBackend.cleared,
            )
        }
    }

    @Test
    fun clearAllAndClearCookiesForRetryWipeStorageAndPersistedOwner() = runTest {
        val file = File(tempFolder.root, "auth-web-clear.preferences_pb")
        val backend = RecordingProfileBackend()
        val store = createStore(file, backend, this)
        val owner = AuthenticatedWebOwner("https://api.okou.ai", "user-1", "org-a")

        store.recordAuthenticatedOwner(owner)
        store.clearCookiesForRetry()
        assertEquals(listOf(AUTHENTICATED_WEB_PROFILE_NAME to false), backend.cleared)
        assertEquals(AuthenticatedWebLoadMode.TransferSso, store.prepareForOpen(owner))

        store.recordAuthenticatedOwner(owner)
        store.clearAll()
        assertEquals(
            listOf(
                AUTHENTICATED_WEB_PROFILE_NAME to false,
                AUTHENTICATED_WEB_PROFILE_NAME to false,
                AUTHENTICATED_WEB_PROFILE_NAME to true,
            ),
            backend.cleared,
        )
        assertEquals(AuthenticatedWebLoadMode.TransferSso, store.prepareForOpen(owner))
    }

    @Test
    fun reconcileAccountClearsOnlyWhenSignedOutOrAccountDiffers() = runTest {
        val file = File(tempFolder.root, "auth-web-reconcile.preferences_pb")
        val backend = RecordingProfileBackend()
        val store = createStore(file, backend, this)
        val owner = AuthenticatedWebOwner("https://api.okou.ai", "user-1", "org-a")

        store.recordAuthenticatedOwner(owner)
        store.reconcileAccount("https://api.okou.ai", "user-1")
        assertTrue(backend.cleared.isEmpty())
        assertEquals(AuthenticatedWebLoadMode.ReuseSession, store.prepareForOpen(owner))

        store.reconcileAccount("https://api.okou.ai", "user-2")
        assertEquals(listOf(AUTHENTICATED_WEB_PROFILE_NAME to true), backend.cleared)
        assertEquals(AuthenticatedWebLoadMode.TransferSso, store.prepareForOpen(owner))

        store.recordAuthenticatedOwner(owner)
        store.reconcileAccount("https://api.okou.ai", null)
        assertEquals(
            listOf(
                AUTHENTICATED_WEB_PROFILE_NAME to true,
                AUTHENTICATED_WEB_PROFILE_NAME to false,
                AUTHENTICATED_WEB_PROFILE_NAME to true,
            ),
            backend.cleared,
        )
    }
}
