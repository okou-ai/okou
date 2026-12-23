package ai.okou.android

import ai.okou.android.web.AuthenticatedWebOpener
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun openWebLink(context: Context, url: HttpUrl): Boolean = openWebLink(context, url.toString())

fun openWebLink(context: Context, url: String): Boolean = tryLaunchLink {
    // Let Android resolve App Links and handle browsers without Custom Tabs.
    CustomTabsIntent.Builder().build().launchUrl(context, url.toUri())
}

fun openWebLink(
    context: Context,
    url: HttpUrl,
    authenticatedWebOpener: AuthenticatedWebOpener?,
    title: String = "",
): Boolean {
    if (authenticatedWebOpener != null && authenticatedWebOpener.canOpen(url)) {
        authenticatedWebOpener.open(url, title)
        return true
    }
    return openWebLink(context, url)
}

fun openWebLink(
    context: Context,
    url: String,
    authenticatedWebOpener: AuthenticatedWebOpener?,
    title: String = "",
): Boolean {
    val opener = authenticatedWebOpener
    val parsed = if (opener != null) url.toHttpUrlOrNull() else null
    if (opener != null && parsed != null && opener.canOpen(parsed)) {
        opener.open(parsed, title)
        return true
    }
    return openWebLink(context, url)
}

fun openAppLink(context: Context, url: String, preferredPackage: String): Boolean =
    tryLaunchLink {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).setPackage(preferredPackage))
    } || openWebLink(context, url)

fun openMailLink(context: Context, uri: String): Boolean = tryLaunchLink {
    context.startActivity(Intent(Intent.ACTION_SENDTO, uri.toUri()))
}

private inline fun tryLaunchLink(open: () -> Unit): Boolean =
    try {
        open()
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
