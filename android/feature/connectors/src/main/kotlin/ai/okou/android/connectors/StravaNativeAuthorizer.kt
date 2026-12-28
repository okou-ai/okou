package ai.okou.android.connectors

import ai.okou.android.findActivity
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.net.toUri
import okhttp3.HttpUrl

internal const val STRAVA_PACKAGE_NAME = "com.strava"
private const val STRAVA_MOBILE_AUTHORIZE_URI = "https://www.strava.com/oauth/mobile/authorize"

internal fun isStravaNativeConnector(slug: String): Boolean = slug == "strava"

internal fun isValidStravaMobileAuthorizationUrl(url: HttpUrl): Boolean =
    url.scheme == "https" &&
        url.host == "www.strava.com" &&
        url.port == 443 &&
        url.encodedPath == "/oauth/mobile/authorize" &&
        url.username.isEmpty() &&
        url.password.isEmpty() &&
        url.fragment == null &&
        url.queryParameter("response_type") == "code" &&
        !url.queryParameter("state").isNullOrBlank()

interface StravaNativeAuthorizer {
    fun isAvailable(context: Context): Boolean = false

    fun launch(context: Context, url: HttpUrl): Boolean = false
}

val LocalStravaNativeAuthorizer =
    staticCompositionLocalOf<StravaNativeAuthorizer> { AndroidStravaNativeAuthorizer }

internal object AndroidStravaNativeAuthorizer : StravaNativeAuthorizer {
    override fun isAvailable(context: Context): Boolean {
        val activity = context.findActivity() ?: return false
        val probe =
            Intent(Intent.ACTION_VIEW, STRAVA_MOBILE_AUTHORIZE_URI.toUri())
                .setPackage(STRAVA_PACKAGE_NAME)
        val resolved = resolveDefaultActivity(activity.packageManager, probe) ?: return false
        return resolved.activityInfo?.packageName == STRAVA_PACKAGE_NAME
    }

    override fun launch(context: Context, url: HttpUrl): Boolean {
        if (!isValidStravaMobileAuthorizationUrl(url)) return false
        val activity = context.findActivity() ?: return false
        val intent =
            Intent(Intent.ACTION_VIEW, url.toString().toUri()).setPackage(STRAVA_PACKAGE_NAME)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            intent.addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER)
        }
        val resolved = resolveDefaultActivity(activity.packageManager, intent) ?: return false
        if (resolved.activityInfo?.packageName != STRAVA_PACKAGE_NAME) return false
        return tryStartActivity(activity, intent)
    }

    private fun resolveDefaultActivity(manager: PackageManager, intent: Intent): ResolveInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.resolveActivity(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            manager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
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
}
