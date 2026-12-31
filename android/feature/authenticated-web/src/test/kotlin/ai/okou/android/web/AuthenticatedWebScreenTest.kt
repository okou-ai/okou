package ai.okou.android.web

import ai.okou.android.OkouTheme
import ai.okou.android.auth.*
import ai.okou.android.web.AuthenticatedWebTransferResult as TransferResult
import android.app.Activity
import android.content.*
import android.net.Uri
import android.net.http.*
import android.os.*
import android.webkit.*
import androidx.activity.ComponentActivity
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.tls.HeldCertificate
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
internal class AuthenticatedWebScreenTest {
    @get:Rule
    val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(inputMode = InputMode.Keyboard),
        )

    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val policy = AuthenticatedWebPolicy("https://app.okou.ai".toHttpUrl(), "clerk.okou.ai")
    private val destination = "https://app.okou.ai/browsers/thread-1".toHttpUrl()

    @After fun tearDown() = testScope.cancel()

    private class SignedInAuthentication : Authentication {
        override val state =
            MutableStateFlow(
                AuthenticationState(
                    initialized = true,
                    session = NativeSession("user-1", "sess-1", "org-a", active = true),
                    complete = true,
                ),
            )

        override fun initialize() = Unit

        override suspend fun refresh(expected: NativeSession): MembershipAccess? = null

        override suspend fun memberships(expected: NativeSession): List<WorkspaceMembership> =
            emptyList()

        override suspend fun selectWorkspace(expected: NativeSession, workspaceId: String) = Unit

        override suspend fun token(expected: NativeSession): String? = null

        override suspend fun signOut(expected: NativeSession) = Unit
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
        val profile: TestAuthenticatedWebProfile,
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
        compose.onNodeWithTag("authenticated-web-retry").performClick()
        return awaitView(expectedCount, expectedCount)
    }

    private fun waitError() =
        compose.waitUntilAtLeastOneExists(hasTestTag("authenticated-web-error"), 5_000)

    private fun waitText(label: String) = compose.waitUntilAtLeastOneExists(hasText(label), 5_000)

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

    private fun renderScreen(
        attachSucceeds: Boolean = true,
        initialTitle: String = "Cloud Browser",
        allowExternalOpen: () -> Boolean = { true },
        onTransfer: suspend (attempt: Int, webView: WebView, url: String) -> TransferResult =
            { _, _, _ ->
                TransferResult.Success
            },
    ): RenderedWebScreen {
        val profile = TestAuthenticatedWebProfile(SignedInAuthentication(), testScope)
        profile.attachSucceeds = attachSucceeds
        val store = profile.store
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
        compose.setContent {
            OkouTheme(dark = false) {
                AuthenticatedWebScreen(
                    destinationUrl = destination,
                    initialTitle = initialTitle,
                    sessionScope = sessionScope,
                    policy = policy,
                    profileStore = store,
                    sessionTransfer = sessionTransfer,
                    onClose = {},
                    webViewFactory = { ctx -> SpyWebView(ctx).also(createdViews::add) },
                    openExternalLink = { _, url ->
                        openedExternal.add(url)
                        allowExternalOpen()
                    },
                )
            }
        }
        return RenderedWebScreen(profile, createdViews, openedExternal, transferAttempts)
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

    private fun openInBrowser() {
        compose.onNodeWithTag("authenticated-web-more-actions").performClick()
        compose.onNodeWithText("Open in browser").performClick()
    }

    @Test
    fun failedExternalLaunchReturnsKeyboardFocusToTheMenuButton() {
        renderScreen(allowExternalOpen = { false }).awaitView()
        val more = compose.onNodeWithTag("authenticated-web-more-actions")
        more.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused().performClick()
        compose.onNodeWithText("Open in browser").assertIsDisplayed()
        more.assertIsNotFocused()
        compose.onNodeWithText("Open in browser").performClick()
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
        compose.onNodeWithText("Couldn’t load page").assertIsDisplayed()
        // Retry creates a fresh WebView, clears profile storage again, and starts a new transfer.
        val secondView = screen.retryAndAwaitView(2)
        assertTrue(firstView.destroyed)
        assertEquals(2, screen.profile.cleared.size)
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
            val attachCountBeforePopup = screen.profile.attachedProfiles.size
            val popup = createPopup(mainView)
            assertEquals(attachCountBeforePopup + 1, screen.profile.attachedProfiles.size)
            assertEquals(AUTHENTICATED_WEB_PROFILE_NAME, screen.profile.attachedProfiles.last())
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
            screen.profile.attachSucceeds = false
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
    @Config(shadows = [FileChooserParamsShadow::class])
    fun fileChooserReturnsOnlyExternalContentUris() {
        val view = renderScreen().awaitView()
        val request = Intent(Intent.ACTION_OPEN_DOCUMENT)
        val params =
            object : WebChromeClient.FileChooserParams() {
                override fun getMode() = MODE_OPEN_MULTIPLE

                override fun getAcceptTypes() = arrayOf("*/*")

                override fun isCaptureEnabled() = false

                override fun getTitle(): CharSequence? = null

                override fun getFilenameHint(): String? = null

                override fun createIntent() = request
            }
        val external = Uri.parse("content://documents.example/photo")
        val own = Uri.parse("content://${compose.activity.packageName}.files/draft")
        val result =
            Intent().apply {
                clipData =
                    ClipData.newRawUri("photo", external).apply {
                        addItem(ClipData.Item(own))
                        addItem(ClipData.Item(Uri.parse("file:///private.txt")))
                    }
            }
        val delivered = mutableListOf<List<Uri>?>()
        compose.runOnIdle {
            assertTrue(view.chrome.onShowFileChooser(view, { delivered.add(it?.toList()) }, params))
            shadowOf(compose.activity).receiveResult(request, Activity.RESULT_OK, result)
        }
        compose.runOnIdle { assertEquals(listOf(listOf(external)), delivered) }
    }

    @Test
    fun profileAttachFailureFailsClosedWithoutLoadingDefaultProfile() {
        val screen = renderScreen(attachSucceeds = false)
        waitError()
        assertEquals(0, screen.transferAttempts.get())
        assertTrue(screen.createdViews.all { it.loadedUrls.isEmpty() })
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
        compose.onNodeWithTag("authenticated-web-error").assertDoesNotExist()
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
        compose.onNodeWithTag("authenticated-web-error").assertDoesNotExist()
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
    fun blankInitialTitleFallsBackToOkou() {
        renderScreen(initialTitle = "")
        waitText("Okou")
        compose.onNodeWithText("Cloud Browser").assertDoesNotExist()
    }
}
