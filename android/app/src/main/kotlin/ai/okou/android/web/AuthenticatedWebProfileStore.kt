package ai.okou.android.web

import android.util.AndroidRuntimeException
import android.webkit.WebView
import androidx.annotation.UiThread
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class AuthenticatedWebOwner(
    val apiOrigin: String,
    val userId: String,
    val workspaceId: String,
)

internal enum class AuthenticatedWebLoadMode {
    ReuseSession,
    TransferSso,
}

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
    private val dataStore: DataStore<Preferences>,
    private val backend: AuthenticatedWebProfileBackend = AndroidAuthenticatedWebProfileBackend(),
    private val scope: CoroutineScope,
    private val profileName: String = AUTHENTICATED_WEB_PROFILE_NAME,
) {
    private val mutex = Mutex()

    @UiThread
    internal fun attachProfile(webView: WebView): Boolean =
        backend.attachProfile(webView, profileName)

    internal suspend fun prepareForOpen(owner: AuthenticatedWebOwner): AuthenticatedWebLoadMode =
        mutex.withLock {
            val previous = readOwner()
            when {
                previous == null -> {
                    backend.clearProfileStorage(profileName, deleteIfUnused = false)
                    AuthenticatedWebLoadMode.TransferSso
                }
                previous.apiOrigin != owner.apiOrigin || previous.userId != owner.userId -> {
                    backend.clearProfileStorage(profileName, deleteIfUnused = false)
                    writeOwner(null)
                    AuthenticatedWebLoadMode.TransferSso
                }
                previous.workspaceId != owner.workspaceId -> {
                    writeOwner(null)
                    AuthenticatedWebLoadMode.TransferSso
                }
                else -> AuthenticatedWebLoadMode.ReuseSession
            }
        }

    internal suspend fun recordAuthenticatedOwner(owner: AuthenticatedWebOwner) {
        mutex.withLock { writeOwner(owner) }
    }

    internal suspend fun clearCookiesForRetry() {
        mutex.withLock {
            backend.clearProfileStorage(profileName, deleteIfUnused = false)
            writeOwner(null)
        }
    }

    internal suspend fun clearAll() {
        mutex.withLock {
            backend.clearProfileStorage(profileName, deleteIfUnused = true)
            writeOwner(null)
        }
    }

    internal fun clearAllAsync() {
        scope.launch {
            try {
                clearAll()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Pre-open owner verification repeats cleanup before any authenticated load.
            }
        }
    }

    internal suspend fun reconcileAccount(apiOrigin: String, userId: String?) {
        mutex.withLock {
            val previous = readOwner() ?: return@withLock
            if (userId == null || previous.apiOrigin != apiOrigin || previous.userId != userId) {
                backend.clearProfileStorage(profileName, deleteIfUnused = true)
                writeOwner(null)
            }
        }
    }

    internal fun reconcileAccountAsync(apiOrigin: String, userId: String?) {
        scope.launch {
            try {
                reconcileAccount(apiOrigin, userId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Pre-open owner verification repeats cleanup before any authenticated load.
            }
        }
    }

    private suspend fun readOwner(): AuthenticatedWebOwner? {
        val preferences = dataStore.data.first()
        val apiOrigin = preferences[KEY_API_ORIGIN]?.takeIf { it.isNotEmpty() } ?: return null
        val userId = preferences[KEY_USER_ID]?.takeIf { it.isNotEmpty() } ?: return null
        val workspaceId = preferences[KEY_WORKSPACE_ID]?.takeIf { it.isNotEmpty() } ?: return null
        return AuthenticatedWebOwner(
            apiOrigin = apiOrigin,
            userId = userId,
            workspaceId = workspaceId,
        )
    }

    private suspend fun writeOwner(owner: AuthenticatedWebOwner?) {
        dataStore.edit { preferences ->
            if (owner == null) {
                preferences.remove(KEY_API_ORIGIN)
                preferences.remove(KEY_USER_ID)
                preferences.remove(KEY_WORKSPACE_ID)
            } else {
                preferences[KEY_API_ORIGIN] = owner.apiOrigin
                preferences[KEY_USER_ID] = owner.userId
                preferences[KEY_WORKSPACE_ID] = owner.workspaceId
            }
        }
    }

    private companion object {
        val KEY_API_ORIGIN = stringPreferencesKey("api_origin")
        val KEY_USER_ID = stringPreferencesKey("user_id")
        val KEY_WORKSPACE_ID = stringPreferencesKey("workspace_id")
    }
}
