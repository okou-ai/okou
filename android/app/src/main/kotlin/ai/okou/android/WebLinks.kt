package ai.okou.android

import android.content.ActivityNotFoundException
import android.content.Context
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import okhttp3.HttpUrl

internal fun openWebLink(context: Context, url: HttpUrl): Boolean =
    openWebLink(context, url.toString())

internal fun openWebLink(context: Context, url: String): Boolean =
    try {
        // Let Android resolve App Links and handle browsers without Custom Tabs.
        CustomTabsIntent.Builder().build().launchUrl(context, url.toUri())
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
