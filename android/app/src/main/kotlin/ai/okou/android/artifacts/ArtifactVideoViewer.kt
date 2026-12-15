package ai.okou.android.artifacts

import ai.okou.android.ContentReadFailure
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.R
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.rememberReducedMotion
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.ContentFrame
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter

private val VideoControlsBarHeight = 72.dp

@OptIn(UnstableApi::class)
@Composable
internal fun VideoViewerPage(
    source: ViewerMediaSource,
    description: String?,
    modifier: Modifier,
    active: Boolean,
    paging: Boolean,
    autoPlay: Boolean,
    animationScale: Float = rememberSystemAnimationScale(),
    pagingFocus: ViewerPagingFocus = ViewerPagingFocus(),
    chrome: ViewerPageChrome = ViewerPageChrome(),
    playerOpened: MutableState<Boolean> = rememberArtifactMediaOpened(),
    playbackPosition: MutableLongState = rememberArtifactMediaPosition(),
) {
    val preview = source.preview
    val model = source.model
    val localState = source.localState
    val thumbnail = source.thumbnail
    val hybridLocal = (source as? ViewerMediaSource.Hybrid)?.localFile
    val hybridReadability = rememberLocalFileReadability(hybridLocal)
    val unavailable =
        localState is LocalFileState.Unavailable || preview?.problem.isImageUnavailable
    val content = (preview?.content as? ArtifactContent.Media)?.takeIf { it.video && !unavailable }
    val readableLocal =
        when (source) {
            is ViewerMediaSource.Local ->
                (source.file as? LocalFileState.Ready)?.file?.takeUnless { unavailable }
            is ViewerMediaSource.Hybrid ->
                source.localFile.takeIf {
                    !unavailable && hybridReadability == LocalFileReadability.Readable
                }
            is ViewerMediaSource.Remote -> null
        }
    val checkingLocal =
        source is ViewerMediaSource.Hybrid &&
            !unavailable &&
            hybridReadability == LocalFileReadability.Checking
    val hasPlayableSource = !unavailable && (content != null || readableLocal != null)

    var failedRead by remember { mutableStateOf<ArtifactContent.Media?>(null) }
    var failedWithoutRemote by remember { mutableStateOf(false) }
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
        )

    val localPosterPainter = readableLocal?.let { file ->
        val context = LocalContext.current
        val request = remember(context, file) { localVideoFrameRequest(context, file) }
        val painter = rememberAsyncImagePainter(request, contentScale = ContentScale.Fit)
        val state by painter.state.collectAsStateWithLifecycle()
        if (state is AsyncImagePainter.State.Success) painter else null
    }

    val useOpeningThumbnail = preview == null || model?.canUseOpeningThumbnail(preview.id) != false
    val independentThumbnail =
        remember(model, preview?.info, preview?.access?.url, content?.posterUrl) {
            content?.posterUrl ?: preview?.let { model?.independentThumbnailUrl(it) }
        }
    val readPoster =
        if (
            localPosterPainter == null &&
                thumbnail == null &&
                independentThumbnail != null &&
                model != null &&
                !unavailable
        ) {
            model.rememberThumbnail(
                independentThumbnail,
                preview?.info?.item,
                preview?.access?.version,
                cacheOnly = !active,
            )
        } else null
    val posterBitmap =
        (thumbnail.takeIf { useOpeningThumbnail } ?: readPoster).takeUnless { unavailable }

    val failureLabel =
        when {
            unavailable ->
                preview?.problem?.videoProblemLabel() ?: R.string.artifact_preview_unavailable
            playbackFailed -> R.string.artifact_preview_unavailable
            preview?.content == ArtifactContent.Unsupported -> R.string.artifact_preview_unsupported
            !hasPlayableSource && !checkingLocal && preview?.problem != null ->
                preview.problem.videoProblemLabel()
            else -> null
        }

    val adjacent = !active
    val showEarlySkeleton = remember { adjacent }
    val waitingForMetadata = !adjacent && !hasPlayableSource && failureLabel == null
    val metadataLoading =
        when {
            chrome.startupLoading != null -> waitingForMetadata && chrome.startupLoading
            source is ViewerMediaSource.Local ->
                rememberPreparationSkeleton(preparing = waitingForMetadata)
            else ->
                rememberContentReadSkeleton(preview?.readStartedAt.takeIf { waitingForMetadata })
        }
    val showMetadataSkeleton =
        !hasPlayableSource &&
            failureLabel == null &&
            (metadataLoading || adjacent || showEarlySkeleton)
    val preparingSpinner = rememberPreparationSkeleton(controller.preparing)

    val needsViewportFocus =
        pagingFocus.focusForPaging || pagingFocus.onViewportFocusRestored != null
    val fallbackLabel =
        if (preview?.item?.kind == ArtifactKind.Avatar) R.string.artifact_avatar
        else R.string.artifact_video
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
                        painterResource(R.drawable.ic_videocam),
                        contentDescription = null,
                        modifier = Modifier.size(48.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
            }
            if (!controller.opened && hasPlayableSource && failureLabel == null) {
                VideoPlayBadge(
                    modifier = Modifier.testTag("artifact_video_play_overlay"),
                    size = 56.dp,
                    iconSize = 28.dp,
                )
            } else if (preparingSpinner) {
                OkouCircularProgressIndicator(
                    modifier = Modifier.testTag("artifact_video_buffering"),
                    reducedMotion = animationScale == 0f || rememberReducedMotion(),
                )
            }
        }
    }

    Column(modifier.fillMaxSize().then(pagingModifier)) {
        BoxWithConstraints(
            Modifier.weight(1f).fillMaxWidth().clipToBounds().testTag("artifact_preview_surface"),
            contentAlignment = Alignment.Center,
        ) {
            when {
                failureLabel != null -> ContentReadFailure(failureLabel, Modifier.fillMaxSize())
                !hasPlayableSource -> {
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
                        if (active && !paging && !controller.opened)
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
                            preview?.problem?.videoProblemLabel()
                                ?: R.string.artifact_preview_only.takeIf {
                                    preview?.access?.previewOnly == true
                                }
                        } else null,
                )
            ViewerActionFeedbackOverlay(
                feedback = feedback,
                snackbar = chrome.shareSnackbar,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        Box(
            Modifier.fillMaxWidth()
                .heightIn(min = VideoControlsBarHeight)
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag("artifact_video_controls"),
            contentAlignment = Alignment.Center,
        ) {
            if (hasPlayableSource && failureLabel == null) {
                MediaPlaybackControlBar(
                    controller = controller,
                    active = active && !paging,
                )
            }
        }
    }
}

@Composable
internal fun ArtifactVideoStartupPlaceholder(loading: Boolean, modifier: Modifier) {
    ViewerStartupPlaceholder(
        loading = loading,
        ratio = 16f / 9f,
        loadingLabel = R.string.inline_video_loading,
        tag = "artifact_video_loading_skeleton",
        modifier = modifier,
        announce = true,
        bottomReservedHeight = VideoControlsBarHeight,
    )
}

@StringRes
private fun ArtifactProblem.videoProblemLabel(): Int =
    when (this) {
        ArtifactProblem.Denied -> R.string.artifact_access_denied
        ArtifactProblem.Missing -> R.string.artifact_preview_source_unavailable
        ArtifactProblem.Unsupported -> R.string.artifact_preview_unsupported
        ArtifactProblem.OriginalUnavailable,
        ArtifactProblem.Temporary,
        ArtifactProblem.Unavailable -> R.string.artifact_preview_unavailable
    }
