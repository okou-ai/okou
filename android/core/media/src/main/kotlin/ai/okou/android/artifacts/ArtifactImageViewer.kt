package ai.okou.android.artifacts

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPagerSettled
import ai.okou.android.LocalWideDetailExpandHost
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.WorkspacePageDirection
import ai.okou.android.WorkspacePageMotion
import ai.okou.android.WorkspacePageTransition
import ai.okou.android.core.media.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.navigationandsearch.OkouTopAppBarDefaults
import ai.okou.android.designsystem.components.statusandfeedback.okouShimmer
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.pageBottomInset
import ai.okou.android.pageGround
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.rememberReducedMotion
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.state.ArtifactImageViewerState
import ai.okou.android.state.ArtifactImageViewpoint
import android.graphics.drawable.Animatable
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.BitmapImage
import coil3.DrawableImage
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import com.github.panpf.zoomimage.ZoomImage
import com.github.panpf.zoomimage.compose.ZoomState
import com.github.panpf.zoomimage.compose.zoom.ZoomableState
import com.github.panpf.zoomimage.compose.zoom.keyZoom
import com.github.panpf.zoomimage.subsampling.ImageSource
import com.github.panpf.zoomimage.subsampling.fromFile
import com.github.panpf.zoomimage.zoom.GestureType
import java.io.File
import java.text.NumberFormat
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * How a preview comes and goes, whatever it shows: iOS presents every one as a sheet. A page
 * [inside] the open preview, an archive entry or a database table, is a push instead, as iOS pushes
 * it inside that sheet.
 */
fun artifactPreviewTransition(direction: WorkspacePageDirection, inside: Boolean = false) =
    WorkspacePageTransition(
        direction,
        if (inside) WorkspacePageMotion.Standard else WorkspacePageMotion.Preview,
    )

// Only the active reader contributes to this surface's menu, including in nested archives.
private class ViewerPageAction(val item: WorkspaceMenuItem, val panelOpen: State<Boolean>?)

private val LocalViewerActions = compositionLocalOf<SnapshotStateList<ViewerPageAction>?> { null }

@Composable
fun ViewerCopyAction(label: String, onCopy: () -> Unit) {
    ViewerAction(label, UiR.drawable.okou_ic_content_copy, panelOpen = null, onClick = onCopy)
}

/** The page's information, in a sheet the menu opens; [panelOpen] while that sheet is up. */
@Composable
fun ViewerDetailsAction(label: String, panelOpen: State<Boolean>, onOpen: () -> Unit) {
    ViewerAction(label, R.drawable.okou_ic_info, panelOpen, onOpen)
}

@Composable
private fun ViewerAction(
    label: String,
    @DrawableRes icon: Int,
    panelOpen: State<Boolean>?,
    onClick: () -> Unit,
) {
    val actions = LocalViewerActions.current ?: return
    val latestClick by rememberUpdatedState(onClick)
    DisposableEffect(actions, label, icon, panelOpen) {
        val action = ViewerPageAction(WorkspaceMenuItem(label, icon) { latestClick() }, panelOpen)
        // The sheet of details comes last, whichever of the two the page adds first.
        if (panelOpen == null) actions.add(0, action) else actions.add(action)
        onDispose { actions.remove(action) }
    }
}

@Composable
fun ImageViewerSurface(
    wide: Boolean,
    expanded: Boolean,
    setExpanded: (Boolean) -> Unit,
    toolbar: @Composable (Boolean, () -> Unit) -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    val fullWindow = wide && expanded
    val interactive = LocalDestinationInteractive.current && rememberDestinationActivated()
    val expandHost = LocalWideDetailExpandHost.current
    val expandInPlace = expandHost != null && interactive && fullWindow
    DisposableEffect(expandHost, expandInPlace) {
        if (expandInPlace) {
            val token = expandHost.acquire()
            onDispose { expandHost.release(token) }
        } else {
            onDispose {}
        }
    }
    LiveDestinationBackHandler(enabled = fullWindow) { setExpanded(false) }
    // Back first leaves the expanded pane, so a pull does not skip that step.
    val pull = rememberPreviewPull(enabled = !fullWindow)
    ProvidePreviewPull(pull) {
        Column(
            Modifier.fillMaxSize()
                .previewPullToDismiss(pull)
                .pageGround(MaterialTheme.colorScheme.surface)
                .testTag("artifact_preview"),
        ) {
            val actions = remember { mutableStateListOf<ViewerPageAction>() }
            CompositionLocalProvider(LocalViewerActions provides actions) {
                toolbar(fullWindow) { setExpanded(!fullWindow) }
                content(Modifier.weight(1f))
            }
        }
    }
}

@Composable
fun ImageViewerPage(
    source: MediaImageSource,
    description: String?,
    zoom: ZoomState?,
    viewer: ArtifactImageViewerState?,
    modifier: Modifier,
    animationScale: Float,
    pagingFocus: ViewerPagingFocus = ViewerPagingFocus(),
    chrome: ViewerPageChrome = ViewerPageChrome(),
) {
    val thumbnail = source.thumbnail
    val localFileState = source.localFileState
    var imageSize by remember { mutableStateOf(IntSize.Zero) }
    // Reading the file again starts its decode again, even when the bytes land in the same place.
    var attempt by remember { mutableIntStateOf(0) }
    val adjacent = zoom == null
    // Keep a return target reserved on mount, and check for focus changes during the image read.
    val focusOnEntry =
        rememberEntryFocusPredicate(enabled = true, adjacent, pagingFocus.preserveEntryFocus)
    val showEarlySkeleton = remember { adjacent }
    val unavailable =
        (source.isLocalSource && localFileState is LocalFileState.Unavailable) ||
            source.problem.isImageUnavailable
    val sourceFile = source.sourceFile.takeUnless { unavailable }
    val bitmap = source.fallbackBitmap
    DisposableEffect(sourceFile) {
        val pin = sourceFile?.pin?.invoke()
        onDispose { pin?.close() }
    }
    val localReady = (localFileState as? LocalFileState.Ready)?.file
    val data = (sourceFile?.file ?: localReady).takeUnless { unavailable }
    val systemReducedMotion = rememberReducedMotion()
    val reducedMotion = animationScale == 0f || systemReducedMotion
    val context = LocalContext.current
    val staticViewportKey =
        if (sourceFile?.cacheKey != null && imageSize.width > 0 && imageSize.height > 0) {
            MemoryCache.Key(
                sourceFile.cacheKey,
                mapOf("viewport" to "${imageSize.width}x${imageSize.height}"),
            )
        } else null
    val knownStaticFromCache =
        staticViewportKey != null && context.imageLoader.memoryCache?.get(staticViewportKey) != null
    val animatedFile =
        if (data == null || knownStaticFromCache) {
            false
        } else {
            key(data) {
                produceState<Boolean?>(null) {
                        value = withContext(Dispatchers.IO) { isAnimatedImage(data) }
                    }
                    .value
            }
        }
    val playAnimated = animatedFile == true && !adjacent && !reducedMotion
    val decoded =
        data
            ?.takeIf { imageSize.width > 0 && imageSize.height > 0 && animatedFile != null }
            ?.let {
                key(attempt) {
                    rememberDecodedViewerImage(
                        data = it,
                        size = imageSize,
                        cacheKey = sourceFile?.cacheKey,
                        animatedFile = animatedFile == true,
                        playAnimated = playAnimated,
                    )
                }
            }
    val original = decoded as? AsyncImagePainter.State.Success
    val animatable = (original?.result?.image as? DrawableImage)?.drawable as? Animatable
    if (animatable != null) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(animatable, lifecycle) {
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) animatable.stop()
            onDispose {}
        }
        LifecycleResumeEffect(animatable) {
            animatable.start()
            onPauseOrDispose { animatable.stop() }
        }
    }
    if (decoded is AsyncImagePainter.State.Error && sourceFile != null) {
        val discard = source.onDiscardUnreadable
        if (discard != null) {
            LaunchedWhenInteractive(sourceFile) { discard(sourceFile) }
        }
    }
    val readThumbnail =
        if (bitmap == null && thumbnail == null && original == null && !adjacent && !unavailable) {
            source.rememberFallbackThumbnail?.invoke()
        } else null
    val cachedStaticFrame =
        remember(context, data, sourceFile?.cacheKey, imageSize, animatedFile, original) {
            val cacheKey = sourceFile?.cacheKey
            if (
                original != null ||
                    animatedFile != true ||
                    cacheKey == null ||
                    imageSize.width <= 0 ||
                    imageSize.height <= 0
            ) {
                null
            } else {
                val frameKey =
                    MemoryCache.Key(
                        cacheKey,
                        mapOf(
                            "viewport" to "${imageSize.width}x${imageSize.height}",
                            "frame" to "0",
                        ),
                    )
                (context.imageLoader.memoryCache?.get(frameKey)?.image as? BitmapImage)?.bitmap
            }
        }
    val fallback =
        (bitmap ?: thumbnail ?: readThumbnail ?: cachedStaticFrame).takeUnless { unavailable }
    val fallbackPainter = remember(fallback) { fallback?.let { BitmapPainter(it.asImageBitmap()) } }
    val image = original?.painter ?: fallbackPainter
    val tileSource = remember(data) { data?.let { ImageSource.fromFile(it) } }
    if (zoom != null)
        LaunchedEffect(zoom, data, original, animatedFile, animatable) {
            zoom.setSubsamplingImage(
                tileSource.takeIf {
                    original != null && animatedFile == false && animatable == null
                },
            )
            val decodedBitmap = (original?.result?.image as? BitmapImage)?.bitmap
            if (sourceFile != null && decodedBitmap != null) {
                source.onRetainDecoded?.invoke(decodedBitmap, original.result.memoryCacheKey)
            }
        }
    val problem =
        when {
            unavailable -> R.string.artifact_image_unavailable
            source.problem != null ||
                source.unsupported ||
                decoded is AsyncImagePainter.State.Error &&
                    (sourceFile != null || !source.hasCatalog) ->
                R.string.artifact_image_load_failed
            else -> null
        }
    val previewOnlyDetails =
        image != null && (source.svgPreview || (source.hasCatalog && problem != null))
    if (
        !adjacent &&
            !unavailable &&
            (data != null || previewOnlyDetails) &&
            LocalPagerSettled.current &&
            LocalDestinationInteractive.current
    ) {
        val filename = source.originalName ?: description
        // The staged file and the pinned download belong to the same immutable chat upload.
        key(localReady ?: sourceFile?.cacheKey, filename) {
            ImageDetailsAction(
                filename = filename,
                file = data,
                knownSize = source.originalSize,
                svgPreview = source.svgPreview,
            )
        }
    }
    val emptyPageFocus =
        Modifier.viewportPagingFocus(
            enabled = image == null && pagingFocus.focusForPaging,
            contentDescription =
                if (unavailable) stringResource(R.string.artifact_image_unavailable)
                else description,
            pagingActions = pagingFocus.actions,
            focusOnEntry =
                focusOnEntry, // Let a pending source return reach the image once it replaces the
            // loading state.
            onFocusRestored = pagingFocus.onViewportFocusRestored.takeIf { problem != null },
            focusOnCondition = unavailable,
        )
    val waiting = !adjacent && image == null && problem == null
    val readStartedAt = rememberRetainedPreviewReadStart(source.readStartedAt, waiting)
    val loading =
        when {
            chrome.startupLoading != null -> waiting && chrome.startupLoading
            !source.hasCatalog || localFileState is LocalFileState.Loading || localReady != null ->
                rememberPreparationSkeleton(preparing = waiting, preparationScope = localReady)
            else -> rememberContentReadSkeleton(readStartedAt)
        }
    val skeleton = image == null && problem == null && (loading || adjacent || showEarlySkeleton)
    val ratio =
        if (skeleton && data != null) {
            key(data) { produceState(4f / 3f) { value = viewerImageRatio(data) ?: value }.value }
        } else 4f / 3f
    ImageViewport(
        hasImage = image != null,
        problem = problem,
        retry = chrome.onRetryImage.takeIf { problem != null },
        skeleton = skeleton,
        skeletonRatio = ratio,
        skeletonAnimationScale = if (adjacent) 0f else animationScale,
        loadingLabel = loading,
        previewOnly = source.previewOnly,
        active = !adjacent,
        saveResult = chrome.saveResult,
        shareSnackbar = chrome.shareSnackbar,
        sharing = chrome.sharing,
        opening = chrome.opening,
        recovery =
            chrome.recovery.copy(
                retry =
                    chrome.recovery.retry
                        ?.takeIf { !source.unsupported && source.problem.canRetry }
                        ?.let { readAgain ->
                            {
                                attempt++
                                readAgain()
                            }
                        },
            ),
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
                    pagingFocus.actions,
                    focusOnEntry,
                    pagingFocus.onViewportFocusRestored,
                    reducedMotion = reducedMotion,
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
        val info = ImageFileInfo(data)
        if (info.width > 0 && info.height > 0) info.width.toFloat() / info.height else null
    }

val ArtifactProblem?.isImageUnavailable: Boolean
    get() =
        this == ArtifactProblem.Denied ||
            this == ArtifactProblem.Missing ||
            this == ArtifactProblem.Unavailable

/**
 * A preview's bar, named by the file it shows. Share stands in it, as on iOS; a page with no file
 * to share, a website or hosted slides, has Open in browser there instead. The rest is in the menu.
 */
@Composable
fun ImageViewerToolbar(
    @StringRes backLabel: Int,
    onBack: () -> Unit,
    wide: Boolean,
    expanded: Boolean,
    onExpand: (() -> Unit)?,
    saveEnabled: Boolean,
    onSave: (() -> Unit)?,
    onShare: (() -> Unit)?,
    onSource: (() -> Unit)?,
    overflowActions: ViewerOverflowActions = ViewerOverflowActions.None,
    restoreSourceFocus: Boolean = false,
    onSourceFocusRestored: () -> Unit = {},
    restoreBrowserFocus: Boolean = false,
    title: String? = null,
    titleFocus: FocusRequester? = null,
    imageActions: Boolean = true,
    wideDetailInset: Boolean = false,
    startupBackFocus: ArtifactPreviewBackFocus? = null,
    onOpenInBrowser: (() -> Unit)? = null,
    onOpenWith: (() -> Unit)? = null,
    onFind: (() -> Unit)? = null,
) {
    val inputMode = LocalInputModeManager.current
    val actionsFocus = remember { FocusRequester() }
    val barActionFocus = remember { FocusRequester() }
    val pageActions = LocalViewerActions.current.orEmpty()
    val browserInBar = onOpenInBrowser != null && onShare == null
    val hasMenu =
        onFind != null ||
            pageActions.isNotEmpty() ||
            (onOpenInBrowser != null && !browserInBar) ||
            onOpenWith != null ||
            onSave != null ||
            onSource != null ||
            overflowActions.hasActions
    val returnFocus =
        when {
            restoreBrowserFocus && browserInBar -> barActionFocus
            (restoreSourceFocus || restoreBrowserFocus) && hasMenu -> actionsFocus
            else -> null
        }
    val colors = MaterialTheme.colorScheme
    val horizontalInset = if (wide && !expanded && wideDetailInset) 28.dp else 12.dp
    LaunchedWhenInteractive(returnFocus) {
        if (returnFocus?.restoreFocusIfKeyboard(inputMode) == true) onSourceFocusRestored()
    }
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(horizontal = horizontalInset)
            .testTag("artifact_image_toolbar"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ImageViewerButton(
            UiR.drawable.okou_ic_arrow_back,
            backLabel,
            onBack,
            modifier = startupBackFocus?.run { Modifier.restoreOnMount() } ?: Modifier,
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (title != null) {
                Text(
                    title,
                    Modifier.padding(horizontal = OkouSpace.xs)
                        .then(
                            if (titleFocus == null) Modifier
                            else Modifier.focusRequester(titleFocus).focusable(),
                        )
                        .semantics { heading() }
                        .testTag("artifact_preview_title"),
                    style = OkouTopAppBarDefaults.titleStyle,
                    color = colors.onSurface,
                    maxLines = 1, // The extension at the end tells files of one name apart.
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
        }
        if (wide) {
            if (onExpand != null) {
                ImageViewerButton(
                    if (expanded) UiR.drawable.okou_ic_fullscreen_exit
                    else UiR.drawable.okou_ic_fullscreen,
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
        }
        if (onShare != null) {
            ImageViewerButton(
                UiR.drawable.okou_ic_share,
                if (imageActions) R.string.artifact_share_image else R.string.artifact_share_file,
                onShare,
                tint = colors.onSurfaceVariant,
                enabled = saveEnabled,
            )
        } else if (onOpenInBrowser != null) {
            ImageViewerButton(
                UiR.drawable.okou_ic_open_in_new,
                UiR.string.okou_action_open_in_browser,
                onOpenInBrowser,
                modifier = Modifier.focusRequester(barActionFocus),
                tint = colors.onSurfaceVariant,
            )
        }
        if (hasMenu) {
            val previewItems = buildList {
                if (onFind != null)
                    add(
                        WorkspaceMenuItem(
                            stringResource(R.string.artifact_find),
                            UiR.drawable.okou_ic_search,
                            onClick = onFind,
                        ),
                    )
                pageActions.forEach { add(it.item) }
                if (onOpenInBrowser != null && !browserInBar)
                    add(
                        WorkspaceMenuItem(
                            stringResource(UiR.string.okou_action_open_in_browser),
                            UiR.drawable.okou_ic_open_in_new,
                            onClick = onOpenInBrowser,
                        ),
                    )
                if (onOpenWith != null)
                    add(
                        WorkspaceMenuItem(
                            stringResource(R.string.artifact_open_with),
                            UiR.drawable.okou_ic_open_in_new,
                            enabled = saveEnabled,
                            onClick = onOpenWith,
                        ),
                    )
                if (onSave != null)
                    add(
                        WorkspaceMenuItem(
                            stringResource(
                                if (imageActions) R.string.artifact_save_image
                                else R.string.artifact_save,
                            ),
                            UiR.drawable.okou_ic_download,
                            enabled = saveEnabled,
                            onClick = onSave,
                        ),
                    )
                if (onSource != null)
                    add(
                        WorkspaceMenuItem(
                            stringResource(R.string.artifact_view_source),
                            R.drawable.okou_ic_arrow_forward,
                            onClick = onSource,
                        ),
                    )
            }
            ViewerOverflowMenu(
                if (imageActions) R.string.artifact_image_actions else UiR.string.chat_more_actions,
                overflowActions =
                    if (pageActions.any { it.panelOpen?.value == true })
                        overflowActions.copy(panelOpen = true)
                    else overflowActions,
                focus = actionsFocus,
                previewItems = previewItems,
                iconColor = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun ViewerOverflowMenu(
    @StringRes label: Int,
    modifier: Modifier = Modifier,
    overflowActions: ViewerOverflowActions = ViewerOverflowActions.None,
    focus: FocusRequester = remember { FocusRequester() },
    previewItems: List<WorkspaceMenuItem> = emptyList(),
    iconColor: Color = Color.Unspecified,
) {
    var expanded by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    var restoreFocus by remember { mutableStateOf(false) }
    val panelOpen = overflowActions.panelOpen
    LaunchedWhenInteractive(expanded, panelOpen, restoreFocus) {
        if (!expanded && !panelOpen && restoreFocus) {
            restoreFocus = false
            focus.requestFocus()
        }
    }
    Box(modifier) {
        IconButton(
            colors = IconButtonDefaults.iconButtonColors(contentColor = iconColor),
            onClick = {
                restoreFocus = focused
                overflowActions.onOpen()
                expanded = true
            },
            modifier = Modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused },
        ) {
            Icon(
                painterResource(UiR.drawable.okou_ic_more_vert),
                stringResource(label),
                Modifier.size(24.dp),
            )
        }
        val items = if (!expanded) emptyList() else previewItems + overflowActions.menuItems()
        WorkspaceMenu(
            expanded = expanded,
            items =
                items.map { item ->
                    item.copy(
                        onClick = {
                            expanded = false
                            item.onClick()
                        },
                    )
                },
            close = { expanded = false },
        )
    }
}

@Composable
private fun ImageViewerButton(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    enabled: Boolean = true,
) {
    IconButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        colors = IconButtonDefaults.iconButtonColors(contentColor = tint),
    ) {
        Icon(painterResource(icon), stringResource(label), Modifier.size(24.dp))
    }
}

@Composable
private fun rememberDecodedViewerImage(
    data: File,
    size: IntSize,
    cacheKey: String?,
    animatedFile: Boolean,
    playAnimated: Boolean,
): AsyncImagePainter.State? {
    val context = LocalContext.current
    val request =
        remember(context, data, size, cacheKey, animatedFile, playAnimated) {
            ImageRequest.Builder(context)
                .data(data)
                .size(size.width, size.height)
                .apply {
                    if (playAnimated) {
                        allowAnimatedImage()
                    } else {
                        if (cacheKey != null) {
                            memoryCacheKey(cacheKey)
                            memoryCacheKeyExtra("viewport", "${size.width}x${size.height}")
                        }
                        if (animatedFile) {
                            memoryCacheKeyExtra("frame", "0")
                        }
                    }
                }
                .build()
        }
    // A reused Coil painter can restart during composition and race its background completion.
    return key(data, size, cacheKey, animatedFile, playAnimated) {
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

fun ZoomableState.viewpoint(): ArtifactImageViewpoint? {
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

val ZoomableState.isZoomed: Boolean
    get() = transform.scaleX > minScale * 1.001f

private suspend fun ZoomableState.restoreViewpoint(point: ArtifactImageViewpoint) {
    locate(
        Offset(point.centerX * contentSize.width, point.centerY * contentSize.height),
        targetScale = minScale * point.scale,
    )
}

private sealed interface ZoomTransitionTarget {
    data object Preserve : ZoomTransitionTarget

    data object Fit : ZoomTransitionTarget

    data class Restore(val viewpoint: ArtifactImageViewpoint) : ZoomTransitionTarget
}

private fun ZoomableState.transitionTargetForScale(target: Float): ZoomTransitionTarget? {
    val size = contentSize
    val viewport = containerSize
    if (size == IntSize.Zero || viewport == IntSize.Zero || minScale <= 0f) return null
    val clampedScale = target.coerceIn(minScale, maxScale)
    if (clampedScale <= minScale * 1.001f) return ZoomTransitionTarget.Fit
    val center = touchPointToContentPointF(Offset(viewport.width / 2f, viewport.height / 2f))
    return ZoomTransitionTarget.Restore(
        ArtifactImageViewpoint(
            clampedScale / minScale,
            center.x / size.width,
            center.y / size.height,
        ),
    )
}

private class ZoomableTransformSession {
    private var scaleJob: Job? = null
    private var scaleToken = 0L
    private var inFlightScaleTarget: ZoomTransitionTarget? = null
    private var pendingTransition: ZoomTransitionTarget = ZoomTransitionTarget.Preserve

    fun isCurrentScale(token: Long): Boolean = scaleToken == token

    fun startScale(target: ZoomTransitionTarget, launch: (Long) -> Job) {
        scaleJob?.cancel()
        val token = ++scaleToken
        inFlightScaleTarget = target
        val job = launch(token)
        if (scaleToken == token && inFlightScaleTarget != null) {
            scaleJob = job
        }
    }

    fun finishScale(token: Long) {
        if (scaleToken == token) {
            scaleJob = null
            inFlightScaleTarget = null
        }
    }

    fun cancelScale() {
        scaleJob?.cancel()
        scaleJob = null
        ++scaleToken
        inFlightScaleTarget = null
    }

    fun resolveTransitionTarget(
        savedViewpoint: ArtifactImageViewpoint?,
        liveViewpoint: ArtifactImageViewpoint?,
    ): ZoomTransitionTarget {
        if (savedViewpoint != null) return ZoomTransitionTarget.Restore(savedViewpoint)
        inFlightScaleTarget?.let {
            return it
        }
        if (pendingTransition != ZoomTransitionTarget.Preserve) return pendingTransition
        if (liveViewpoint != null) return ZoomTransitionTarget.Restore(liveViewpoint)
        return ZoomTransitionTarget.Preserve
    }

    fun commitTransition(target: ZoomTransitionTarget) {
        cancelScale()
        pendingTransition = target
    }

    fun consumeTransitionTarget(fallback: ZoomTransitionTarget): ZoomTransitionTarget {
        val active = inFlightScaleTarget ?: return fallback
        cancelScale()
        pendingTransition = active
        return active
    }

    fun completeTransition(restored: ZoomTransitionTarget) {
        if (pendingTransition == restored) {
            pendingTransition = ZoomTransitionTarget.Preserve
        }
    }
}

@Composable
private fun ImageViewport(
    hasImage: Boolean,
    @StringRes problem: Int?,
    retry: (() -> Unit)?,
    skeleton: Boolean,
    skeletonRatio: Float,
    skeletonAnimationScale: Float,
    loadingLabel: Boolean,
    previewOnly: Boolean,
    active: Boolean,
    saveResult: ArtifactSaveResult?,
    shareSnackbar: SnackbarHostState?,
    sharing: Boolean,
    opening: Boolean,
    recovery: ViewerRecovery,
    modifier: Modifier,
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    Column(modifier.fillMaxSize().pageBottomInset()) {
        BoxWithConstraints(
            Modifier.weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .testTag("artifact_preview_surface"),
            contentAlignment = Alignment.Center,
        ) {
            content()
            val retryAction: (@Composable () -> Unit)? =
                if (retry == null) null
                else {
                    {
                        OkouActionButton(
                            stringResource(UiR.string.okou_retry),
                            retry,
                            treatment = OkouActionTreatment.Text,
                        )
                    }
                }
            if (!hasImage && problem != null) {
                ViewerReadFailure(
                    problem,
                    if (retry == null) recovery else recovery.copy(retry = retry),
                    Modifier.fillMaxSize(),
                )
            } else if (!hasImage && skeleton) {
                ViewerLoadingSkeleton(skeletonRatio, skeletonAnimationScale, loadingLabel)
            }
            val feedback =
                resolveViewerActionFeedback(
                    sharing = sharing,
                    saveResult = saveResult,
                    fallbackMessage = if (hasImage) problem else null,
                    opening = opening,
                )
            ViewerActionFeedbackOverlay(
                feedback = feedback,
                snackbar = shareSnackbar,
                modifier = Modifier.align(Alignment.BottomCenter),
                action = retryAction.takeIf { hasImage && feedback == problem },
            )
        }
        if (hasImage && previewOnly) {
            PreviewOnlyFooter(active = active)
        }
    }
}

@Composable
private fun PreviewOnlyFooter(active: Boolean) {
    var heightPx by remember { mutableIntStateOf(0) }
    val announce = active && LocalDestinationInteractive.current && LocalPagerSettled.current
    if (active) {
        ViewerBottomControls(with(LocalDensity.current) { heightPx.toDp() })
    }
    Box(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .onSizeChanged { heightPx = it.height }
            .padding(horizontal = OkouSpace.lg, vertical = OkouSpace.sm)
            .testTag("artifact_preview_only_bar"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            stringResource(R.string.artifact_preview_only),
            modifier =
                if (announce) Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                else Modifier,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
fun BoxWithConstraintsScope.ViewerLoadingSkeleton(
    ratio: Float,
    animationScale: Float,
    announce: Boolean,
    @StringRes loadingLabel: Int = R.string.artifact_image_loading,
    tag: String = "artifact_image_loading_skeleton",
) {
    val width = minOf(260.dp, maxWidth, maxHeight * ratio)
    val okou = LocalOkouColors.current
    val label =
        if (announce && LocalDestinationInteractive.current) stringResource(loadingLabel) else null
    Box(
        Modifier.sizeIn(minWidth = width, minHeight = width / ratio, maxWidth = 260.dp)
            .clip(
                RoundedCornerShape(OkouRadius.small),
            ) // A neighbor waits still; the page in view carries the shared shimmer.
            .then(
                if (animationScale == 0f) Modifier
                else Modifier.okouShimmer(okou.tokens.background),
            )
            .background(okou.fillHover)
            .testTag(tag)
            .clearAndSetSemantics {
                if (label != null) {
                    contentDescription = label
                    liveRegion = LiveRegionMode.Polite
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (animationScale == 0f && label != null) {
            Text(
                label,
                Modifier.padding(8.dp),
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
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
    val transformSession = remember(zoomable) { ZoomableTransformSession() }
    val previousTarget =
        remember(zoomable, viewport, imageDimensions) {
            transformSession.resolveTransitionTarget(viewer.pendingViewpoint, zoomable.viewpoint())
        }
    val previousPoint = (previousTarget as? ZoomTransitionTarget.Restore)?.viewpoint
    var transformReady by remember(zoomable, viewport, imageDimensions) { mutableStateOf(false) }
    DisposableEffect(zoomable, viewport, imageDimensions) {
        transformSession.commitTransition(previousTarget)
        onDispose { transformSession.cancelScale() }
    }
    LaunchedEffect(zoomable, viewport, imageDimensions) {
        snapshotFlow {
            zoomable.containerSize == viewport && zoomable.contentSize == imageDimensions
        }
            .first { it }
        val target = transformSession.consumeTransitionTarget(previousTarget)
        when (target) {
            ZoomTransitionTarget.Preserve -> Unit
            ZoomTransitionTarget.Fit -> zoomable.scale(zoomable.minScale)
            is ZoomTransitionTarget.Restore -> zoomable.restoreViewpoint(target.viewpoint)
        }
        transformSession.completeTransition(target)
        transformReady = true
        viewer.pendingViewpoint = null
    }
    fun changeScale(target: Float) {
        val transitionTarget = zoomable.transitionTargetForScale(target) ?: return
        transformSession.startScale(transitionTarget) { token ->
            scope.launch {
                try {
                    if (transformSession.isCurrentScale(token)) {
                        zoomable.scale(target, animated = !reducedMotion)
                    }
                } finally {
                    transformSession.finishScale(token)
                }
            }
        }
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
    ViewportFocusEffects(
        focus = focus,
        focusOnEntry = focusOnEntry,
        onFocusRestored = onViewportFocusRestored,
    )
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
                    if (!transformReady || event.type != KeyEventType.KeyDown) {
                        return@onPreviewKeyEvent false
                    }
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
                .then(if (transformReady && zoomed) Modifier.keyZoom(zoomable) else Modifier)
                .then(if (reducedMotion) Modifier.suppressImageReleaseFling(zoomable) else Modifier)
                .focusable()
                .semantics {
                    role = Role.Image
                    if (description != null) contentDescription = description
                    stateDescription = scaleDescription
                    customActions = buildList {
                        addAll(pagingActions)
                        if (transformReady) {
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
