package ai.okou.android.web

import ai.okou.android.auth.WorkspaceIdentity
import android.util.AndroidRuntimeException
import android.webkit.WebView
import androidx.annotation.UiThread
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal interface AuthenticatedWebProfileBackend {
    @UiThread fun attachProfile(webView: WebView, profileName: String): Boolean

    suspend fun clearProfileStorage(profileName: String, deleteIfUnused: Boolean)
}

internal class AndroidAuthenticatedWebProfileBackend(
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : AuthenticatedWebProfileBackend {
    @UiThread
    override fun attachProfile(webView: WebView, profileName: String): Boolean =
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                WebViewCompat.setProfile(webView, profileName)
                true
            } else {
                false
            }
        } catch (_: AndroidRuntimeException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: IllegalStateException) {
            false
        }

    override suspend fun clearProfileStorage(profileName: String, deleteIfUnused: Boolean) {
        withContext(mainDispatcher) {
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    val profileStore = ProfileStore.getInstance()
                    if (deleteIfUnused) {
                        val deleted =
                            try {
                                val _ = profileStore.deleteProfile(profileName)
                                true
                            } catch (_: IllegalStateException) {
                                // Profile is already loaded in memory or attached to a live WebView
                                // in this process; fall through to wipe its cookies and storage.
                                false
                            }
                        if (deleted) return@withContext
                    }
                    val profile = profileStore.getProfile(profileName) ?: return@withContext
                    val cookieManager = profile.cookieManager
                    suspendCancellableCoroutine { continuation ->
                        cookieManager.removeAllCookies {
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    }
                    cookieManager.flush()
                    profile.webStorage.deleteAllData()
                }
            } catch (_: AndroidRuntimeException) {
                // WebView provider unavailable during cleanup.
            } catch (_: UnsupportedOperationException) {
                // Multi-profile unavailable during cleanup.
            }
        }
    }
}

class AuthenticatedWebProfileStore
internal constructor(
    private val backend: AuthenticatedWebProfileBackend = AndroidAuthenticatedWebProfileBackend(),
    private val scope: CoroutineScope,
    private val profileName: String = AUTHENTICATED_WEB_PROFILE_NAME,
) {
    private val mutex = Mutex()
    private val mutableLaunchToken = MutableStateFlow(UUID.randomUUID().toString())
    internal val launchToken = mutableLaunchToken.asStateFlow()

    internal fun sessionScope(identity: WorkspaceIdentity) =
        AuthenticatedWebSessionScope(
            identity.apiOrigin,
            identity.userId,
            identity.sessionId,
            identity.workspaceId,
            launchToken.value,
        )

    @UiThread
    internal fun attachProfile(webView: WebView): Boolean =
        backend.attachProfile(webView, profileName)

    internal suspend fun clearForTransfer(token: String): Boolean = mutex.withLock {
        if (token != launchToken.value) return@withLock false
        backend.clearProfileStorage(profileName, deleteIfUnused = false)
        token == launchToken.value
    }

    internal suspend fun clearAll() {
        mutex.withLock { backend.clearProfileStorage(profileName, deleteIfUnused = true) }
    }

    internal fun clearAllAsync() {
        // Revoke active and queued launches before scheduling the isolated storage wipe.
        mutableLaunchToken.value = UUID.randomUUID().toString()
        scope.launch {
            try {
                clearAll()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Next authenticated open wipes the isolated profile before SSO transfer.
            }
        }
    }
}
