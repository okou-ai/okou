package ai.okou.android.web

import android.webkit.WebView
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AuthenticatedWebProfileStoreTest {
    private class RecordingProfileBackend : AuthenticatedWebProfileBackend {
        val cleared = mutableListOf<Pair<String, Boolean>>()

        override fun attachProfile(webView: WebView, profileName: String): Boolean = true

        override suspend fun clearProfileStorage(profileName: String, deleteIfUnused: Boolean) {
            cleared.add(profileName to deleteIfUnused)
        }
    }

    @Test
    fun clearForTransferWipesCookiesAndStorageWithoutDeletingActiveProfile() = runTest {
        val backend = RecordingProfileBackend()
        val store = AuthenticatedWebProfileStore(backend = backend, scope = backgroundScope)

        store.clearForTransfer()

        assertEquals(listOf(AUTHENTICATED_WEB_PROFILE_NAME to false), backend.cleared)
    }

    @Test
    fun clearAllAndClearAllAsyncRequestProfileDeletion() = runTest {
        val backend = RecordingProfileBackend()
        val store = AuthenticatedWebProfileStore(backend = backend, scope = backgroundScope)

        store.clearAll()
        store.clearAllAsync()
        runCurrent()

        assertEquals(
            listOf(
                AUTHENTICATED_WEB_PROFILE_NAME to true,
                AUTHENTICATED_WEB_PROFILE_NAME to true,
            ),
            backend.cleared,
        )
    }
}
