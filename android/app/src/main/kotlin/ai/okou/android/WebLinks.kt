package ai.okou.android

import android.content.ActivityNotFoundException
import android.content.Context
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import okhttp3.HttpUrl

internal fun openWebLink(context: Context, url: HttpUrl): Boolean =
    try {
        // Let Android resolve App Links and handle browsers without Custom Tabs.
        CustomTabsIntent.Builder().build().launchUrl(context, url.toString().toUri())
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
