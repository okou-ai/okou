package ai.okou.android.web

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.OkouThemeMode
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.BrowserSessionCard
import ai.okou.android.chat.BrowserSessionModel
import ai.okou.android.chat.ConversationActionCardStores
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.browserSessionWire
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import ai.okou.android.withViewModelStore
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStoreOwner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class AuthenticatedWebScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val policy =
        AuthenticatedWebPolicy(
            webOrigin = "https://app.okou.ai".toHttpUrl(),
            clerkFrontendApiHost = "clerk.okou.ai",
        )
    private val sessionScope =
        AuthenticatedWebSessionScope(
            apiOrigin = "https://api.okou.ai",
            userId = "user-1",
            sessionId = "sess-1",
            workspaceId = "org-a",
        )
    private val cardSessionScope =
        AuthenticatedWebSessionScope(
            apiOrigin = BuildConfig.API_ORIGIN,
            userId = "user-1",
            sessionId = "sess-1",
            workspaceId = "org-1",
        )
    private val destination = "https://app.okou.ai/browsers/thread-1".toHttpUrl()

    @After
    fun tearDown() {
        testScope.cancel()
    }

    private class FakeProfileBackend(var attachSucceeds: Boolean = true) :
        AuthenticatedWebProfileBackend {
        val attachedProfiles = CopyOnWriteArrayList<String>()
        val cleared = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val events = CopyOnWriteArrayList<String>()

        override fun attachProfile(webView: WebView, profileName: String): Boolean {
            attachedProfiles.add(profileName)
            events.add("attach:$profileName")
            return attachSucceeds
        }

        override suspend fun clearProfileStorage(profileName: String, deleteIfUnused: Boolean) {
            cleared.add(profileName to deleteIfUnused)
            events.add("clear:$profileName:$deleteIfUnused")
        }
    }

    private class SpyWebView(context: Context) : WebView(context) {
        val loadedUrls = CopyOnWriteArrayList<String>()
        var installedClient: WebViewClient? = null
        var installedChrome: WebChromeClient? = null
        var canGoBackOverride: Boolean = false
        var goBackCalls: Int = 0
        var clearHistoryCalls: Int = 0
        var destroyCalls: Int = 0
        val destroyed: Boolean
            get() = destroyCalls > 0

        override fun setWebViewClient(client: WebViewClient) {
            installedClient = client
            super.setWebViewClient(client)
        }

        override fun setWebChromeClient(client: WebChromeClient?) {
            installedChrome = client
            super.setWebChromeClient(client)
        }

        override fun loadUrl(url: String) {
            loadedUrls.add(url)
        }

        override fun canGoBack(): Boolean = canGoBackOverride

        override fun goBack() {
            goBackCalls++
            canGoBackOverride = false
        }

        override fun clearHistory() {
            clearHistoryCalls++
            canGoBackOverride = false
            super.clearHistory()
        }

        override fun destroy() {
            destroyCalls++
            super.destroy()
        }
    }

    private fun mainFrameRequest(url: String, mainFrame: Boolean = true): WebResourceRequest =
        object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse(url)

            override fun isForMainFrame(): Boolean = mainFrame

            override fun isRedirect(): Boolean = false

            override fun hasGesture(): Boolean = false

            override fun getMethod(): String = "GET"

            override fun getRequestHeaders(): Map<String, String> = emptyMap()
        }

    private data class RenderedWebScreen(
        val backend: FakeProfileBackend,
        val createdViews: CopyOnWriteArrayList<SpyWebView>,
        val openedExternal: CopyOnWriteArrayList<HttpUrl>,
    )

    private fun renderScreen(
        backend: FakeProfileBackend = FakeProfileBackend(),
        initialTitle: String = "Cloud Browser",
        fontScale: Float? = null,
        onClose: () -> Unit = {},
        allowExternalOpen: () -> Boolean = { true },
        sessionTransfer: AuthenticatedWebSessionTransfer =
            AuthenticatedWebSessionTransfer { _, _, _ ->
                AuthenticatedWebTransferResult.Success
            },
    ): RenderedWebScreen {
        val store = AuthenticatedWebProfileStore(backend = backend, scope = testScope)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val openedExternal = CopyOnWriteArrayList<HttpUrl>()
        compose.setContent {
            val body: @Composable () -> Unit = {
                OkouTheme(dark = false) {
                    AuthenticatedWebScreen(
                        destinationUrl = destination,
                        initialTitle = initialTitle,
                        sessionScope = sessionScope,
                        policy = policy,
                        profileStore = store,
                        sessionTransfer = sessionTransfer,
                        onClose = onClose,
                        webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                        openExternalLink = { _, url ->
                            openedExternal.add(url)
                            allowExternalOpen()
                        },
                    )
                }
            }
            if (fontScale != null) {
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(baseDensity.density, fontScale = fontScale),
                    content = body,
                )
            } else {
                body()
            }
        }
        return RenderedWebScreen(backend, createdViews, openedExternal)
    }

    @Suppress("DEPRECATION")
    private fun crashDetail(): RenderProcessGoneDetail =
        object : RenderProcessGoneDetail() {
            override fun didCrash(): Boolean = true

            override fun rendererPriorityAtExit(): Int = 0
        }

    private fun requestPopup(mainView: SpyWebView): Pair<Boolean, WebView.WebViewTransport> {
        val transport = mainView.WebViewTransport()
        val message = Message.obtain(Handler(Looper.getMainLooper())).apply { obj = transport }
        val accepted = mainView.installedChrome!!.onCreateWindow(mainView, false, true, message)
        return accepted to transport
    }

    private fun createPopup(mainView: SpyWebView): SpyWebView {
        val (accepted, transport) = requestPopup(mainView)
        assertTrue(accepted)
        return transport.webView as SpyWebView
    }

    private fun openInBrowser(assertDisplayed: Boolean = false) {
        compose.onNodeWithTag("authenticated-web-more-actions").performClick()
        val action = compose.onNodeWithText("Open in browser")
        if (assertDisplayed) action.assertIsDisplayed()
        action.performClick()
    }

    @Test
    fun ssoLoadClearsProfileConfiguresSafeSettingsAndOverflowEscapeHatch() {
        val backend = FakeProfileBackend()
        val transferCalls = CopyOnWriteArrayList<String>()
        var allowExternalOpen = true
        val screen =
            renderScreen(
                backend = backend,
                allowExternalOpen = { allowExternalOpen },
            ) { _, webView, url ->
                backend.events.add("transfer:$url")
                transferCalls.add(url)
                webView.loadUrl("https://clerk.okou.ai/v1/transfer?token=secret-1")
                AuthenticatedWebTransferResult.Success
            }

        compose.waitUntil(5_000) { transferCalls.size == 1 && screen.createdViews.isNotEmpty() }
        val view = screen.createdViews.first()
        val layoutParams = checkNotNull(view.layoutParams)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.width)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.height)
        assertEquals(
            listOf(
                "attach:$AUTHENTICATED_WEB_PROFILE_NAME",
                "clear:$AUTHENTICATED_WEB_PROFILE_NAME:false",
                "transfer:$destination",
            ),
            backend.events,
        )
        assertTrue(view.settings.javaScriptEnabled)
        assertTrue(view.settings.domStorageEnabled)
        assertFalse(view.settings.allowFileAccess)
        assertFalse(view.settings.allowContentAccess)
        assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, view.settings.mixedContentMode)
        assertTrue(view.settings.supportMultipleWindows())

        // Overflow "Open in browser" uses the safe destination URL, never the Clerk transfer URL.
        openInBrowser(assertDisplayed = true)
        assertEquals(listOf(destination), screen.openedExternal)

        // Destination commit updates safe title and strips Clerk query params from overflow URL.
        compose.runOnIdle {
            view.installedChrome?.onReceivedTitle(view, "https://clerk.okou.ai/secret")
            view.installedChrome?.onReceivedTitle(view, "Research browser")
            view.installedClient?.onPageCommitVisible(
                view,
                "$destination?__clerk_handshake=hs-1",
            )
            view.installedChrome?.onProgressChanged(view, 100)
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntilAtLeastOneExists(hasText("Research browser"), 5_000)

        openInBrowser()
        assertEquals(listOf(destination, destination), screen.openedExternal)

        // External browser launch failure reports the shared Snackbar message.
        allowExternalOpen = false
        openInBrowser()
        compose.waitUntilAtLeastOneExists(hasText("Couldn’t open a browser."), 5_000)
    }

    @Test
    fun transferFailureAndAuthFormRedirectsFailClosedWithoutExposingWebSignIn() {
        val transferAttempts = AtomicInteger(0)
        val screen = renderScreen { _, _, _ ->
            transferAttempts.incrementAndGet()
            AuthenticatedWebTransferResult.Success
        }

        compose.waitUntil(5_000) { transferAttempts.get() == 1 && screen.createdViews.isNotEmpty() }
        val firstView = screen.createdViews.first()
        compose.runOnIdle {
            firstView.installedClient!!.onPageStarted(
                firstView,
                "https://app.okou.ai/browsers/thread-1?__clerk_status=session_transfer_failed&__clerk_error_code=other_user_signed_in",
                null,
            )
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        compose.onNodeWithText("Couldn’t load page.").assertIsDisplayed()

        // Retry creates a fresh WebView, clears profile storage again, and starts a new transfer.
        compose.onNodeWithTag("authenticated-web-retry").performClick()
        compose.waitUntil(5_000) { transferAttempts.get() == 2 && screen.createdViews.size == 2 }
        assertTrue(firstView.destroyed)
        assertEquals(2, screen.backend.cleared.size)

        val secondView = screen.createdViews[1]
        compose.runOnIdle {
            assertTrue(
                secondView.installedClient!!.shouldOverrideUrlLoading(
                    secondView,
                    mainFrameRequest("https://app.okou.ai/sign-in"),
                ),
            )
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        assertEquals(2, transferAttempts.get())
    }

    @Test
    fun transferApiFailureAndRenderProcessCrashRecoverCleanlyViaRetry() {
        val transferAttempts = AtomicInteger(0)
        val screen = renderScreen { _, _, _ ->
            if (transferAttempts.incrementAndGet() == 1) {
                AuthenticatedWebTransferResult.Failed
            } else {
                AuthenticatedWebTransferResult.Success
            }
        }

        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        compose.onNodeWithTag("authenticated-web-retry").performClick()
        compose.waitUntil(5_000) { transferAttempts.get() == 2 && screen.createdViews.size == 2 }
        assertTrue(screen.createdViews[0].destroyed)

        val secondView = screen.createdViews[1]
        compose.runOnIdle {
            assertTrue(secondView.installedClient!!.onRenderProcessGone(secondView, crashDetail()))
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        compose.onNodeWithTag("authenticated-web-retry").performClick()
        compose.waitUntil(5_000) { transferAttempts.get() == 3 && screen.createdViews.size == 3 }
        assertTrue(secondView.destroyed)
    }

    @Test
    fun externalLinksAndAsyncBlankPopupsRouteToCustomTabsWithoutLeakingTransportWebView() {
        val screen = renderScreen()

        compose.waitUntil(5_000) { screen.createdViews.isNotEmpty() }
        val mainView = screen.createdViews.first()
        compose.runOnIdle {
            assertTrue(
                mainView.installedClient!!.shouldOverrideUrlLoading(
                    mainView,
                    mainFrameRequest("https://checkout.stripe.com/session-1"),
                ),
            )
            val attachCountBeforePopup = screen.backend.attachedProfiles.size
            val popup = createPopup(mainView)
            assertEquals(attachCountBeforePopup + 1, screen.backend.attachedProfiles.size)
            assertEquals(AUTHENTICATED_WEB_PROFILE_NAME, screen.backend.attachedProfiles.last())
            assertFalse(popup.settings.javaScriptEnabled)
            assertFalse(
                popup.installedClient!!.shouldOverrideUrlLoading(
                    popup,
                    mainFrameRequest("about:blank"),
                ),
            )
            // Subframe requests inside an about:blank popup are blocked without consuming popup.
            assertTrue(
                popup.installedClient!!.shouldOverrideUrlLoading(
                    popup,
                    mainFrameRequest("https://tracker.example.com/pixel", mainFrame = false),
                ),
            )
            assertFalse(popup.destroyed)
            assertTrue(
                popup.installedClient!!.shouldOverrideUrlLoading(
                    popup,
                    mainFrameRequest("https://docs.example.com/guide?__clerk_handshake=hs-1"),
                ),
            )
            assertTrue(popup.destroyed)

            // Unnavigated about:blank popup closes cleanly via onCloseWindow.
            val closedPopup = createPopup(mainView)
            closedPopup.installedChrome!!.onCloseWindow(closedPopup)
            assertTrue(closedPopup.destroyed)

            // Clerk FAPI popup URLs are blocked rather than forwarded to an external browser.
            val clerkPopup = createPopup(mainView)
            assertTrue(
                clerkPopup.installedClient!!.shouldOverrideUrlLoading(
                    clerkPopup,
                    mainFrameRequest("https://clerk.okou.ai/v1/transfer?token=secret"),
                ),
            )
            assertTrue(clerkPopup.destroyed)

            // Popup renderer crash destroys transport cleanly.
            val crashedPopup = createPopup(mainView)
            assertTrue(
                crashedPopup.installedClient!!.onRenderProcessGone(crashedPopup, crashDetail()),
            )
            assertTrue(crashedPopup.destroyed)

            // Profile attachment failure rejects and destroys popup immediately.
            screen.backend.attachSucceeds = false
            val (accepted, rejectedTransport) = requestPopup(mainView)
            assertFalse(accepted)
            assertNull(rejectedTransport.webView)
            assertTrue(screen.createdViews.last().destroyed)
            Snapshot.sendApplyNotifications()
        }
        assertEquals(
            listOf(
                "https://checkout.stripe.com/session-1".toHttpUrl(),
                "https://docs.example.com/guide".toHttpUrl(),
            ),
            screen.openedExternal,
        )
    }

    @Test
    fun backPrecedenceClearsPreSsoHistoryThenNavigatesWebHistoryBeforeClosing() {
        val transferCalls = AtomicInteger(0)
        var closedCount = 0
        val screen =
            renderScreen(onClose = { closedCount++ }) { _, _, _ ->
                transferCalls.incrementAndGet()
                AuthenticatedWebTransferResult.Success
            }

        compose.waitUntil(5_000) { transferCalls.get() == 1 && screen.createdViews.isNotEmpty() }
        val view = screen.createdViews.first()
        compose.runOnIdle {
            // Clerk FAPI hop entries are cleared once when the authenticated destination commits.
            view.canGoBackOverride = true
            view.installedClient?.onPageFinished(view, destination.toString())
            Snapshot.sendApplyNotifications()
        }
        compose.waitForIdle()
        assertEquals(1, view.clearHistoryCalls)
        assertFalse(view.canGoBackOverride)

        compose.runOnIdle {
            view.canGoBackOverride = true
            view.installedClient?.doUpdateVisitedHistory(view, "$destination?tab=2", false)
            Snapshot.sendApplyNotifications()
        }
        compose.waitForIdle()

        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(1, view.goBackCalls)
        assertEquals(0, closedCount)

        compose.onNodeWithContentDescription("Close").performClick()
        assertEquals(1, closedCount)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-mdpi")
    fun chromeAndErrorStateRemainReachableAt320dpAnd200PercentFontScale() {
        renderScreen(initialTitle = "Cloud Browser Session", fontScale = 2f) { _, _, _ ->
            AuthenticatedWebTransferResult.Failed
        }

        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        val minTouchPx = with(compose.density) { 48.dp.roundToPx() }
        val closeTouch =
            compose
                .onNodeWithContentDescription("Close")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .touchBoundsInRoot
        assertTrue(closeTouch.width >= minTouchPx && closeTouch.height >= minTouchPx)
        val moreTouch =
            compose
                .onNodeWithTag("authenticated-web-more-actions")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .touchBoundsInRoot
        assertTrue(moreTouch.width >= minTouchPx && moreTouch.height >= minTouchPx)
        compose.onNodeWithText("Couldn’t load page.").assertIsDisplayed()
        val retryTouch =
            compose
                .onNodeWithTag("authenticated-web-retry")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .touchBoundsInRoot
        assertTrue(retryTouch.height >= minTouchPx)
    }

    @Test
    fun profileAttachFailureFailsClosedWithoutLoadingDefaultProfile() {
        val transferCalls = AtomicInteger(0)
        val screen =
            renderScreen(backend = FakeProfileBackend(attachSucceeds = false)) { _, _, _ ->
                transferCalls.incrementAndGet()
                AuthenticatedWebTransferResult.Success
            }

        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        assertEquals(0, transferCalls.get())
        assertTrue(screen.createdViews.all { it.loadedUrls.isEmpty() })
    }

    @Test
    fun renderProcessCrashDuringInitialTransferCancelsInFlightTransfer() {
        val transferStarted = CompletableDeferred<Unit>()
        val transferCancelled = AtomicBoolean(false)
        val transferGate = CompletableDeferred<Unit>()
        val screen = renderScreen { _, webView, _ ->
            val _ = transferStarted.complete(Unit)
            try {
                transferGate.await()
                webView.loadUrl("https://clerk.okou.ai/v1/transfer?late=1")
                AuthenticatedWebTransferResult.Success
            } catch (cancelled: CancellationException) {
                transferCancelled.set(true)
                throw cancelled
            }
        }

        compose.waitUntil(5_000) { transferStarted.isCompleted && screen.createdViews.isNotEmpty() }
        val view = screen.createdViews.first()
        compose.runOnIdle {
            assertTrue(view.installedClient!!.onRenderProcessGone(view, crashDetail()))
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntil(5_000) { transferCancelled.get() }
        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        assertTrue(view.loadedUrls.isEmpty())
    }

    @Test
    fun mainFrameHttpErrorsFailClosedAndIgnoreSubresourceErrors() {
        val transferAttempts = AtomicInteger(0)
        val screen = renderScreen { _, _, _ ->
            transferAttempts.incrementAndGet()
            AuthenticatedWebTransferResult.Success
        }

        compose.waitUntil(5_000) { transferAttempts.get() == 1 && screen.createdViews.isNotEmpty() }
        val firstView = screen.createdViews.first()
        compose.runOnIdle {
            firstView.installedClient!!.onReceivedHttpError(
                firstView,
                mainFrameRequest("https://app.okou.ai/favicon.ico", mainFrame = false),
                WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), null),
            )
            Snapshot.sendApplyNotifications()
        }
        compose.waitForIdle()
        compose.onNodeWithTag("authenticated-web-error").assertDoesNotExist()

        compose.runOnIdle {
            firstView.installedClient!!.onReceivedHttpError(
                firstView,
                mainFrameRequest("https://clerk.okou.ai/v1/client/sessions/s1/transfer"),
                WebResourceResponse(
                    "application/json",
                    "UTF-8",
                    500,
                    "Internal Server Error",
                    emptyMap(),
                    null,
                ),
            )
            firstView.installedClient!!.onPageFinished(firstView, destination.toString())
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)

        compose.onNodeWithTag("authenticated-web-retry").performClick()
        compose.waitUntil(5_000) { transferAttempts.get() == 2 && screen.createdViews.size == 2 }
        val secondView = screen.createdViews[1]
        compose.runOnIdle {
            secondView.installedClient!!.onReceivedHttpError(
                secondView,
                mainFrameRequest(destination.toString()),
                WebResourceResponse("text/html", "UTF-8", 502, "Bad Gateway", emptyMap(), null),
            )
            secondView.installedClient!!.onPageCommitVisible(secondView, destination.toString())
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
    }

    @Test
    fun spaVisitedHistoryUpdatesBrowserUrlAndFailsClosedOnSignInRoute() {
        val transferAttempts = AtomicInteger(0)
        val screen = renderScreen { _, _, _ ->
            transferAttempts.incrementAndGet()
            AuthenticatedWebTransferResult.Success
        }

        compose.waitUntil(5_000) { transferAttempts.get() == 1 && screen.createdViews.isNotEmpty() }
        val view = screen.createdViews.first()
        val updatedSpaUrl = "$destination?panel=logs"
        compose.runOnIdle {
            view.installedClient!!.onPageCommitVisible(view, destination.toString())
            view.installedChrome!!.onReceivedTitle(view, "Logs panel")
            view.installedClient!!.doUpdateVisitedHistory(
                view,
                "$updatedSpaUrl&__clerk_handshake=hs-1",
                false,
            )
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntilAtLeastOneExists(hasText("Logs panel"), 5_000)
        openInBrowser()
        assertEquals(listOf(updatedSpaUrl.toHttpUrl()), screen.openedExternal)

        // SPA navigation to /sign-in fails closed; retrying resets currentBrowserUrl and pageTitle
        // back to the initial destination.
        compose.runOnIdle {
            view.installedClient!!.doUpdateVisitedHistory(
                view,
                "https://app.okou.ai/sign-in",
                false,
            )
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        compose.onNodeWithTag("authenticated-web-retry").performClick()
        compose.waitUntil(5_000) { transferAttempts.get() == 2 && screen.createdViews.size == 2 }
        compose.waitUntilAtLeastOneExists(hasText("Cloud Browser"), 5_000)
        openInBrowser()
        assertEquals(listOf(updatedSpaUrl.toHttpUrl(), destination), screen.openedExternal)
    }

    @Test
    fun firstPartySslErrorsFailClosedWhileThirdPartySubresourceSslErrorsAreIgnored() {
        val transferAttempts = AtomicInteger(0)
        val certificate = SslCertificate(HeldCertificate.Builder().build().certificate)
        val screen = renderScreen { _, _, _ ->
            transferAttempts.incrementAndGet()
            AuthenticatedWebTransferResult.Success
        }

        compose.waitUntil(5_000) { transferAttempts.get() == 1 && screen.createdViews.isNotEmpty() }
        val firstView = screen.createdViews.first()
        compose.runOnIdle {
            firstView.installedClient!!.onReceivedSslError(
                firstView,
                Shadow.newInstanceOf(SslErrorHandler::class.java),
                SslError(SslError.SSL_UNTRUSTED, certificate, "https://cdn.example.invalid/a.png"),
            )
            Snapshot.sendApplyNotifications()
        }
        compose.waitForIdle()
        compose.onNodeWithTag("authenticated-web-error").assertDoesNotExist()

        compose.runOnIdle {
            firstView.installedClient!!.onReceivedSslError(
                firstView,
                Shadow.newInstanceOf(SslErrorHandler::class.java),
                SslError(
                    SslError.SSL_UNTRUSTED,
                    certificate,
                    "https://clerk.okou.ai/v1/client/sessions/s1/transfer",
                ),
            )
            firstView.installedClient!!.onPageFinished(firstView, destination.toString())
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)

        compose.onNodeWithTag("authenticated-web-retry").performClick()
        compose.waitUntil(5_000) { transferAttempts.get() == 2 && screen.createdViews.size == 2 }
        val secondView = screen.createdViews[1]
        compose.runOnIdle {
            secondView.installedClient!!.onReceivedSslError(
                secondView,
                Shadow.newInstanceOf(SslErrorHandler::class.java),
                SslError(SslError.SSL_UNTRUSTED, certificate, destination.toString()),
            )
            secondView.installedClient!!.onPageFinished(secondView, destination.toString())
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
    }

    @Test
    fun failedAttemptDestroysPendingPopupAndCancelsPendingFileChooserOnRelease() {
        val fileChooserInvocations = AtomicInteger(0)
        var receivedFileUris: Array<Uri>? = arrayOf(Uri.parse("content://sentinel"))
        val screen = renderScreen()

        compose.waitUntil(5_000) { screen.createdViews.isNotEmpty() }
        val mainView = screen.createdViews.first()
        compose.runOnIdle {
            val pendingPopup = createPopup(mainView)

            val params =
                object : WebChromeClient.FileChooserParams() {
                    override fun getMode(): Int = MODE_OPEN

                    override fun getAcceptTypes(): Array<String> = arrayOf("*/*")

                    override fun isCaptureEnabled(): Boolean = false

                    override fun getTitle(): CharSequence? = null

                    override fun getFilenameHint(): String? = null

                    override fun createIntent(): Intent = Intent(Intent.ACTION_GET_CONTENT)
                }
            assertTrue(
                mainView.installedChrome!!.onShowFileChooser(
                    mainView,
                    ValueCallback { uris ->
                        fileChooserInvocations.incrementAndGet()
                        receivedFileUris = uris
                    },
                    params,
                ),
            )

            // Main-frame failure immediately destroys pending popups and suppresses late popup
            // URLs.
            mainView.installedClient!!.onReceivedHttpError(
                mainView,
                mainFrameRequest(destination.toString()),
                WebResourceResponse("text/html", "UTF-8", 500, "Server Error", emptyMap(), null),
            )
            assertEquals(1, pendingPopup.destroyCalls)
            assertTrue(
                pendingPopup.installedClient!!.shouldOverrideUrlLoading(
                    pendingPopup,
                    mainFrameRequest("https://docs.example.com/late"),
                ),
            )
            assertEquals(1, pendingPopup.destroyCalls)
            Snapshot.sendApplyNotifications()
        }

        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        assertTrue(screen.openedExternal.isEmpty())
        assertEquals(1, fileChooserInvocations.get())
        assertNull(receivedFileUris)
    }

    @Test
    @Config(qualifiers = "en-rUS-w768dp-h720dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun supportedCardRenders24dpChevronLaunchesAuthenticatedWebActivityAndRefreshesOnResume() {
        val reads = AtomicInteger(0)
        ChatListApiFixture().use { api ->
            api.commandResponse = { request ->
                if (request.path == "/api/chat-threads/$CHAT_PERSONAL/browser") {
                    val count = reads.incrementAndGet()
                    jsonResponse(
                        browserSessionWire(
                            name = if (count == 1) "Initial browser" else "Refreshed browser",
                        ),
                    )
                } else null
            }
            compose.withViewModelStore { store ->
                val owner =
                    object : ViewModelStoreOwner {
                        override val viewModelStore = store
                    }
                compose.setContent {
                    val cards =
                        androidx.lifecycle.viewmodel.compose.viewModel(
                            viewModelStoreOwner = owner,
                        ) {
                            ConversationActionCards.forTesting(changes = emptyFlow()) { scope ->
                                ConversationActionCardStores(
                                    browserSessions =
                                        BrowserSessionModel(
                                            checkNotNull(api.service.browserSessions),
                                            { throw it },
                                            scope,
                                        ),
                                )
                            }
                        }
                    val opener =
                        rememberAuthenticatedWebOpener(
                            sessionScope = cardSessionScope,
                            themeMode = { OkouThemeMode.DARK },
                            colorPalette = { OkouColorPalette.BLUE_HORIZON },
                            supportedOverride = true,
                        )
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(
                            LocalConversationActionCards provides cards,
                            LocalAuthenticatedWebOpener provides opener,
                        ) {
                            Box(Modifier.fillMaxWidth()) {
                                BrowserSessionCard(
                                    originalUrl = "/browsers/$CHAT_PERSONAL",
                                    threadId = CHAT_PERSONAL,
                                    model = cards.browserSessions,
                                )
                            }
                        }
                    }
                }

                compose.waitUntilAtLeastOneExists(hasText("Initial browser"), 5_000)
                val colors = resolvePalette(OkouColorPalette.DEFAULT, false)
                val trailingIcon =
                    compose.onNodeWithTag("resource-card-trailing-icon", useUnmergedTree = true)
                trailingIcon.assertWidthIsEqualTo(24.dp).assertHeightIsEqualTo(24.dp)
                assertTrue(
                    "In-app trailing chevron should render in OnSurfaceVariant",
                    colors.onSurfaceVariant.toArgb() in
                        trailingIcon.captureToImage().toPixelMap().buffer,
                )

                compose.onNodeWithTag("browser-session-card").performClick()
                val launched = shadowOf(compose.activity).nextStartedActivity
                assertNotNull(launched)
                assertEquals(
                    AuthenticatedWebActivity::class.java.name,
                    launched.component?.className,
                )
                val app = compose.activity.application as TestOkouApplication
                val request =
                    AuthenticatedWebActivity.extractLaunchRequest(
                        intent = launched,
                        policy = app.authenticatedWebPolicy,
                        expectedLaunchToken = app.authenticatedWebLaunchToken,
                        expectedApiOrigin = BuildConfig.API_ORIGIN,
                    )
                assertEquals(
                    AuthenticatedWebLaunchRequest(
                        url = "${BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL".toHttpUrl(),
                        title = "Initial browser",
                        sessionScope = cardSessionScope,
                        themeMode = OkouThemeMode.DARK,
                        colorPalette = OkouColorPalette.BLUE_HORIZON,
                    ),
                    request,
                )

                // Returning from AuthenticatedWebActivity resumes the host Activity and triggers
                // BrowserSessionCard's LifecycleResumeEffect refresh.
                compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntilAtLeastOneExists(hasText("Refreshed browser"), 5_000)
                assertEquals(2, reads.get())
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w768dp-h720dp-mdpi")
    fun mismatchedOriginCardFallsBackTo20dpOpenInNewAndCustomTabs() {
        val previewUrl = "https://pr-42-app.vm6.ai/browsers/$CHAT_PERSONAL"

        compose.setContent {
            val opener =
                rememberAuthenticatedWebOpener(
                    sessionScope = cardSessionScope,
                    themeMode = { OkouThemeMode.SYSTEM },
                    colorPalette = { OkouColorPalette.DEFAULT },
                    supportedOverride = true,
                )
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalAuthenticatedWebOpener provides opener) {
                    Box(Modifier.fillMaxWidth()) {
                        BrowserSessionCard(
                            originalUrl = previewUrl,
                            threadId = CHAT_PERSONAL,
                            model = null,
                        )
                    }
                }
            }
        }

        compose
            .onNodeWithTag("resource-card-trailing-icon", useUnmergedTree = true)
            .assertWidthIsEqualTo(20.dp)
            .assertHeightIsEqualTo(20.dp)
        compose.onNodeWithTag("browser-session-card").performClick()
        assertEquals(previewUrl, shadowOf(compose.activity).nextStartedActivity.dataString)
    }

    @Test
    fun blankInitialTitleFallsBackToOkou() {
        renderScreen(initialTitle = "")
        compose.waitUntilAtLeastOneExists(hasText("Okou"), 5_000)
        compose.onNodeWithText("Cloud Browser").assertDoesNotExist()
    }
}
