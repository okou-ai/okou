package ai.okou.android.web

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.BrowserSessionCard
import ai.okou.android.chat.BrowserSessionModel
import ai.okou.android.chat.ConversationActionCardStores
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.browserSessionWire
import ai.okou.android.desc
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import ai.okou.android.setOkouContent
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.waitAny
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
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
internal class AuthenticatedWebScreenTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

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

        val client: WebViewClient
            get() = installedClient!!

        val chrome: WebChromeClient
            get() = installedChrome!!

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
        val transferAttempts: AtomicInteger,
    )

    private fun RenderedWebScreen.awaitView(
        expectedTransfers: Int = 1,
        expectedViews: Int = expectedTransfers,
    ): SpyWebView {
        compose.waitUntil(5_000) {
            transferAttempts.get() == expectedTransfers && createdViews.size == expectedViews
        }
        return createdViews.last()
    }

    private fun RenderedWebScreen.retryAndAwaitView(expectedCount: Int): SpyWebView {
        tag("authenticated-web-retry").performClick()
        return awaitView(expectedCount, expectedCount)
    }

    private fun waitError() = waitAny(hasTestTag("authenticated-web-error"), 5_000)

    private fun waitText(label: String) = waitAny(hasText(label), 5_000)

    private fun onIdleApply(block: () -> Unit) = compose.runOnIdle {
        block()
        Snapshot.sendApplyNotifications()
    }

    private fun SpyWebView.overrideUrl(url: String, mainFrame: Boolean = true): Boolean =
        client.shouldOverrideUrlLoading(this, mainFrameRequest(url, mainFrame))

    private fun SpyWebView.crash(): Boolean = client.onRenderProcessGone(this, crashDetail())

    private fun httpError(
        view: SpyWebView,
        url: String,
        status: Int,
        reason: String,
        mimeType: String = "text/html",
        mainFrame: Boolean = true,
    ) =
        view.client.onReceivedHttpError(
            view,
            mainFrameRequest(url, mainFrame),
            WebResourceResponse(mimeType, "UTF-8", status, reason, emptyMap(), null),
        )

    private fun sslError(view: SpyWebView, certificate: SslCertificate, url: String) =
        view.client.onReceivedSslError(
            view,
            Shadow.newInstanceOf(SslErrorHandler::class.java),
            SslError(SslError.SSL_UNTRUSTED, certificate, url),
        )

    private fun renderBrowserSessionCard(
        originalUrl: String,
        themeMode: OkouThemeMode = OkouThemeMode.SYSTEM,
        colorPalette: OkouColorPalette = OkouColorPalette.DEFAULT,
        api: ChatListApiFixture? = null,
        owner: ViewModelStoreOwner? = null,
    ) =
        compose.setOkouContent(dark = false) {
            val cards =
                if (api != null && owner != null) {
                    androidx.lifecycle.viewmodel.compose.viewModel(viewModelStoreOwner = owner) {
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
                } else null
            val opener =
                rememberAuthenticatedWebOpener(
                    cardSessionScope,
                    { themeMode },
                    { colorPalette },
                    supportedOverride = true,
                )
            val locals =
                listOfNotNull(
                        cards?.let { LocalConversationActionCards provides it },
                        LocalAuthenticatedWebOpener provides opener,
                    )
                    .toTypedArray()
            CompositionLocalProvider(*locals) {
                Box(Modifier.fillMaxWidth()) {
                    BrowserSessionCard(originalUrl, CHAT_PERSONAL, model = cards?.browserSessions)
                }
            }
        }

    private fun renderScreen(
        backend: FakeProfileBackend = FakeProfileBackend(),
        initialTitle: String = "Cloud Browser",
        fontScale: Float? = null,
        onClose: () -> Unit = {},
        allowExternalOpen: () -> Boolean = { true },
        onTransfer:
            suspend (
                attempt: Int,
                webView: WebView,
                url: String,
            ) -> AuthenticatedWebTransferResult =
            { _, _, _ ->
                AuthenticatedWebTransferResult.Success
            },
    ): RenderedWebScreen {
        val store = AuthenticatedWebProfileStore(backend = backend, scope = testScope)
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val openedExternal = CopyOnWriteArrayList<HttpUrl>()
        val transferAttempts = AtomicInteger(0)
        val sessionTransfer = AuthenticatedWebSessionTransfer { _, webView, url ->
            onTransfer(transferAttempts.incrementAndGet(), webView, url)
        }
        compose.setOkouContent(dark = false) {
            val body: @Composable () -> Unit = {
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
        return RenderedWebScreen(backend, createdViews, openedExternal, transferAttempts)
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
        val accepted = mainView.chrome.onCreateWindow(mainView, false, true, message)
        return accepted to transport
    }

    private fun createPopup(mainView: SpyWebView): SpyWebView {
        val (accepted, transport) = requestPopup(mainView)
        assertTrue(accepted)
        return transport.webView as SpyWebView
    }

    private fun openInBrowser(assertDisplayed: Boolean = false) {
        tag("authenticated-web-more-actions").performClick()
        val action = text("Open in browser")
        if (assertDisplayed) action.assertIsDisplayed()
        action.performClick()
    }

    @Test
    fun ssoLoadClearsProfileConfiguresSafeSettingsAndOverflowEscapeHatch() {
        val backend = FakeProfileBackend()
        var allowExternalOpen = true
        val screen =
            renderScreen(
                backend = backend,
                allowExternalOpen = { allowExternalOpen },
            ) { _, webView, url ->
                backend.events.add("transfer:$url")
                webView.loadUrl("https://clerk.okou.ai/v1/transfer?token=secret-1")
                AuthenticatedWebTransferResult.Success
            }

        val view = screen.awaitView()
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
        onIdleApply {
            view.installedChrome?.onReceivedTitle(view, "https://clerk.okou.ai/secret")
            view.installedChrome?.onReceivedTitle(view, "Research browser")
            view.installedClient?.onPageCommitVisible(
                view,
                "$destination?__clerk_handshake=hs-1",
            )
            view.installedChrome?.onProgressChanged(view, 100)
        }
        waitText("Research browser")

        openInBrowser()
        assertEquals(listOf(destination, destination), screen.openedExternal)

        // External browser launch failure reports the shared Snackbar message.
        allowExternalOpen = false
        openInBrowser()
        waitText("Couldn’t open a browser.")
    }

    @Test
    fun transferFailureAndAuthFormRedirectsFailClosedWithoutExposingWebSignIn() {
        val screen = renderScreen()

        val firstView = screen.awaitView()
        onIdleApply {
            firstView.client.onPageStarted(
                firstView,
                "https://app.okou.ai/browsers/thread-1?__clerk_status=session_transfer_failed&__clerk_error_code=other_user_signed_in",
                null,
            )
        }
        waitError()
        text("Couldn’t load page").assertIsDisplayed()

        // Retry creates a fresh WebView, clears profile storage again, and starts a new transfer.
        val secondView = screen.retryAndAwaitView(2)
        assertTrue(firstView.destroyed)
        assertEquals(2, screen.backend.cleared.size)

        onIdleApply { assertTrue(secondView.overrideUrl("https://app.okou.ai/sign-in")) }
        waitError()
        assertEquals(2, screen.transferAttempts.get())
    }

    @Test
    fun transferApiFailureAndRenderProcessCrashRecoverCleanlyViaRetry() {
        val screen = renderScreen { attempt, _, _ ->
            if (attempt == 1) AuthenticatedWebTransferResult.Failed
            else AuthenticatedWebTransferResult.Success
        }

        waitError()
        val secondView = screen.retryAndAwaitView(2)
        assertTrue(screen.createdViews[0].destroyed)

        onIdleApply { assertTrue(secondView.crash()) }
        waitError()
        screen.retryAndAwaitView(3)
        assertTrue(secondView.destroyed)
    }

    @Test
    fun externalLinksAndAsyncBlankPopupsRouteToCustomTabsWithoutLeakingTransportWebView() {
        val screen = renderScreen()

        compose.waitUntil(5_000) { screen.createdViews.isNotEmpty() }
        val mainView = screen.createdViews.first()
        onIdleApply {
            assertTrue(mainView.overrideUrl("https://checkout.stripe.com/session-1"))
            val attachCountBeforePopup = screen.backend.attachedProfiles.size
            val popup = createPopup(mainView)
            assertEquals(attachCountBeforePopup + 1, screen.backend.attachedProfiles.size)
            assertEquals(AUTHENTICATED_WEB_PROFILE_NAME, screen.backend.attachedProfiles.last())
            assertFalse(popup.settings.javaScriptEnabled)
            assertFalse(popup.overrideUrl("about:blank"))
            // Subframe requests inside an about:blank popup are blocked without consuming popup.
            assertTrue(popup.overrideUrl("https://tracker.example.com/pixel", mainFrame = false))
            assertFalse(popup.destroyed)
            assertTrue(popup.overrideUrl("https://docs.example.com/guide?__clerk_handshake=hs-1"))
            assertTrue(popup.destroyed)

            // Unnavigated about:blank popup closes cleanly via onCloseWindow.
            val closedPopup = createPopup(mainView)
            closedPopup.chrome.onCloseWindow(closedPopup)
            assertTrue(closedPopup.destroyed)

            // Clerk FAPI popup URLs are blocked rather than forwarded to an external browser.
            val clerkPopup = createPopup(mainView)
            assertTrue(clerkPopup.overrideUrl("https://clerk.okou.ai/v1/transfer?token=secret"))
            assertTrue(clerkPopup.destroyed)

            // Popup renderer crash destroys transport cleanly.
            val crashedPopup = createPopup(mainView)
            assertTrue(crashedPopup.crash())
            assertTrue(crashedPopup.destroyed)

            // Profile attachment failure rejects and destroys popup immediately.
            screen.backend.attachSucceeds = false
            val (accepted, rejectedTransport) = requestPopup(mainView)
            assertFalse(accepted)
            assertNull(rejectedTransport.webView)
            assertTrue(screen.createdViews.last().destroyed)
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
        var closedCount = 0
        val screen = renderScreen(onClose = { closedCount++ })

        val view = screen.awaitView()
        onIdleApply {
            // Clerk FAPI hop entries are cleared once when the authenticated destination commits.
            view.canGoBackOverride = true
            view.installedClient?.onPageFinished(view, destination.toString())
        }
        compose.waitForIdle()
        assertEquals(1, view.clearHistoryCalls)
        assertFalse(view.canGoBackOverride)

        onIdleApply {
            view.canGoBackOverride = true
            view.installedClient?.doUpdateVisitedHistory(view, "$destination?tab=2", false)
        }
        compose.waitForIdle()

        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(1, view.goBackCalls)
        assertEquals(0, closedCount)

        desc("Close").performClick()
        assertEquals(1, closedCount)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-mdpi")
    fun chromeAndErrorStateRemainReachableAt320dpAnd200PercentFontScale() {
        renderScreen(initialTitle = "Cloud Browser Session", fontScale = 2f) { _, _, _ ->
            AuthenticatedWebTransferResult.Failed
        }

        waitError()
        val minTouchPx = with(compose.density) { 48.dp.roundToPx() }
        fun assertMinTouch(target: SemanticsNodeInteraction, checkWidth: Boolean = true) {
            val bounds = target.assertIsDisplayed().fetchSemanticsNode().touchBoundsInRoot
            assertTrue(bounds.height >= minTouchPx)
            if (checkWidth) assertTrue(bounds.width >= minTouchPx)
        }
        assertMinTouch(desc("Close"))
        assertMinTouch(tag("authenticated-web-more-actions"))
        text("Couldn’t load page").assertIsDisplayed()
        assertMinTouch(tag("authenticated-web-retry"), checkWidth = false)
    }

    @Test
    fun profileAttachFailureFailsClosedWithoutLoadingDefaultProfile() {
        val screen = renderScreen(backend = FakeProfileBackend(attachSucceeds = false))

        waitError()
        assertEquals(0, screen.transferAttempts.get())
        assertTrue(screen.createdViews.all { it.loadedUrls.isEmpty() })
    }

    @Test
    fun renderProcessCrashDuringInitialTransferCancelsInFlightTransfer() {
        val transferStarted = CompletableDeferred<Unit>()
        val transferCancelled = AtomicBoolean(false)
        val transferGate = CompletableDeferred<Unit>()
        val screen = renderScreen { _, webView, _ ->
            transferStarted.complete(Unit)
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
        onIdleApply { assertTrue(view.crash()) }
        compose.waitUntil(5_000) { transferCancelled.get() }
        waitError()
        assertTrue(view.loadedUrls.isEmpty())
    }

    @Test
    fun mainFrameHttpErrorsFailClosedAndIgnoreSubresourceErrors() {
        val screen = renderScreen()

        val firstView = screen.awaitView()
        onIdleApply {
            httpError(
                firstView,
                "https://app.okou.ai/favicon.ico",
                404,
                "Not Found",
                mimeType = "text/plain",
                mainFrame = false,
            )
        }
        tag("authenticated-web-error").assertDoesNotExist()

        onIdleApply {
            httpError(
                firstView,
                "https://clerk.okou.ai/v1/client/sessions/s1/transfer",
                500,
                "Internal Server Error",
                mimeType = "application/json",
            )
            firstView.client.onPageFinished(firstView, destination.toString())
        }
        waitError()

        val secondView = screen.retryAndAwaitView(2)
        onIdleApply {
            httpError(secondView, destination.toString(), 502, "Bad Gateway")
            secondView.client.onPageCommitVisible(secondView, destination.toString())
        }
        waitError()
    }

    @Test
    fun spaVisitedHistoryUpdatesBrowserUrlAndFailsClosedOnSignInRoute() {
        val screen = renderScreen()

        val view = screen.awaitView()
        val updatedSpaUrl = "$destination?panel=logs"
        onIdleApply {
            view.client.onPageCommitVisible(view, destination.toString())
            view.chrome.onReceivedTitle(view, "Logs panel")
            view.client.doUpdateVisitedHistory(view, "$updatedSpaUrl&__clerk_handshake=hs-1", false)
        }
        waitText("Logs panel")
        openInBrowser()
        assertEquals(listOf(updatedSpaUrl.toHttpUrl()), screen.openedExternal)

        // SPA navigation to /sign-in fails closed; retrying resets currentBrowserUrl and pageTitle
        // back to the initial destination.
        onIdleApply {
            view.client.doUpdateVisitedHistory(view, "https://app.okou.ai/sign-in", false)
        }
        waitError()
        screen.retryAndAwaitView(2)
        waitText("Cloud Browser")
        openInBrowser()
        assertEquals(listOf(updatedSpaUrl.toHttpUrl(), destination), screen.openedExternal)
    }

    @Test
    fun firstPartySslErrorsFailClosedWhileThirdPartySubresourceSslErrorsAreIgnored() {
        val certificate = SslCertificate(HeldCertificate.Builder().build().certificate)
        val screen = renderScreen()

        val firstView = screen.awaitView()
        onIdleApply { sslError(firstView, certificate, "https://cdn.example.invalid/a.png") }
        tag("authenticated-web-error").assertDoesNotExist()

        onIdleApply {
            sslError(firstView, certificate, "https://clerk.okou.ai/v1/client/sessions/s1/transfer")
            firstView.client.onPageFinished(firstView, destination.toString())
        }
        waitError()

        val secondView = screen.retryAndAwaitView(2)
        onIdleApply {
            sslError(secondView, certificate, destination.toString())
            secondView.client.onPageFinished(secondView, destination.toString())
        }
        waitError()
    }

    @Test
    fun failedAttemptDestroysPendingPopupAndCancelsPendingFileChooserOnRelease() {
        val fileChooserInvocations = AtomicInteger(0)
        var receivedFileUris: Array<Uri>? = arrayOf(Uri.parse("content://sentinel"))
        val screen = renderScreen()

        compose.waitUntil(5_000) { screen.createdViews.isNotEmpty() }
        val mainView = screen.createdViews.first()
        onIdleApply {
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
                mainView.chrome.onShowFileChooser(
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
            httpError(mainView, destination.toString(), 500, "Server Error")
            assertEquals(1, pendingPopup.destroyCalls)
            assertTrue(pendingPopup.overrideUrl("https://docs.example.com/late"))
            assertEquals(1, pendingPopup.destroyCalls)
        }

        waitError()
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
                renderBrowserSessionCard(
                    originalUrl = "/browsers/$CHAT_PERSONAL",
                    themeMode = OkouThemeMode.DARK,
                    colorPalette = OkouColorPalette.BLUE_HORIZON,
                    api = api,
                    owner = owner,
                )

                waitText("Initial browser")
                val colors = resolvePalette(OkouColorPalette.DEFAULT, false)
                val trailingIcon = tag("resource-card-trailing-icon", useUnmergedTree = true)
                trailingIcon.assertWidthIsEqualTo(24.dp).assertHeightIsEqualTo(24.dp)
                assertTrue(
                    "In-app trailing chevron should render in OnSurfaceVariant",
                    colors.onSurfaceVariant.toArgb() in
                        trailingIcon.captureToImage().toPixelMap().buffer,
                )

                tag("browser-session-card").performClick()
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
                waitText("Refreshed browser")
                assertEquals(2, reads.get())
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w768dp-h720dp-mdpi")
    fun mismatchedOriginCardFallsBackTo20dpOpenInNewAndCustomTabs() {
        val previewUrl = "https://pr-42-app.vm6.ai/browsers/$CHAT_PERSONAL"

        renderBrowserSessionCard(originalUrl = previewUrl)

        tag("resource-card-trailing-icon", useUnmergedTree = true)
            .assertWidthIsEqualTo(20.dp)
            .assertHeightIsEqualTo(20.dp)
        tag("browser-session-card").performClick()
        assertEquals(previewUrl, shadowOf(compose.activity).nextStartedActivity.dataString)
    }

    @Test
    fun blankInitialTitleFallsBackToOkou() {
        renderScreen(initialTitle = "")
        waitText("Okou")
        text("Cloud Browser").assertDoesNotExist()
    }
}
