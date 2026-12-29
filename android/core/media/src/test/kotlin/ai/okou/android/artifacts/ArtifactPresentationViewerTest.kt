package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import android.content.Intent
import android.net.Uri
import android.net.http.*
import android.webkit.*
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.net.toUri
import androidx.core.view.allViews
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowWebView

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = MediaTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
    shadows = [PresentationWebViewShadow::class, PresentationSslHandlerShadow::class],
)
class ArtifactPresentationViewerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val url = "https://slides.okou.app/deck".toHttpUrl()
    private var active by mutableStateOf(true)
    private var snackbar by mutableStateOf<SnackbarHostState?>(null)
    private var grant by
        mutableStateOf<HostedWebDocument?>(HostedWebDocument(url, remainingRetries = 2))

    @Test
    fun externalNavigationHandsGestureLinksToCustomTabsAndBlocksUnsafeOrScriptedRedirects() {
        val view = showPreview()
        val client = compose.runOnIdle { view.webViewClient }
        val activity = shadowOf(compose.activity)

        compose.runOnIdle {
            assertFalse(
                client.shouldOverrideUrlLoading(
                    view,
                    webRequest("https://slides.okou.app/other#s2", hasGesture = true),
                ),
            )
            assertNull(activity.nextStartedActivity)

            assertTrue(
                client.shouldOverrideUrlLoading(
                    view,
                    webRequest("https://example.com/docs", hasGesture = true),
                ),
            )
            val external = checkNotNull(activity.nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, external.action)
            assertEquals("https://example.com/docs", external.dataString)
            assertTrue(external.hasExtra("android.support.customtabs.extra.SESSION"))

            assertTrue(
                client.shouldOverrideUrlLoading(
                    view,
                    webRequest("mailto:contact@example.com", hasGesture = true),
                ),
            )
            val mail = checkNotNull(activity.nextStartedActivity)
            assertEquals(Intent.ACTION_SENDTO, mail.action)
            assertEquals("mailto:contact@example.com", mail.dataString)

            assertTrue(
                client.shouldOverrideUrlLoading(
                    view,
                    webRequest("https://example.com/auto", hasGesture = false),
                ),
            )
            assertTrue(
                client.shouldOverrideUrlLoading(
                    view,
                    webRequest("https://user:pass@example.com/docs", hasGesture = true),
                ),
            )
            assertTrue(
                client.shouldOverrideUrlLoading(
                    view,
                    webRequest("javascript:alert(1)", hasGesture = true),
                ),
            )
            assertTrue(
                client.shouldOverrideUrlLoading(
                    view,
                    webRequest("file:///etc/hosts", hasGesture = true),
                ),
            )
            assertNull(activity.nextStartedActivity)
        }
    }

    private fun webRequest(
        rawUrl: String,
        hasGesture: Boolean,
        isForMainFrame: Boolean = true,
    ): WebResourceRequest =
        object : WebResourceRequest {
            override fun getUrl(): Uri = rawUrl.toUri()

            override fun isForMainFrame(): Boolean = isForMainFrame

            override fun isRedirect(): Boolean = false

            override fun hasGesture(): Boolean = hasGesture

            override fun getMethod(): String = "GET"

            override fun getRequestHeaders(): Map<String, String> = emptyMap()
        }

    private fun showPreview(): WebView {
        compose.setContent {
            OkouTheme(false) {
                grant?.let {
                    HostedWebViewerPage(
                        source = MediaHostedWebSource(it),
                        description = "Slides",
                        modifier = Modifier,
                        active = active,
                        animationScale = 0f,
                        chrome = ViewerPageChrome(startupLoading = true, shareSnackbar = snackbar),
                    )
                }
            }
        }
        return currentView()
    }

    private fun mountedViews() =
        compose.activity.window.decorView.allViews.filterIsInstance<HostedArtifactWebView>()

    private fun currentView() = compose.runOnIdle { mountedViews().single() }
}

@Implements(SslErrorHandler::class)
class PresentationSslHandlerShadow {
    var cancelled = false

    @Implementation
    fun cancel() {
        cancelled = true
    }
}

@Implements(WebView::class)
class PresentationWebViewShadow : ShadowWebView() {
    var stoppedBeforeDestroy = false
    var onStop: (() -> Unit)? = null

    @Implementation
    fun stopLoading() {
        stoppedBeforeDestroy = !wasDestroyCalled()
        onStop?.invoke()
    }
}
