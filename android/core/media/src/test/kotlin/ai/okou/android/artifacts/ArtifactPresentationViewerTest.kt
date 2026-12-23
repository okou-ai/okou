package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import android.net.http.SslCertificate
import android.net.http.SslError
import android.webkit.SslErrorHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.core.view.allViews
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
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
    private var grant by
        mutableStateOf<HostedPresentation?>(HostedPresentation(url, remainingRetries = 2))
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

        compose.runOnIdle { grant = HostedPresentation(url, remainingRetries = 2) }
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
        compose.runOnIdle { grant = HostedPresentation(url, remainingRetries = 2) }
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
            grant = HostedPresentation(url, remainingRetries = 2)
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

    private fun showPreview(): WebView {
        compose.setContent {
            OkouTheme(false) {
                grant?.let {
                    PresentationViewerPage(
                        source = MediaPresentationSource(it),
                        description = "Slides",
                        modifier = Modifier,
                        active = active,
                        animationScale = 0f,
                        chrome = ViewerPageChrome(startupLoading = true),
                    )
                }
            }
        }
        return currentView()
    }

    private fun mountedViews() =
        compose.activity.window.decorView.allViews.filterIsInstance<PresentationWebView>()

    private fun currentView() = compose.runOnIdle { mountedViews().single() }

    private fun WebViewClient.certificateError(view: WebView, address: String = url.toString()) {
        val handler = Shadow.newInstanceOf(SslErrorHandler::class.java)
        onReceivedSslError(
            view,
            handler,
            SslError(SslError.SSL_UNTRUSTED, certificate, address),
        )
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
