package ai.okou.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import okhttp3.HttpUrl

internal fun openWebLink(context: Context, url: HttpUrl): Boolean =
    openWebLink(context, url.toString())

internal fun openWebLink(context: Context, url: String): Boolean = tryOpenWebLink {
    // Let Android resolve App Links and handle browsers without Custom Tabs.
    CustomTabsIntent.Builder().build().launchUrl(context, url.toUri())
}

internal fun openInSystemBrowser(context: Context, url: HttpUrl): Boolean = tryOpenWebLink {
    context.startActivity(
        Intent(Intent.ACTION_VIEW, url.toString().toUri()).addCategory(Intent.CATEGORY_BROWSABLE),
    )
}

private inline fun tryOpenWebLink(open: () -> Unit): Boolean =
    try {
        open()
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
