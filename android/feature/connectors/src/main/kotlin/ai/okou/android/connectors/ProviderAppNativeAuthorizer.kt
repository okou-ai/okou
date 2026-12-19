package ai.okou.android.connectors

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.net.toUri
import java.security.MessageDigest
import okhttp3.HttpUrl

internal const val STRAVA_PACKAGE_NAME = "com.strava"
private const val STRAVA_MOBILE_AUTHORIZE_URI = "https://www.strava.com/oauth/mobile/authorize"

internal const val DROPBOX_PACKAGE_NAME = "com.dropbox.android"
internal const val DROPBOX_ACTION_AUTHENTICATE_V2 = "com.dropbox.android.AUTHENTICATE_V2"
internal const val DROPBOX_PKCE_CODE_MARKER = "oauth2code:"
internal const val DROPBOX_SDK_JAVA_VERSION = "7.0.0"

internal const val DROPBOX_EXTRA_CONSUMER_KEY = "CONSUMER_KEY"
internal const val DROPBOX_EXTRA_CONSUMER_SIG = "CONSUMER_SIG"
internal const val DROPBOX_EXTRA_CALLING_PACKAGE = "CALLING_PACKAGE"
internal const val DROPBOX_EXTRA_CALLING_CLASS = "CALLING_CLASS"
internal const val DROPBOX_EXTRA_AUTH_STATE = "AUTH_STATE"
internal const val DROPBOX_EXTRA_AUTH_QUERY_PARAMS = "AUTH_QUERY_PARAMS"
internal const val DROPBOX_EXTRA_TARGET_SDK_VERSION = "TARGET_SDK_VERSION"
internal const val DROPBOX_EXTRA_DROPBOX_SDK_JAVA_VERSION = "DROPBOX_SDK_JAVA_VERSION"

internal const val DROPBOX_EXTRA_ACCESS_TOKEN = "ACCESS_TOKEN"
internal const val DROPBOX_EXTRA_ACCESS_SECRET = "ACCESS_SECRET"
internal const val DROPBOX_EXTRA_UID = "UID"
internal const val DROPBOX_EXTRA_REFRESH_TOKEN = "REFRESH_TOKEN"
internal const val DROPBOX_EXTRA_EXPIRES_AT = "EXPIRES_AT"
internal const val DROPBOX_EXTRA_SCOPE = "SCOPE"

// SHA-256 of Dropbox's production Android signing certificate
// (C=US, ST=CA, L=San Francisco, O=Dropbox, CN=Tom Meyer, valid 2010-2040;
// DbxOfficialAppConnector.DROPBOX_APP_SIGNATURES[0]).
// DROPBOX_APP_SIGNATURES[1] ("Android Debug") is intentionally excluded.
private val DROPBOX_PRODUCTION_SIGNING_CERT_SHA256: ByteArray =
    byteArrayOf(
        0x34.toByte(),
        0x67.toByte(),
        0xb9.toByte(),
        0x09.toByte(),
        0xbe.toByte(),
        0x2a.toByte(),
        0x57.toByte(),
        0x70.toByte(),
        0x43.toByte(),
        0xbb.toByte(),
        0x77.toByte(),
        0x40.toByte(),
        0x63.toByte(),
        0x88.toByte(),
        0x32.toByte(),
        0x0d.toByte(),
        0xf8.toByte(),
        0x82.toByte(),
        0x27.toByte(),
        0x6c.toByte(),
        0x93.toByte(),
        0x7d.toByte(),
        0x09.toByte(),
        0x68.toByte(),
        0x9c.toByte(),
        0x4d.toByte(),
        0x89.toByte(),
        0x41.toByte(),
        0x93.toByte(),
        0x98.toByte(),
        0x4c.toByte(),
        0x01.toByte(),
    )

private val PROVIDER_APP_NATIVE_CONNECTOR_SLUGS: Set<String> = setOf("strava", "dropbox")

internal fun isProviderAppNativeConnector(slug: String): Boolean =
    slug in PROVIDER_APP_NATIVE_CONNECTOR_SLUGS

internal fun isAndroidNativeConnector(slug: String): Boolean =
    isGoogleNativeConnector(slug) || isProviderAppNativeConnector(slug)

data class DropboxAuthorizationReturn(val authState: String, val code: String)

fun dropboxCallbackScheme(appKey: String?): String? =
    appKey?.trim()?.takeIf(String::isNotEmpty)?.let { "db-$it" }

fun extractDropboxAuthorizationReturn(
    intent: Intent?,
    expectedScheme: String? = null,
): DropboxAuthorizationReturn? {
    if (intent == null) return null
    if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
    if (expectedScheme != null) {
        if (!expectedScheme.startsWith("db-") || expectedScheme.length <= 3) return null
        val scheme = intent.data?.scheme
        if (scheme != null && scheme != expectedScheme) return null
    }
    val tokenType = safeIntentStringExtra(intent, DROPBOX_EXTRA_ACCESS_TOKEN)
    val code = safeIntentStringExtra(intent, DROPBOX_EXTRA_ACCESS_SECRET)?.trim()
    val uid = safeIntentStringExtra(intent, DROPBOX_EXTRA_UID)?.trim()
    val authState = safeIntentStringExtra(intent, DROPBOX_EXTRA_AUTH_STATE)?.trim()
    // Accept only the documented PKCE authorization code marker ("oauth2code:").
    // Never accept legacy implicit-flow access tokens ("oauth2:").
    if (
        tokenType != DROPBOX_PKCE_CODE_MARKER ||
            code.isNullOrEmpty() ||
            uid.isNullOrEmpty() ||
            authState.isNullOrEmpty()
    ) {
        return null
    }
    return DropboxAuthorizationReturn(authState = authState, code = code)
}

fun clearDropboxAuthorizationExtras(intent: Intent?) {
    if (intent == null) return
    try {
        intent.removeExtra(DROPBOX_EXTRA_ACCESS_TOKEN)
        intent.removeExtra(DROPBOX_EXTRA_ACCESS_SECRET)
        intent.removeExtra(DROPBOX_EXTRA_UID)
        intent.removeExtra(DROPBOX_EXTRA_AUTH_STATE)
        intent.removeExtra(DROPBOX_EXTRA_REFRESH_TOKEN)
        intent.removeExtra(DROPBOX_EXTRA_EXPIRES_AT)
        intent.removeExtra(DROPBOX_EXTRA_SCOPE)
        intent.removeExtra(DROPBOX_EXTRA_CONSUMER_KEY)
    } catch (_: RuntimeException) {
        // Ignore malformed external intent extras.
    }
}

private fun safeIntentStringExtra(intent: Intent, key: String): String? =
    try {
        intent.getStringExtra(key)
    } catch (_: RuntimeException) {
        null
    }

internal fun buildDropboxPkceAuthState(codeChallenge: String, scope: String?): String =
    buildString {
        append("oauth2code:")
        append(codeChallenge)
        append(":S256:offline")
        scope?.trim()?.takeIf(String::isNotEmpty)?.let {
            append(':')
            append(it)
        }
    }

internal fun buildDropboxAuthQueryParams(codeChallenge: String, scope: String?): String =
    buildString {
        append("code_challenge=")
        append(codeChallenge)
        append("&code_challenge_method=S256&token_access_type=offline&response_type=code")
        scope?.trim()?.takeIf(String::isNotEmpty)?.let {
            append("&scope=")
            append(it)
        }
    }

internal fun isValidStravaMobileAuthorizationUrl(url: HttpUrl): Boolean =
    url.isHttps &&
        url.host == "www.strava.com" &&
        url.encodedPath == "/oauth/mobile/authorize" &&
        url.username.isEmpty() &&
        url.password.isEmpty() &&
        url.fragment == null &&
        url.port == 443 &&
        url.queryParameter("response_type") == "code" &&
        !url.queryParameter("state").isNullOrBlank()

internal fun constantTimeEquals(expected: String, actual: String): Boolean =
    MessageDigest.isEqual(
        expected.toByteArray(Charsets.UTF_8),
        actual.toByteArray(Charsets.UTF_8),
    )

interface ProviderAppNativeAuthorizer {
    val dropboxAppKey: String?
        get() = null

    fun isAvailable(context: Context, slug: String): Boolean = false

    fun launchStrava(context: Context, url: HttpUrl): Boolean = false

    fun launchDropbox(context: Context, request: ConnectorAuthorization.DropboxNative): Boolean =
        false
}

val LocalProviderAppNativeAuthorizer =
    staticCompositionLocalOf<ProviderAppNativeAuthorizer> { AndroidProviderAppNativeAuthorizer() }

class AndroidProviderAppNativeAuthorizer(
    dropboxAppKey: String? = null,
    private val dropboxCallbackActivityClassName: String? = null,
) : ProviderAppNativeAuthorizer {
    override val dropboxAppKey: String? = dropboxAppKey?.trim()?.takeIf(String::isNotEmpty)

    override fun isAvailable(context: Context, slug: String): Boolean =
        when (slug) {
            "strava" -> isStravaAvailable(context)
            "dropbox" -> isDropboxAvailable(context)
            else -> false
        }

    override fun launchStrava(context: Context, url: HttpUrl): Boolean {
        val activity = context.findActivity() ?: return false
        if (!isValidStravaMobileAuthorizationUrl(url)) return false
        val intent = buildStravaAuthorizationIntent(url)
        val resolved = resolveDefaultActivity(activity.packageManager, intent) ?: return false
        if (resolved.activityInfo?.packageName != STRAVA_PACKAGE_NAME) return false
        return tryStartActivity(activity, intent)
    }

    override fun launchDropbox(
        context: Context,
        request: ConnectorAuthorization.DropboxNative,
    ): Boolean {
        val activity = context.findActivity() ?: return false
        val key = dropboxAppKey ?: return false
        val callbackClass =
            dropboxCallbackActivityClassName?.takeIf(String::isNotBlank) ?: return false
        if (request.clientId != key) return false
        if (!isDropboxAvailable(activity)) return false
        val intent = buildDropboxAuthorizationIntent(activity, callbackClass, request)
        return tryStartActivity(activity, intent)
    }

    internal fun buildStravaAuthorizationIntent(url: HttpUrl): Intent =
        Intent(Intent.ACTION_VIEW, url.toString().toUri()).apply {
            setPackage(STRAVA_PACKAGE_NAME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER)
            }
        }

    internal fun buildDropboxAuthorizationIntent(
        activity: Activity,
        callingClassName: String,
        request: ConnectorAuthorization.DropboxNative,
    ): Intent =
        Intent(DROPBOX_ACTION_AUTHENTICATE_V2).apply {
            setPackage(DROPBOX_PACKAGE_NAME)
            putExtra(DROPBOX_EXTRA_CONSUMER_KEY, request.clientId)
            putExtra(DROPBOX_EXTRA_CONSUMER_SIG, "")
            putExtra(DROPBOX_EXTRA_CALLING_PACKAGE, activity.packageName)
            putExtra(DROPBOX_EXTRA_CALLING_CLASS, callingClassName)
            putExtra(DROPBOX_EXTRA_AUTH_STATE, request.expectedAuthState)
            putExtra(
                DROPBOX_EXTRA_AUTH_QUERY_PARAMS,
                buildDropboxAuthQueryParams(request.codeChallenge, request.scope),
            )
            putExtra(DROPBOX_EXTRA_DROPBOX_SDK_JAVA_VERSION, DROPBOX_SDK_JAVA_VERSION)
            putExtra(DROPBOX_EXTRA_TARGET_SDK_VERSION, activity.applicationInfo.targetSdkVersion)
        }

    private fun isStravaAvailable(context: Context): Boolean {
        val activity = context.findActivity() ?: return false
        val probe =
            Intent(Intent.ACTION_VIEW, STRAVA_MOBILE_AUTHORIZE_URI.toUri())
                .setPackage(STRAVA_PACKAGE_NAME)
        val resolved = resolveDefaultActivity(activity.packageManager, probe) ?: return false
        return resolved.activityInfo?.packageName == STRAVA_PACKAGE_NAME
    }

    private fun isDropboxAvailable(context: Context): Boolean {
        val key = dropboxAppKey ?: return false
        val callbackClass =
            dropboxCallbackActivityClassName?.takeIf(String::isNotBlank) ?: return false
        val activity = context.findActivity() ?: return false
        val manager = activity.packageManager
        if (!isDropboxCallbackSchemeRegistered(manager, activity.packageName, callbackClass, key)) {
            return false
        }
        val probe = Intent(DROPBOX_ACTION_AUTHENTICATE_V2).setPackage(DROPBOX_PACKAGE_NAME)
        val matches = queryActivities(manager, probe)
        if (matches.size != 1) return false
        val resolved = resolveDefaultActivity(manager, probe) ?: return false
        if (resolved.activityInfo?.packageName != DROPBOX_PACKAGE_NAME) return false
        return hasVerifiedDropboxProductionSignature(manager)
    }

    private fun isDropboxCallbackSchemeRegistered(
        manager: PackageManager,
        packageName: String,
        callbackClass: String,
        appKey: String,
    ): Boolean {
        val callbackProbe =
            Intent(Intent.ACTION_VIEW, "db-$appKey://".toUri())
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .setPackage(packageName)
        val resolved = resolveDefaultActivity(manager, callbackProbe) ?: return false
        return resolved.activityInfo?.packageName == packageName &&
            resolved.activityInfo?.name == callbackClass
    }

    private fun hasVerifiedDropboxProductionSignature(manager: PackageManager): Boolean {
        val packageInfo =
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    manager.getPackageInfo(
                        DROPBOX_PACKAGE_NAME,
                        PackageManager.PackageInfoFlags.of(
                            PackageManager.GET_SIGNING_CERTIFICATES.toLong(),
                        ),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    manager.getPackageInfo(
                        DROPBOX_PACKAGE_NAME,
                        PackageManager.GET_SIGNING_CERTIFICATES,
                    )
                }
            } catch (_: PackageManager.NameNotFoundException) {
                return false
            } catch (_: SecurityException) {
                return false
            }
        val signingInfo = packageInfo.signingInfo ?: return false
        if (signingInfo.hasMultipleSigners()) return false
        val history = signingInfo.signingCertificateHistory
        val certificates =
            when {
                history != null -> history
                else -> signingInfo.apkContentsSigners?.takeIf { it.size == 1 } ?: return false
            }
        return certificates.any { signature ->
            MessageDigest.isEqual(
                sha256(signature.toByteArray()),
                DROPBOX_PRODUCTION_SIGNING_CERT_SHA256,
            )
        }
    }

    private fun resolveDefaultActivity(manager: PackageManager, intent: Intent): ResolveInfo? =
        resolveActivity(manager, intent, PackageManager.MATCH_DEFAULT_ONLY)

    private fun resolveActivity(manager: PackageManager, intent: Intent, flags: Int): ResolveInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION") manager.resolveActivity(intent, flags)
        }

    private fun queryActivities(manager: PackageManager, intent: Intent): List<ResolveInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION") manager.queryIntentActivities(intent, 0)
        }

    private fun tryStartActivity(activity: Activity, intent: Intent): Boolean =
        try {
            activity.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)
}
