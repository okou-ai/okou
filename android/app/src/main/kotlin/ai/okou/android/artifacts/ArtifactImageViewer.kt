package ai.okou.android.artifacts

import ai.okou.android.ContentReadFailure
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.OkouMotion
import ai.okou.android.R
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.WorkspacePageDirection
import ai.okou.android.WorkspacePageMotion
import ai.okou.android.WorkspacePageTransition
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.state.ArtifactImageViewerState
import ai.okou.android.state.ArtifactImageViewpoint
import ai.okou.android.state.rememberArtifactImageViewerState
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.BitmapImage
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import com.github.panpf.zoomimage.ZoomImage
import com.github.panpf.zoomimage.compose.ZoomState
import com.github.panpf.zoomimage.compose.rememberZoomState
import com.github.panpf.zoomimage.compose.zoom.ZoomableState
import com.github.panpf.zoomimage.compose.zoom.keyZoom
import com.github.panpf.zoomimage.subsampling.ImageSource
import com.github.panpf.zoomimage.subsampling.fromFile
import com.github.panpf.zoomimage.zoom.GestureType
import java.io.File
import java.io.IOException
import java.text.NumberFormat
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun artifactPreviewTransition(direction: WorkspacePageDirection, openingImage: Boolean) =
    WorkspacePageTransition(
        direction,
        if (openingImage) WorkspacePageMotion.ImageViewer else WorkspacePageMotion.Standard,
    )

@Composable
internal fun ArtifactImageViewer(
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
) {
    val zoom = rememberZoomState()
    val viewer = rememberArtifactImageViewerState(zoom.zoomable::viewpoint)
    val animationScale = rememberSystemAnimationScale()
    ImageViewerSurface(
        wide,
        viewer.expanded,
        { viewer.expanded = it },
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
                startupBackFocus = startupBackFocus,
            )
        },
    ) { modifier ->
        ImageViewerPage(
            preview,
            model,
            preview.item?.title,
            zoom,
            viewer,
            modifier,
            animationScale,
            preserveEntryFocus = { restoreSourceFocus || startupBackFocus?.isFocused == true },
            onViewportFocusRestored =
                onSourceFocusRestored.takeIf {
                    restoreSourceFocus &&
                        preview.hasReadResult &&
                        onSave == null &&
                        onSource == null &&
                        links == null
                },
            saveResult = saveResult,
            shareSnackbar = shareSnackbar,
            sharing = sharing,
            startupLoading = startupLoading,
        )
    }
}

@Composable
internal fun ImageViewerSurface(
    wide: Boolean,
    expanded: Boolean,
    setExpanded: (Boolean) -> Unit,
    onBack: () -> Unit,
    overlayStart: Dp? = null,
    toolbar: @Composable (Boolean, () -> Unit) -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    val fullWindow = wide && expanded
    val pane: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .testTag("artifact_preview"),
        ) {
            toolbar(fullWindow) { setExpanded(!fullWindow) }
            content(Modifier.weight(1f))
        }
    }
    val interactive = LocalDestinationInteractive.current
    if (overlayStart != null || fullWindow) {
        if (!interactive) {
            if (overlayStart == null) pane()
            return
        }
        Dialog(
            onDismissRequest = { if (fullWindow) setExpanded(false) else onBack() },
            properties =
                DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            val lightSystemBars = !LocalOkouDarkMode.current
            SideEffect {
                window?.let {
                    it.clearFlags(FLAG_DIM_BEHIND)
                    val bars = WindowCompat.getInsetsController(it, it.decorView)
                    bars.isAppearanceLightStatusBars = lightSystemBars
                    bars.isAppearanceLightNavigationBars = lightSystemBars
                }
            }
            Box(
                Modifier.fillMaxSize()
                    .padding(start = overlayStart?.takeUnless { fullWindow } ?: 0.dp)
                    .background(MaterialTheme.colorScheme.surface)
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                pane()
            }
        }
    } else {
        pane()
    }
}

@Composable
internal fun ImageViewerPage(
    preview: ArtifactPreviewState?,
    model: ArtifactCatalogModel?,
    description: String?,
    zoom: ZoomState?,
    viewer: ArtifactImageViewerState?,
    modifier: Modifier,
    animationScale: Float,
    localFile: File? = null,
    thumbnail: Bitmap? = null,
    unavailableLocal: Boolean = false,
    pagingActions: List<CustomAccessibilityAction> = emptyList(),
    focusForPaging: Boolean = pagingActions.isNotEmpty(),
    preserveEntryFocus: () -> Boolean = { false },
    onViewportFocusRestored: (() -> Unit)? = null,
    saveResult: ArtifactSaveResult? = null,
    shareSnackbar: SnackbarHostState? = null,
    sharing: Boolean = false,
    startupLoading: Boolean? = null,
) {
    var imageSize by remember { mutableStateOf(IntSize.Zero) }
    val adjacent = zoom == null
    // Keep a return target reserved on mount, and check for focus changes during the image read.
    val focusOnEntry: (() -> Boolean)? =
        if (remember(adjacent) { preserveEntryFocus() }) null else ({ !preserveEntryFocus() })
    val showEarlySkeleton = remember { adjacent }
    val unavailable = unavailableLocal || preview?.problem.isImageUnavailable
    val originalUnavailable = preview?.problem == ArtifactProblem.OriginalUnavailable
    val source = (preview?.content as? ArtifactContent.OriginalImage).takeUnless { unavailable }
    val bitmap = preview?.content?.previewBitmap
    val useOpeningThumbnail = preview == null || model?.canUseOpeningThumbnail(preview.id) != false
    val sourceFile = source?.source
    DisposableEffect(sourceFile) {
        val pin = sourceFile?.pin?.invoke()
        onDispose { pin?.close() }
    }
    val data = (sourceFile?.file ?: localFile).takeUnless { unavailable || originalUnavailable }
    val decoded =
        data
            ?.takeIf { imageSize.width > 0 && imageSize.height > 0 }
            ?.let {
                rememberDecodedViewerImage(it, imageSize, sourceFile?.cacheKey)
            }
    val original = decoded as? AsyncImagePainter.State.Success
    if (decoded is AsyncImagePainter.State.Error && sourceFile != null && preview != null)
        LaunchedEffect(sourceFile) { model?.discardUnreadableImage(preview.id, sourceFile) }
    val independentThumbnail =
        remember(model, preview?.info, preview?.access?.url) {
            preview?.let { model?.independentThumbnailUrl(it) }
        }
    val thumbnailUrl =
        if (
            bitmap == null &&
                thumbnail == null &&
                original == null &&
                !adjacent &&
                !unavailable &&
                !originalUnavailable
        ) {
            independentThumbnail
                ?: preview?.info?.thumbnailUrl?.takeIf {
                    useOpeningThumbnail && preview.access != null
                }
        } else null
    val readThumbnail =
        thumbnailUrl
            ?.takeIf { model != null }
            ?.let { url ->
                key(
                    model,
                    url,
                    model?.thumbnailRevision,
                    preview?.access?.version,
                    preview?.info?.item?.catalogImageIdentity,
                ) {
                    val cacheOnly = independentThumbnail == null
                    val result by
                        produceState<Bitmap?>(null, cacheOnly) {
                            value = model?.thumbnail(url, cacheOnly, preview?.info?.item)
                        }
                    result
                }
            }
    val fallback =
        (bitmap ?: thumbnail.takeIf { useOpeningThumbnail } ?: readThumbnail).takeUnless {
            unavailable || originalUnavailable && bitmap == null
        }
    val fallbackPainter = remember(fallback) { fallback?.let { BitmapPainter(it.asImageBitmap()) } }
    val image = original?.painter ?: fallbackPainter
    val tileSource = remember(data) { data?.let { ImageSource.fromFile(it) } }
    if (zoom != null)
        LaunchedEffect(zoom, data, original) {
            zoom.setSubsamplingImage(tileSource.takeIf { original != null })
            val decodedBitmap = (original?.result?.image as? BitmapImage)?.bitmap
            if (preview != null && source != null && decodedBitmap != null)
                model?.retainDecodedImage(
                    preview.id,
                    source,
                    decodedBitmap,
                    original.result.memoryCacheKey,
                )
        }
    val problem =
        when {
            unavailable -> R.string.artifact_image_unavailable
            originalUnavailable ->
                if (image != null) R.string.artifact_image_original_unavailable
                else R.string.artifact_image_unavailable
            preview?.problem != null ||
                preview?.content == ArtifactContent.Unsupported ||
                decoded is AsyncImagePainter.State.Error && (source != null || model == null) ->
                R.string.artifact_image_load_failed
            else -> null
        }
    val emptyPageFocus =
        if (image == null && focusForPaging) {
            val focus = remember { FocusRequester() }
            val label =
                if (unavailable) stringResource(R.string.artifact_image_unavailable)
                else description
            // Let a pending source return reach the image once it replaces the loading state.
            val onFailureFocusRestored = onViewportFocusRestored.takeIf { problem != null }
            val restoreFailureFocus = onFailureFocusRestored != null
            var entryFocusHandled by remember(focus) { mutableStateOf(false) }
            var unavailableFocusHandled by remember(focus, unavailable) { mutableStateOf(false) }
            val needsEntryFocus = focusOnEntry != null && !entryFocusHandled
            val needsUnavailableFocus = unavailable && !unavailableFocusHandled
            if (
                LocalDestinationInteractive.current &&
                    (needsEntryFocus || needsUnavailableFocus || restoreFailureFocus)
            ) {
                LaunchedEffect(focus, restoreFailureFocus, needsUnavailableFocus, needsEntryFocus) {
                    val wantsEntryFocus = needsEntryFocus && focusOnEntry()
                    if (
                        (restoreFailureFocus || needsUnavailableFocus || wantsEntryFocus) &&
                            focus.requestFocus()
                    ) {
                        entryFocusHandled = true
                        if (unavailable) unavailableFocusHandled = true
                        onFailureFocusRestored?.invoke()
                    } else if (needsEntryFocus && !wantsEntryFocus) {
                        entryFocusHandled = true
                    }
                }
            }
            Modifier.focusRequester(focus).focusable().semantics {
                if (label != null) contentDescription = label
                customActions = pagingActions
            }
        } else Modifier
    val waiting = !adjacent && image == null && problem == null
    val loading =
        when {
            startupLoading != null -> waiting && startupLoading
            model == null || localFile != null ->
                rememberPreparationSkeleton(preparing = waiting, preparationScope = localFile)
            else -> rememberContentReadSkeleton(preview?.readStartedAt.takeIf { waiting })
        }
    val skeleton = image == null && problem == null && (loading || adjacent || showEarlySkeleton)
    val ratio =
        if (skeleton && data != null) {
            key(data) { produceState(4f / 3f) { value = viewerImageRatio(data) ?: value }.value }
        } else 4f / 3f
    ImageViewport(
        hasImage = image != null,
        problem = problem,
        skeleton = skeleton,
        skeletonRatio = ratio,
        skeletonAnimationScale = if (adjacent) 0f else animationScale,
        loadingLabel = loading,
        previewOnly = preview?.access?.previewOnly == true,
        saveResult = saveResult,
        shareSnackbar = shareSnackbar,
        sharing = sharing,
        modifier = modifier.then(emptyPageFocus),
    ) {
        val viewport = IntSize(constraints.maxWidth, constraints.maxHeight)
        Box(Modifier.fillMaxSize().onSizeChanged { imageSize = it }) {
            if (image != null && zoom != null && viewer != null) {
                ZoomableArtifactImage(
                    image,
                    description.takeUnless { unavailable },
                    zoom,
                    viewport,
                    viewer,
                    pagingActions,
                    focusOnEntry,
                    onViewportFocusRestored,
                    reducedMotion = animationScale == 0f,
                )
            } else if (image != null) {
                FittedViewerImage(image, Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun FittedViewerImage(image: Painter, modifier: Modifier) {
    Image(image, null, modifier, contentScale = ContentScale.Fit)
}

private suspend fun viewerImageRatio(data: File): Float? =
    withContext(Dispatchers.IO) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val orientation =
            try {
                BitmapFactory.decodeFile(data.path, bounds)
                ExifInterface(data.path)
                    .getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL,
                    )
            } catch (_: IOException) {
                null
            }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
        if (
            orientation != null &&
                orientation in
                    ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
        )
            bounds.outHeight.toFloat() / bounds.outWidth
        else bounds.outWidth.toFloat() / bounds.outHeight
    }

internal val ArtifactProblem?.isImageUnavailable: Boolean
    get() =
        this == ArtifactProblem.Denied ||
            this == ArtifactProblem.Missing ||
            this == ArtifactProblem.Unavailable

@Composable
internal fun ImageViewerToolbar(
    @StringRes backLabel: Int,
    onBack: () -> Unit,
    wide: Boolean,
    expanded: Boolean,
    onExpand: (() -> Unit)?,
    saveEnabled: Boolean,
    onSave: (() -> Unit)?,
    onShare: (() -> Unit)?,
    onSource: (() -> Unit)?,
    links: ArtifactLinkActions?,
    restoreSourceFocus: Boolean = false,
    onSourceFocusRestored: () -> Unit = {},
    scopeTitle: String? = null,
    imageActions: Boolean = true,
    wideDetailInset: Boolean = false,
    startupBackFocus: ArtifactPreviewBackFocus? = null,
) {
    val actionsFocus = remember { FocusRequester() }
    val hasActions = onSave != null || onSource != null || links != null
    val colors = MaterialTheme.colorScheme
    val horizontalInset = if (wide && !expanded && wideDetailInset) 28.dp else 12.dp
    val interactive = LocalDestinationInteractive.current
    LaunchedEffect(interactive, restoreSourceFocus, hasActions) {
        if (interactive && restoreSourceFocus && hasActions && actionsFocus.requestFocus()) {
            onSourceFocusRestored()
        }
    }
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(horizontal = horizontalInset)
            .testTag("artifact_image_toolbar"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(if (wide) 100.dp else 48.dp)) {
            ImageViewerButton(
                R.drawable.ic_arrow_back,
                backLabel,
                onBack,
                modifier = startupBackFocus?.run { Modifier.restoreOnMount() } ?: Modifier,
            )
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            if (scopeTitle != null) {
                Text(
                    scopeTitle,
                    Modifier.padding(horizontal = 4.dp)
                        .semantics { heading() }
                        .testTag("artifact_preview_scope_title"),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (wide) {
            if (onExpand == null) {
                Spacer(Modifier.width(48.dp))
            } else {
                ImageViewerButton(
                    if (expanded) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen,
                    when {
                        imageActions && expanded -> R.string.artifact_image_collapse
                        imageActions -> R.string.artifact_image_expand
                        expanded -> R.string.artifact_preview_collapse
                        else -> R.string.artifact_preview_expand
                    },
                    onExpand,
                    tint = colors.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(4.dp))
        }
        if (hasActions) {
            val previewItems = buildList {
                if (onShare != null)
                    add(
                        WorkspaceMenuItem(
                            stringResource(
                                if (imageActions) R.string.artifact_share_image
                                else R.string.artifact_share_file,
                            ),
                            R.drawable.ic_share,
                            enabled = saveEnabled,
                            onClick = onShare,
                        ),
                    )
                if (onSave != null)
                    add(
                        WorkspaceMenuItem(
                            stringResource(
                                if (imageActions) R.string.artifact_save_image
                                else R.string.artifact_save,
                            ),
                            R.drawable.ic_download,
                            enabled = saveEnabled,
                            onClick = onSave,
                        ),
                    )
                if (onSource != null)
                    add(
                        WorkspaceMenuItem(
                            stringResource(R.string.artifact_view_source),
                            R.drawable.ic_chevron_right,
                            onClick = onSource,
                        ),
                    )
            }
            ArtifactOverflowMenu(
                if (imageActions) R.string.artifact_image_actions
                else R.string.artifact_more_actions,
                links,
                modifier = Modifier.focusProperties { canFocus = true },
                focus = actionsFocus,
                previewItems = previewItems,
                iconColor = colors.onSurfaceVariant,
            )
        } else {
            Spacer(Modifier.size(48.dp))
        }
    }
}

@Composable
private fun ImageViewerButton(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurface,
) {
    IconButton(onClick = onClick, modifier = modifier) {
        Icon(
            painterResource(icon),
            stringResource(label),
            Modifier.size(24.dp),
            tint = tint,
        )
    }
}

@Composable
private fun rememberDecodedViewerImage(
    data: File,
    size: IntSize,
    cacheKey: String?,
): AsyncImagePainter.State? {
    val context = LocalContext.current
    val request =
        remember(context, data, size, cacheKey) {
            ImageRequest.Builder(context)
                .data(data)
                .size(size.width, size.height)
                .apply {
                    if (cacheKey != null) {
                        memoryCacheKey(cacheKey)
                        memoryCacheKeyExtra("viewport", "${size.width}x${size.height}")
                    }
                }
                .build()
        }
    // A reused Coil painter can restart during composition and race its background completion.
    return key(request) {
        val state by
            rememberAsyncImagePainter(request, contentScale = ContentScale.Fit)
                .state
                .collectAsStateWithLifecycle()
        when (val result = state) {
            is AsyncImagePainter.State.Success -> result.takeIf { it.result.request.data == data }
            is AsyncImagePainter.State.Error -> result.takeIf { it.result.request.data == data }
            else -> null
        }
    }
}

internal fun ZoomableState.viewpoint(): ArtifactImageViewpoint? {
    val size = contentSize
    val viewport = containerSize
    if (size == IntSize.Zero || viewport == IntSize.Zero || !isZoomed) return null
    val center = touchPointToContentPointF(Offset(viewport.width / 2f, viewport.height / 2f))
    return ArtifactImageViewpoint(
        transform.scaleX / minScale,
        center.x / size.width,
        center.y / size.height,
    )
}

internal val ZoomableState.isZoomed: Boolean
    get() = transform.scaleX > minScale * 1.001f

private suspend fun ZoomableState.restoreViewpoint(point: ArtifactImageViewpoint) {
    locate(
        Offset(point.centerX * contentSize.width, point.centerY * contentSize.height),
        targetScale = minScale * point.scale,
    )
}

@Composable
private fun ImageViewport(
    hasImage: Boolean,
    @StringRes problem: Int?,
    skeleton: Boolean,
    skeletonRatio: Float,
    skeletonAnimationScale: Float,
    loadingLabel: Boolean,
    previewOnly: Boolean,
    saveResult: ArtifactSaveResult?,
    shareSnackbar: SnackbarHostState?,
    sharing: Boolean,
    modifier: Modifier,
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    BoxWithConstraints(
        modifier.fillMaxWidth().clipToBounds().testTag("artifact_preview_surface"),
        contentAlignment = Alignment.Center,
    ) {
        content()
        if (!hasImage && problem != null) {
            ContentReadFailure(problem, Modifier.fillMaxSize())
        } else if (!hasImage && skeleton) {
            ViewerLoadingSkeleton(skeletonRatio, skeletonAnimationScale, loadingLabel)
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
                        if (hasImage) {
                            problem ?: R.string.artifact_preview_only.takeIf { previewOnly }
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
}

@Composable
internal fun ArtifactImageStartupPlaceholder(loading: Boolean, modifier: Modifier) {
    BoxWithConstraints(
        modifier.background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) ViewerLoadingSkeleton(4f / 3f, rememberSystemAnimationScale(), announce = true)
    }
}

@Composable
internal fun BoxWithConstraintsScope.ViewerLoadingSkeleton(
    ratio: Float,
    animationScale: Float,
    announce: Boolean,
    @StringRes loadingLabel: Int = R.string.artifact_image_loading,
    tag: String = "artifact_image_loading_skeleton",
) {
    val width = minOf(260.dp, maxWidth, maxHeight * ratio)
    val fade =
        if (animationScale == 0f) Modifier
        else {
            var opacity by remember(animationScale) { mutableFloatStateOf(1f) }
            LaunchedEffect(animationScale) {
                val duration =
                    object : MotionDurationScale {
                        override val scaleFactor = animationScale
                    }
                withContext(duration) {
                    animate(
                        initialValue = 1f,
                        targetValue = .6f,
                        animationSpec =
                            infiniteRepeatable(
                                tween(800, easing = OkouMotion.Standard),
                                RepeatMode.Reverse,
                            ),
                    ) { value, _ ->
                        opacity = value
                    }
                }
            }
            Modifier.graphicsLayer { alpha = opacity }
        }
    val accessibility =
        if (announce) {
            val label = stringResource(loadingLabel)
            Modifier.semantics {
                contentDescription = label
                liveRegion = LiveRegionMode.Polite
            }
        } else Modifier
    Spacer(
        Modifier.size(width, width / ratio)
            .then(fade)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(8.dp))
            .then(accessibility)
            .testTag(tag),
    )
}

@Composable
private fun BoxScope.ZoomableArtifactImage(
    image: Painter,
    description: String?,
    zoom: ZoomState,
    viewport: IntSize,
    viewer: ArtifactImageViewerState,
    pagingActions: List<CustomAccessibilityAction>,
    focusOnEntry: (() -> Boolean)?,
    onViewportFocusRestored: (() -> Unit)?,
    reducedMotion: Boolean,
) {
    val zoomIn = stringResource(R.string.artifact_image_zoom_in)
    val zoomOut = stringResource(R.string.artifact_image_zoom_out)
    val reset = stringResource(R.string.artifact_image_fit)
    val panLeft = stringResource(R.string.artifact_image_pan_left)
    val panRight = stringResource(R.string.artifact_image_pan_right)
    val panUp = stringResource(R.string.artifact_image_pan_up)
    val panDown = stringResource(R.string.artifact_image_pan_down)
    val focus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val zoomable = zoom.zoomable
    val zoomed = zoomable.isZoomed
    val locale = LocalConfiguration.current.locales[0]
    val percentFormat = remember(locale) { NumberFormat.getPercentInstance(locale) }
    val scaleDescription =
        if (zoomed) percentFormat.format((zoomable.transform.scaleX / zoomable.minScale).toDouble())
        else stringResource(R.string.artifact_image_fitted)
    val imageDimensions =
        with(image.intrinsicSize) {
            if (isSpecified) IntSize(width.roundToInt(), height.roundToInt()) else IntSize.Zero
        }
    val previousPoint =
        remember(zoomable, viewport, imageDimensions) {
            viewer.pendingViewpoint ?: zoomable.viewpoint()
        }
    var transformReady by remember(zoomable, viewport, imageDimensions) { mutableStateOf(false) }
    LaunchedEffect(zoomable, viewport, imageDimensions) {
        snapshotFlow {
            zoomable.containerSize == viewport && zoomable.contentSize == imageDimensions
        }
            .first { it }
        if (previousPoint == null) zoomable.scale(zoomable.minScale)
        else zoomable.restoreViewpoint(previousPoint)
        transformReady = true
        viewer.pendingViewpoint = null
    }
    fun changeScale(target: Float) {
        scope.launch { zoomable.scale(target, animated = !reducedMotion) }
    }
    fun increase() =
        changeScale(
            if (zoomable.transform.scaleX < zoomable.mediumScale) zoomable.mediumScale
            else zoomable.maxScale,
        )
    fun decrease() =
        changeScale(
            if (zoomable.transform.scaleX > zoomable.mediumScale) zoomable.mediumScale
            else zoomable.minScale,
        )
    fun pan(horizontal: Boolean, direction: Int): Boolean {
        if (!zoomable.isZoomed || !zoomable.canScroll(horizontal, direction)) return false
        val offset =
            if (horizontal) Offset(-direction * viewport.width / 2f, 0f)
            else Offset(0f, -direction * viewport.height / 2f)
        scope.launch { zoomable.offsetBy(offset, animated = !reducedMotion) }
        return true
    }
    var entryFocusHandled by remember(focus) { mutableStateOf(false) }
    val needsEntryFocus = focusOnEntry != null && !entryFocusHandled
    if (
        LocalDestinationInteractive.current && (needsEntryFocus || onViewportFocusRestored != null)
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
    // ZoomImage resets its transform when the painter size changes. Draw the incoming image
    // at the captured viewpoint until the interactive surface has restored it.
    if (!transformReady) RestoringViewerImage(image, zoomable, previousPoint)
    ZoomImage(
        painter = image,
        contentDescription = null,
        modifier =
            Modifier.fillMaxSize()
                .then(if (transformReady) Modifier else Modifier.drawWithContent {})
                .focusRequester(focus)
                .testTag("artifact_image_transform")
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.Plus,
                        Key.Equals,
                        Key.NumPadAdd -> increase()
                        Key.Minus,
                        Key.NumPadSubtract -> decrease()
                        Key.Zero,
                        Key.NumPad0 -> changeScale(zoomable.minScale)
                        else -> return@onPreviewKeyEvent false
                    }
                    true
                }
                .then(if (zoomed) Modifier.keyZoom(zoomable) else Modifier)
                .then(if (reducedMotion) Modifier.suppressImageReleaseFling(zoomable) else Modifier)
                .focusable()
                .semantics {
                    role = Role.Image
                    if (description != null) contentDescription = description
                    stateDescription = scaleDescription
                    customActions = buildList {
                        addAll(pagingActions)
                        if (zoomable.transform.scaleX < zoomable.maxScale) {
                            add(
                                CustomAccessibilityAction(zoomIn) {
                                    increase()
                                    true
                                },
                            )
                        }
                        if (zoomed) {
                            add(
                                CustomAccessibilityAction(zoomOut) {
                                    decrease()
                                    true
                                },
                            )
                            add(
                                CustomAccessibilityAction(reset) {
                                    changeScale(zoomable.minScale)
                                    true
                                },
                            )
                            if (zoomable.canScroll(true, -1))
                                add(CustomAccessibilityAction(panLeft) { pan(true, -1) })
                            if (zoomable.canScroll(true, 1))
                                add(CustomAccessibilityAction(panRight) { pan(true, 1) })
                            if (zoomable.canScroll(false, -1))
                                add(CustomAccessibilityAction(panUp) { pan(false, -1) })
                            if (zoomable.canScroll(false, 1))
                                add(CustomAccessibilityAction(panDown) { pan(false, 1) })
                        }
                    }
                },
        zoomState = zoom,
        scrollBar = null,
    )
}

@Composable
private fun BoxScope.RestoringViewerImage(
    image: Painter,
    zoomable: ZoomableState,
    point: ArtifactImageViewpoint?,
) {
    if (point == null) {
        FittedViewerImage(image, Modifier.matchParentSize())
        return
    }
    // Transform native image pixels directly so zoom never magnifies a rounded fit offset.
    Canvas(Modifier.matchParentSize()) {
        val targetScale =
            (zoomable.minScale * point.scale).coerceIn(zoomable.minScale, zoomable.maxScale)
        val base = zoomable.baseTransform
        val relativeScale = targetScale / base.scaleX
        val content = zoomable.contentSize.toSize()
        val imageSize = content * targetScale
        fun origin(center: Float, extent: Float, viewport: Float, baseOffset: Float): Float {
            // ZoomImage rounds pan bounds relative to the scaled base transform.
            val start = baseOffset * relativeScale
            val space = viewport - extent
            val end = if (extent.roundToInt() < viewport) space / 2f else 0f
            val minPan = (minOf(space, end) - start).roundToInt().toFloat()
            val maxPan = (end - start).roundToInt().toFloat()
            return start + (viewport / 2f - center * extent - start).coerceIn(minPan, maxPan)
        }
        withTransform({
            translate(
                left = origin(point.centerX, imageSize.width, size.width, base.offsetX),
                top = origin(point.centerY, imageSize.height, size.height, base.offsetY),
            )
            scale(targetScale, targetScale, pivot = Offset.Zero)
        }) {
            with(image) { draw(content) }
        }
    }
}

private fun Modifier.suppressImageReleaseFling(zoomable: ZoomableState): Modifier =
    pointerInput(zoomable) {
        val gestures = zoomable.disabledGestureTypes
        try {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                zoomable.setDisabledGestureTypes(gestures)
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                } while (event.changes.any { it.pressed })
                // ZoomImage checks drag support again at release before starting its decay.
                zoomable.setDisabledGestureTypes(gestures or GestureType.ONE_FINGER_DRAG)
            }
        } finally {
            zoomable.setDisabledGestureTypes(gestures)
        }
    }
