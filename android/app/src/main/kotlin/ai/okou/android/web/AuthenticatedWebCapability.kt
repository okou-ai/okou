package ai.okou.android.web

import android.content.Context
import android.util.AndroidRuntimeException
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

internal const val AUTHENTICATED_WEB_PROFILE_NAME = "okou-auth-web"
internal const val MINIMUM_AUTHENTICATED_WEBVIEW_CHROMIUM_MAJOR = 138

internal fun parseWebViewMajorVersion(versionName: String?): Int? {
    val raw = versionName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val majorSegment = raw.substringBefore('.')
    if (majorSegment.isEmpty() || !majorSegment.all(Char::isDigit)) return null
    return majorSegment.toIntOrNull()
}

internal fun isAuthenticatedWebViewVersionSupported(versionName: String?): Boolean {
    val major = parseWebViewMajorVersion(versionName) ?: return false
    return major >= MINIMUM_AUTHENTICATED_WEBVIEW_CHROMIUM_MAJOR
}

internal fun isMultiProfileSupported(): Boolean =
    try {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    } catch (_: AndroidRuntimeException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }

internal fun canOpenInAppAuthWeb(
    resolveVersionName: () -> String?,
    checkMultiProfileSupported: () -> Boolean,
): Boolean =
    isAuthenticatedWebViewVersionSupported(resolveVersionName()) && checkMultiProfileSupported()

internal fun canOpenInAppAuthWeb(context: Context): Boolean =
    canOpenInAppAuthWeb(
        resolveVersionName = {
            try {
                WebViewCompat.getCurrentWebViewPackage(context)?.versionName
            } catch (_: AndroidRuntimeException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            }
        },
        checkMultiProfileSupported = ::isMultiProfileSupported,
    )
