package ai.okou.android.web

import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.chat.parseMailtoUri
import java.util.Base64
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val CLERK_TRANSFER_STATUS_PARAM = "__clerk_status"
internal const val CLERK_TRANSFER_FAILED_STATUS = "session_transfer_failed"

internal sealed interface AuthenticatedWebNavigationDecision {
    data object FailClosed : AuthenticatedWebNavigationDecision

    data object AllowInWebView : AuthenticatedWebNavigationDecision

    data class OpenExternal(val url: HttpUrl) : AuthenticatedWebNavigationDecision

    data class OpenMailto(val uri: String) : AuthenticatedWebNavigationDecision

    data object BlockUnsafe : AuthenticatedWebNavigationDecision
}

internal sealed interface AuthenticatedWebPopupDecision {
    data class OpenExternal(val url: HttpUrl) : AuthenticatedWebPopupDecision

    data class OpenMailto(val uri: String) : AuthenticatedWebPopupDecision

    data object Block : AuthenticatedWebPopupDecision
}

internal fun extractClerkFrontendApiHost(publishableKey: String): String? {
    val encoded =
        when {
            publishableKey.startsWith("pk_live_") -> publishableKey.removePrefix("pk_live_")
            publishableKey.startsWith("pk_test_") -> publishableKey.removePrefix("pk_test_")
            else -> return null
        }
    if (encoded.isEmpty()) return null
    val normalized = encoded.replace('-', '+').replace('_', '/')
    val padded =
        when (normalized.length % 4) {
            0 -> normalized
            2 -> "$normalized=="
            3 -> "$normalized="
            else -> return null
        }
    val decoded =
        try {
            String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return null
        }
    if (!decoded.endsWith("$")) return null
    val rawHost = decoded.dropLast(1)
    if (rawHost.isEmpty() || rawHost.any { it.isWhitespace() || it in "/?#:@" }) return null
    val parsed = "https://$rawHost".toHttpUrlOrNull() ?: return null
    if (parsed.encodedPath != "/" || parsed.encodedQuery != null || parsed.fragment != null) {
        return null
    }
    return parsed.host.lowercase(Locale.ROOT)
}

class AuthenticatedWebPolicy
internal constructor(
    webOrigin: HttpUrl,
    clerkFrontendApiHost: String?,
) {
    private val normalizedWebOriginKey: String = TrustedPlatformUrls.originKey(webOrigin)
    private val normalizedClerkHost: String? =
        clerkFrontendApiHost?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    internal fun isSameWebOrigin(url: HttpUrl): Boolean =
        (url.scheme == "https" || url.scheme == "http") &&
            url.username.isEmpty() &&
            url.password.isEmpty() &&
            TrustedPlatformUrls.originKey(url) == normalizedWebOriginKey

    internal fun isClerkFrontendApiOrigin(url: HttpUrl): Boolean =
        normalizedClerkHost != null &&
            url.scheme == "https" &&
            url.port == 443 &&
            url.username.isEmpty() &&
            url.password.isEmpty() &&
            url.host.lowercase(Locale.ROOT) == normalizedClerkHost

    fun isAllowedDestination(url: HttpUrl): Boolean {
        if (!isSameWebOrigin(url)) return false
        if (url.queryParameter(CLERK_TRANSFER_STATUS_PARAM) == CLERK_TRANSFER_FAILED_STATUS) {
            return false
        }
        val path = url.encodedPath.lowercase(Locale.ROOT)
        return !isAuthFormPath(path)
    }

    fun stripClerkQueryParams(url: HttpUrl): HttpUrl {
        val clerkParams =
            url.queryParameterNames.filter { it.startsWith("__clerk", ignoreCase = true) }
        if (clerkParams.isEmpty()) return url
        val builder = url.newBuilder()
        for (name in clerkParams) {
            builder.removeAllQueryParameters(name)
        }
        return builder.build()
    }

    internal fun isSafeDisplayTitle(rawTitle: String?): Boolean {
        val title = rawTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val lower = title.lowercase(Locale.ROOT)
        if (lower == "about:blank") return false
        if (lower.startsWith("http://") || lower.startsWith("https://")) return false
        if (normalizedClerkHost != null && lower.contains(normalizedClerkHost)) return false
        return true
    }

    internal fun decideMainFrameNavigation(rawUrl: String): AuthenticatedWebNavigationDecision {
        val parsed = rawUrl.toHttpUrlOrNull()
        if (parsed == null) {
            val mailto = parseMailtoUri(rawUrl)
            return if (mailto != null) {
                AuthenticatedWebNavigationDecision.OpenMailto(mailto)
            } else {
                AuthenticatedWebNavigationDecision.BlockUnsafe
            }
        }
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            return AuthenticatedWebNavigationDecision.BlockUnsafe
        }
        // Inspect Clerk session-transfer failure before any redirect strips query parameters.
        if (parsed.queryParameter(CLERK_TRANSFER_STATUS_PARAM) == CLERK_TRANSFER_FAILED_STATUS) {
            return AuthenticatedWebNavigationDecision.FailClosed
        }
        if (isSameWebOrigin(parsed)) {
            val path = parsed.encodedPath.lowercase(Locale.ROOT)
            return if (isAuthFormPath(path)) {
                AuthenticatedWebNavigationDecision.FailClosed
            } else {
                AuthenticatedWebNavigationDecision.AllowInWebView
            }
        }
        if (isClerkFrontendApiOrigin(parsed)) {
            return AuthenticatedWebNavigationDecision.AllowInWebView
        }
        return AuthenticatedWebNavigationDecision.OpenExternal(stripClerkQueryParams(parsed))
    }

    internal fun decidePopupNavigation(rawUrl: String): AuthenticatedWebPopupDecision {
        val parsed = rawUrl.toHttpUrlOrNull()
        if (parsed == null) {
            val mailto = parseMailtoUri(rawUrl)
            return if (mailto != null) {
                AuthenticatedWebPopupDecision.OpenMailto(mailto)
            } else {
                AuthenticatedWebPopupDecision.Block
            }
        }
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            return AuthenticatedWebPopupDecision.Block
        }
        if (isClerkFrontendApiOrigin(parsed)) {
            return AuthenticatedWebPopupDecision.Block
        }
        return AuthenticatedWebPopupDecision.OpenExternal(stripClerkQueryParams(parsed))
    }

    companion object {
        fun forApp(webOrigin: String, publishableKey: String): AuthenticatedWebPolicy =
            AuthenticatedWebPolicy(
                webOrigin = requireNotNull(webOrigin.toHttpUrlOrNull()),
                clerkFrontendApiHost = extractClerkFrontendApiHost(publishableKey),
            )

        private fun isAuthFormPath(lowercasePath: String): Boolean =
            lowercasePath == "/sign-in" ||
                lowercasePath.startsWith("/sign-in/") ||
                lowercasePath == "/sign-up" ||
                lowercasePath.startsWith("/sign-up/")
    }
}
