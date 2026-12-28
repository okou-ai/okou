package ai.okou.android.artifacts

import ai.okou.android.core.media.R
import ai.okou.android.designsystem.components.content.OkouPlayMark
import ai.okou.android.pageBottomInset
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.state.rememberSavedFloat
import ai.okou.android.state.rememberSavedLong
import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.ContentFrame
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter

private val VideoControlsHorizontalPadding = 12.dp
private val VideoControlsVerticalPadding = 8.dp

@Composable
internal fun rememberVideoControlsLayout(widthPx: Int): PlaybackControlsLayout {
    val inset = with(LocalDensity.current) { VideoControlsHorizontalPadding.roundToPx() }
    return rememberPlaybackControlsLayout(widthPx - inset * 2)
}

internal val PlaybackControlsLayout.videoHeight: Dp
    get() = maxOf(72.dp, height + VideoControlsVerticalPadding * 2)

@OptIn(UnstableApi::class)
@Composable
fun VideoViewerPage(
    source: MediaVideoSource,
    description: String?,
    modifier: Modifier,
    active: Boolean,
    paging: Boolean,
    autoPlay: Boolean,
    animationScale: Float = rememberSystemAnimationScale(),
    pagingFocus: ViewerPagingFocus = ViewerPagingFocus(),
    chrome: ViewerPageChrome = ViewerPageChrome(),
    playerOpened: MutableState<Boolean> = rememberSavedBoolean(),
    playbackPosition: MutableLongState = rememberSavedLong(),
    playbackSpeed: MutableFloatState = rememberSavedFloat(1f),
    muted: MutableState<Boolean> = rememberSavedBoolean(),
) {
    val thumbnail = source.thumbnail
    val localFileState = source.localFileState
    val unavailable =
        (source.isLocalSource && localFileState is LocalFileState.Unavailable) ||
            source.problem.isImageUnavailable
    val content = source.stream?.takeIf { it.video && !unavailable }
    val readableLocal = (localFileState as? LocalFileState.Ready)?.file?.takeUnless { unavailable }
    val checkingLocal =
        !source.isLocalSource && !unavailable && localFileState is LocalFileState.Loading
    val hasPlayableSource = !unavailable && (content != null || readableLocal != null)

    var failedRead by remember { mutableStateOf<MediaStream?>(null) }
    var failedWithoutRemote by remember(localFileState) { mutableStateOf(false) }
    val currentContent by rememberUpdatedState(content)
    LaunchedEffect(content) {
        if (content != null && content !== failedRead) failedWithoutRemote = false
    }
    val playbackFailed =
        (content != null && failedRead === content) || (content == null && failedWithoutRemote)

    val controller =
        rememberArtifactMediaPlayer(
            content = content.takeUnless { checkingLocal },
            video = true,
            active = active && !unavailable,
            paging = paging,
            autoPlay = autoPlay,
            localFile = readableLocal,
            playerOpened = playerOpened,
            playbackPosition = playbackPosition,
            failed = playbackFailed,
            onRenewMediaAccess = source.onRenewMediaAccess,
            onPlaybackFailure = {
                val failed = currentContent
                if (failed != null) failedRead = failed else failedWithoutRemote = true
            },
            playbackSpeed = playbackSpeed,
            muted = muted,
        )

    val localPosterPainter = readableLocal?.let { file ->
        val context = LocalContext.current
        val request = remember(context, file) { localVideoFrameRequest(context, file) }
        val painter = rememberAsyncImagePainter(request, contentScale = ContentScale.Fit)
        val state by painter.state.collectAsStateWithLifecycle()
        if (state is AsyncImagePainter.State.Success) painter else null
    }

    val readPoster =
        if (localPosterPainter == null && thumbnail == null && !unavailable) {
            source.rememberFallbackPoster?.invoke(!active)
        } else null
    val posterBitmap = (thumbnail ?: readPoster).takeUnless { unavailable }

    val failureLabel =
        when {
            unavailable -> source.problem?.videoProblemLabel() ?: R.string.inline_video_unavailable
            playbackFailed -> R.string.artifact_preview_unavailable
            source.unsupported -> R.string.artifact_preview_unsupported
            !hasPlayableSource && !checkingLocal && source.problem != null ->
                source.problem.videoProblemLabel()
            else -> null
        }

    val adjacent = !active
    val showEarlySkeleton = remember { adjacent }
    val waitingForMetadata = !adjacent && !hasPlayableSource && failureLabel == null
    val readStartedAt = rememberRetainedPreviewReadStart(source.readStartedAt, waitingForMetadata)
    val metadataLoading =
        when {
            chrome.startupLoading != null -> waitingForMetadata && chrome.startupLoading
            !source.hasCatalog -> rememberPreparationSkeleton(preparing = waitingForMetadata)
            else -> rememberContentReadSkeleton(readStartedAt)
        }
    val showMetadataSkeleton =
        !hasPlayableSource &&
            failureLabel == null &&
            (metadataLoading || adjacent || showEarlySkeleton)
    val preparingSpinner = rememberPreparationSkeleton(controller.preparing)

    val needsViewportFocus =
        pagingFocus.focusForPaging || pagingFocus.onViewportFocusRestored != null
    val fallbackLabel = if (source.isAvatar) R.string.artifact_avatar else R.string.artifact_video
    val label = description?.takeIf { it.isNotBlank() } ?: stringResource(fallbackLabel)
    val pagingModifier =
        Modifier.viewportPagingFocus(
            enabled = needsViewportFocus,
            contentDescription = label,
            pagingActions = pagingFocus.actions,
            focusOnEntry =
                rememberEntryFocusPredicate(
                    pagingFocus.focusForPaging,
                    adjacent,
                    pagingFocus.preserveEntryFocus,
                ),
            onFocusRestored = pagingFocus.onViewportFocusRestored,
        )

    // A known frame stands in while the video is found, as iOS shows the thumbnail first.
    val posterKnown = localPosterPainter != null || posterBitmap != null
    val posterDescription = description?.takeIf { it.isNotBlank() && !needsViewportFocus }
    val posterContent: @Composable () -> Unit = {
        Box(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
            contentAlignment = Alignment.Center,
        ) {
            when {
                localPosterPainter != null ->
                    Image(
                        localPosterPainter,
                        contentDescription = posterDescription,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                posterBitmap != null ->
                    Image(
                        remember(posterBitmap) { posterBitmap.asImageBitmap() },
                        contentDescription = posterDescription,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                else ->
                    Icon(
                        painterResource(R.drawable.okou_ic_videocam),
                        contentDescription = null,
                        modifier = Modifier.size(48.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
            }
            if (!controller.opened && hasPlayableSource && failureLabel == null) {
                OkouPlayMark(Modifier.testTag("artifact_video_play_overlay"))
            }
        }
    }

    Column(modifier.fillMaxSize().pageBottomInset().then(pagingModifier)) {
        BoxWithConstraints(
            Modifier.weight(1f).fillMaxWidth().clipToBounds().testTag("artifact_preview_surface"),
            contentAlignment = Alignment.Center,
        ) {
            when {
                failureLabel != null ->
                    ViewerReadFailure(
                        failureLabel,
                        chrome.recovery.copy(
                            retry =
                                chrome.recovery.retry?.let { readAgain ->
                                    {
                                        failedRead = null
                                        failedWithoutRemote = false
                                        readAgain()
                                    }
                                },
                        ),
                        Modifier.fillMaxSize(),
                        canRetry = !source.unsupported && source.problem.canRetry,
                    )
                !hasPlayableSource && !posterKnown -> {
                    if (showMetadataSkeleton) {
                        ViewerLoadingSkeleton(
                            ratio = 16f / 9f,
                            animationScale = if (adjacent) 0f else animationScale,
                            announce = metadataLoading,
                            loadingLabel = R.string.inline_video_loading,
                            tag = "artifact_video_loading_skeleton",
                        )
                    }
                }
                controller.player != null -> {
                    ContentFrame(
                        player = controller.player,
                        modifier = Modifier.fillMaxSize().testTag("artifact_video_surface"),
                        surfaceType = SURFACE_TYPE_TEXTURE_VIEW,
                        contentScale = ContentScale.Fit,
                        keepContentOnReset = false,
                        shutter = posterContent,
                    )
                }
                else -> {
                    val tapToPlay =
                        if (hasPlayableSource && active && !paging && !controller.opened)
                            Modifier.clickable(
                                role = Role.Button,
                                onClickLabel = stringResource(R.string.artifact_play),
                            ) {
                                controller.requestPlay()
                            }
                        else Modifier
                    Box(Modifier.fillMaxSize().then(tapToPlay)) { posterContent() }
                }
            }

            val feedback =
                resolveViewerActionFeedback(
                    sharing = chrome.sharing,
                    saveResult = chrome.saveResult,
                    fallbackMessage =
                        if (failureLabel == null && hasPlayableSource) {
                            source.problem?.videoProblemLabel()
                        } else null,
                    opening = chrome.opening,
                )
            ViewerActionFeedbackOverlay(
                feedback = feedback,
                snackbar = chrome.shareSnackbar,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
            chrome.edgeOverlay?.invoke(this)
        }

        BoxWithConstraints(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .testTag("artifact_video_controls"),
            contentAlignment = Alignment.Center,
        ) {
            val layout = rememberVideoControlsLayout(constraints.maxWidth)
            if (active) ViewerBottomControls(layout.videoHeight)
            Box(
                Modifier.fillMaxWidth()
                    .height(layout.videoHeight)
                    .padding(horizontal = VideoControlsHorizontalPadding),
                contentAlignment = Alignment.Center,
            ) {
                if (hasPlayableSource && failureLabel == null) {
                    MediaPlaybackControlBar(
                        controller = controller,
                        active = active && !paging,
                        layout = layout,
                        showBuffering = preparingSpinner,
                        bufferingTag = "artifact_video_buffering",
                    )
                }
            }
        }
    }
}

@StringRes
private fun ArtifactProblem.videoProblemLabel(): Int =
    when (this) {
        ArtifactProblem.Denied -> R.string.artifact_access_denied
        ArtifactProblem.Missing -> R.string.artifact_preview_source_unavailable
        ArtifactProblem.Unsupported -> R.string.artifact_preview_unsupported
        ArtifactProblem.Temporary -> R.string.artifact_preview_unavailable
        ArtifactProblem.Unavailable -> R.string.inline_video_unavailable
    }
