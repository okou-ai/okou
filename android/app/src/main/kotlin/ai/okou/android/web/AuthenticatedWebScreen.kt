package ai.okou.android.web

import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadProgress
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.R
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.browser.R as BrowserR
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.showFeedbackFailure
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private enum class AuthenticatedWebLoadStage {
    Loading,
    Ready,
    Failed,
}

@Composable
internal fun AuthenticatedWebScreen(
    destinationUrl: HttpUrl,
    initialTitle: String,
    sessionScope: AuthenticatedWebSessionScope,
    policy: AuthenticatedWebPolicy,
    profileStore: AuthenticatedWebProfileStore,
    sessionTransfer: AuthenticatedWebSessionTransfer,
    onClose: () -> Unit,
    onCanGoBackChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    interactive: Boolean = LocalDestinationInteractive.current,
    webViewFactory: (Context) -> WebView = ::WebView,
    openExternalLink: (Context, HttpUrl) -> Boolean = ::openWebLink,
    openMailtoLink: (Context, String) -> Boolean = ::openMailLink,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val backgroundArgb = colors.background.toArgb()
    val fallbackTitle = stringResource(BrowserR.string.conversation_browser_session_title)
    val browserUnavailable = stringResource(UiR.string.browser_unavailable)
    val mailUnavailable = stringResource(UiR.string.mail_app_unavailable)
    val snackbar = remember { SnackbarHostState() }
    val latestOnCanGoBackChanged by rememberUpdatedState(onCanGoBackChanged)
    val latestOpenExternalLink by rememberUpdatedState(openExternalLink)
    val latestOpenMailtoLink by rememberUpdatedState(openMailtoLink)

    var retryToken by remember(destinationUrl, sessionScope, policy) { mutableIntStateOf(0) }
    var loadStage by
        remember(destinationUrl, retryToken, sessionScope, policy) {
            mutableStateOf(AuthenticatedWebLoadStage.Loading)
        }
    var loadingProgress by
        remember(destinationUrl, retryToken, sessionScope, policy) { mutableIntStateOf(0) }
    var pageTitle by
        remember(destinationUrl, initialTitle) {
            mutableStateOf(initialTitle.ifBlank { fallbackTitle })
        }
    var currentBrowserUrl by
        remember(destinationUrl, policy) {
            mutableStateOf(policy.stripClerkQueryParams(destinationUrl))
        }
    var webCanGoBack by
        remember(destinationUrl, retryToken, sessionScope, policy) { mutableStateOf(false) }
    var activeWebView by
        remember(destinationUrl, retryToken, sessionScope, policy) {
            mutableStateOf<WebView?>(null)
        }
    var menuOpen by remember { mutableStateOf(false) }
    var restoreMenuFocus by remember { mutableStateOf(false) }
    val menuFocus = remember { FocusRequester() }

    val fileChooserState = remember { PendingFileChooserState() }
    val fileChooserLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result
            ->
            val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            fileChooserState.complete(uris)
        }
    DisposableEffect(fileChooserState) { onDispose { fileChooserState.cancel() } }

    val effectiveCanGoBack = webCanGoBack && loadStage != AuthenticatedWebLoadStage.Failed
    LaunchedEffect(effectiveCanGoBack) { latestOnCanGoBackChanged(effectiveCanGoBack) }
    DisposableEffect(Unit) { onDispose { latestOnCanGoBackChanged(false) } }

    LiveDestinationBackHandler(enabled = effectiveCanGoBack) { activeWebView?.goBack() }

    fun reportBrowserUnavailable() {
        scope.launch { snackbar.showFeedbackFailure(browserUnavailable) }
    }

    fun reportMailUnavailable() {
        scope.launch { snackbar.showFeedbackFailure(mailUnavailable) }
    }

    fun openExternally(url: HttpUrl) {
        if (!latestOpenExternalLink(context, url)) {
            reportBrowserUnavailable()
        }
    }

    fun openMailto(uri: String) {
        if (!latestOpenMailtoLink(context, uri)) {
            reportMailUnavailable()
        }
    }

    val active = interactive && rememberDestinationResumed()
    val canMountWebView = rememberDestinationActivated(enabled = active)

    LaunchedWhenInteractive(menuOpen, restoreMenuFocus) {
        if (!menuOpen && restoreMenuFocus) {
            restoreMenuFocus = false
            menuFocus.requestFocus()
        }
    }

    Column(
        modifier.fillMaxSize().background(colors.background).testTag("authenticated-web-screen"),
    ) {
        WorkspaceDetailTopBar(
            title = pageTitle,
            modifier = Modifier.testTag("authenticated-web-toolbar"),
            onBack = onClose,
            backIcon = UiR.drawable.okou_ic_close,
            backLabel = stringResource(UiR.string.updates_close),
            actions = {
                Box {
                    WithButtonFocusOutline(colors.onSurface) {
                        IconButton(
                            onClick = { menuOpen = true },
                            modifier =
                                Modifier.focusRequester(menuFocus)
                                    .testTag("authenticated-web-more-actions"),
                            colors =
                                IconButtonDefaults.iconButtonColors(
                                    contentColor = colors.onSurface,
                                ),
                        ) {
                            Icon(
                                painterResource(UiR.drawable.okou_ic_more_horiz),
                                stringResource(UiR.string.chat_more_actions),
                            )
                        }
                    }
                    fun closeMenu(restoreFocus: Boolean) {
                        menuOpen = false
                        restoreMenuFocus = restoreFocus
                    }
                    WorkspaceMenu(
                        expanded = menuOpen,
                        items =
                            if (menuOpen) {
                                listOf(
                                    WorkspaceMenuItem(
                                        label =
                                            stringResource(
                                                R.string.authenticated_web_open_in_browser,
                                            ),
                                        icon = UiR.drawable.okou_ic_open_in_new,
                                        onClick = {
                                            closeMenu(restoreFocus = false)
                                            openExternally(currentBrowserUrl)
                                        },
                                    ),
                                )
                            } else {
                                emptyList()
                            },
                        close = { closeMenu(restoreFocus = true) },
                    )
                }
            },
        )
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            key(destinationUrl, retryToken, sessionScope, policy) {
                val attempt =
                    remember(
                        destinationUrl,
                        retryToken,
                        sessionScope,
                        policy,
                        profileStore,
                        sessionTransfer,
                    ) {
                        AuthenticatedWebAttempt(
                            destinationUrl = destinationUrl,
                            sessionScope = sessionScope,
                            policy = policy,
                            profileStore = profileStore,
                            sessionTransfer = sessionTransfer,
                            scope = scope,
                            webViewFactory = webViewFactory,
                            onLoading = {
                                loadStage = AuthenticatedWebLoadStage.Loading
                                loadingProgress = 0
                            },
                            onProgressChanged = { progress -> loadingProgress = progress },
                            onTitleChanged = { title -> pageTitle = title },
                            onCanGoBackChanged = { canBack -> webCanGoBack = canBack },
                            onDestinationLoaded = { url ->
                                currentBrowserUrl = url
                                if (loadStage == AuthenticatedWebLoadStage.Loading) {
                                    loadStage = AuthenticatedWebLoadStage.Ready
                                }
                            },
                            onFailed = {
                                webCanGoBack = false
                                loadStage = AuthenticatedWebLoadStage.Failed
                            },
                            onOpenExternal = ::openExternally,
                            onOpenMailto = ::openMailto,
                            onLaunchFileChooser = { callback, params ->
                                val intent =
                                    params?.createIntent() ?: return@AuthenticatedWebAttempt false
                                fileChooserState.replace(callback)
                                try {
                                    fileChooserLauncher.launch(intent)
                                    true
                                } catch (_: ActivityNotFoundException) {
                                    fileChooserState.clearWithoutResult()
                                    false
                                } catch (_: SecurityException) {
                                    fileChooserState.clearWithoutResult()
                                    false
                                }
                            },
                        )
                    }
                if (loadStage != AuthenticatedWebLoadStage.Failed && canMountWebView) {
                    var mountedWebView by remember(attempt) { mutableStateOf<WebView?>(null) }
                    LaunchedEffect(attempt, mountedWebView) {
                        val view = mountedWebView ?: return@LaunchedEffect
                        attempt.startInitialLoad(view)
                    }
                    AndroidView(
                        modifier =
                            Modifier.fillMaxSize().clipToBounds().testTag("authenticated-web-view"),
                        factory = { viewContext ->
                            configureAuthenticatedWebView(
                                    webView = webViewFactory(viewContext),
                                    backgroundArgb = backgroundArgb,
                                    attempt = attempt,
                                    profileStore = profileStore,
                                )
                                .also { view ->
                                    mountedWebView = view
                                    activeWebView = view
                                }
                        },
                        update = { view ->
                            view.setBackgroundColor(backgroundArgb)
                            if (active) view.onResume() else view.onPause()
                            view.importantForAccessibility =
                                if (active) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                                else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        },
                        onRelease = { view ->
                            attempt.release()
                            if (activeWebView === view) activeWebView = null
                            if (mountedWebView === view) mountedWebView = null
                            view.stopLoading()
                            view.destroy()
                        },
                    )
                }
                if (loadStage == AuthenticatedWebLoadStage.Failed) {
                    ContentReadFailure(
                        message = R.string.authenticated_web_load_failed,
                        modifier = Modifier.fillMaxSize().testTag("authenticated-web-error"),
                        action = {
                            OkouActionButton(
                                label = stringResource(UiR.string.retry),
                                onClick = { retryToken++ },
                                modifier = Modifier.testTag("authenticated-web-retry"),
                            )
                        },
                    )
                }
            }
            ContentReadProgress(
                label = R.string.authenticated_web_loading,
                visible =
                    loadStage == AuthenticatedWebLoadStage.Loading ||
                        (loadStage == AuthenticatedWebLoadStage.Ready && loadingProgress in 1..99),
                modifier =
                    Modifier.align(Alignment.TopCenter).testTag("authenticated-web-progress"),
            )
            WorkspaceFeedbackHost(
                state = snackbar,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
            )
        }
    }
}

private class PendingFileChooserState {
    private var pending: ValueCallback<Array<Uri>>? = null

    fun replace(callback: ValueCallback<Array<Uri>>) {
        pending?.onReceiveValue(null)
        pending = callback
    }

    fun complete(uris: Array<Uri>?) {
        val callback = pending ?: return
        pending = null
        callback.onReceiveValue(uris)
    }

    fun clearWithoutResult() {
        pending = null
    }

    fun cancel() {
        complete(null)
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun configureAuthenticatedWebView(
    webView: WebView,
    backgroundArgb: Int,
    attempt: AuthenticatedWebAttempt,
    profileStore: AuthenticatedWebProfileStore,
): WebView = webView.apply {
    attempt.profileAttached = profileStore.attachProfile(this)
    setBackgroundColor(backgroundArgb)
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
    settings.setSupportMultipleWindows(true)
    webViewClient = attempt.createWebViewClient()
    webChromeClient = attempt.createWebChromeClient()
}

internal class AuthenticatedWebAttempt(
    private val destinationUrl: HttpUrl,
    private val sessionScope: AuthenticatedWebSessionScope,
    private val policy: AuthenticatedWebPolicy,
    private val profileStore: AuthenticatedWebProfileStore,
    private val sessionTransfer: AuthenticatedWebSessionTransfer,
    private val scope: CoroutineScope,
    private val webViewFactory: (Context) -> WebView,
    private val onLoading: () -> Unit,
    private val onProgressChanged: (Int) -> Unit,
    private val onTitleChanged: (String) -> Unit,
    private val onCanGoBackChanged: (Boolean) -> Unit,
    private val onDestinationLoaded: (HttpUrl) -> Unit,
    private val onFailed: () -> Unit,
    private val onOpenExternal: (HttpUrl) -> Unit,
    private val onOpenMailto: (String) -> Unit,
    private val onLaunchFileChooser:
        (ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams?) -> Boolean,
) {
    var profileAttached: Boolean = false
    private var released = false
    private var started = false
    private var awaitingSsoCommit = false
    private var retriedAuthRedirect = false
    private var retriedOtherUser = false
    private var transferJob: Job? = null
    private val transportWebViews = mutableSetOf<WebView>()

    fun startInitialLoad(webView: WebView) {
        if (released || started) return
        started = true
        if (!profileAttached) {
            onFailed()
            return
        }
        transferJob?.cancel()
        transferJob = scope.launch {
            val mode =
                try {
                    profileStore.prepareForOpen(sessionScope.toOwner())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (!released) onFailed()
                    return@launch
                }
            if (released) return@launch
            when (mode) {
                AuthenticatedWebLoadMode.ReuseSession -> webView.loadUrl(destinationUrl.toString())
                AuthenticatedWebLoadMode.TransferSso ->
                    runSsoTransfer(webView, clearCookiesFirst = false)
            }
        }
    }

    private fun launchSsoTransfer(webView: WebView, clearCookiesFirst: Boolean) {
        transferJob?.cancel()
        transferJob = scope.launch { runSsoTransfer(webView, clearCookiesFirst) }
    }

    private suspend fun runSsoTransfer(webView: WebView, clearCookiesFirst: Boolean) {
        if (released) return
        try {
            if (clearCookiesFirst) {
                profileStore.clearCookiesForRetry()
            }
            if (released) return
            awaitingSsoCommit = true
            val result =
                sessionTransfer.loadInWebView(sessionScope, webView, destinationUrl.toString())
            if (released) return
            if (result != AuthenticatedWebTransferResult.Success) {
                awaitingSsoCommit = false
                onFailed()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!released) {
                awaitingSsoCommit = false
                onFailed()
            }
        }
    }

    private fun handleNavigationUrl(
        view: WebView,
        rawUrl: String,
        stopCurrentLoadFirst: Boolean = false,
    ): Boolean {
        if (released) return true
        val decision = policy.decideMainFrameNavigation(rawUrl)
        if (decision == AuthenticatedWebNavigationDecision.AllowInWebView) return false
        if (stopCurrentLoadFirst) view.stopLoading()
        when (decision) {
            is AuthenticatedWebNavigationDecision.TransferFailed -> {
                if (decision.errorCode == CLERK_ERROR_OTHER_USER_SIGNED_IN && !retriedOtherUser) {
                    retriedOtherUser = true
                    onLoading()
                    launchSsoTransfer(view, clearCookiesFirst = true)
                } else {
                    awaitingSsoCommit = false
                    onFailed()
                }
            }
            AuthenticatedWebNavigationDecision.AuthRedirect -> {
                if (!awaitingSsoCommit && !retriedAuthRedirect) {
                    retriedAuthRedirect = true
                    onLoading()
                    launchSsoTransfer(view, clearCookiesFirst = false)
                } else {
                    awaitingSsoCommit = false
                    onFailed()
                }
            }
            AuthenticatedWebNavigationDecision.BlockAuthForm -> {
                awaitingSsoCommit = false
                onFailed()
            }
            AuthenticatedWebNavigationDecision.AllowInWebView -> Unit
            is AuthenticatedWebNavigationDecision.OpenExternal -> onOpenExternal(decision.url)
            is AuthenticatedWebNavigationDecision.OpenMailto -> onOpenMailto(decision.uri)
            AuthenticatedWebNavigationDecision.BlockUnsafe -> Unit
        }
        return true
    }

    private fun recordDestinationCommitted(view: WebView, rawUrl: String?) {
        if (released) return
        onCanGoBackChanged(view.canGoBack())
        val parsed = rawUrl?.toHttpUrlOrNull() ?: return
        if (!policy.isAllowedDestination(parsed)) return
        onDestinationLoaded(policy.stripClerkQueryParams(parsed))
        if (awaitingSsoCommit) {
            awaitingSsoCommit = false
            scope.launch {
                try {
                    profileStore.recordAuthenticatedOwner(sessionScope.toOwner())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Failure to persist lastOwner safely degrades to fresh SSO on next open.
                }
            }
        }
    }

    fun createWebViewClient(): WebViewClient =
        object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                if (!request.isForMainFrame) return false
                val rawUrl = request.url?.toString() ?: return true
                return handleNavigationUrl(view, rawUrl)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (released || url == null || url.equals("about:blank", ignoreCase = true)) return
                // Fail closed if a blocked/transfer-failed URL ever reaches page start without a
                // prior shouldOverrideUrlLoading callback, stopping it before any retry loads.
                if (handleNavigationUrl(view, url, stopCurrentLoadFirst = true)) {
                    return
                }
                onCanGoBackChanged(view.canGoBack())
            }

            override fun onPageCommitVisible(view: WebView, url: String?) {
                recordDestinationCommitted(view, url)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                recordDestinationCommitted(view, url)
            }

            override fun doUpdateVisitedHistory(
                view: WebView,
                url: String?,
                isReload: Boolean,
            ) {
                if (!released) onCanGoBackChanged(view.canGoBack())
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (released || !request.isForMainFrame || transferJob?.isActive == true) return
                awaitingSsoCommit = false
                onFailed()
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail,
            ): Boolean {
                release()
                onFailed()
                return true
            }
        }

    fun createWebChromeClient(): WebChromeClient =
        object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (!released) onProgressChanged(newProgress)
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!released && policy.isSafeDisplayTitle(title)) {
                    onTitleChanged(requireNotNull(title).trim())
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                if (released || view == null) return false
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popup = createPopupTransportWebView(view.context) ?: return false
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                if (released || filePathCallback == null) return false
                return onLaunchFileChooser(filePathCallback, fileChooserParams)
            }
        }

    private fun createPopupTransportWebView(context: Context): WebView? {
        val popup = webViewFactory(context)
        if (!profileStore.attachProfile(popup)) {
            popup.destroy()
            return null
        }
        transportWebViews.add(popup)
        popup.settings.javaScriptEnabled = false
        popup.settings.allowFileAccess = false
        popup.settings.allowContentAccess = false
        popup.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        var consumed = false
        fun consumePopupUrl(popupView: WebView, rawUrl: String): Boolean {
            if (consumed) return true
            if (rawUrl.equals("about:blank", ignoreCase = true)) return false
            consumed = true
            when (val decision = policy.decidePopupNavigation(rawUrl)) {
                is AuthenticatedWebPopupDecision.OpenExternal -> onOpenExternal(decision.url)
                is AuthenticatedWebPopupDecision.OpenMailto -> onOpenMailto(decision.uri)
                AuthenticatedWebPopupDecision.Block -> Unit
            }
            transportWebViews.remove(popupView)
            popupView.stopLoading()
            popupView.destroy()
            return true
        }
        popup.webViewClient =
            object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val rawUrl = request.url?.toString() ?: return true
                    return consumePopupUrl(view, rawUrl)
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    if (url != null) consumePopupUrl(view, url)
                }

                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail,
                ): Boolean {
                    if (consumed) return true
                    consumed = true
                    transportWebViews.remove(view)
                    view.destroy()
                    return true
                }
            }
        return popup
    }

    fun release() {
        released = true
        transferJob?.cancel()
        transferJob = null
        val pendingTransports = transportWebViews.toList()
        transportWebViews.clear()
        for (popup in pendingTransports) {
            popup.stopLoading()
            popup.destroy()
        }
    }
}
