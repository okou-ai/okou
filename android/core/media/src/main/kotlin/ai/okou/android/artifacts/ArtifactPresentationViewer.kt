package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.api.boundedRetryDelayMillis
import ai.okou.android.api.finiteReadRetryDelays
import ai.okou.android.api.retryAfter
import ai.okou.android.chat.parseMailtoUri
import ai.okou.android.core.media.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.pageBottomInset
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.showFeedbackFailure
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.state.rememberSavedInt
import ai.okou.android.web.AuthenticatedWebOpener
import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.abs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

const val HostedWebSkeletonAspectRatio = 16f / 9f

@Stable
class BrowserReturnFocus(private val restoreReturnState: MutableState<Boolean>) {
    var restorePending: Boolean
        get() = restoreReturnState.value
        private set(value) {
            restoreReturnState.value = value
        }

    var returned by mutableStateOf(false)
        private set

    fun onResume() {
        returned = restorePending
    }

    fun onPause() {
        returned = false
    }

    fun launch(
        context: Context,
        url: HttpUrl,
        onLaunchFailure: (() -> Unit)?,
        authenticatedWebOpener: AuthenticatedWebOpener? = null,
        title: String = "",
    ) {
        returned = false
        restorePending = true
        if (!openWebLink(context, url, authenticatedWebOpener, title)) {
            restorePending = false
            onLaunchFailure?.invoke()
        }
    }

    fun shouldRestore(hasAction: Boolean): Boolean = returned && hasAction

    fun consume() {
        returned = false
        restorePending = false
    }
}

private class BrowserFocusResetKey(var value: Any?)

@Composable
fun rememberBrowserReturnFocus(
    enabled: Boolean,
    hasBrowserUrl: Boolean,
    observeLifecycle: Boolean = LocalDestinationInteractive.current,
    resetKey: Any? = Unit,
): BrowserReturnFocus {
    val restoreReturn = rememberSavedBoolean()
    val controller = remember(restoreReturn) { BrowserReturnFocus(restoreReturn) }
    val lastResetKey = remember { BrowserFocusResetKey(resetKey) }
    if (resetKey != null && lastResetKey.value != resetKey) {
        val hadPrevious = lastResetKey.value != null
        lastResetKey.value = resetKey
        if (hadPrevious) controller.consume()
    }
    LaunchedEffect(enabled, controller.returned, controller.restorePending) {
        if (!enabled && (controller.returned || controller.restorePending)) {
            controller.consume()
        }
    }
    if (observeLifecycle && (hasBrowserUrl || controller.restorePending)) {
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { controller.onResume() }
        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { controller.onPause() }
    }
    return controller
}

@Composable
fun HostedWebViewerPage(
    source: MediaHostedWebSource,
    description: String?,
    modifier: Modifier,
    active: Boolean,
    animationScale: Float = rememberSystemAnimationScale(),
    pagingFocus: ViewerPagingFocus = ViewerPagingFocus(),
    chrome: ViewerPageChrome = ViewerPageChrome(),
    scrollPosition: MutableIntState = rememberSavedInt(),
) {
    val document = source.document
    val problem = source.problem
    val documentUrl = document?.url
    var documentVisible by remember(documentUrl) { mutableStateOf(false) }
    val waitingForDocument = documentUrl != null && !documentVisible
    val waiting = problem == null && (!source.hasContent || waitingForDocument)
    val readStartedAt = rememberRetainedPreviewReadStart(source.readStartedAt, waiting)
    val waited = chrome.startupLoading ?: rememberContentReadSkeleton(readStartedAt)
    var preparedNeighbor by remember { mutableStateOf(!active) }
    LaunchedEffect(active) { if (!active) preparedNeighbor = true }
    val showLoading = waiting && (!active || preparedNeighbor || waited)
    val interactiveActive = active && LocalDestinationInteractive.current
    val announceLoading = interactiveActive && waited
    val adjacent = !active
    val skeletonAnimationScale = if (adjacent) 0f else animationScale

    val label =
        description?.takeIf { it.isNotBlank() } ?: stringResource(R.string.artifact_presentation)
    val pagingEnabled =
        active && (pagingFocus.focusForPaging || pagingFocus.onViewportFocusRestored != null)
    val pagingModifier =
        if (pagingEnabled) {
            Modifier.viewportPagingFocus(
                enabled = true,
                contentDescription = label,
                pagingActions = pagingFocus.actions,
                focusOnEntry =
                    rememberEntryFocusPredicate(
                        enabled = pagingFocus.focusForPaging,
                        key = adjacent,
                        preserveEntryFocus = pagingFocus.preserveEntryFocus,
                    ),
                onFocusRestored = pagingFocus.onViewportFocusRestored,
            )
        } else {
            Modifier.semantics { contentDescription = label }
        }

    Box(modifier.fillMaxSize().pageBottomInset().then(pagingModifier)) {
        BoxWithConstraints(
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .clipToBounds()
                .testTag("artifact_preview_surface"),
            contentAlignment = Alignment.Center,
        ) {
            when {
                document != null ->
                    key(document.url) {
                        HostedArtifactPreview(
                            content = document,
                            scrollPosition = scrollPosition,
                            pendingProblem = problem.takeUnless { documentVisible },
                            showLoading = showLoading,
                            announceLoading = announceLoading,
                            skeletonAnimationScale = skeletonAnimationScale,
                            active = active && rememberDestinationResumed(),
                            onVisibilityChanged = { documentVisible = it },
                            recovery = chrome.recovery,
                            snackbar = chrome.shareSnackbar,
                        )
                    }
                problem != null ->
                    ViewerReadFailure(
                        problem.previewLabel(),
                        chrome.recovery,
                        Modifier.fillMaxSize(),
                        canRetry = problem.canRetry,
                    )
                source.unsupported ->
                    ViewerReadFailure(
                        R.string.artifact_preview_unsupported,
                        chrome.recovery,
                        Modifier.fillMaxSize(),
                        canRetry = false,
                    )
                showLoading ->
                    ViewerLoadingSkeleton(
                        ratio = HostedWebSkeletonAspectRatio,
                        animationScale = skeletonAnimationScale,
                        announce = announceLoading,
                        loadingLabel = R.string.artifact_preview_loading,
                        tag = "artifact_preview_loading",
                    )
            }
            val refreshFeedback = if (documentVisible) problem?.previewLabel() else null
            ViewerActionFeedbackOverlay(
                feedback = refreshFeedback,
                snackbar = chrome.shareSnackbar,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

@Composable
private fun BoxWithConstraintsScope.HostedArtifactPreview(
    content: HostedWebDocument,
    scrollPosition: MutableIntState,
    pendingProblem: ArtifactProblem?,
    showLoading: Boolean,
    announceLoading: Boolean,
    skeletonAnimationScale: Float,
    active: Boolean,
    onVisibilityChanged: (Boolean) -> Unit,
    recovery: ViewerRecovery,
    snackbar: SnackbarHostState?,
) {
    var currentRead by remember { mutableStateOf(content) }
    var usedRetries by remember(currentRead) { mutableIntStateOf(0) }
    val attempt = remember(currentRead, usedRetries) { HostedDocumentAttempt() }
    val failure = attempt.failure
    // A same-URL refresh received while healthy must not become a retry on resume.
    LaunchedEffect(content) {
        if (failure != null) currentRead = content
    }
    key(attempt) {
        val canMountDocument = rememberDestinationActivated(enabled = active)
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
                val currentSnackbar by rememberUpdatedState(snackbar)
                val scope = rememberCoroutineScope()
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        val initialScroll = scrollPosition.intValue
                        var scrolled = false
                        isolatedPreview(
                                context,
                                currentRead.url,
                                onLinkFailure = { message ->
                                    currentSnackbar?.let { host ->
                                        scope.launch {
                                            host.showFeedbackFailure(context.getString(message))
                                        }
                                    }
                                },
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
                                        scrollPosition.intValue = y
                                    }
                                }
                            }
                    },
                    onRelease = {
                        attempt.release()
                        it.stopLoading()
                        it.destroy()
                    },
                    update = { view ->
                        view.descendantFocusability =
                            if (active) ViewGroup.FOCUS_BEFORE_DESCENDANTS
                            else ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        view.isFocusable = active
                        view.isFocusableInTouchMode = active
                        if (active) {
                            view.onResume()
                        } else {
                            if (view.hasFocus()) view.clearFocus()
                            view.onPause()
                        }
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
                        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                            delay(retryDelay)
                            currentCoroutineContext().ensureActive()
                            usedRetries++
                        }
                    }
                }
            }
            failure != null ->
                ViewerReadFailure(
                    failure.problem.previewLabel(),
                    recovery,
                    Modifier.fillMaxSize(),
                    canRetry = failure.problem.canRetry,
                )
        }
        if (failure == null || retryDelay != null) {
            when {
                showLoading ->
                    ViewerLoadingSkeleton(
                        ratio = HostedWebSkeletonAspectRatio,
                        animationScale = skeletonAnimationScale,
                        announce = announceLoading,
                        loadingLabel = R.string.artifact_preview_loading,
                        tag = "artifact_preview_loading",
                    )
                pendingProblem != null ->
                    ViewerReadFailure(
                        pendingProblem.previewLabel(),
                        recovery,
                        Modifier.fillMaxSize(),
                        canRetry = pendingProblem.canRetry,
                    )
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

enum class HostedWebTouchOwner {
    Undecided,
    WebView,
    Pager,
}

/**
 * Coordinates horizontal touch gestures between a hosted [WebView] and an ancestor
 * `HorizontalPager`:
 * - Multi-touch gestures (pinch zoom) and vertical drags stay owned by the [WebView].
 * - Horizontal drags that start where the [WebView] can scroll in that direction stay owned by the
 *   [WebView] for the entire gesture, even after hitting a horizontal boundary mid-drag.
 * - Horizontal drags that start already at a horizontal scroll boundary (or when there is no
 *   horizontal overflow) release interception so the ancestor pager can switch pages.
 */
class HostedWebHorizontalTouchCoordinator(private val touchSlopPx: Float) {
    var owner: HostedWebTouchOwner = HostedWebTouchOwner.Undecided
        private set

    private var downX = 0f
    private var downY = 0f
    private var initialCanScrollLeft = false
    private var initialCanScrollRight = false

    fun onActionDown(
        x: Float,
        y: Float,
        canScrollLeft: Boolean,
        canScrollRight: Boolean,
    ): Boolean {
        downX = x
        downY = y
        initialCanScrollLeft = canScrollLeft
        initialCanScrollRight = canScrollRight
        owner = HostedWebTouchOwner.Undecided
        return canScrollLeft || canScrollRight
    }

    fun onPointerDown(): Boolean {
        owner = HostedWebTouchOwner.WebView
        return true
    }

    fun onActionMove(x: Float, y: Float, pointerCount: Int): Boolean {
        if (pointerCount > 1) {
            owner = HostedWebTouchOwner.WebView
            return true
        }
        if (owner == HostedWebTouchOwner.Undecided) {
            val dx = x - downX
            val dy = y - downY
            val absDx = abs(dx)
            val absDy = abs(dy)
            if (absDy > touchSlopPx && absDy > absDx) {
                owner = HostedWebTouchOwner.WebView
            } else if (absDx > touchSlopPx && absDx >= absDy) {
                val webCanScroll = if (dx > 0f) initialCanScrollLeft else initialCanScrollRight
                owner = if (webCanScroll) HostedWebTouchOwner.WebView else HostedWebTouchOwner.Pager
            }
        }
        return when (owner) {
            HostedWebTouchOwner.WebView -> true
            HostedWebTouchOwner.Pager -> false
            HostedWebTouchOwner.Undecided -> initialCanScrollLeft || initialCanScrollRight
        }
    }

    fun onGestureEnd(): Boolean {
        owner = HostedWebTouchOwner.Undecided
        initialCanScrollLeft = false
        initialCanScrollRight = false
        return false
    }
}

open class HostedArtifactWebView(context: Context) : WebView(context) {
    private val touchCoordinator =
        HostedWebHorizontalTouchCoordinator(
            ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        )

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val disallowIntercept =
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    touchCoordinator.onActionDown(
                        x = event.x,
                        y = event.y,
                        canScrollLeft = canScrollHorizontally(-1),
                        canScrollRight = canScrollHorizontally(1),
                    )
                MotionEvent.ACTION_POINTER_DOWN -> touchCoordinator.onPointerDown()
                MotionEvent.ACTION_MOVE ->
                    touchCoordinator.onActionMove(
                        x = event.x,
                        y = event.y,
                        pointerCount = event.pointerCount,
                    )
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> touchCoordinator.onGestureEnd()
                else -> touchCoordinator.owner == HostedWebTouchOwner.WebView
            }
        val handled = super.dispatchTouchEvent(event)
        parent?.requestDisallowInterceptTouchEvent(disallowIntercept)
        return handled
    }
}

// Hosted content runs on its server-authorized HTTPS origin. It receives no app token,
// local file access, native bridge, or cross-origin top-level navigation.
@SuppressLint("SetJavaScriptEnabled")
private fun isolatedPreview(
    context: Context,
    url: HttpUrl,
    onLinkFailure: (Int) -> Unit,
    onFailure: (HostedDocumentFailure) -> Unit,
    onVisible: (WebView) -> Unit,
    onLoaded: (WebView) -> Unit,
): WebView =
    HostedArtifactWebView(context).apply {
        layoutParams =
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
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
                    if (!request.isForMainFrame) return false
                    val raw = request.url?.toString() ?: return true
                    val parsed = raw.toHttpUrlOrNull()
                    if (parsed != null && parsed.hasNoCredentials()) {
                        if (parsed.isSameHttpsOrigin(url)) return false
                        if (request.hasGesture() && !openWebLink(context, parsed)) {
                            onLinkFailure(UiR.string.browser_unavailable)
                        }
                        return true
                    }
                    if (request.hasGesture()) {
                        parseMailtoUri(raw)?.let {
                            if (!openMailLink(context, it)) {
                                onLinkFailure(UiR.string.mail_app_unavailable)
                            }
                        }
                    }
                    return true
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

                override fun onReceivedSslError(
                    view: WebView,
                    handler: SslErrorHandler,
                    error: SslError,
                ) {
                    handler.cancel()
                    onFailure(HostedDocumentFailure(ArtifactProblem.Unavailable))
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

private fun HttpUrl.hasNoCredentials(): Boolean = username.isEmpty() && password.isEmpty()

private fun HttpUrl.isSameHttpsOrigin(other: HttpUrl): Boolean =
    scheme == "https" && host == other.host && port == other.port
