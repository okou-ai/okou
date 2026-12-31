package ai.okou.android.web

import ai.okou.android.auth.Authentication
import android.webkit.WebView
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope

/** Exercise the real store without requiring an installed WebView provider. */
class TestAuthenticatedWebProfile(authentication: Authentication, scope: CoroutineScope) {
    val attachedProfiles = CopyOnWriteArrayList<String>()
    val cleared = CopyOnWriteArrayList<Pair<String, Boolean>>()
    var attachSucceeds = true
    var onTransferClear: () -> Unit = {}

    private val backend =
        object : AuthenticatedWebProfileBackend {
            override fun attachProfile(webView: WebView, profileName: String): Boolean {
                attachedProfiles.add(profileName)
                return attachSucceeds
            }

            override suspend fun clearProfileStorage(profileName: String, deleteIfUnused: Boolean) {
                cleared.add(profileName to deleteIfUnused)
                if (!deleteIfUnused) onTransferClear()
            }
        }

    val store = AuthenticatedWebProfileStore(authentication, backend, scope)

    suspend fun prepareTransfer(request: AuthenticatedWebSessionScope): Boolean =
        store.prepareTransfer(request)
}
