package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.FeedbackReceipt
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.WorkspaceDetailEmptyPlaceholder
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.retainLivePageContent
import ai.okou.android.state.ArtifactImageViewerState
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.rememberArtifactImageViewerState
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberArtifactWebScroll
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.panpf.zoomimage.compose.ZoomState
import com.github.panpf.zoomimage.compose.rememberZoomState
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

@Composable
internal fun ArtifactVisibilityLifecycle(model: ArtifactCatalogModel?) {
    if (model == null || !LocalDestinationInteractive.current) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(model, lifecycle) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) model.pause()
        onDispose {}
    }
    LifecycleResumeEffect(model) {
        model.resume()
        onPauseOrDispose { model.pause() }
    }
}

@Composable
internal fun ArtifactDetailPane(
    model: ArtifactCatalogModel?,
    page: ArtifactPageState,
    selectedId: String?,
    fromAllSearch: Boolean,
    openingMode: ArtifactPreviewMode,
    wide: Boolean,
    saveLauncher: ActivityResultLauncher<Intent>?,
    threads: List<ConfirmedChat>,
    onBack: () -> Unit,
    onSource: (ArtifactChatSourceRequest) -> Unit,
    modifier: Modifier = Modifier,
    startupRecovery: (@Composable () -> Unit)? = null,
    chatReturn: ArtifactChatReturnChannel? = null,
) {
    val openingFullViewport = openingMode.isFullViewport
    val previewStartedDuringStartup = remember(selectedId) { selectedId != null && model == null }
    val startupBackFocus =
        if (previewStartedDuringStartup) remember(selectedId) { ArtifactPreviewBackFocus() }
        else null
    val currentPreview =
        if (model != null && selectedId != null) {
            remember(model, selectedId) { model.observePreview(selectedId) }
                .collectAsStateWithLifecycle()
                .value
        } else null
    val previewRecovery = startupRecovery.takeIf {
        selectedId != null && currentPreview?.hasReadResult != true
    }
    val startupPreviewLoading =
        if (
            previewStartedDuringStartup &&
                previewRecovery == null &&
                currentPreview?.problem == null
        ) {
            key(selectedId) {
                rememberContentPresentationSkeleton(
                    currentPreview?.readStartedAt,
                    preparing = model == null,
                )
            }
        } else null
    val gallery = model?.previewVisit?.takeIf { it.initialLink == selectedId }

    LaunchedWhenInteractive(model, selectedId, gallery) {
        if (gallery == null) model?.select(selectedId)
    }

    if (selectedId != null) {
        val openingFallback = model == null || saveLauncher == null || previewRecovery != null
        Column(
            modifier.fillMaxSize().let {
                if (openingFullViewport && openingFallback) {
                    it.background(MaterialTheme.colorScheme.surface)
                } else it
            },
        ) {
            val backLabel =
                if (!fromAllSearch) R.string.artifact_return_list
                else R.string.chat_search_close_artifact_preview
            val openingFilter =
                retainLivePageContent(
                    LocalDestinationInteractive.current,
                    gallery?.query?.filter
                        ?: page.catalogOpening?.query?.filter
                        ?: ArtifactFilter.All,
                )
            val scopeTitle =
                stringResource(
                    when {
                        fromAllSearch -> R.string.chat_search_preview_scope
                        openingFilter == ArtifactFilter.All -> R.string.artifact_title
                        else -> openingFilter.label()
                    },
                )
            if (model != null && saveLauncher != null && previewRecovery == null) {
                ArtifactSelectionPreview(
                    model,
                    page,
                    selectedId,
                    wide,
                    saveLauncher,
                    onBack = onBack,
                    backLabel = backLabel,
                    threads = threads,
                    onSource = onSource,
                    scopeTitle = scopeTitle,
                    startupLoading = startupPreviewLoading,
                    startupBackFocus = startupBackFocus,
                    openingMode = openingMode,
                    chatReturn = chatReturn,
                )
            } else {
                ImageViewerToolbar(
                    backLabel,
                    onBack,
                    wide,
                    expanded = false,
                    onExpand = null,
                    saveEnabled = false,
                    onSave = null,
                    onShare = null,
                    onSource = null,
                    links = null,
                    scopeTitle = scopeTitle,
                    imageActions = openingMode == ArtifactPreviewMode.Image,
                    wideDetailInset = !openingFullViewport,
                    startupBackFocus = startupBackFocus,
                )
                if (previewRecovery != null) {
                    if (!wide) Box(Modifier.padding(horizontal = 16.dp)) { previewRecovery() }
                } else {
                    when (openingMode) {
                        ArtifactPreviewMode.Image ->
                            ArtifactImageStartupPlaceholder(
                                startupPreviewLoading == true,
                                Modifier.weight(1f).fillMaxSize(),
                            )
                        ArtifactPreviewMode.Video ->
                            ArtifactVideoStartupPlaceholder(
                                startupPreviewLoading == true,
                                Modifier.weight(1f).fillMaxSize(),
                            )
                        ArtifactPreviewMode.Pdf ->
                            ArtifactPdfStartupPlaceholder(
                                startupPreviewLoading == true,
                                Modifier.weight(1f).fillMaxSize(),
                            )
                        ArtifactPreviewMode.Presentation ->
                            ArtifactPresentationStartupPlaceholder(
                                startupPreviewLoading == true,
                                Modifier.weight(1f).fillMaxSize(),
                            )
                        ArtifactPreviewMode.Standard ->
                            ArtifactPreview(
                                source = ViewerMediaSource.Remote(preview = null, model = null),
                                position = rememberScrollState(),
                                wide = wide,
                                sourceChat = null,
                                restoreSourceFocus = false,
                                onSourceFocusRestored = {},
                                onSource = {},
                                chrome = ViewerPageChrome(startupLoading = startupPreviewLoading),
                                onBrowserLaunchFailure = null,
                            )
                    }
                }
            }
        }
    } else if (wide) {
        WorkspaceDetailEmptyPlaceholder(R.string.artifact_select_prompt, modifier)
    }
}

/** Register with the route so a document result can arrive after a preview closes. */
@Composable
internal fun rememberArtifactSaveLauncher(
    model: ArtifactCatalogModel,
    page: ArtifactPageState,
): ActivityResultLauncher<Intent> {
    val context = LocalContext.current
    return rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        result ->
        val id = page.pickerArtifactId ?: return@rememberLauncherForActivityResult
        page.pickerArtifactId = null
        val destination = extractDocumentResultUri(result)
        if (destination != null) {
            model.save(id) {
                context.contentResolver.openDocumentOutputStream(destination)
                    ?: throw IOException("Document provider did not open its destination")
            }
        } else {
            model.clearSaveConfirmation()
        }
    }
}

@Composable
internal fun ArtifactSelectionPreview(
    model: ArtifactCatalogModel,
    page: ArtifactPageState,
    selectedId: String,
    wide: Boolean,
    saveLauncher: ActivityResultLauncher<Intent>,
    onBack: () -> Unit,
    @StringRes backLabel: Int,
    threads: List<ConfirmedChat> = emptyList(),
    onSource: ((ArtifactChatSourceRequest) -> Unit)? = null,
    scopeTitle: String? = null,
    startupLoading: Boolean? = null,
    startupBackFocus: ArtifactPreviewBackFocus? = null,
    openingMode: ArtifactPreviewMode = ArtifactPreviewMode.Standard,
    chatReturn: ArtifactChatReturnChannel? = null,
) {
    // Back clears the shared selection before the outgoing preview finishes drawing.
    val interactive = LocalDestinationInteractive.current
    val gallery =
        retainLivePageContent(interactive, model.previewVisit)?.takeIf {
            it.initialLink == selectedId
        }
    if (gallery != null) {
        key(gallery) {
            ArtifactPreviewSequence(
                model = model,
                visit = gallery,
                wide = wide,
                onBack = onBack,
                backLabel = backLabel,
                page = page,
                saveLauncher = saveLauncher,
                threads = threads,
                onSource = onSource,
                scopeTitle = scopeTitle,
                chatReturn = chatReturn,
            )
        }
        return
    }
    key(selectedId) {
        val visit =
            remember(selectedId) {
                ArtifactPreviewVisit(
                    threadId = null,
                    entries = listOf(ArtifactPreviewEntry(selectedId, "")),
                    start = 0,
                )
            }
        ArtifactPreviewSequence(
            model = model,
            visit = visit,
            wide = wide,
            onBack = onBack,
            backLabel = backLabel,
            page = page,
            saveLauncher = saveLauncher,
            threads = threads,
            onSource = onSource,
            scopeTitle = scopeTitle,
            chatReturn = chatReturn,
            standalone =
                StandalonePreviewOptions(
                    fallbackMode = openingMode,
                    startupLoading = startupLoading,
                    startupBackFocus = startupBackFocus,
                ),
        )
    }
}

internal fun resolveArtifactPreviewMode(
    preview: ArtifactPreviewState?,
    fallbackMode: ArtifactPreviewMode,
): ArtifactPreviewMode =
    when {
        preview == null -> fallbackMode
        preview.isImage -> ArtifactPreviewMode.Image
        preview.isVideo -> ArtifactPreviewMode.Video
        preview.isPdf -> ArtifactPreviewMode.Pdf
        preview.isHosted -> ArtifactPreviewMode.Presentation
        preview.item == null -> fallbackMode
        else -> ArtifactPreviewMode.Standard
    }

@Composable
internal fun artifactPreviewDescription(
    explicitDescription: String,
    preview: ArtifactPreviewState?,
    mode: ArtifactPreviewMode,
    fallbackKind: ArtifactKind? = null,
): String {
    if (explicitDescription.isNotBlank()) return explicitDescription
    val title = preview?.item?.title?.takeIf { it.isNotBlank() }
    if (title != null) return title
    val kind = preview?.item?.kind ?: fallbackKind
    return stringResource(
        when (mode) {
            ArtifactPreviewMode.Image -> R.string.artifact_image
            ArtifactPreviewMode.Video ->
                if (kind == ArtifactKind.Avatar) R.string.artifact_avatar
                else R.string.artifact_video
            ArtifactPreviewMode.Pdf -> R.string.artifact_pdf
            ArtifactPreviewMode.Presentation -> R.string.artifact_presentation
            ArtifactPreviewMode.Standard -> R.string.artifact_file
        },
    )
}

@Composable
internal fun ArtifactPreviewViewportBody(
    mode: ArtifactPreviewMode,
    source: ViewerMediaSource,
    description: String?,
    modifier: Modifier,
    active: Boolean,
    animationScale: Float,
    pagingFocus: ViewerPagingFocus = ViewerPagingFocus(),
    chrome: ViewerPageChrome = ViewerPageChrome(),
    zoom: ZoomState? = null,
    imageViewer: ArtifactImageViewerState? = null,
    paging: Boolean = false,
    autoPlay: Boolean = false,
    mediaState: ArtifactPreviewMediaState? = null,
    webScrollPosition: MutableIntState? = null,
    onPdfLockPagingChanged: (Boolean) -> Unit = {},
) {
    when (mode) {
        ArtifactPreviewMode.Image -> {
            val resolvedZoom = if (active) zoom ?: rememberZoomState() else null
            val resolvedViewer = resolvedZoom?.let {
                imageViewer ?: rememberArtifactImageViewerState(it.zoomable::viewpoint)
            }
            ImageViewerPage(
                source = source,
                description = description,
                zoom = resolvedZoom,
                viewer = resolvedViewer,
                modifier = modifier,
                animationScale = animationScale,
                pagingFocus = pagingFocus,
                chrome = chrome,
            )
        }
        ArtifactPreviewMode.Video -> {
            val opened = mediaState?.opened ?: rememberArtifactMediaOpened()
            val position = mediaState?.position ?: rememberArtifactMediaPosition()
            VideoViewerPage(
                source = source,
                description = description,
                modifier = modifier,
                active = active,
                paging = paging,
                autoPlay = autoPlay,
                animationScale = animationScale,
                pagingFocus = pagingFocus,
                chrome = chrome,
                playerOpened = opened,
                playbackPosition = position,
            )
        }
        ArtifactPreviewMode.Pdf -> {
            PdfViewerPage(
                source = source,
                description = description,
                modifier = modifier,
                active = active,
                animationScale = animationScale,
                pagingFocus = pagingFocus,
                chrome = chrome,
                onLockPagingChanged = onPdfLockPagingChanged,
            )
        }
        ArtifactPreviewMode.Presentation -> {
            val scrollPosition = webScrollPosition ?: rememberArtifactWebScroll()
            PresentationViewerPage(
                preview = source.preview,
                description = description,
                modifier = modifier,
                active = active,
                animationScale = animationScale,
                pagingFocus = pagingFocus,
                chrome = chrome,
                scrollPosition = scrollPosition,
            )
        }
        ArtifactPreviewMode.Standard -> Unit
    }
}

/** Keep the same Back target when a restored preview replaces its toolbar. */
internal class ArtifactPreviewBackFocus {
    var isFocused = false
        private set

    @Composable
    fun Modifier.restoreOnMount(): Modifier {
        // Capture the outgoing button's focus before its Compose node detaches.
        var restore by remember { mutableStateOf(isFocused) }
        val latestInteractive by rememberUpdatedState(LocalDestinationInteractive.current)
        val requester = remember { FocusRequester() }
        LaunchedWhenInteractive(requester) {
            if (restore) {
                restore = false
                requester.requestFocus()
            }
        }
        return focusRequester(requester).onFocusChanged {
            if (latestInteractive) isFocused = it.isFocused
        }
    }
}

internal data class ArtifactExportControls(
    val enabled: Boolean,
    val sharing: Boolean,
    val snackbar: SnackbarHostState,
    val result: ArtifactSaveResult?,
    val save: (ArtifactSave) -> Unit,
    val share: (() -> Unit)?,
    val onLinkCopyFeedback: (CopyFeedbackNotice) -> Unit,
    val onBrowserLaunchFailure: () -> Unit,
    val leavePreview: () -> Unit,
)

@Composable
internal fun rememberArtifactExportControls(
    model: ArtifactCatalogModel,
    page: ArtifactPageState,
    id: String,
    saveLauncher: ActivityResultLauncher<Intent>,
    shareableOriginal: ArtifactSave?,
): ArtifactExportControls =
    key(id) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val snackbar = remember { SnackbarHostState() }
        val actionFailures = remember { mutableStateListOf<FeedbackReceipt<Int>>() }
        var copyResult by remember { mutableStateOf<FeedbackReceipt<Int>?>(null) }
        var sharing by remember { mutableStateOf(false) }
        var launchFailed by remember { mutableStateOf(false) }
        val activeSaveResult by model.saveResult.collectAsStateWithLifecycle()
        val saveResult = activeSaveResult?.takeIf { it.first == id }
        val saving = activeSaveResult?.second == ArtifactSaveResult.Saving
        val effectiveSaveResult = if (launchFailed) id to ArtifactSaveResult.Failed else saveResult

        ArtifactExportFeedback(
            snackbar = snackbar,
            failure = actionFailures.firstOrNull(),
            dismissFailure = { actionFailures.remove(it) },
            saveResult = effectiveSaveResult,
            dismissSaved = model::dismissSaveSuccess,
            copyResult = copyResult,
            dismissCopied = { if (copyResult === it) copyResult = null },
        )

        fun reportFailure(@StringRes message: Int) {
            copyResult = null
            model.saveResult.value
                ?.takeIf { it.first == id && it.second == ArtifactSaveResult.Saved }
                ?.let(model::dismissSaveSuccess)
            actionFailures.add(FeedbackReceipt(message))
        }

        fun isBusyNow(): Boolean =
            model.saveResult.value?.second == ArtifactSaveResult.Saving ||
                sharing ||
                page.pickerArtifactId != null

        val share: (() -> Unit)? = shareableOriginal?.let { file ->
            {
                if (!isBusyNow()) {
                    model.clearSaveConfirmation()
                    launchFailed = false
                    sharing = true
                    scope.launch {
                        val outcome =
                            try {
                                shareArtifactOriginal(context, model, id, file)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                ArtifactSaveResult.Failed
                            } finally {
                                sharing = false
                            }
                        outcome.toShareFailureMessageRes()?.let(::reportFailure)
                    }
                }
            }
        }
        ArtifactExportControls(
            enabled = !saving && !sharing && page.pickerArtifactId == null,
            sharing = sharing,
            snackbar = snackbar,
            result = effectiveSaveResult?.second,
            save = { file ->
                if (!isBusyNow()) {
                    model.clearSaveConfirmation()
                    launchFailed = false
                    page.pickerArtifactId = id
                    model.expectSaveConfirmation(id)
                    if (!launchDocumentPicker(saveLauncher, file.filename, file.contentType)) {
                        page.pickerArtifactId = null
                        model.clearSaveConfirmation()
                        launchFailed = true
                    }
                }
            },
            share = share,
            onLinkCopyFeedback = { notice ->
                if (notice.isError) reportFailure(notice.message)
                else copyResult = FeedbackReceipt(notice.message)
            },
            onBrowserLaunchFailure = { reportFailure(R.string.browser_unavailable) },
            leavePreview = {
                model.clearSaveConfirmation()
                launchFailed = false
                scope.coroutineContext.cancelChildren()
                actionFailures.clear()
                copyResult = null
            },
        )
    }
