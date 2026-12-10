package ai.okou.android

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class WebLinksTest {
    @Test
    fun launchModesReportMissingOrBlockedHandlers() {
        val url = "https://example.com/path?request=123".toHttpUrl()
        for (failure in
            listOf(ActivityNotFoundException("No handler"), SecurityException("Blocked"))) {
            val context =
                object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
                    override fun startActivity(intent: Intent) {
                        throw failure
                    }

                    override fun startActivity(intent: Intent, options: Bundle?) {
                        throw failure
                    }
                }
            assertFalse(openWebLink(context, url))
            assertFalse(openInSystemBrowser(context, url))
            assertFalse(openMailLink(context, "mailto:team@example.org"))
        }
    }

    @Test
    fun emailLaunchUsesSendToAndPreservesTheEncodedDestination() {
        val uri = "mailto:user%2Btag@example.org?subject=Release%20notes"
        var launched: Intent? = null
        val context =
            object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
                override fun startActivity(intent: Intent) {
                    launched = intent
                }
            }

        assertTrue(openMailLink(context, uri))
        assertEquals(Intent.ACTION_SENDTO, launched?.action)
        assertEquals(uri, launched?.dataString)
    }
}
