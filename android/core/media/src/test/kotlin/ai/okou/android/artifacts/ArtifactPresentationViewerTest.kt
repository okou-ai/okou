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
import okhttp3.tls.HeldCertificate
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadow.api.Shadow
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
    private val certificate by lazy {
        SslCertificate(HeldCertificate.Builder().build().certificate)
    }

    @Test
    fun certificateErrorAloneEndsLoadingAndAFreshGrantCanShowTheSameDocument() {
        val first = showPreview()
        val client = compose.runOnIdle { first.webViewClient }
        compose.onNodeWithTag("artifact_preview_loading").assertIsDisplayed()
        compose.runOnIdle { client.certificateError(first) }

        compose.onNodeWithText("Couldn’t load preview").assertIsDisplayed()
        compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()
        assertReleased(first)

        compose.runOnIdle { grant = HostedWebDocument(url, remainingRetries = 2) }
        val next = currentView()
        assertNotSame(first, next)
        compose.runOnIdle {
            client.onPageCommitVisible(first, url.toString())
            client.onPageFinished(first, url.toString())
        }
        compose.onNodeWithTag("artifact_preview_loading").assertIsDisplayed()
        compose.runOnIdle {
            next.webViewClient.onPageCommitVisible(next, url.toString())
            client.certificateError(first)
        }
        compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()
        compose.onNodeWithText("Couldn’t load preview").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1f, next.alpha, 0f) }
    }

    @Test
    fun returningAfterACertificateErrorCannotReuseAnEarlierRefresh() {
        val view = showPreview()
        compose.runOnIdle { view.webViewClient.onPageCommitVisible(view, url.toString()) }
        compose.runOnIdle { grant = HostedWebDocument(url, remainingRetries = 2) }
        assertSame(view, currentView())

        compose.runOnIdle {
            view.webViewClient.certificateError(view, "https://assets.example.org/slide.png")
        }
        compose.onNodeWithText("Couldn’t load preview").assertIsDisplayed()
        compose.runOnIdle { active = false }
        compose.runOnIdle { active = true }
        compose.onNodeWithText("Couldn’t load preview").assertIsDisplayed()
        compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()

        compose.runOnIdle {
            active = false
            grant = HostedWebDocument(url, remainingRetries = 2)
        }
        compose.runOnIdle {
            assertTrue(mountedViews().none())
            active = true
        }
        assertNotSame(view, currentView())
    }

    @Test
    fun leavingPendingPreviewRetiresCallbacksBeforeStoppingTheLoad() {
        val view = showPreview()
        compose.runOnIdle {
            val client = view.webViewClient
            Shadow.extract<PresentationWebViewShadow>(view).onStop = {
                client.onPageCommitVisible(view, url.toString())
                assertEquals(0f, view.alpha, 0f)
                client.certificateError(view)
            }
            grant = null
        }
        assertReleased(view)
    }

    @Test
    fun missingHandlersReportToTheCurrentPageWithoutReplacingTheDocument() {
        val view = showPreview()
        val client = compose.runOnIdle { view.webViewClient }
        compose.runOnIdle { client.onPageCommitVisible(view, url.toString()) }
        val application = shadowOf(compose.activity.application)
        application.checkActivities(true)
        try {
            for ((address, message) in
                listOf(
                    "https://example.org/" to "Couldn’t open a browser.",
                    "mailto:team@example.org" to "Couldn’t open an email app.",
                )) {
                compose.runOnIdle { snackbar = SnackbarHostState() }
                compose.runOnIdle {
                    assertTrue(
                        client.shouldOverrideUrlLoading(
                            view,
                            webRequest(address, hasGesture = true),
                        ),
                    )
                }
                compose.onNodeWithText(message).assertIsDisplayed()
                assertSame(view, currentView())
            }
        } finally {
            application.checkActivities(false)
        }
    }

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

    private fun WebViewClient.certificateError(view: WebView, address: String = url.toString()) {
        val handler = Shadow.newInstanceOf(SslErrorHandler::class.java)
        onReceivedSslError(view, handler, SslError(SslError.SSL_UNTRUSTED, certificate, address))
        assertTrue(Shadow.extract<PresentationSslHandlerShadow>(handler).cancelled)
    }

    private fun assertReleased(view: WebView) = compose.runOnIdle {
        val shadow = Shadow.extract<PresentationWebViewShadow>(view)
        assertTrue(shadow.stoppedBeforeDestroy)
        assertTrue(shadow.wasDestroyCalled())
    }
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
