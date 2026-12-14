package ai.okou.android.artifacts

import ai.okou.android.FeedbackReceipt
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.PaneFeedbackResult
import ai.okou.android.R
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.api.boundedRetryDelayMillis
import ai.okou.android.api.finiteReadRetryDelays
import ai.okou.android.api.retryAfter
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationTextAction
import ai.okou.android.openInSystemBrowser
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.state.rememberArtifactBrowserFocusReturn
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberArtifactPageHolder
import ai.okou.android.state.rememberArtifactWebScroll
import ai.okou.android.workspaceSearchFocusOutline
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
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl

private const val PreviewAspectRatio = 16f / 9f
internal val AudioPreviewHeight = 96.dp

/** Preview body shared by sequence pages and one-off artifact links. */
@Composable
internal fun ArtifactPreview(
    preview: ArtifactPreviewState?,
    position: ScrollState,
    wide: Boolean,
    source: ConfirmedChat?,
    restoreSourceFocus: Boolean,
    onSourceFocusRestored: () -> Unit,
    onSource: (ConfirmedChat) -> Unit,
    saveResult: ArtifactSaveResult?,
    sharing: Boolean,
    shareSnackbar: SnackbarHostState?,
    onBrowserLaunchFailure: (() -> Unit)?,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    paging: Boolean = false,
    localFile: File? = null,
    documentActions: ArtifactDocumentActions? = null,
    startupLoading: Boolean? = null,
    mediaState: ArtifactPreviewMediaState? = null,
    onRenewMediaAccess: (suspend () -> HttpUrl?)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val dates = rememberLocalActivityDates()
    val context = LocalContext.current
    val sourceFocus = remember { FocusRequester() }
    val titleFocus = remember { FocusRequester() }
    val browserFocus = remember { FocusRequester() }
    var restoreBrowserFocus by rememberArtifactBrowserFocusReturn()
    var browserReturned by remember { mutableStateOf(false) }
    var browserFocused by remember { mutableStateOf(false) }
    val browserUrl = preview?.info?.browserUrl.takeUnless { preview?.problem.isImageUnavailable }
    val browserActionAvailable by rememberUpdatedState(browserUrl != null)
    val website = preview?.item?.kind == ArtifactKind.Website
    val focusActive = active && LocalDestinationInteractive.current
    LaunchedWhenInteractive(active, source?.id, restoreSourceFocus) {
        if (active && source != null && restoreSourceFocus && sourceFocus.requestFocus()) {
            onSourceFocusRestored()
        }
    }
    if (focusActive && (browserUrl != null || restoreBrowserFocus)) {
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { browserReturned = restoreBrowserFocus }
        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { browserReturned = false }
    }
    val returnToTitle =
        website && preview.problem.isImageUnavailable && (browserReturned || browserFocused)
    LaunchedWhenInteractive(active, browserUrl, browserReturned, returnToTitle) {
        if (!active) return@LaunchedWhenInteractive
        val restored =
            when {
                returnToTitle -> titleFocus.requestFocus()
                browserReturned && browserUrl != null -> browserFocus.requestFocus()
                else -> false
            }
        if (restored) {
            browserReturned = false
            restoreBrowserFocus = false
            if (returnToTitle) browserFocused = false
        }
    }
    // Keep a saved offset until the page has a reading range again.
    val atTop by remember(position) { derivedStateOf { position.value == 0 } }
    val readingScroll =
        if (preview?.content != null || preview?.problem != null || atTop)
            Modifier.verticalScroll(position)
        else Modifier
    Box(
        modifier
            .fillMaxSize()
            .focusProperties {
                canFocus = false
                if (!focusActive) onEnter = { cancelFocusChange() }
            }
            .focusGroup(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier.widthIn(max = 768.dp)
                .fillMaxWidth()
                .then(readingScroll)
                .padding(
                    start = if (wide) 32.dp else 20.dp,
                    end = if (wide) 32.dp else 20.dp,
                    top = 16.dp,
                    bottom = 24.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val item = preview?.item
            if (item != null) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(painterResource(item.kind.icon()), null, Modifier.size(20.dp))
                        Text(
                            item.title,
                            Modifier.semantics { heading() }
                                .testTag("artifact_preview_title")
                                .then(
                                    if (website)
                                        Modifier.focusRequester(titleFocus)
                                            .workspaceSearchFocusOutline(
                                                MaterialTheme.shapes.extraSmall,
                                            )
                                            .focusProperties { canFocus = focusActive }
                                            .focusable()
                                    else if (documentActions != null)
                                        Modifier.focusRequester(titleFocus)
                                            .focusProperties { canFocus = focusActive }
                                            .focusable()
                                    else Modifier,
                                ),
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val kind = stringResource(item.kind.label())
                    val metadata =
                        item.createdAt?.let {
                            stringResource(
                                R.string.artifact_metadata,
                                kind,
                                dates.timestamp(it),
                            )
                        } ?: kind
                    Text(
                        if (preview.access?.previewOnly == true)
                            stringResource(
                                R.string.artifact_metadata,
                                metadata,
                                stringResource(R.string.artifact_preview_only),
                            )
                        else metadata,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                    if (source != null) {
                        ArtifactSourceAction(source, Modifier.focusRequester(sourceFocus), active) {
                            onSource(source)
                        }
                    }
                }
            }
            if (browserUrl != null) {
                ArtifactAction(
                    R.string.artifact_open_website,
                    R.drawable.ic_open_in_new,
                    modifier =
                        Modifier.focusRequester(browserFocus)
                            .onFocusChanged {
                                // Losing the node on access loss still requires a focus handoff.
                                if (it.hasFocus || browserActionAvailable)
                                    browserFocused = it.hasFocus
                            }
                            .focusProperties { canFocus = active },
                ) {
                    if (!active) return@ArtifactAction
                    browserReturned = false
                    restoreBrowserFocus = true
                    if (!openInSystemBrowser(context, browserUrl)) {
                        restoreBrowserFocus = false
                        onBrowserLaunchFailure?.invoke()
                    }
                }
            }
            if (sharing) PreviewFeedback(R.string.artifact_share_preparing)
            val feedback =
                when (saveResult) {
                    ArtifactSaveResult.Saving -> R.string.artifact_saving
                    ArtifactSaveResult.Denied -> R.string.artifact_save_denied
                    ArtifactSaveResult.Failed -> R.string.artifact_save_failed
                    ArtifactSaveResult.Saved,
                    null -> null
                }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PreviewContent(
                    preview,
                    active,
                    paging,
                    localFile,
                    documentActions?.copy(
                        media =
                            documentActions.media.copy(
                                restoreReply = {
                                    if (titleFocus.requestFocus()) {
                                        documentActions.media.restored()
                                        documentActions.code.returning?.let(
                                            documentActions.code.restored,
                                        )
                                    }
                                },
                            ),
                    ),
                    startupLoading,
                    mediaState,
                    onRenewMediaAccess,
                )
                if (preview?.hasReadableContent == true) {
                    preview.problem?.let { PreviewFeedback(it.previewLabel()) }
                }
                if (feedback != null) PreviewFeedback(feedback)
            }
        }
        if (shareSnackbar != null)
            ArtifactActionFeedback(shareSnackbar, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun ArtifactSourceAction(
    source: ConfirmedChat,
    modifier: Modifier,
    active: Boolean,
    onClick: () -> Unit,
) {
    val name = source.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.chat_untitled)
    val label = stringResource(R.string.artifact_view_source)
    val description = stringResource(R.string.artifact_metadata, label, name)
    val accessibility =
        if (active) Modifier.semantics { contentDescription = description }
        else Modifier.clearAndSetSemantics { hideFromAccessibility() }
    ConversationTextAction(
        onClick,
        modifier
            .focusProperties { canFocus = active }
            .testTag("artifact_source_conversation")
            .then(accessibility),
        enabled = active,
        role = Role.Button,
    ) { color ->
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                name,
                Modifier.weight(1f, fill = false).clearAndSetSemantics {},
                style = MaterialTheme.typography.bodyMedium,
                color = color,
            )
            Icon(
                painterResource(R.drawable.ic_arrow_forward),
                null,
                Modifier.size(16.dp),
                tint = color,
            )
        }
    }
}

@Composable
internal fun ArtifactExportFeedback(
    snackbar: SnackbarHostState,
    failure: FeedbackReceipt<Int>?,
    dismissFailure: (FeedbackReceipt<Int>) -> Unit,
    saveResult: Pair<String, ArtifactSaveResult>?,
    dismissSaved: (Pair<String, ArtifactSaveResult>) -> Unit,
    copyResult: FeedbackReceipt<Int>?,
    dismissCopied: (FeedbackReceipt<Int>) -> Unit,
) {
    if (!LocalDestinationInteractive.current) return
    PaneFeedback(
        listOf(
            failure?.let {
                PaneFeedbackError(it.order) {
                    PaneFeedbackFailure(snackbar, it, stringResource(it.value)) {
                        dismissFailure(it)
                    }
                }
            },
        ),
    ) {
        if (saveResult?.second == ArtifactSaveResult.Saved) {
            ArtifactSavedFeedback(snackbar, saveResult, dismissSaved)
        } else if (copyResult != null) {
            PaneFeedbackResult(snackbar, copyResult, stringResource(copyResult.value)) {
                dismissCopied(copyResult)
            }
        }
    }
}

@Composable
internal fun ArtifactSavedFeedback(
    state: SnackbarHostState,
    result: Pair<String, ArtifactSaveResult>?,
    onConsumed: (Pair<String, ArtifactSaveResult>) -> Unit,
) {
    if (result?.second != ArtifactSaveResult.Saved) return
    PaneFeedbackResult(state, result, stringResource(R.string.artifact_saved)) {
        onConsumed(result)
    }
}

@Composable
internal fun ArtifactActionFeedback(state: SnackbarHostState, modifier: Modifier = Modifier) {
    Box(modifier) {
        WorkspaceFeedbackHost(
            state,
            Modifier.padding(bottom = 8.dp),
            surfaceModifier = Modifier.testTag("artifact_action_feedback"),
        )
    }
}

@Composable
private fun PreviewFeedback(@StringRes label: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(label),
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ArtifactAction(
    @StringRes label: Int,
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        modifier =
            modifier
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .workspaceSearchFocusOutline(ButtonDefaults.outlinedShape),
        enabled = enabled,
        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(ButtonDefaults.IconSpacing),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(icon), null, Modifier.size(ButtonDefaults.IconSize))
            Text(stringResource(label))
        }
    }
}

@Composable
private fun PreviewContent(
    preview: ArtifactPreviewState?,
    active: Boolean,
    paging: Boolean,
    localFile: File?,
    documentActions: ArtifactDocumentActions?,
    startupLoading: Boolean?,
    mediaState: ArtifactPreviewMediaState?,
    onRenewMediaAccess: (suspend () -> HttpUrl?)?,
) {
    val content = preview?.content
    val problem = preview?.problem
    val hosted = preview?.isHosted == true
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
    val surface = Modifier.fillMaxWidth().testTag("artifact_preview_surface")
    val colors = MaterialTheme.colorScheme
    // A page can briefly show a placeholder while leaving or reentering the pager's
    // prepared range. Keep block state until the document itself is composed again.
    val documentState = rememberArtifactPageHolder()
    when {
        content is ArtifactContent.WebsiteCover -> {
            val cover = content.bitmap ?: return
            Image(
                remember(cover) { cover.asImageBitmap() },
                contentDescription = stringResource(R.string.artifact_website_cover_description),
                modifier =
                    Modifier.fillMaxWidth()
                        .aspectRatio(cover.width.toFloat() / cover.height)
                        .testTag("artifact_website_cover"),
                contentScale = ContentScale.Fit,
            )
        }
        content is ArtifactContent.Text ->
            SelectionContainer(surface) {
                val style = MaterialTheme.typography.bodyLarge
                val markup = content.markdown
                if (markup != null) {
                    documentState.SaveableStateProvider("markdown") {
                        CompositionLocalProvider(
                            LocalDestinationInteractive provides interactiveActive,
                        ) {
                            markup.Content(style, documentActions)
                        }
                    }
                } else Text(content.text, Modifier.fillMaxWidth(), style = style)
            }
        hosted -> {
            Surface(
                surface.aspectRatio(PreviewAspectRatio),
                color =
                    if (waiting && !showLoading) colors.surface else colors.surfaceContainerHigh,
            ) {
                HostedPreviewContent(
                    content,
                    problem.takeUnless { documentVisible },
                    showLoading,
                    interactiveActive,
                ) {
                    documentVisible = it
                }
            }
            if (documentVisible) problem?.let { PreviewFeedback(it.previewLabel()) }
        }
        content is ArtifactContent.Image ->
            Image(
                remember(content) { content.bitmap.asImageBitmap() },
                preview.item?.title,
                surface.aspectRatio(content.bitmap.width.toFloat() / content.bitmap.height),
                contentScale = ContentScale.Fit,
            )
        (content is ArtifactContent.Media && !content.video) ||
            (preview?.item?.kind == ArtifactKind.Audio &&
                localFile?.takeIf { it.isFile && it.canRead() } != null &&
                !problem.isImageUnavailable) ->
            key(preview.id) {
                AudioMediaPreview(
                    content = content as? ArtifactContent.Media,
                    localFile = localFile,
                    active = active,
                    paging = paging,
                    problem = problem,
                    mediaState = mediaState,
                    onRenewMediaAccess = onRenewMediaAccess,
                    modifier = surface,
                )
            }
        problem != null || content == ArtifactContent.Unsupported ->
            Box(surface) {
                PreviewStatus(
                    problem?.previewLabel() ?: R.string.artifact_preview_unsupported,
                    ratio = preview.item?.kind != ArtifactKind.Audio,
                )
            }
        showLoading ->
            Box(surface) {
                PreviewLoading(
                    Modifier.fillMaxWidth()
                        .then(
                            if (preview?.item?.kind == ArtifactKind.Audio)
                                Modifier.height(AudioPreviewHeight)
                            else Modifier.aspectRatio(PreviewAspectRatio),
                        ),
                    announce = interactiveActive,
                )
            }
    }
}

@Composable
private fun HostedPreviewContent(
    content: ArtifactContent?,
    problem: ArtifactProblem?,
    showLoading: Boolean,
    active: Boolean,
    onDocumentVisibilityChanged: (Boolean) -> Unit,
) {
    var siteScroll by rememberArtifactWebScroll()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val inset = if (maxWidth >= 600.dp) 32.dp else 16.dp
        Box(Modifier.fillMaxSize().padding(inset), contentAlignment = Alignment.Center) {
            when {
                content is ArtifactContent.HostedPresentation ->
                    key(content.url) {
                        HostedArtifactPreview(
                            content,
                            siteScroll,
                            pendingProblem = problem,
                            showLoading = showLoading,
                            active =
                                active &&
                                    LocalLifecycleOwner.current.lifecycle
                                        .currentStateAsState()
                                        .value
                                        .isAtLeast(Lifecycle.State.RESUMED),
                            onScroll = { siteScroll = it },
                            onVisibilityChanged = onDocumentVisibilityChanged,
                        )
                    }
                problem != null -> PreviewStatusText(problem.previewLabel())
                content == ArtifactContent.Unsupported ->
                    PreviewStatusText(R.string.artifact_preview_unsupported)
                showLoading -> PreviewLoading(Modifier.fillMaxSize(), announce = active)
            }
        }
    }
}

@Composable
internal fun PreviewLoading(modifier: Modifier, announce: Boolean = true) {
    val accessibility =
        if (announce) {
            val label = stringResource(R.string.artifact_preview_loading)
            Modifier.semantics {
                    contentDescription = label
                    liveRegion = LiveRegionMode.Polite
                }
                .testTag("artifact_preview_loading")
        } else Modifier
    Spacer(
        modifier
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(8.dp))
            .then(accessibility),
    )
}

@Composable
private fun PreviewStatus(@StringRes label: Int, ratio: Boolean = true) {
    PreviewStatusFrame(ratio) { PreviewStatusText(label) }
}

@Composable
private fun PreviewStatusFrame(ratio: Boolean, content: @Composable BoxScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val height = if (ratio) maxWidth / PreviewAspectRatio else AudioPreviewHeight
        val inset = if (maxWidth >= 600.dp) 32.dp else 16.dp
        Box(
            Modifier.fillMaxWidth().heightIn(min = height).padding(inset),
            contentAlignment = Alignment.Center,
            content = content,
        )
    }
}

@Composable
private fun PreviewStatusText(@StringRes label: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(label),
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@StringRes
private fun ArtifactProblem.previewLabel(): Int =
    when (this) {
        ArtifactProblem.Denied -> R.string.artifact_access_denied
        ArtifactProblem.Missing -> R.string.artifact_preview_source_unavailable
        ArtifactProblem.OriginalUnavailable -> R.string.artifact_image_original_unavailable
        ArtifactProblem.Unsupported -> R.string.artifact_preview_unsupported
        ArtifactProblem.Temporary,
        ArtifactProblem.Unavailable -> R.string.artifact_preview_unavailable
    }

@Composable
private fun HostedArtifactPreview(
    content: ArtifactContent.HostedPresentation,
    scrollY: Int,
    pendingProblem: ArtifactProblem?,
    showLoading: Boolean,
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
            failure != null -> PreviewStatusText(failure.problem.previewLabel())
        }
        if (failure == null || retryDelay != null) {
            when {
                showLoading -> PreviewLoading(Modifier.fillMaxSize(), announce = active)
                pendingProblem != null -> PreviewStatusText(pendingProblem.previewLabel())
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

@Composable
private fun AudioMediaPreview(
    content: ArtifactContent.Media?,
    localFile: File?,
    active: Boolean,
    paging: Boolean,
    problem: ArtifactProblem?,
    mediaState: ArtifactPreviewMediaState?,
    onRenewMediaAccess: (suspend () -> HttpUrl?)?,
    modifier: Modifier,
) {
    val opened = mediaState?.opened ?: rememberArtifactMediaOpened()
    val position = mediaState?.position ?: rememberArtifactMediaPosition()
    val currentRead by rememberUpdatedState(content)
    var failedRead by remember { mutableStateOf<ArtifactContent.Media?>(null) }
    var failedWithoutRemote by remember { mutableStateOf(false) }
    LaunchedEffect(content) {
        if (content != null && content !== failedRead) failedWithoutRemote = false
    }
    val onPlaybackFailure = {
        val current = currentRead
        if (current != null) failedRead = current else failedWithoutRemote = true
    }
    val failed =
        (content != null && failedRead === content) || (content == null && failedWithoutRemote)
    Box(modifier) {
        if (failed) {
            PreviewStatus(R.string.artifact_preview_unavailable, ratio = false)
        } else {
            AudioArtifactPreview(
                content = content,
                active = active,
                playerOpened = opened,
                playbackPosition = position,
                failed = failed,
                onPlaybackFailure = onPlaybackFailure,
                localFile = localFile,
                paging = paging,
                onRenewMediaAccess = onRenewMediaAccess,
            )
        }
    }
    if (!failed) problem?.let { PreviewFeedback(it.previewLabel()) }
}
