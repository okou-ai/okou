package ai.okou.android.web

import android.webkit.WebView
import com.clerk.api.Clerk
import com.clerk.api.network.serialization.ClerkResult

internal data class AuthenticatedWebSessionScope(
    val apiOrigin: String,
    val userId: String,
    val sessionId: String,
    val workspaceId: String,
) {
    fun toOwner(): AuthenticatedWebOwner =
        AuthenticatedWebOwner(
            apiOrigin = apiOrigin,
            userId = userId,
            workspaceId = workspaceId,
        )
}

internal enum class AuthenticatedWebTransferResult {
    Success,
    Failed,
}

internal fun interface AuthenticatedWebSessionTransfer {
    suspend fun loadInWebView(
        scope: AuthenticatedWebSessionScope,
        webView: WebView,
        destinationUrl: String,
    ): AuthenticatedWebTransferResult
}

internal object ClerkAuthenticatedWebSessionTransfer : AuthenticatedWebSessionTransfer {
    override suspend fun loadInWebView(
        scope: AuthenticatedWebSessionScope,
        webView: WebView,
        destinationUrl: String,
    ): AuthenticatedWebTransferResult {
        val active = Clerk.activeSession ?: return AuthenticatedWebTransferResult.Failed
        if (
            active.id != scope.sessionId ||
                active.user?.id != scope.userId ||
                active.lastActiveOrganizationId != scope.workspaceId
        ) {
            return AuthenticatedWebTransferResult.Failed
        }
        return when (Clerk.auth.loadInWebView(webView, destinationUrl)) {
            is ClerkResult.Success -> AuthenticatedWebTransferResult.Success
            is ClerkResult.Failure -> AuthenticatedWebTransferResult.Failed
        }
    }
}
