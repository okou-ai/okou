package ai.okou.android.web

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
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

    private fun createStore(backend: FakeProfileBackend): AuthenticatedWebProfileStore =
        AuthenticatedWebProfileStore(backend = backend, scope = testScope)

    @Test
    fun ssoLoadClearsProfileConfiguresSafeSettingsAndOverflowEscapeHatch() {
        val backend = FakeProfileBackend()
        val store = createStore(backend)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val transferCalls = CopyOnWriteArrayList<String>()
        val openedExternal = CopyOnWriteArrayList<HttpUrl>()
        var allowExternalOpen = true

        compose.setContent {
            OkouTheme(dark = false) {
                AuthenticatedWebScreen(
                    destinationUrl = destination,
                    initialTitle = "Cloud Browser",
                    sessionScope = sessionScope,
                    policy = policy,
                    profileStore = store,
                    sessionTransfer = { _, webView, url ->
                        backend.events.add("transfer:$url")
                        transferCalls.add(url)
                        webView.loadUrl("https://clerk.okou.ai/v1/transfer?token=secret-1")
                        AuthenticatedWebTransferResult.Success
                    },
                    onClose = {},
                    webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                    openExternalLink = { _, url ->
                        openedExternal.add(url)
                        allowExternalOpen
                    },
                )
            }
        }

        compose.waitUntil(5_000) { transferCalls.size == 1 && createdViews.isNotEmpty() }
        val view = createdViews.first()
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
        compose.onNodeWithTag("authenticated-web-more-actions").performClick()
        compose.onNodeWithText("Open in browser").assertIsDisplayed().performClick()
        assertEquals(listOf(destination), openedExternal)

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

        compose.onNodeWithTag("authenticated-web-more-actions").performClick()
        compose.onNodeWithText("Open in browser").performClick()
        assertEquals(listOf(destination, destination), openedExternal)

        // External browser launch failure reports the shared Snackbar message.
        allowExternalOpen = false
        compose.onNodeWithTag("authenticated-web-more-actions").performClick()
        compose.onNodeWithText("Open in browser").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Couldn’t open a browser."), 5_000)
    }

    @Test
    fun transferFailureAndAuthFormRedirectsFailClosedWithoutExposingWebSignIn() {
        val backend = FakeProfileBackend()
        val store = createStore(backend)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val transferAttempts = AtomicInteger(0)

        compose.setContent {
            OkouTheme(dark = false) {
                AuthenticatedWebScreen(
                    destinationUrl = destination,
                    initialTitle = "Cloud Browser",
                    sessionScope = sessionScope,
                    policy = policy,
                    profileStore = store,
                    sessionTransfer = { _, _, _ ->
                        transferAttempts.incrementAndGet()
                        AuthenticatedWebTransferResult.Success
                    },
                    onClose = {},
                    webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                )
            }
        }

        compose.waitUntil(5_000) { transferAttempts.get() == 1 && createdViews.isNotEmpty() }
        val firstView = createdViews.first()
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
        compose.waitUntil(5_000) { transferAttempts.get() == 2 && createdViews.size == 2 }
        assertTrue(firstView.destroyed)
        assertEquals(2, backend.cleared.size)

        val secondView = createdViews[1]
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
        val backend = FakeProfileBackend()
        val store = createStore(backend)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val transferAttempts = AtomicInteger(0)

        compose.setContent {
            OkouTheme(dark = false) {
                AuthenticatedWebScreen(
                    destinationUrl = destination,
                    initialTitle = "Cloud Browser",
                    sessionScope = sessionScope,
                    policy = policy,
                    profileStore = store,
                    sessionTransfer = { _, _, _ ->
                        if (transferAttempts.incrementAndGet() == 1) {
                            AuthenticatedWebTransferResult.Failed
                        } else {
                            AuthenticatedWebTransferResult.Success
                        }
                    },
                    onClose = {},
                    webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                )
            }
        }

        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        compose.onNodeWithTag("authenticated-web-retry").performClick()
        compose.waitUntil(5_000) { transferAttempts.get() == 2 && createdViews.size == 2 }
        assertTrue(createdViews[0].destroyed)

        val secondView = createdViews[1]
        compose.runOnIdle {
            @Suppress("DEPRECATION")
            val detail =
                object : RenderProcessGoneDetail() {
                    override fun didCrash(): Boolean = true

                    override fun rendererPriorityAtExit(): Int = 0
                }
            assertTrue(secondView.installedClient!!.onRenderProcessGone(secondView, detail))
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        compose.onNodeWithTag("authenticated-web-retry").performClick()
        compose.waitUntil(5_000) { transferAttempts.get() == 3 && createdViews.size == 3 }
        assertTrue(secondView.destroyed)
    }

    @Test
    fun externalLinksAndAsyncBlankPopupsRouteToCustomTabsWithoutLeakingTransportWebView() {
        val backend = FakeProfileBackend()
        val store = createStore(backend)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val openedExternal = CopyOnWriteArrayList<HttpUrl>()

        compose.setContent {
            OkouTheme(dark = false) {
                AuthenticatedWebScreen(
                    destinationUrl = destination,
                    initialTitle = "Cloud Browser",
                    sessionScope = sessionScope,
                    policy = policy,
                    profileStore = store,
                    sessionTransfer = { _, _, _ -> AuthenticatedWebTransferResult.Success },
                    onClose = {},
                    webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                    openExternalLink = { _, url ->
                        openedExternal.add(url)
                        true
                    },
                )
            }
        }

        compose.waitUntil(5_000) { createdViews.isNotEmpty() }
        val mainView = createdViews.first()
        compose.runOnIdle {
            assertTrue(
                mainView.installedClient!!.shouldOverrideUrlLoading(
                    mainView,
                    mainFrameRequest("https://checkout.stripe.com/session-1"),
                ),
            )
            val attachCountBeforePopup = backend.attachedProfiles.size
            val transport = mainView.WebViewTransport()
            val message = Message.obtain(Handler(Looper.getMainLooper())).apply { obj = transport }
            assertTrue(mainView.installedChrome!!.onCreateWindow(mainView, false, true, message))
            assertEquals(attachCountBeforePopup + 1, backend.attachedProfiles.size)
            assertEquals(AUTHENTICATED_WEB_PROFILE_NAME, backend.attachedProfiles.last())
            val popup = transport.webView as SpyWebView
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
            val closeTransport = mainView.WebViewTransport()
            val closeMessage =
                Message.obtain(Handler(Looper.getMainLooper())).apply { obj = closeTransport }
            assertTrue(
                mainView.installedChrome!!.onCreateWindow(mainView, false, true, closeMessage),
            )
            val closedPopup = closeTransport.webView as SpyWebView
            closedPopup.installedChrome!!.onCloseWindow(closedPopup)
            assertTrue(closedPopup.destroyed)

            // Clerk FAPI popup URLs are blocked rather than forwarded to an external browser.
            val clerkTransport = mainView.WebViewTransport()
            val clerkMessage =
                Message.obtain(Handler(Looper.getMainLooper())).apply { obj = clerkTransport }
            assertTrue(
                mainView.installedChrome!!.onCreateWindow(mainView, false, true, clerkMessage),
            )
            val clerkPopup = clerkTransport.webView as SpyWebView
            assertTrue(
                clerkPopup.installedClient!!.shouldOverrideUrlLoading(
                    clerkPopup,
                    mainFrameRequest("https://clerk.okou.ai/v1/transfer?token=secret"),
                ),
            )
            assertTrue(clerkPopup.destroyed)

            // Popup renderer crash destroys transport cleanly.
            val crashTransport = mainView.WebViewTransport()
            val crashMessage =
                Message.obtain(Handler(Looper.getMainLooper())).apply { obj = crashTransport }
            assertTrue(
                mainView.installedChrome!!.onCreateWindow(mainView, false, true, crashMessage),
            )
            val crashedPopup = crashTransport.webView as SpyWebView
            @Suppress("DEPRECATION")
            val crashDetail =
                object : RenderProcessGoneDetail() {
                    override fun didCrash(): Boolean = true

                    override fun rendererPriorityAtExit(): Int = 0
                }
            assertTrue(
                crashedPopup.installedClient!!.onRenderProcessGone(crashedPopup, crashDetail),
            )
            assertTrue(crashedPopup.destroyed)

            // Profile attachment failure rejects and destroys popup immediately.
            backend.attachSucceeds = false
            val rejectedTransport = mainView.WebViewTransport()
            val rejectedMessage =
                Message.obtain(Handler(Looper.getMainLooper())).apply { obj = rejectedTransport }
            assertFalse(
                mainView.installedChrome!!.onCreateWindow(mainView, false, true, rejectedMessage),
            )
            assertNull(rejectedTransport.webView)
            assertTrue(createdViews.last().destroyed)
            Snapshot.sendApplyNotifications()
        }
        assertEquals(
            listOf(
                "https://checkout.stripe.com/session-1".toHttpUrl(),
                "https://docs.example.com/guide".toHttpUrl(),
            ),
            openedExternal,
        )
    }

    @Test
    fun backPrecedenceClearsPreSsoHistoryThenNavigatesWebHistoryBeforeClosing() {
        val backend = FakeProfileBackend()
        val store = createStore(backend)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val transferCalls = AtomicInteger(0)
        var closedCount = 0

        compose.setContent {
            OkouTheme(dark = false) {
                AuthenticatedWebScreen(
                    destinationUrl = destination,
                    initialTitle = "Cloud Browser",
                    sessionScope = sessionScope,
                    policy = policy,
                    profileStore = store,
                    sessionTransfer = { _, _, _ ->
                        transferCalls.incrementAndGet()
                        AuthenticatedWebTransferResult.Success
                    },
                    onClose = { closedCount++ },
                    webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                )
            }
        }

        compose.waitUntil(5_000) { transferCalls.get() == 1 && createdViews.isNotEmpty() }
        val view = createdViews.first()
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
        val backend = FakeProfileBackend()
        val store = createStore(backend)

        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2f),
            ) {
                OkouTheme(dark = false) {
                    AuthenticatedWebScreen(
                        destinationUrl = destination,
                        initialTitle = "Cloud Browser Session",
                        sessionScope = sessionScope,
                        policy = policy,
                        profileStore = store,
                        sessionTransfer = { _, _, _ -> AuthenticatedWebTransferResult.Failed },
                        onClose = {},
                        webViewFactory = { ctx -> SpyWebView(ctx) },
                    )
                }
            }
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
        val backend = FakeProfileBackend(attachSucceeds = false)
        val store = createStore(backend)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val transferCalls = AtomicInteger(0)

        compose.setContent {
            OkouTheme(dark = false) {
                AuthenticatedWebScreen(
                    destinationUrl = destination,
                    initialTitle = "Cloud Browser",
                    sessionScope = sessionScope,
                    policy = policy,
                    profileStore = store,
                    sessionTransfer = { _, _, _ ->
                        transferCalls.incrementAndGet()
                        AuthenticatedWebTransferResult.Success
                    },
                    onClose = {},
                    webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                )
            }
        }

        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        assertEquals(0, transferCalls.get())
        assertTrue(createdViews.all { it.loadedUrls.isEmpty() })
    }

    @Test
    fun renderProcessCrashDuringInitialTransferCancelsInFlightTransfer() {
        val backend = FakeProfileBackend()
        val store = createStore(backend)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val transferStarted = CompletableDeferred<Unit>()
        val transferCancelled = AtomicBoolean(false)
        val transferGate = CompletableDeferred<Unit>()

        compose.setContent {
            OkouTheme(dark = false) {
                AuthenticatedWebScreen(
                    destinationUrl = destination,
                    initialTitle = "Cloud Browser",
                    sessionScope = sessionScope,
                    policy = policy,
                    profileStore = store,
                    sessionTransfer = { _, webView, _ ->
                        val _ = transferStarted.complete(Unit)
                        try {
                            transferGate.await()
                            webView.loadUrl("https://clerk.okou.ai/v1/transfer?late=1")
                            AuthenticatedWebTransferResult.Success
                        } catch (cancelled: CancellationException) {
                            transferCancelled.set(true)
                            throw cancelled
                        }
                    },
                    onClose = {},
                    webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                )
            }
        }

        compose.waitUntil(5_000) { transferStarted.isCompleted && createdViews.isNotEmpty() }
        val view = createdViews.first()
        compose.runOnIdle {
            @Suppress("DEPRECATION")
            val detail =
                object : RenderProcessGoneDetail() {
                    override fun didCrash(): Boolean = true

                    override fun rendererPriorityAtExit(): Int = 0
                }
            assertTrue(view.installedClient!!.onRenderProcessGone(view, detail))
            Snapshot.sendApplyNotifications()
        }
        compose.waitUntil(5_000) { transferCancelled.get() }
        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)
        assertTrue(view.loadedUrls.isEmpty())
    }

    @Test
    fun mainFrameHttpErrorsFailClosedAndIgnoreSubresourceErrors() {
        val backend = FakeProfileBackend()
        val store = createStore(backend)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val transferAttempts = AtomicInteger(0)

        compose.setContent {
            OkouTheme(dark = false) {
                AuthenticatedWebScreen(
                    destinationUrl = destination,
                    initialTitle = "Cloud Browser",
                    sessionScope = sessionScope,
                    policy = policy,
                    profileStore = store,
                    sessionTransfer = { _, _, _ ->
                        transferAttempts.incrementAndGet()
                        AuthenticatedWebTransferResult.Success
                    },
                    onClose = {},
                    webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                )
            }
        }

        compose.waitUntil(5_000) { transferAttempts.get() == 1 && createdViews.isNotEmpty() }
        val firstView = createdViews.first()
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
        compose.waitUntil(5_000) { transferAttempts.get() == 2 && createdViews.size == 2 }
        val secondView = createdViews[1]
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
        val backend = FakeProfileBackend()
        val store = createStore(backend)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val openedExternal = CopyOnWriteArrayList<HttpUrl>()
        val transferAttempts = AtomicInteger(0)

        compose.setContent {
            OkouTheme(dark = false) {
                AuthenticatedWebScreen(
                    destinationUrl = destination,
                    initialTitle = "Cloud Browser",
                    sessionScope = sessionScope,
                    policy = policy,
                    profileStore = store,
                    sessionTransfer = { _, _, _ ->
                        transferAttempts.incrementAndGet()
                        AuthenticatedWebTransferResult.Success
                    },
                    onClose = {},
                    webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                    openExternalLink = { _, url ->
                        openedExternal.add(url)
                        true
                    },
                )
            }
        }

        compose.waitUntil(5_000) { transferAttempts.get() == 1 && createdViews.isNotEmpty() }
        val view = createdViews.first()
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
        compose.onNodeWithTag("authenticated-web-more-actions").performClick()
        compose.onNodeWithText("Open in browser").performClick()
        assertEquals(listOf(updatedSpaUrl.toHttpUrl()), openedExternal)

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
        compose.waitUntil(5_000) { transferAttempts.get() == 2 && createdViews.size == 2 }
        compose.waitUntilAtLeastOneExists(hasText("Cloud Browser"), 5_000)
        compose.onNodeWithTag("authenticated-web-more-actions").performClick()
        compose.onNodeWithText("Open in browser").performClick()
        assertEquals(listOf(updatedSpaUrl.toHttpUrl(), destination), openedExternal)
    }

    @Test
    fun firstPartySslErrorsFailClosedWhileThirdPartySubresourceSslErrorsAreIgnored() {
        val backend = FakeProfileBackend()
        val store = createStore(backend)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val transferAttempts = AtomicInteger(0)
        val certificate = SslCertificate(HeldCertificate.Builder().build().certificate)

        compose.setContent {
            OkouTheme(dark = false) {
                AuthenticatedWebScreen(
                    destinationUrl = destination,
                    initialTitle = "Cloud Browser",
                    sessionScope = sessionScope,
                    policy = policy,
                    profileStore = store,
                    sessionTransfer = { _, _, _ ->
                        transferAttempts.incrementAndGet()
                        AuthenticatedWebTransferResult.Success
                    },
                    onClose = {},
                    webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                )
            }
        }

        compose.waitUntil(5_000) { transferAttempts.get() == 1 && createdViews.isNotEmpty() }
        val firstView = createdViews.first()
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
        compose.waitUntil(5_000) { transferAttempts.get() == 2 && createdViews.size == 2 }
        val secondView = createdViews[1]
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
        val backend = FakeProfileBackend()
        val store = createStore(backend)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val openedExternal = CopyOnWriteArrayList<HttpUrl>()
        val fileChooserInvocations = AtomicInteger(0)
        var receivedFileUris: Array<Uri>? = arrayOf(Uri.parse("content://sentinel"))

        compose.setContent {
            OkouTheme(dark = false) {
                AuthenticatedWebScreen(
                    destinationUrl = destination,
                    initialTitle = "Cloud Browser",
                    sessionScope = sessionScope,
                    policy = policy,
                    profileStore = store,
                    sessionTransfer = { _, _, _ -> AuthenticatedWebTransferResult.Success },
                    onClose = {},
                    webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                    openExternalLink = { _, url ->
                        openedExternal.add(url)
                        true
                    },
                )
            }
        }

        compose.waitUntil(5_000) { createdViews.isNotEmpty() }
        val mainView = createdViews.first()
        compose.runOnIdle {
            val transport = mainView.WebViewTransport()
            val message = Message.obtain(Handler(Looper.getMainLooper())).apply { obj = transport }
            assertTrue(mainView.installedChrome!!.onCreateWindow(mainView, false, true, message))
            val pendingPopup = transport.webView as SpyWebView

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
        assertTrue(openedExternal.isEmpty())
        assertEquals(1, fileChooserInvocations.get())
        assertNull(receivedFileUris)
    }
}
