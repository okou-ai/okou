package ai.okou.android.artifacts

import ai.okou.android.ContentReadFailure
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.R
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.rememberReducedMotion
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberImageViewerExpanded
import android.graphics.Bitmap
import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.ContentFrame
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import java.io.File
import okhttp3.HttpUrl

private val VideoControlsBarHeight = 72.dp

@Composable
internal fun ArtifactVideoViewer(
    preview: ArtifactPreviewState,
    model: ArtifactCatalogModel,
    wide: Boolean,
    @StringRes backLabel: Int,
    onBack: () -> Unit,
    saveEnabled: Boolean,
    onSave: (() -> Unit)?,
    saveResult: ArtifactSaveResult?,
    onShare: (() -> Unit)?,
    sharing: Boolean,
    shareSnackbar: SnackbarHostState,
    links: ArtifactLinkActions?,
    onSource: (() -> Unit)?,
    restoreSourceFocus: Boolean,
    onSourceFocusRestored: () -> Unit,
    scopeTitle: String?,
    startupLoading: Boolean? = null,
    startupBackFocus: ArtifactPreviewBackFocus? = null,
    onRenewMediaAccess: (suspend () -> HttpUrl?)? = null,
) {
    var expanded by rememberImageViewerExpanded()
    val opened = rememberArtifactMediaOpened()
    val position = rememberArtifactMediaPosition()
    val animationScale = rememberSystemAnimationScale()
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
                saveEnabled,
                onSave,
                onShare,
                onSource,
                links,
                restoreSourceFocus,
                onSourceFocusRestored,
                scopeTitle = scopeTitle,
                imageActions = false,
                wideDetailInset = false,
                startupBackFocus = startupBackFocus,
            )
        },
    ) { modifier ->
        VideoViewerPage(
            preview = preview,
            model = model,
            description = preview.item?.title,
            modifier = modifier,
            active = true,
            paging = false,
            autoPlay = false,
            animationScale = animationScale,
            preserveEntryFocus = { restoreSourceFocus || startupBackFocus?.isFocused == true },
            onViewportFocusRestored =
                onSourceFocusRestored.takeIf {
                    restoreSourceFocus &&
                        preview.hasReadResult &&
                        onSave == null &&
                        onSource == null &&
                        links == null
                },
            playerOpened = opened,
            playbackPosition = position,
            saveResult = saveResult,
            shareSnackbar = shareSnackbar,
            sharing = sharing,
            startupLoading = startupLoading,
            onRenewMediaAccess = onRenewMediaAccess,
        )
    }
}

@OptIn(UnstableApi::class)
@Composable
internal fun VideoViewerPage(
    preview: ArtifactPreviewState?,
    model: ArtifactCatalogModel?,
    description: String?,
    modifier: Modifier,
    active: Boolean,
    paging: Boolean,
    autoPlay: Boolean,
    animationScale: Float = rememberSystemAnimationScale(),
    localFile: File? = null,
    thumbnail: Bitmap? = null,
    pagingActions: List<CustomAccessibilityAction> = emptyList(),
    focusForPaging: Boolean = pagingActions.isNotEmpty(),
    preserveEntryFocus: () -> Boolean = { false },
    onViewportFocusRestored: (() -> Unit)? = null,
    saveResult: ArtifactSaveResult? = null,
    shareSnackbar: SnackbarHostState? = null,
    sharing: Boolean = false,
    startupLoading: Boolean? = null,
    playerOpened: MutableState<Boolean> = rememberArtifactMediaOpened(),
    playbackPosition: MutableLongState = rememberArtifactMediaPosition(),
    onRenewMediaAccess: (suspend () -> HttpUrl?)? = null,
) {
    val unavailable = preview?.problem.isImageUnavailable
    val content = (preview?.content as? ArtifactContent.Media)?.takeIf { it.video && !unavailable }
    val readableLocal = localFile?.takeIf { !unavailable && it.isFile && it.canRead() }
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
            content = content,
            video = true,
            active = active && !unavailable,
            paging = paging,
            autoPlay = autoPlay,
            localFile = readableLocal,
            playerOpened = playerOpened,
            playbackPosition = playbackPosition,
            failed = playbackFailed,
            onRenewMediaAccess = onRenewMediaAccess,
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
            key(
                model,
                independentThumbnail,
                model.thumbnailRevision,
                preview?.access?.version,
                preview?.info?.item?.catalogImageIdentity,
            ) {
                val result by
                    produceState<Bitmap?>(null) {
                        value =
                            model.thumbnail(
                                independentThumbnail,
                                cacheOnly = false,
                                item = preview?.info?.item,
                            )
                    }
                result
            }
        } else null
    val posterBitmap =
        (thumbnail.takeIf { useOpeningThumbnail } ?: readPoster).takeUnless { unavailable }

    val failureLabel =
        when {
            unavailable -> preview?.problem?.videoProblemLabel()
            playbackFailed -> R.string.artifact_preview_unavailable
            preview?.content == ArtifactContent.Unsupported -> R.string.artifact_preview_unsupported
            !hasPlayableSource && preview?.problem != null -> preview.problem.videoProblemLabel()
            else -> null
        }

    val adjacent = !active
    val showEarlySkeleton = remember { adjacent }
    val waitingForMetadata = !adjacent && !hasPlayableSource && failureLabel == null
    val metadataLoading =
        when {
            startupLoading != null -> waitingForMetadata && startupLoading
            model == null -> rememberPreparationSkeleton(preparing = waitingForMetadata)
            else ->
                rememberContentReadSkeleton(preview?.readStartedAt.takeIf { waitingForMetadata })
        }
    val showMetadataSkeleton =
        !hasPlayableSource &&
            failureLabel == null &&
            (metadataLoading || adjacent || showEarlySkeleton)
    val preparingSpinner = rememberPreparationSkeleton(controller.preparing)

    val needsViewportFocus = focusForPaging || onViewportFocusRestored != null
    val pagingModifier =
        if (needsViewportFocus) {
            val focus = remember { FocusRequester() }
            val label =
                description?.takeIf { it.isNotBlank() } ?: stringResource(R.string.artifact_video)
            val focusOnEntry: (() -> Boolean)? =
                if (!focusForPaging || remember(adjacent) { preserveEntryFocus() }) null
                else ({ !preserveEntryFocus() })
            var entryFocusHandled by remember(focus) { mutableStateOf(false) }
            val needsEntryFocus = focusOnEntry != null && !entryFocusHandled
            if (
                LocalDestinationInteractive.current &&
                    (needsEntryFocus || onViewportFocusRestored != null)
            ) {
                LaunchedEffect(focus, onViewportFocusRestored != null, needsEntryFocus) {
                    if (
                        (onViewportFocusRestored != null || (needsEntryFocus && focusOnEntry())) &&
                            focus.requestFocus()
                    ) {
                        entryFocusHandled = true
                        onViewportFocusRestored?.invoke()
                    }
                }
            }
            Modifier.focusRequester(focus).focusable().semantics {
                contentDescription = label
                if (pagingActions.isNotEmpty()) customActions = pagingActions
            }
        } else Modifier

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
                if (sharing) R.string.artifact_share_preparing
                else
                    when (saveResult) {
                        ArtifactSaveResult.Saving -> R.string.artifact_saving
                        ArtifactSaveResult.Denied -> R.string.artifact_save_denied
                        ArtifactSaveResult.Failed -> R.string.artifact_save_failed
                        ArtifactSaveResult.Saved,
                        null ->
                            if (failureLabel == null && hasPlayableSource) {
                                preview?.problem?.videoProblemLabel()
                                    ?: R.string.artifact_preview_only.takeIf {
                                        preview?.access?.previewOnly == true
                                    }
                            } else null
                    }
            Column(
                Modifier.align(Alignment.BottomCenter),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (feedback != null) {
                    Surface(
                        modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        shape = RoundedCornerShape(4.dp),
                    ) {
                        Text(
                            stringResource(feedback),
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
    val animationScale = rememberSystemAnimationScale()
    Column(modifier.background(MaterialTheme.colorScheme.surface)) {
        BoxWithConstraints(
            Modifier.weight(1f).fillMaxWidth().clipToBounds(),
            contentAlignment = Alignment.Center,
        ) {
            if (loading) {
                ViewerLoadingSkeleton(
                    ratio = 16f / 9f,
                    animationScale = animationScale,
                    announce = true,
                    loadingLabel = R.string.inline_video_loading,
                    tag = "artifact_video_loading_skeleton",
                )
            }
        }
        Spacer(Modifier.fillMaxWidth().heightIn(min = VideoControlsBarHeight))
    }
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
