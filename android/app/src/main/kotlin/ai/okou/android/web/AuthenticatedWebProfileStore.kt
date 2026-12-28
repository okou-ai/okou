package ai.okou.android.web

import ai.okou.android.api.generated.OrganizationRole
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.NativeSession
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.effectiveForSession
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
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
    private val authentication: Authentication,
    private val backend: AuthenticatedWebProfileBackend = AndroidAuthenticatedWebProfileBackend(),
    private val scope: CoroutineScope,
    private val profileName: String = AUTHENTICATED_WEB_PROFILE_NAME,
) {
    // Organization only distinguishes admin from member. The chooser and Clerk know
    // the exact role, including custom roles that share the same member classification.
    private data class Role(val admin: Boolean, val exact: String? = null) {
        constructor(role: String) : this(role == "org:admin", role)

        fun agreesWith(other: Role): Boolean =
            admin == other.admin && (exact == null || other.exact == null || exact == other.exact)
    }

    private val mutex = Mutex()
    private val mutableLaunchToken = MutableStateFlow(UUID.randomUUID().toString())
    internal val launchToken = mutableLaunchToken.asStateFlow()

    // A refresh can confirm access before Clerk publishes it to the SDK state flow.
    private var observed: AuthenticationState? = null
    private var confirmed: MembershipAccess? = null
    private var pendingRole: Role? = null
    // A workspace can be rebuilt while the same sign-in is waiting for Clerk. Compare
    // each response with the last read from that source, never with a rebuilt UI cache.
    private var organizationRole: Role? = null
    private var chooserRole: Role? = null

    private fun AuthenticationState.webSession() = session?.takeIf {
        initialized && complete && !failed && it.active && it.workspaceId != null
    }

    @UiThread
    internal fun syncAuthentication(): NativeSession? {
        val current = authentication.state.value.effectiveForSession()
        val session = current.webSession()
        val previous = observed
        if (current == previous) return session
        observed = current
        val selected = current.membershipAccess?.firstOrNull()
        val previousSession = previous?.webSession()
        if (session == null || session != previousSession) {
            val signedOut = current.initialized && !current.failed && current.session == null
            if (previousSession != null || signedOut) clearAllAsync()
            confirmed = selected
        } else if (previous.membershipAccess != current.membershipAccess) {
            observeMembership(selected)
        }
        return session
    }

    @UiThread
    internal fun confirmMembership(access: MembershipAccess?) {
        // A refresh may still return the old role. Leave the retry on screen in that case.
        if (access != null && pendingRole?.agreesWith(Role(access.role)) == false) return
        observeMembership(access)
    }

    private fun observeMembership(access: MembershipAccess?) {
        if (access != null && pendingRole?.agreesWith(Role(access.role)) == true) {
            pendingRole = null
        } else if (access == null || confirmed != access) {
            // A distinct SDK change invalidates even a launch waiting on a role refresh.
            // Keep the role requirement for the next launch until it is confirmed.
            revoke(pendingRole)
        }
        confirmed = access
    }

    @UiThread
    internal fun observeRole(role: OrganizationRole) {
        val current = Role(role == OrganizationRole.ADMIN)
        observeRole(current, organizationRole)
        organizationRole = current
    }

    @UiThread
    internal fun observeRole(role: String) {
        val current = Role(role)
        observeRole(current, chooserRole)
        chooserRole = current
    }

    private fun observeRole(role: Role, previous: Role?) {
        if (previous == role) return
        val expected = pendingRole
        if (expected != null) {
            if (expected.agreesWith(role)) {
                if (role.exact != null) pendingRole = role
                return
            }
            if (previous == null) return
        }
        // Clerk may have already invalidated the intermediate role this read supersedes.
        val known =
            confirmed?.let { Role(it.role) }
                ?: previous
                ?: chooserRole
                ?: organizationRole
                ?: return
        if (known.agreesWith(role)) pendingRole = null else revoke(role)
    }

    @UiThread
    internal fun sessionScope(identity: WorkspaceIdentity): AuthenticatedWebSessionScope {
        syncAuthentication()
        return AuthenticatedWebSessionScope(
            identity.apiOrigin,
            identity.userId,
            identity.sessionId,
            identity.workspaceId,
            launchToken.value,
        )
    }

    private fun currentSession(request: AuthenticatedWebSessionScope) =
        syncAuthentication()?.takeIf {
            it.userId == request.userId &&
                it.sessionId == request.sessionId &&
                it.workspaceId == request.workspaceId &&
                launchToken.value == request.launchToken
        }

    @UiThread
    internal fun isCurrent(request: AuthenticatedWebSessionScope) = currentSession(request) != null

    internal fun validity(request: AuthenticatedWebSessionScope) =
        combine(authentication.state, launchToken) { _, _ -> isCurrent(request) }

    @UiThread
    internal fun attachProfile(webView: WebView): Boolean =
        backend.attachProfile(webView, profileName)

    // The intent identifies a launch request. Only a confirmed role may proceed to SSO.
    @UiThread
    internal suspend fun prepareTransfer(request: AuthenticatedWebSessionScope): Boolean {
        val session = currentSession(request) ?: return false
        if (pendingRole != null) {
            val refreshed = authentication.refresh(session)
            currentCoroutineContext().ensureActive()
            if (!isCurrent(request)) return false
            // The SDK may have already confirmed this request while refresh was suspended.
            if (pendingRole != null && refreshed?.workspaceId == request.workspaceId) {
                confirmMembership(refreshed)
            }
        }
        return mutex.withLock {
            if (!isCurrent(request) || pendingRole != null) return@withLock false
            backend.clearProfileStorage(profileName, deleteIfUnused = false)
            isCurrent(request)
        }
    }

    internal suspend fun clearAll() {
        mutex.withLock { backend.clearProfileStorage(profileName, deleteIfUnused = true) }
    }

    @UiThread
    internal fun clearAllAsync() {
        organizationRole = null
        chooserRole = null
        revoke(null)
    }

    private fun revoke(role: Role?) {
        confirmed = null
        pendingRole = role
        // Revoke active and queued launches before scheduling the isolated storage wipe.
        mutableLaunchToken.value = UUID.randomUUID().toString()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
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
