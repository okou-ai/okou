package ai.okou.android.capture

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.ScreenCapture
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceOuterHost
import ai.okou.android.WorkspaceScreen
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.artifacts.ArtifactImageFiles
import ai.okou.android.chat.BrowserSessionCard
import ai.okou.android.chat.BrowserSessionModel
import ai.okou.android.chat.ConversationActionBlock
import ai.okou.android.chat.ConversationActionCardStores
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.browserSessionWire
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.jsonResponse
import ai.okou.android.state.AuthenticatedWebVisit
import ai.okou.android.web.AuthenticatedWebOpener
import ai.okou.android.web.AuthenticatedWebPolicy
import ai.okou.android.web.AuthenticatedWebProfileStore
import ai.okou.android.web.AuthenticatedWebScreen
import ai.okou.android.web.AuthenticatedWebSessionScope
import ai.okou.android.web.AuthenticatedWebSessionTransfer
import ai.okou.android.web.AuthenticatedWebTransferResult
import ai.okou.android.web.LocalAuthenticatedWebOpener
import ai.okou.android.web.isMultiProfileSupported
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.waitForStableInActiveWindow
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private fun buildBrowserPreviewPng(): ByteArray {
    val bitmap = createBitmap(640, 400)
    return try {
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFFF5F6F8.toInt())
        val topBar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        canvas.drawRect(0f, 0f, 640f, 52f, topBar)
        val dotColors = intArrayOf(0xFFE57373.toInt(), 0xFFFFD54F.toInt(), 0xFF81C784.toInt())
        dotColors.forEachIndexed { index, color ->
            canvas.drawCircle(
                24f + index * 18f,
                26f,
                5f,
                Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color },
            )
        }
        val urlPill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFEEF0F4.toInt() }
        canvas.drawRoundRect(RectF(96f, 12f, 596f, 40f), 14f, 14f, urlPill)
        val card = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        canvas.drawRoundRect(RectF(28f, 76f, 612f, 372f), 16f, 16f, card)
        val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1D4ED8.toInt() }
        canvas.drawRoundRect(RectF(56f, 108f, 240f, 128f), 6f, 6f, accent)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFCBD5E1.toInt() }
        canvas.drawRoundRect(RectF(56f, 148f, 560f, 162f), 5f, 5f, line)
        canvas.drawRoundRect(RectF(56f, 178f, 480f, 192f), 5f, 5f, line)
        val block = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE2E8F0.toInt() }
        canvas.drawRoundRect(RectF(56f, 216f, 290f, 344f), 12f, 12f, block)
        canvas.drawRoundRect(RectF(314f, 216f, 584f, 344f), 12f, 12f, block)
        val out = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        out.toByteArray()
    } finally {
        bitmap.recycle()
    }
}

private fun cloudBrowserHtml(dark: Boolean): String {
    val bg = if (dark) "#121316" else "#F8FAFC"
    val surface = if (dark) "#1C1E24" else "#FFFFFF"
    val border = if (dark) "#2C303A" else "#E2E8F0"
    val text = if (dark) "#F1F5F9" else "#0F172A"
    val muted = if (dark) "#94A3B8" else "#64748B"
    val chipBg = if (dark) "#172554" else "#DBEAFE"
    val chipText = if (dark) "#93C5FD" else "#1D4ED8"
    return """
        <!doctype html>
        <html>
          <head>
            <meta charset="utf-8" />
            <meta name="viewport" content="width=device-width, initial-scale=1" />
            <link rel="icon" href="data:," />
            <title>Research browser</title>
            <style>
              * { box-sizing: border-box; font-family: system-ui, -apple-system, sans-serif; }
              body { margin: 0; background: $bg; color: $text; padding: 16px; }
              .bar { display: flex; align-items: center; gap: 10px; padding: 10px 14px; border-radius: 12px; background: $surface; border: 1px solid $border; margin-bottom: 14px; }
              .badge { font-size: 12px; font-weight: 600; padding: 3px 8px; border-radius: 999px; background: $chipBg; color: $chipText; }
              .url { font-size: 13px; color: $muted; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
              .viewport { border-radius: 16px; background: $surface; border: 1px solid $border; padding: 20px; min-height: 460px; }
              h1 { margin: 0 0 8px 0; font-size: 20px; }
              p { margin: 0 0 16px 0; font-size: 14px; line-height: 1.5; color: $muted; }
              .card { padding: 14px; border-radius: 12px; border: 1px solid $border; margin-bottom: 12px; }
              .label { font-size: 12px; color: $muted; margin-bottom: 4px; }
              .val { font-size: 15px; font-weight: 600; }
            </style>
          </head>
          <body>
            <div class="bar">
              <span class="badge">Live</span>
              <span class="url">${BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL</span>
            </div>
            <div class="viewport">
              <h1>Cloud Browser Session</h1>
              <p>Signed in via Clerk Native to Web SSO inside isolated Android WebKit profile okou-auth-web.</p>
              <div class="card">
                <div class="label">Active Workspace</div>
                <div class="val">Workspace A</div>
              </div>
              <div class="card">
                <div class="label">WebView Profile</div>
                <div class="val">okou-auth-web (isolated)</div>
              </div>
            </div>
          </body>
        </html>
    """
        .trimIndent()
}

private fun createInterceptingWebView(context: Context): WebView =
    object : WebView(context) {
        override fun setWebViewClient(client: WebViewClient) {
            super.setWebViewClient(
                object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest,
                    ): Boolean = client.shouldOverrideUrlLoading(view, request)

                    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) =
                        client.onPageStarted(view, url, favicon)

                    override fun onPageCommitVisible(view: WebView, url: String?) =
                        client.onPageCommitVisible(view, url)

                    override fun onPageFinished(view: WebView, url: String?) =
                        client.onPageFinished(view, url)

                    override fun doUpdateVisitedHistory(
                        view: WebView,
                        url: String?,
                        isReload: Boolean,
                    ) = client.doUpdateVisitedHistory(view, url, isReload)

                    override fun onReceivedError(
                        view: WebView,
                        request: WebResourceRequest,
                        error: WebResourceError,
                    ) = client.onReceivedError(view, request, error)

                    override fun onRenderProcessGone(
                        view: WebView,
                        detail: RenderProcessGoneDetail,
                    ): Boolean = client.onRenderProcessGone(view, detail)

                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest,
                    ): WebResourceResponse? {
                        val uri = request.url
                        val url = uri?.toString()
                        if (
                            request.isForMainFrame &&
                                uri != null &&
                                url != null &&
                                url.startsWith("${BuildConfig.WEB_ORIGIN}/browsers/")
                        ) {
                            val isDark = uri.getQueryParameter("theme") == "dark"
                            return WebResourceResponse(
                                "text/html",
                                "utf-8",
                                200,
                                "OK",
                                mapOf("Cache-Control" to "no-store"),
                                cloudBrowserHtml(dark = isDark).byteInputStream(),
                            )
                        }
                        if (!request.isForMainFrame) {
                            return WebResourceResponse(
                                "text/plain",
                                "utf-8",
                                204,
                                "No Content",
                                emptyMap(),
                                ByteArrayInputStream(byteArrayOf()),
                            )
                        }
                        return client.shouldInterceptRequest(view, request)
                    }
                },
            )
        }
    }

private fun findWebView(view: View): WebView? {
    if (view is WebView) return view
    if (view is ViewGroup) {
        for (i in 0 until view.childCount) {
            findWebView(view.getChildAt(i))?.let {
                return it
            }
        }
    }
    return null
}

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun captureAuthenticatedWebViewFlows() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        assertTrue(
            "API 35 managed emulator must support WebViewFeature.MULTI_PROFILE",
            isMultiProfileSupported(),
        )

        val previewPng = buildBrowserPreviewPng()
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeFile =
            app.noBackupFilesDir.resolve("capture-auth-web-${UUID.randomUUID()}.preferences_pb")
        val profileStore =
            AuthenticatedWebProfileStore(
                dataStore = PreferenceDataStoreFactory.create(scope = storeScope) { storeFile },
                scope = storeScope,
            )
        val policy =
            AuthenticatedWebPolicy.forApp(
                webOrigin = BuildConfig.WEB_ORIGIN,
                publishableKey = BuildConfig.CLERK_PUBLISHABLE_KEY,
            )
        val sessionScope =
            AuthenticatedWebSessionScope(
                apiOrigin = BuildConfig.API_ORIGIN,
                userId = "user-a",
                sessionId = "sess-a",
                workspaceId = "org-a",
            )
        val viewModelStore = ViewModelStore()
        val viewModelOwner =
            object : ViewModelStoreOwner {
                override val viewModelStore = viewModelStore
            }

        var darkMode by mutableStateOf(false)
        var activeVisit by mutableStateOf<AuthenticatedWebVisit?>(null)
        val failNextTransfer = AtomicBoolean(false)
        val transfer = AuthenticatedWebSessionTransfer { _, webView, destinationUrl ->
            if (failNextTransfer.get()) {
                AuthenticatedWebTransferResult.Failed
            } else {
                withContext(Dispatchers.Main) { webView.loadUrl(destinationUrl) }
                AuthenticatedWebTransferResult.Success
            }
        }

        fun awaitObject(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 15_000)) {
                "Expected UI object: $selector"
            }

        fun waitForObject(selector: BySelector) {
            val _ = awaitObject(selector)
        }

        fun waitUntilGone(selector: BySelector, message: String) {
            assertTrue(message, device.wait(Until.gone(selector), 15_000) == true)
        }

        fun settleAndCapture(filename: String) {
            device.waitForStableInActiveWindow(stableTimeoutMs = 1_000).screenshot?.recycle()
            ScreenCapture.takeScreenshot(filename)
        }

        val webOrigin = BuildConfig.WEB_ORIGIN.trimEnd('/')
        val previewServed = AtomicBoolean(false)
        val browserModel = AtomicReference<BrowserSessionModel?>(null)
        MockWebServer().use { imageServer ->
            imageServer.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.requestUrl?.encodedPath == "/browser-preview.png") {
                            previewServed.set(true)
                            return MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "image/png")
                                .setBody(Buffer().write(previewPng))
                        }
                        return MockResponse().setResponseCode(404)
                    }
                }
            imageServer.start()
            val previewUrl = imageServer.url("/browser-preview.png").toString()
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactImageFiles({ app }, transfers).use { images ->
                    ChatListApiFixture().use { api ->
                        api.commandResponse = { request ->
                            when (request.requestUrl?.encodedPath) {
                                "/api/chat-threads/$CHAT_PERSONAL/browser" ->
                                    jsonResponse(
                                        browserSessionWire(
                                            name = "Research browser",
                                            active = true,
                                            screenshotUrl = previewUrl,
                                        ),
                                    )
                                else -> null
                            }
                        }

                        val scenario = ActivityScenario.launch(MainActivity::class.java)
                        try {
                            fun awaitWebViewSettled(
                                expectedTitle: String,
                                expectedUrl: String,
                                previousWebView: WebView? = null,
                            ): WebView {
                                var matched: WebView? = null
                                val ready =
                                    object : Condition<UiDevice, Boolean> {
                                        override fun apply(value: UiDevice): Boolean {
                                            var settled = false
                                            scenario.onActivity { activity ->
                                                val webView = findWebView(activity.window.decorView)
                                                if (
                                                    webView != null &&
                                                        webView !== previousWebView &&
                                                        webView.isAttachedToWindow &&
                                                        webView.progress == 100 &&
                                                        webView.title == expectedTitle &&
                                                        webView.url == expectedUrl
                                                ) {
                                                    matched = webView
                                                    settled = true
                                                }
                                            }
                                            return settled
                                        }
                                    }
                                assertTrue(
                                    "Expected real WebView to finish loading '$expectedUrl'",
                                    device.wait(ready, 15_000) == true,
                                )
                                return checkNotNull(matched)
                            }

                            scenario.onActivity { activity ->
                                activity.setContent {
                                    val cards =
                                        viewModel(viewModelStoreOwner = viewModelOwner) {
                                            ConversationActionCards.forTesting(
                                                changes = emptyFlow(),
                                            ) { scope ->
                                                val model =
                                                    BrowserSessionModel(
                                                        checkNotNull(api.service.browserSessions),
                                                        { throw it },
                                                        scope,
                                                        images = images,
                                                    )
                                                browserModel.set(model)
                                                ConversationActionCardStores(
                                                    browserSessions = model,
                                                )
                                            }
                                        }
                                    val opener =
                                        AuthenticatedWebOpener(
                                            canOpen = policy::isAllowedDestination,
                                            open = { url, title ->
                                                activeVisit =
                                                    AuthenticatedWebVisit(url.toString(), title)
                                            },
                                        )
                                    val backStack =
                                        activeVisit?.let {
                                            listOf(
                                                WorkspaceScreen.Workspace(0),
                                                WorkspaceScreen.AuthenticatedWeb(it, 10),
                                            )
                                        } ?: listOf(WorkspaceScreen.Workspace(0))

                                    LaunchedEffect(darkMode) {
                                        val style =
                                            if (darkMode)
                                                SystemBarStyle.dark(
                                                    android.graphics.Color.TRANSPARENT,
                                                )
                                            else
                                                SystemBarStyle.light(
                                                    android.graphics.Color.TRANSPARENT,
                                                    android.graphics.Color.BLACK,
                                                )
                                        activity.enableEdgeToEdge(
                                            statusBarStyle = style,
                                            navigationBarStyle = style,
                                        )
                                    }
                                    OkouTheme(dark = darkMode) {
                                        val windowBackground =
                                            MaterialTheme.colorScheme.background.toArgb()
                                        LaunchedEffect(windowBackground) {
                                            activity.window.setBackgroundDrawable(
                                                windowBackground.toDrawable(),
                                            )
                                        }
                                        CompositionLocalProvider(
                                            LocalConversationActionCards provides cards,
                                            LocalAuthenticatedWebOpener provides opener,
                                        ) {
                                            Scaffold(
                                                modifier = Modifier.fillMaxSize(),
                                                containerColor =
                                                    MaterialTheme.colorScheme.background,
                                                contentWindowInsets = WindowInsets.safeDrawing,
                                            ) { insets ->
                                                WorkspaceOuterHost(
                                                    backStack = backStack,
                                                    modifier =
                                                        Modifier.fillMaxSize()
                                                            .padding(insets)
                                                            .consumeWindowInsets(insets),
                                                    animate = false,
                                                    onBack =
                                                        if (activeVisit != null) {
                                                            { activeVisit = null }
                                                        } else null,
                                                ) { screen ->
                                                    when (screen) {
                                                        is WorkspaceScreen.Workspace ->
                                                            Column(Modifier.fillMaxSize()) {
                                                                WorkspaceDetailTopBar(
                                                                    title = "Research chat",
                                                                    onBack = {},
                                                                )
                                                                Column(
                                                                    modifier =
                                                                        Modifier.fillMaxWidth()
                                                                            .padding(16.dp),
                                                                    verticalArrangement =
                                                                        Arrangement.spacedBy(12.dp),
                                                                ) {
                                                                    Text(
                                                                        text =
                                                                            "I started a Cloud Browser session for your research. Tap the card below to open it right inside Okou.",
                                                                        style =
                                                                            MaterialTheme.typography
                                                                                .bodyLarge,
                                                                        color =
                                                                            MaterialTheme
                                                                                .colorScheme
                                                                                .onSurface,
                                                                    )
                                                                    BrowserSessionCard(
                                                                        ConversationActionBlock
                                                                            .BrowserSession(
                                                                                "/browsers/$CHAT_PERSONAL",
                                                                                CHAT_PERSONAL,
                                                                            ),
                                                                    )
                                                                }
                                                            }
                                                        is WorkspaceScreen.AuthenticatedWeb ->
                                                            AuthenticatedWebScreen(
                                                                destinationUrl =
                                                                    screen.visit.url.toHttpUrl(),
                                                                initialTitle = screen.visit.title,
                                                                sessionScope = sessionScope,
                                                                policy = policy,
                                                                profileStore = profileStore,
                                                                sessionTransfer = transfer,
                                                                onClose = { activeVisit = null },
                                                                onCanGoBackChanged = {},
                                                                webViewFactory =
                                                                    ::createInterceptingWebView,
                                                            )
                                                        else -> Unit
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            val loadingIndicator =
                                By.pkg(app.packageName)
                                    .desc(app.getString(R.string.authenticated_web_loading))

                            // 1. Conversation BrowserSessionCard with live 16:10 preview and 24dp
                            // chevron.
                            val cardTitle =
                                awaitObject(By.pkg(app.packageName).text("Research browser"))
                            waitForObject(By.pkg(app.packageName).text("Live"))
                            assertTrue(
                                "Expected browser preview PNG to be fetched and decoded",
                                device.wait(
                                    object : Condition<UiDevice, Boolean> {
                                        override fun apply(value: UiDevice) =
                                            previewServed.get() &&
                                                browserModel
                                                    .get()
                                                    ?.currentEntry(CHAT_PERSONAL)
                                                    ?.screenshot != null
                                    },
                                    10_000,
                                ) == true,
                            )
                            settleAndCapture("01-chat-browser-card-light.png")

                            // 2. Tap the card to open AuthenticatedWebScreen (light mode,
                            // TransferSso).
                            val lightUrl = "$webOrigin/browsers/$CHAT_PERSONAL"
                            cardTitle.click()
                            waitForObject(
                                By.pkg(app.packageName)
                                    .desc(app.getString(UiR.string.updates_close)),
                            )
                            val lightWebView =
                                awaitWebViewSettled(
                                    expectedTitle = "Research browser",
                                    expectedUrl = lightUrl,
                                )
                            waitUntilGone(
                                loadingIndicator,
                                "Expected light mode loading indicator to clear",
                            )
                            settleAndCapture("02-authenticated-webview-light.png")

                            // 3. Open the overflow menu ("Open in browser").
                            val moreButton =
                                awaitObject(
                                    By.pkg(app.packageName)
                                        .desc(app.getString(UiR.string.chat_more_actions)),
                                )
                            moreButton.click()
                            val openInBrowser =
                                By.pkg(app.packageName)
                                    .text(
                                        app.getString(R.string.authenticated_web_open_in_browser),
                                    )
                            waitForObject(openInBrowser)
                            settleAndCapture("03-authenticated-webview-overflow-light.png")

                            // 4. Dismiss menu and capture Dark Mode (exercises ReuseSession fast
                            // path).
                            val _ = device.pressKeyCode(KeyEvent.KEYCODE_BACK)
                            waitUntilGone(openInBrowser, "Expected overflow menu to dismiss")
                            val darkUrl = "$webOrigin/browsers/$CHAT_PERSONAL?theme=dark"
                            scenario.onActivity {
                                darkMode = true
                                activeVisit =
                                    AuthenticatedWebVisit(
                                        url = darkUrl,
                                        title = "Research browser",
                                    )
                            }
                            val _ =
                                awaitWebViewSettled(
                                    expectedTitle = "Research browser",
                                    expectedUrl = darkUrl,
                                    previousWebView = lightWebView,
                                )
                            waitForObject(
                                By.pkg(app.packageName)
                                    .desc(app.getString(UiR.string.updates_close)),
                            )
                            waitForObject(
                                By.pkg(app.packageName).text("Research browser"),
                            )
                            waitUntilGone(
                                loadingIndicator,
                                "Expected dark mode loading indicator to clear",
                            )
                            settleAndCapture("04-authenticated-webview-dark.png")

                            // 5. Release WebView, clear profile, and capture error + retry state.
                            scenario.onActivity { activeVisit = null }
                            waitUntilGone(
                                By.pkg(app.packageName)
                                    .desc(app.getString(UiR.string.updates_close)),
                                "Expected AuthenticatedWebScreen to close before error capture",
                            )
                            runBlocking { profileStore.clearAll() }
                            failNextTransfer.set(true)
                            scenario.onActivity {
                                darkMode = false
                                activeVisit =
                                    AuthenticatedWebVisit(
                                        url = "$webOrigin/browsers/$CHAT_PERSONAL?mode=error",
                                        title = "Research browser",
                                    )
                            }
                            waitForObject(
                                By.pkg(app.packageName)
                                    .text(app.getString(R.string.authenticated_web_load_failed)),
                            )
                            waitForObject(
                                By.pkg(app.packageName).text(app.getString(UiR.string.retry)),
                            )
                            waitUntilGone(
                                loadingIndicator,
                                "Expected error state loading indicator to clear",
                            )
                            settleAndCapture("05-authenticated-webview-error-light.png")
                        } finally {
                            scenario.close()
                            instrumentation.runOnMainSync { viewModelStore.clear() }
                            runBlocking { profileStore.clearAll() }
                            storeScope.cancel()
                            val _ = storeFile.delete()
                        }
                    }
                }
            }
        }
    }
}
