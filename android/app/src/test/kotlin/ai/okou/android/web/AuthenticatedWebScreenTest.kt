package ai.okou.android.web

import ai.okou.android.*
import ai.okou.android.BuildConfig
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.web.AuthenticatedWebTransferResult as TransferResult
import android.app.Activity
import android.content.*
import android.net.Uri
import android.net.http.*
import android.os.*
import android.view.ViewGroup
import android.webkit.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.tls.HeldCertificate
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadow.api.Shadow

// Stand in for the system WebView provider while exercising the screen's activity-result handler.
@Implements(WebChromeClient.FileChooserParams::class)
class FileChooserParamsShadow {
    companion object {
        @JvmStatic
        @Implementation
        fun parseResult(resultCode: Int, data: Intent?): Array<out Uri?>? {
            if (resultCode != Activity.RESULT_OK) return null
            val clip = data?.clipData ?: return data?.data?.let { arrayOf(it) }
            return Array(clip.itemCount) { clip.getItemAt(it).uri }
        }
    }
}

@Config(qualifiers = "en-rUS")
internal class AuthenticatedWebScreenTest : ActivityComposeFixture() {
    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val policy = AuthenticatedWebPolicy("https://app.okou.ai".toHttpUrl(), "clerk.okou.ai")
    private val cardIdentity =
        WorkspaceIdentity(BuildConfig.API_ORIGIN, "user-1", "sess-1", "org-1")
    private val destination = "https://app.okou.ai/browsers/thread-1".toHttpUrl()

    @After fun tearDown() = testScope.cancel()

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
    ) = compose.setOkouContent {
        val cards =
            if (api != null && owner != null) {
                androidx.lifecycle.viewmodel.compose.viewModel(viewModelStoreOwner = owner) {
                    ConversationActionCards.forTesting(changes = emptyFlow()) { scope ->
                        val browserSessionModel =
                            BrowserSessionModel(
                                checkNotNull(api.service.browserSessions),
                                { throw it },
                                scope,
                            )
                        ConversationActionCardStores(browserSessions = browserSessionModel)
                    }
                }
            } else null
        val app = compose.activity.application as TestOkouApplication
        val opener =
            rememberAuthenticatedWebOpener(
                app.authenticatedWebProfileStore.sessionScope(cardIdentity),
                { themeMode },
                { colorPalette },
                supportedOverride = true,
            )
        val locals = buildList {
            cards?.let { addAll(conversationActionCardLocals(it)) }
            add(LocalAuthenticatedWebOpener provides opener)
        }
        CompositionLocalProvider(*locals.toTypedArray()) {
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
        onTransfer: suspend (attempt: Int, webView: WebView, url: String) -> TransferResult =
            { _, _, _ ->
                TransferResult.Success
            },
    ): RenderedWebScreen {
        val store =
            AuthenticatedWebProfileStore(
                authentication = TestAuthentication(testAuthenticationState("user-1", "sess-1")),
                backend = backend,
                scope = testScope,
            )
        val sessionScope =
            store.sessionScope(
                WorkspaceIdentity("https://api.okou.ai", "user-1", "sess-1", "org-a"),
            )
        val createdViews = CopyOnWriteArrayList<SpyWebView>()
        val openedExternal = CopyOnWriteArrayList<HttpUrl>()
        val transferAttempts = AtomicInteger(0)
        val sessionTransfer = AuthenticatedWebSessionTransfer { _, webView, url ->
            onTransfer(transferAttempts.incrementAndGet(), webView, url)
        }
        compose.setOkouContent {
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
                val densityOverride =
                    LocalDensity provides Density(baseDensity.density, fontScale = fontScale)
                CompositionLocalProvider(densityOverride, content = body)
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
        return mainView.chrome.onCreateWindow(mainView, false, true, message) to transport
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
            renderScreen(backend, allowExternalOpen = { allowExternalOpen }) { _, webView, url ->
                backend.events.add("transfer:$url")
                webView.loadUrl("https://clerk.okou.ai/v1/transfer?token=secret-1")
                TransferResult.Success
            }
        val view = screen.awaitView()
        val layoutParams = checkNotNull(view.layoutParams)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.width)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.height)
        val expected =
            listOf(
                "attach:$AUTHENTICATED_WEB_PROFILE_NAME",
                "clear:$AUTHENTICATED_WEB_PROFILE_NAME:false",
                "transfer:$destination",
            )
        assertEquals(expected, backend.events)
        assertAllTrue(view.settings.javaScriptEnabled, view.settings.domStorageEnabled)
        assertAllFalse(view.settings.allowFileAccess, view.settings.allowContentAccess)
        assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, view.settings.mixedContentMode)
        assertTrue(view.settings.supportMultipleWindows())
        // Overflow "Open in browser" uses the safe destination URL, never the Clerk transfer URL.
        openInBrowser(assertDisplayed = true)
        assertEquals(listOf(destination), screen.openedExternal)
        // Destination commit updates safe title and strips Clerk query params from overflow URL.
        onIdleApply {
            view.installedChrome?.onReceivedTitle(view, "https://clerk.okou.ai/secret")
            view.installedChrome?.onReceivedTitle(view, "Research browser")
            view.installedClient?.onPageCommitVisible(view, "$destination?__clerk_handshake=hs-1")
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
    @KeyboardInput
    fun failedExternalLaunchReturnsKeyboardFocusToTheMenuButton() {
        renderScreen(allowExternalOpen = { false }).awaitView()
        val more = tag("authenticated-web-more-actions")
        more.focus(assertSuccess = false).assertIsFocused().performClick()
        text("Open in browser").assertIsDisplayed()
        more.assertIsNotFocused()
        text("Open in browser").performClick()
        waitText("Couldn’t open a browser.")
        more.assertIsFocused()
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
        assertDisplayed("Couldn’t load page")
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
            if (attempt == 1) TransferResult.Failed else TransferResult.Success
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
        val screen =
            renderScreen(
                onClose = { closedCount++ },
            )
        val view = screen.awaitView()
        onIdleApply {
            // Clerk FAPI hop entries are cleared once when the authenticated destination commits.
            view.canGoBackOverride = true
            view.installedClient?.onPageFinished(view, destination.toString())
        }
        compose.expectAfterIdle { assertEquals(1, view.clearHistoryCalls) }
        assertFalse(view.canGoBackOverride)
        onIdleApply {
            view.canGoBackOverride = true
            view.installedClient?.doUpdateVisitedHistory(view, "$destination?tab=2", false)
        }
        compose.waitForIdle()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(1, view.goBackCalls)
        assertEquals(0, closedCount)
        desc("Close").clickAndExpect { assertEquals(1, closedCount) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-mdpi")
    fun chromeAndErrorStateRemainReachableAt320dpAnd200PercentFontScale() {
        renderScreen(initialTitle = "Cloud Browser Session", fontScale = 2f) { _, _, _ ->
            TransferResult.Failed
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
        assertDisplayed("Couldn’t load page")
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
                TransferResult.Success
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

    private object ChooserParams : WebChromeClient.FileChooserParams() {
        override fun getMode(): Int = MODE_OPEN

        override fun getAcceptTypes(): Array<String> = arrayOf("*/*")

        override fun isCaptureEnabled(): Boolean = false

        override fun getTitle(): CharSequence? = null

        override fun getFilenameHint(): String? = null

        override fun createIntent(): Intent = Intent(Intent.ACTION_GET_CONTENT)
    }

    @Test
    @Config(shadows = [FileChooserParamsShadow::class])
    fun fileChooserReturnsOnlyExternalContentAndCanReopenAfterRejection() {
        val view = renderScreen().awaitView()
        onIdleApply {
            val activity = compose.activity

            fun choose(data: Intent?): List<Uri>? {
                val results = mutableListOf<List<Uri>?>()
                val callback = ValueCallback<Array<Uri>> { results.add(it?.toList()) }
                assertTrue(view.chrome.onShowFileChooser(view, callback, ChooserParams))
                val launch = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
                val code = if (data == null) Activity.RESULT_CANCELED else Activity.RESULT_OK
                assertTrue(
                    activity.activityResultRegistry.dispatchResult(launch.requestCode, code, data),
                )
                return results.single()
            }

            val own = Uri.parse("content://${activity.packageName}.chat-attachments/item")
            val prefixed = Uri.parse("content://10@${activity.packageName}.artifact-shares/item")
            val first = Uri.parse("content://com.external.docs/first")
            val second = Uri.parse("content://com.external.docs/second")
            assertNull(choose(Intent().setData(Uri.parse("file:///document.txt"))))
            assertNull(choose(Intent().setData(Uri.parse("https://example.com/document"))))
            assertNull(choose(Intent().setData(own)))
            assertNull(choose(Intent().setData(prefixed)))
            assertEquals(listOf(first), choose(Intent().setData(first)))
            val mixed =
                ClipData.newRawUri("files", first).apply {
                    addItem(ClipData.Item(own))
                    addItem(ClipData.Item("text"))
                    addItem(ClipData.Item(second))
                    addItem(ClipData.Item(prefixed))
                }
            assertEquals(listOf(first, second), choose(Intent().apply { clipData = mixed }))
            assertNull(choose(null))
        }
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
            val handled =
                mainView.chrome.onShowFileChooser(
                    mainView,
                    ValueCallback { uris ->
                        fileChooserInvocations.incrementAndGet()
                        receivedFileUris = uris
                    },
                    ChooserParams,
                )
            assertTrue(handled)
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
    fun blankInitialTitleFallsBackToOkou() {
        renderScreen(initialTitle = "")
        waitText("Okou")
        text("Cloud Browser").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w768dp-h720dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun supportedCardRendersChevronLaunchesAuthenticatedWebActivityAndRefreshesOnResume() {
        val reads = AtomicInteger(0)
        ChatListApiFixture().use { api ->
            api.commandResponse = { request ->
                if (request.path == "/api/chat-threads/$CHAT_PERSONAL/browser") {
                    val count = reads.incrementAndGet()
                    browserSessionWire(
                            name = if (count == 1) "Initial browser" else "Refreshed browser",
                        )
                        .toJsonResponse()
                } else null
            }
            compose.withViewModelStore { store ->
                val owner =
                    object : ViewModelStoreOwner {
                        override val viewModelStore = store
                    }
                renderBrowserSessionCard(
                    "/browsers/$CHAT_PERSONAL",
                    themeMode = OkouThemeMode.DARK,
                    colorPalette = OkouColorPalette.BLUE_HORIZON,
                    api = api,
                    owner = owner,
                )
                waitAny(hasText("Initial browser", substring = true), 5_000)
                val card = tag("browser-session-card")
                val message = "In-app trailing chevron should render in the shared trailing colour"
                assertTrue(message, OkouLightColors.trailingValue.toArgb() in card.pixels().buffer)
                card.performClick()
                val launched = shadowOf(compose.activity).nextStartedActivity
                assertNotNull(launched)
                val expected = AuthenticatedWebActivity::class.java.name
                assertEquals(expected, launched.component?.className)
                val app = compose.activity.application as TestOkouApplication
                val request = app.extractTestLaunchRequest(launched)
                val expectedValue =
                    AuthenticatedWebLaunchRequest(
                        url = "${BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL".toHttpUrl(),
                        title = "Initial browser",
                        sessionScope = app.authenticatedWebProfileStore.sessionScope(cardIdentity),
                        themeMode = OkouThemeMode.DARK,
                        colorPalette = OkouColorPalette.BLUE_HORIZON,
                    )
                assertEquals(expectedValue, request)
                // Returning from AuthenticatedWebActivity resumes the host Activity and triggers
                // BrowserSessionCard's LifecycleResumeEffect refresh.
                compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                waitAny(hasText("Refreshed browser", substring = true), 5_000)
                assertEquals(2, reads.get())
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w768dp-h720dp-mdpi")
    fun mismatchedOriginCardFallsBackToCustomTabs() {
        val previewUrl = "https://pr-42-app.vm7.ai/browsers/$CHAT_PERSONAL"
        renderBrowserSessionCard(originalUrl = previewUrl)
        tag("browser-session-card").performClick()
        assertEquals(previewUrl, shadowOf(compose.activity).nextStartedActivity.dataString)
    }
}
