package ai.okou.android.artifacts

import ai.okou.android.ContentReadFailure
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.api.boundedRetryDelayMillis
import ai.okou.android.api.finiteReadRetryDelays
import ai.okou.android.api.retryAfter
import ai.okou.android.openInSystemBrowser
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.state.rememberArtifactBrowserFocusReturn
import ai.okou.android.state.rememberArtifactWebScroll
import ai.okou.android.state.rememberImageViewerExpanded
import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl

private const val PresentationSkeletonAspectRatio = 16f / 9f

@Stable
internal class ArtifactBrowserFocusController(
    private val restoreReturnState: MutableState<Boolean>,
) {
    var restoreBrowserFocus: Boolean
        get() = restoreReturnState.value
        private set(value) {
            restoreReturnState.value = value
        }

    var browserReturned by mutableStateOf(false)
        private set

    var actionFocused by mutableStateOf(false)
        private set

    fun onResume() {
        browserReturned = restoreBrowserFocus
    }

    fun onPause() {
        browserReturned = false
    }

    fun launch(context: Context, url: HttpUrl, onLaunchFailure: (() -> Unit)?) {
        browserReturned = false
        restoreBrowserFocus = true
        if (!openInSystemBrowser(context, url)) {
            restoreBrowserFocus = false
            onLaunchFailure?.invoke()
        }
    }

    fun onActionFocusChanged(focused: Boolean, actionAvailable: Boolean) {
        // Losing the control on access loss still requires a focus handoff.
        if (focused || actionAvailable) actionFocused = focused
    }

    fun onActionFocusRestored() {
        if (browserReturned) {
            browserReturned = false
            restoreBrowserFocus = false
        }
    }

    fun onFallbackFocusRestored() {
        browserReturned = false
        restoreBrowserFocus = false
        actionFocused = false
    }

    fun reset() {
        browserReturned = false
        restoreBrowserFocus = false
        actionFocused = false
    }

    fun shouldRestoreActionFocus(hasAction: Boolean): Boolean = browserReturned && hasAction

    fun shouldFallbackFocus(
        eligible: Boolean,
        hasAction: Boolean,
        readSettled: Boolean,
        unavailable: Boolean,
    ): Boolean =
        eligible &&
            !hasAction &&
            ((browserReturned && readSettled) || (actionFocused && unavailable))
}

@Composable
internal fun rememberArtifactBrowserFocusController(
    enabled: Boolean,
    hasBrowserUrl: Boolean,
    observeLifecycle: Boolean = LocalDestinationInteractive.current,
    resetKey: Any? = Unit,
): ArtifactBrowserFocusController {
    val restoreReturn = rememberArtifactBrowserFocusReturn()
    val controller = remember(restoreReturn) { ArtifactBrowserFocusController(restoreReturn) }
    var lastResetKey by remember { mutableStateOf(resetKey) }
    if (lastResetKey != resetKey) {
        lastResetKey = resetKey
        controller.reset()
    }
    LaunchedEffect(enabled, controller.browserReturned, controller.restoreBrowserFocus) {
        if (!enabled && (controller.browserReturned || controller.restoreBrowserFocus)) {
            controller.reset()
        }
    }
    if (observeLifecycle && (hasBrowserUrl || controller.restoreBrowserFocus)) {
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { controller.onResume() }
        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { controller.onPause() }
    }
    return controller
}

@Composable
internal fun ArtifactPresentationViewer(
    preview: ArtifactPreviewState,
    wide: Boolean,
    @StringRes backLabel: Int,
    onBack: () -> Unit,
    shareSnackbar: SnackbarHostState,
    links: ArtifactLinkActions?,
    onSource: (() -> Unit)?,
    restoreSourceFocus: Boolean,
    onSourceFocusRestored: () -> Unit,
    onBrowserLaunchFailure: (() -> Unit)?,
    scopeTitle: String?,
    startupLoading: Boolean? = null,
    startupBackFocus: ArtifactPreviewBackFocus? = null,
) {
    val context = LocalContext.current
    var expanded by rememberImageViewerExpanded()
    val scrollPosition = rememberArtifactWebScroll()
    val animationScale = rememberSystemAnimationScale()
    val browserUrl = preview.info?.browserUrl.takeUnless { preview.problem.isImageUnavailable }
    val browserFocus =
        rememberArtifactBrowserFocusController(
            enabled = true,
            hasBrowserUrl = browserUrl != null,
        )
    val onOpenInBrowser = browserUrl?.let { url ->
        { browserFocus.launch(context, url, onBrowserLaunchFailure) }
    }
    val hasActions = onOpenInBrowser != null || onSource != null || links != null
    val actionsAvailable by rememberUpdatedState(hasActions)
    val restoreActionsFocus =
        restoreSourceFocus || browserFocus.shouldRestoreActionFocus(hasActions)
    val restoreViewportForSource = restoreSourceFocus && preview.hasReadResult && !hasActions
    val restoreViewportForBrowser =
        browserFocus.shouldFallbackFocus(
            eligible = true,
            hasAction = hasActions,
            readSettled = preview.hasReadResult,
            unavailable = preview.problem.isImageUnavailable,
        )
    ImageViewerSurface(
        wide,
        expanded,
        { expanded = it },
        onBack,
        toolbar = { fullWindow, toggle ->
            ImageViewerToolbar(
                backLabel,
                onBack,
                wide,
                fullWindow,
                toggle,
                saveEnabled = false,
                onSave = null,
                onShare = null,
                onSource = onSource,
                links = links,
                restoreSourceFocus = restoreActionsFocus,
                onSourceFocusRestored = {
                    if (restoreSourceFocus) onSourceFocusRestored()
                    browserFocus.onActionFocusRestored()
                },
                scopeTitle = scopeTitle,
                imageActions = false,
                wideDetailInset = false,
                startupBackFocus = startupBackFocus,
                onOpenInBrowser = onOpenInBrowser,
                onActionsFocusChanged = { focused ->
                    browserFocus.onActionFocusChanged(focused, actionsAvailable)
                },
            )
        },
    ) { modifier ->
        PresentationViewerPage(
            preview = preview,
            description = preview.item?.title,
            modifier = modifier,
            active = true,
            animationScale = animationScale,
            preserveEntryFocus = {
                restoreSourceFocus ||
                    browserFocus.restoreBrowserFocus ||
                    startupBackFocus?.isFocused == true
            },
            onViewportFocusRestored =
                if (!restoreViewportForSource && !restoreViewportForBrowser) null
                else {
                    {
                        if (restoreViewportForSource) onSourceFocusRestored()
                        if (restoreViewportForBrowser) browserFocus.onFallbackFocusRestored()
                    }
                },
            shareSnackbar = shareSnackbar,
            startupLoading = startupLoading,
            scrollPosition = scrollPosition,
        )
    }
}

@Composable
internal fun PresentationViewerPage(
    preview: ArtifactPreviewState?,
    description: String?,
    modifier: Modifier,
    active: Boolean,
    animationScale: Float = rememberSystemAnimationScale(),
    pagingActions: List<CustomAccessibilityAction> = emptyList(),
    focusForPaging: Boolean = pagingActions.isNotEmpty(),
    preserveEntryFocus: () -> Boolean = { false },
    onViewportFocusRestored: (() -> Unit)? = null,
    shareSnackbar: SnackbarHostState? = null,
    startupLoading: Boolean? = null,
    scrollPosition: MutableIntState = rememberArtifactWebScroll(),
) {
    val content = preview?.content
    val problem = preview?.problem
    val documentUrl = (content as? ArtifactContent.HostedPresentation)?.url
    var documentVisible by remember(documentUrl) { mutableStateOf(false) }
    val waitingForDocument = documentUrl != null && !documentVisible
    val waiting = problem == null && (content == null || waitingForDocument)
    val waited =
        startupLoading ?: rememberContentReadSkeleton(preview?.readStartedAt.takeIf { waiting })
    var preparedNeighbor by remember { mutableStateOf(!active) }
    LaunchedEffect(active) { if (!active) preparedNeighbor = true }
    val showLoading = waiting && (!active || preparedNeighbor || waited)
    val interactiveActive = active && LocalDestinationInteractive.current
    val adjacent = !active
    val skeletonAnimationScale = if (adjacent) 0f else animationScale
    var siteScroll by scrollPosition

    var keepViewportFocus by remember { mutableStateOf(false) }
    LaunchedEffect(active) { if (!active) keepViewportFocus = false }
    val restoringViewportFocus by rememberUpdatedState(onViewportFocusRestored != null)
    val latestOnViewportFocusRestored by rememberUpdatedState(onViewportFocusRestored)
    val needsViewportFocus =
        active && (focusForPaging || onViewportFocusRestored != null || keepViewportFocus)
    val label =
        description?.takeIf { it.isNotBlank() } ?: stringResource(R.string.artifact_presentation)
    val pagingModifier =
        if (needsViewportFocus) {
            val focus = remember { FocusRequester() }
            val focusOnEntry: (() -> Boolean)? =
                if (!focusForPaging || remember(adjacent) { preserveEntryFocus() }) null
                else ({ !preserveEntryFocus() })
            if (focusOnEntry != null) {
                LaunchedWhenInteractive(focus) {
                    if (focusOnEntry()) focus.requestFocus()
                }
            }
            if (onViewportFocusRestored != null) {
                LaunchedWhenInteractive(focus) {
                    if (focus.requestFocus()) {
                        keepViewportFocus = true
                        latestOnViewportFocusRestored?.invoke()
                    }
                }
            }
            Modifier.focusRequester(focus)
                .onFocusChanged {
                    if (!it.hasFocus && !restoringViewportFocus) keepViewportFocus = false
                }
                .focusable()
                .semantics {
                    contentDescription = label
                    if (pagingActions.isNotEmpty()) customActions = pagingActions
                }
        } else {
            Modifier.semantics { contentDescription = label }
        }

    Box(modifier.fillMaxSize().then(pagingModifier)) {
        BoxWithConstraints(
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .clipToBounds()
                .testTag("artifact_preview_surface"),
            contentAlignment = Alignment.Center,
        ) {
            when {
                content is ArtifactContent.HostedPresentation ->
                    key(content.url) {
                        HostedArtifactPreview(
                            content = content,
                            scrollY = siteScroll,
                            pendingProblem = problem.takeUnless { documentVisible },
                            showLoading = showLoading,
                            announceLoading = interactiveActive,
                            skeletonAnimationScale = skeletonAnimationScale,
                            active =
                                interactiveActive &&
                                    LocalLifecycleOwner.current.lifecycle
                                        .currentStateAsState()
                                        .value
                                        .isAtLeast(Lifecycle.State.RESUMED),
                            onScroll = { siteScroll = it },
                            onVisibilityChanged = { documentVisible = it },
                        )
                    }
                problem != null ->
                    ContentReadFailure(problem.previewLabel(), Modifier.fillMaxSize())
                content == ArtifactContent.Unsupported ->
                    ContentReadFailure(
                        R.string.artifact_preview_unsupported,
                        Modifier.fillMaxSize(),
                    )
                showLoading ->
                    ViewerLoadingSkeleton(
                        ratio = PresentationSkeletonAspectRatio,
                        animationScale = skeletonAnimationScale,
                        announce = interactiveActive,
                        loadingLabel = R.string.artifact_preview_loading,
                        tag = "artifact_preview_loading",
                    )
            }
            val refreshFeedback = if (documentVisible) problem?.previewLabel() else null
            Column(
                Modifier.align(Alignment.BottomCenter),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (refreshFeedback != null) {
                    Surface(
                        modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        shape = RoundedCornerShape(4.dp),
                    ) {
                        Text(
                            stringResource(refreshFeedback),
                            Modifier.padding(horizontal = 12.dp, vertical = 8.dp).semantics {
                                liveRegion = LiveRegionMode.Polite
                            },
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                if (shareSnackbar != null) ArtifactActionFeedback(shareSnackbar)
            }
        }
    }
}

@Composable
internal fun ArtifactPresentationStartupPlaceholder(loading: Boolean, modifier: Modifier) {
    BoxWithConstraints(
        modifier.background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            ViewerLoadingSkeleton(
                ratio = PresentationSkeletonAspectRatio,
                animationScale = rememberSystemAnimationScale(),
                announce = LocalDestinationInteractive.current,
                loadingLabel = R.string.artifact_preview_loading,
                tag = "artifact_preview_loading",
            )
        }
    }
}

@Composable
private fun BoxWithConstraintsScope.HostedArtifactPreview(
    content: ArtifactContent.HostedPresentation,
    scrollY: Int,
    pendingProblem: ArtifactProblem?,
    showLoading: Boolean,
    announceLoading: Boolean,
    skeletonAnimationScale: Float,
    active: Boolean,
    onScroll: (Int) -> Unit,
    onVisibilityChanged: (Boolean) -> Unit,
) {
    var currentRead by remember { mutableStateOf(content) }
    var usedRetries by remember(currentRead) { mutableIntStateOf(0) }
    val attempt = remember(currentRead, usedRetries) { HostedDocumentAttempt() }
    LaunchedEffect(active, content) {
        // A fresh grant can recover a failed view without reloading a healthy document.
        if (active && content !== currentRead && attempt.failure != null) {
            onVisibilityChanged(false)
            currentRead = content
        }
    }
    key(attempt) {
        val canMountDocument = rememberDestinationActivated(enabled = active)
        val failure = attempt.failure
        val retryDelay =
            if (failure?.problem == ArtifactProblem.Temporary) {
                val retriesBeforeDocument =
                    finiteReadRetryDelays.size - currentRead.remainingRetries
                boundedRetryDelayMillis(
                    retriesBeforeDocument + usedRetries,
                    retryAfterSeconds = failure.retryAfterSeconds,
                )
            } else null
        when {
            failure == null && canMountDocument -> {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = {
                        val initialScroll = scrollY
                        var scrolled = false
                        isolatedPreview(
                                it,
                                currentRead.url,
                                onFailure = {
                                    if (attempt.recordFailure(it)) onVisibilityChanged(false)
                                },
                                onVisible = { view ->
                                    if (attempt.active) {
                                        view.alpha = 1f
                                        onVisibilityChanged(true)
                                    }
                                },
                                onLoaded = { view ->
                                    if (attempt.active && !scrolled) {
                                        view.scrollTo(0, initialScroll)
                                    }
                                },
                            )
                            .apply {
                                setOnScrollChangeListener { _, _, y, _, previousY ->
                                    if (attempt.active && y != previousY) {
                                        scrolled = true
                                        onScroll(y)
                                    }
                                }
                            }
                    },
                    onRelease = {
                        attempt.release()
                        it.destroy()
                    },
                    update = { view ->
                        if (active) view.onResume() else view.onPause()
                        view.importantForAccessibility =
                            if (active) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                            else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    },
                )
            }
            retryDelay != null -> {
                if (active) {
                    val lifecycle = LocalLifecycleOwner.current.lifecycle
                    LaunchedEffect(lifecycle) {
                        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                            delay(retryDelay)
                            currentCoroutineContext().ensureActive()
                            usedRetries++
                        }
                    }
                }
            }
            failure != null ->
                ContentReadFailure(failure.problem.previewLabel(), Modifier.fillMaxSize())
        }
        if (failure == null || retryDelay != null) {
            when {
                showLoading ->
                    ViewerLoadingSkeleton(
                        ratio = PresentationSkeletonAspectRatio,
                        animationScale = skeletonAnimationScale,
                        announce = announceLoading,
                        loadingLabel = R.string.artifact_preview_loading,
                        tag = "artifact_preview_loading",
                    )
                pendingProblem != null ->
                    ContentReadFailure(pendingProblem.previewLabel(), Modifier.fillMaxSize())
            }
        }
    }
}

private data class HostedDocumentFailure(
    val problem: ArtifactProblem,
    val retryAfterSeconds: Long? = null,
)

private class HostedDocumentAttempt {
    var failure by mutableStateOf<HostedDocumentFailure?>(null)
        private set

    private var released = false

    val active: Boolean
        get() = !released && failure == null

    fun recordFailure(failure: HostedDocumentFailure): Boolean {
        if (!active) return false
        this.failure = failure
        return true
    }

    fun release() {
        released = true
    }
}

// Hosted content runs on its server-authorized HTTPS origin. It receives no app token,
// local file access, native bridge, or cross-origin top-level navigation.
@SuppressLint("SetJavaScriptEnabled")
private fun isolatedPreview(
    context: Context,
    url: HttpUrl,
    onFailure: (HostedDocumentFailure) -> Unit,
    onVisible: (WebView) -> Unit,
    onLoaded: (WebView) -> Unit,
): WebView =
    WebView(context).apply {
        // Leave the themed frame visible until WebView can draw its first document.
        alpha = 0f
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.javaScriptEnabled = true
        webViewClient =
            object : WebViewClient() {
                private val initialAddress = url.toString().substringBefore('#')
                private var openingDocument = true
                private var needsScrollRestore = true

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    if (request.isForMainFrame && !request.isRedirect) openingDocument = false
                    val next = request.url
                    val port = if (next.port == -1) 443 else next.port
                    return request.isForMainFrame &&
                        (next.scheme != "https" || next.host != url.host || port != url.port)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    val temporary =
                        when (error.errorCode) {
                            ERROR_HOST_LOOKUP,
                            ERROR_CONNECT,
                            ERROR_IO,
                            ERROR_TIMEOUT -> true
                            else -> false
                        }
                    reportFailure(
                        request,
                        if (temporary) ArtifactProblem.Temporary else ArtifactProblem.Unavailable,
                    )
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    response: WebResourceResponse,
                ) {
                    val retryAfterHeader =
                        response.responseHeaders
                            ?.entries
                            ?.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                            ?.value
                    reportFailure(
                        request,
                        artifactHttpProblem(response.statusCode),
                        retryAfterHeader,
                    )
                }

                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail,
                ): Boolean {
                    onFailure(HostedDocumentFailure(ArtifactProblem.Unavailable))
                    return true
                }

                override fun onPageCommitVisible(view: WebView, address: String) {
                    openingDocument = false
                    onVisible(view)
                }

                override fun onPageFinished(view: WebView, address: String) {
                    openingDocument = false
                    if (needsScrollRestore) {
                        needsScrollRestore = false
                        onLoaded(view)
                    }
                }

                private fun reportFailure(
                    request: WebResourceRequest,
                    problem: ArtifactProblem,
                    retryAfterHeader: String? = null,
                ) {
                    if (!request.isForMainFrame) return
                    // Only the app's original GET is safe to replay, before the hosted page is
                    // shown.
                    val retry =
                        openingDocument &&
                            request.method == "GET" &&
                            request.url.toString().substringBefore('#') == initialAddress
                    openingDocument = false
                    onFailure(
                        if (!retry && problem == ArtifactProblem.Temporary)
                            HostedDocumentFailure(ArtifactProblem.Unavailable)
                        else HostedDocumentFailure(problem, retryAfter(retryAfterHeader)),
                    )
                }
            }
        loadUrl(url.toString())
    }
