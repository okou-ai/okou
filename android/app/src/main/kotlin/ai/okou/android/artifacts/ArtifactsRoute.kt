package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.FeedbackReceipt
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.WorkspaceDetailEmptyPlaceholder
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationLink
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.retainLivePageContent
import ai.okou.android.state.ArtifactImageViewerState
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.rememberArtifactImageViewerState
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberArtifactWebScroll
import ai.okou.android.state.rememberImageViewerExpanded
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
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
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.panpf.zoomimage.compose.ZoomState
import com.github.panpf.zoomimage.compose.rememberZoomState
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import okhttp3.HttpUrl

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
                                preview = null,
                                position = rememberScrollState(),
                                wide = wide,
                                source = null,
                                restoreSourceFocus = false,
                                onSourceFocusRestored = {},
                                onSource = {},
                                saveResult = null,
                                sharing = false,
                                shareSnackbar = null,
                                onBrowserLaunchFailure = null,
                                startupLoading = startupPreviewLoading,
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
        val destination = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && destination?.scheme == "content") {
            model.save(id) {
                context.contentResolver.openOutputStream(destination, "wt")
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
                model,
                gallery,
                wide,
                onBack,
                backLabel,
                page,
                saveLauncher,
                threads,
                onSource,
                scopeTitle,
                chatReturn = chatReturn,
            )
        }
        return
    }
    key(selectedId) {
        val id = selectedId
        ArtifactDocumentHost(model, wide) {
            val contentInteractive = LocalDestinationInteractive.current
            val restoreSourceFocus = page.restoreSourceArtifactId == id
            val preview =
                remember(model, id) { model.observePreview(id) }.collectAsStateWithLifecycle().value
            val original = preview?.access?.save.takeUnless { preview?.problem.isImageUnavailable }
            val imagePreview = preview ?: ArtifactPreviewState(id, null)
            val export =
                rememberArtifactExportControls(
                    model,
                    page,
                    id,
                    saveLauncher,
                    original,
                )
            val previewMarkdownRevision =
                (preview?.content as? ArtifactContent.Text)?.markdown?.revision
            val previewHasContent = preview?.content != null
            val previewUnavailable = preview?.content == null && preview?.problem != null
            LaunchedEffect(
                chatReturn,
                id,
                previewMarkdownRevision,
                previewHasContent,
                previewUnavailable,
            ) {
                chatReturn?.reconcile(
                    id,
                    previewMarkdownRevision,
                    previewHasContent,
                    previewUnavailable,
                )
            }
            LaunchedWhenInteractive(chatReturn, id) { chatReturn?.onArtifactSelected(id) }
            val unavailableChat =
                chatReturn?.pending?.takeIf {
                    it.chatUnavailable &&
                        it.artifactId == id &&
                        !it.isStale(
                            previewMarkdownRevision,
                            previewHasContent,
                            previewUnavailable,
                        )
                }
            LaunchedWhenInteractive(unavailableChat) {
                if (unavailableChat != null) {
                    export.onLinkCopyFeedback(
                        CopyFeedbackNotice(R.string.conversation_link_unavailable, isError = true),
                    )
                    chatReturn?.consumeUnavailable(id)
                }
            }
            val source =
                preview
                    ?.info
                    ?.sourceChatId
                    ?.takeIf {
                        onSource != null &&
                            (preview.isHosted || !preview.problem.isImageUnavailable)
                    }
                    ?.let { sourceId ->
                        threads.firstOrNull { it.id == sourceId && it.hidden != true }
                    }
            val openSource: (ConfirmedChat) -> Unit = {
                export.leavePreview()
                page.restoreSourceArtifactId = id
                model.clearDocumentReturn()
                onSource?.invoke(
                    ArtifactChatSourceRequest(
                        ConversationLink.Chat(it.id, null),
                        ArtifactDocumentChatOrigin(id),
                    ),
                )
            }
            val finishSourceReturn: () -> Unit = {
                if (page.restoreSourceArtifactId == id) page.restoreSourceArtifactId = null
                chatReturn?.clearSourceChat(id)
            }
            ArtifactLinkControls(
                id,
                preview?.linkSource.takeUnless { preview?.problem.isImageUnavailable },
                preview?.item?.title.orEmpty(),
                model,
                export.onLinkCopyFeedback,
            ) { links ->
                val expanded = rememberImageViewerExpanded()
                val mode = resolveArtifactPreviewMode(imagePreview, openingMode)
                val markdown =
                    if (mode == ArtifactPreviewMode.Standard) {
                        (preview?.content as? ArtifactContent.Text)?.markdown
                    } else null
                if (contentInteractive && markdown?.hasInlineMedia == true) {
                    LifecycleResumeEffect(model, id) {
                        model.inlineImages.revisit(artifactDocumentImageScope(id))
                        onPauseOrDispose {}
                    }
                }
                val documentActions =
                    if (markdown != null)
                        rememberDocumentActions(
                            model = model,
                            id = id,
                            revision = markdown.revision,
                            expanded = expanded.value,
                            export = export,
                            threads = threads,
                            onSource = onSource,
                            active = true,
                            chatReturn = chatReturn,
                        )
                    else null
                ArtifactStandalonePreviewSurface(
                    preview = preview,
                    viewportPreview = imagePreview,
                    mode = mode,
                    wide = wide,
                    backLabel = backLabel,
                    onBack = onBack,
                    saveEnabled = export.enabled,
                    onSave = original?.let { { export.save(it) } },
                    saveResult = export.result,
                    onShare = export.share,
                    sharing = export.sharing,
                    shareSnackbar = export.snackbar,
                    links = links,
                    source = source,
                    onSource = openSource,
                    restoreSourceFocus = restoreSourceFocus,
                    onSourceFocusRestored = finishSourceReturn,
                    onBrowserLaunchFailure = export.onBrowserLaunchFailure,
                    scopeTitle = scopeTitle,
                    expandedState = expanded,
                    model = model,
                    documentActions = documentActions,
                    startupLoading = startupLoading,
                    startupBackFocus = startupBackFocus,
                    onRenewMediaAccess = { model.renewMediaAccess(id) },
                )
            }
        }
    }
}

@Composable
internal fun ArtifactStandalonePreviewSurface(
    preview: ArtifactPreviewState?,
    viewportPreview: ArtifactPreviewState,
    mode: ArtifactPreviewMode,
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
    source: ConfirmedChat?,
    onSource: ((ConfirmedChat) -> Unit)?,
    restoreSourceFocus: Boolean,
    onSourceFocusRestored: () -> Unit,
    onBrowserLaunchFailure: (() -> Unit)?,
    scopeTitle: String?,
    expandedState: MutableState<Boolean> = rememberImageViewerExpanded(),
    model: ArtifactCatalogModel? = null,
    documentActions: ArtifactDocumentActions? = null,
    startupLoading: Boolean? = null,
    startupBackFocus: ArtifactPreviewBackFocus? = null,
    onRenewMediaAccess: (suspend () -> HttpUrl?)? = null,
) {
    var expanded by expandedState
    val context = LocalContext.current
    val animationScale = rememberSystemAnimationScale()
    val toolbarSource =
        if (mode.isFullViewport) {
            source?.let { chat -> onSource?.let { open -> { open(chat) } } }
        } else null
    val presentationBrowserUrl =
        viewportPreview.info?.browserUrl.takeIf {
            mode == ArtifactPreviewMode.Presentation && !viewportPreview.problem.isImageUnavailable
        }
    val browserFocus =
        rememberArtifactBrowserFocusController(
            enabled = mode == ArtifactPreviewMode.Presentation,
            hasBrowserUrl = presentationBrowserUrl != null,
        )
    val onOpenInBrowser = presentationBrowserUrl?.let { url ->
        { browserFocus.launch(context, url, onBrowserLaunchFailure) }
    }
    val toolbarSave = if (mode == ArtifactPreviewMode.Presentation) null else onSave
    val toolbarShare = if (mode == ArtifactPreviewMode.Presentation) null else onShare
    val hasToolbarActions =
        toolbarSave != null || toolbarSource != null || links != null || onOpenInBrowser != null
    val actionsAvailable by rememberUpdatedState(hasToolbarActions)
    val restoreToolbarFocus =
        (restoreSourceFocus && mode.isFullViewport) ||
            browserFocus.shouldRestoreActionFocus(hasToolbarActions)
    val restoreViewportForSource =
        restoreSourceFocus &&
            mode.isFullViewport &&
            viewportPreview.hasReadResult &&
            !hasToolbarActions
    val restoreViewportForBrowser =
        browserFocus.shouldFallbackFocus(
            eligible = mode == ArtifactPreviewMode.Presentation,
            hasAction = hasToolbarActions,
            readSettled = viewportPreview.hasReadResult,
            unavailable = viewportPreview.problem.isImageUnavailable,
        )
    val onViewportFocusRestored: (() -> Unit)? =
        if (!restoreViewportForSource && !restoreViewportForBrowser) null
        else {
            {
                if (restoreViewportForSource) onSourceFocusRestored()
                if (restoreViewportForBrowser) browserFocus.onFallbackFocusRestored()
            }
        }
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
                saveEnabled = mode != ArtifactPreviewMode.Presentation && saveEnabled,
                onSave = toolbarSave,
                onShare = toolbarShare,
                onSource = toolbarSource,
                links = links,
                restoreSourceFocus = restoreToolbarFocus,
                onSourceFocusRestored = {
                    if (restoreSourceFocus && mode.isFullViewport) onSourceFocusRestored()
                    browserFocus.onActionFocusRestored()
                },
                scopeTitle = scopeTitle,
                imageActions = mode == ArtifactPreviewMode.Image,
                wideDetailInset = !mode.isFullViewport,
                startupBackFocus = startupBackFocus,
                onOpenInBrowser = onOpenInBrowser,
                onActionsFocusChanged = { focused ->
                    if (mode == ArtifactPreviewMode.Presentation) {
                        browserFocus.onActionFocusChanged(focused, actionsAvailable)
                    }
                },
            )
        },
    ) { modifier ->
        if (mode == ArtifactPreviewMode.Standard) {
            val position = rememberScrollState()
            val mediaOpened = rememberArtifactMediaOpened()
            val mediaPosition = rememberArtifactMediaPosition()
            val mediaState =
                remember(mediaOpened, mediaPosition) {
                    ArtifactPreviewMediaState(mediaOpened, mediaPosition)
                }
            ArtifactPreview(
                preview,
                position,
                wide && !expanded,
                source,
                restoreSourceFocus = restoreSourceFocus,
                onSourceFocusRestored = onSourceFocusRestored,
                onSource = onSource ?: {},
                saveResult = saveResult,
                sharing = sharing,
                shareSnackbar = shareSnackbar,
                onBrowserLaunchFailure = onBrowserLaunchFailure,
                modifier = modifier,
                documentActions = documentActions,
                startupLoading = startupLoading,
                mediaState = mediaState,
                onRenewMediaAccess = onRenewMediaAccess,
            )
        } else {
            ArtifactPreviewViewportBody(
                mode = mode,
                preview = viewportPreview,
                model = model,
                description = viewportPreview.item?.title,
                modifier = modifier,
                active = true,
                animationScale = animationScale,
                preserveEntryFocus = {
                    restoreSourceFocus ||
                        browserFocus.restoreBrowserFocus ||
                        startupBackFocus?.isFocused == true
                },
                onViewportFocusRestored = onViewportFocusRestored,
                saveResult = saveResult,
                shareSnackbar = shareSnackbar,
                sharing = sharing,
                startupLoading = startupLoading,
                onRenewMediaAccess = onRenewMediaAccess,
            )
        }
    }
}

internal fun resolveArtifactPreviewMode(
    preview: ArtifactPreviewState,
    fallbackMode: ArtifactPreviewMode,
): ArtifactPreviewMode =
    when {
        preview.isImage || isChatAttachmentImage(preview.id) -> ArtifactPreviewMode.Image
        preview.isVideo || isChatAttachmentVideo(preview.id) -> ArtifactPreviewMode.Video
        preview.isPdf || isChatAttachmentPdf(preview.id) -> ArtifactPreviewMode.Pdf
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
    preview: ArtifactPreviewState?,
    model: ArtifactCatalogModel?,
    description: String?,
    modifier: Modifier,
    active: Boolean,
    animationScale: Float,
    preserveEntryFocus: () -> Boolean,
    onViewportFocusRestored: (() -> Unit)?,
    saveResult: ArtifactSaveResult?,
    shareSnackbar: SnackbarHostState?,
    sharing: Boolean,
    zoom: ZoomState? = null,
    imageViewer: ArtifactImageViewerState? = null,
    paging: Boolean = false,
    autoPlay: Boolean = false,
    localFile: File? = null,
    thumbnail: Bitmap? = null,
    pagingActions: List<CustomAccessibilityAction> = emptyList(),
    focusForPaging: Boolean = false,
    startupLoading: Boolean? = null,
    mediaState: ArtifactPreviewMediaState? = null,
    webScrollPosition: MutableIntState? = null,
    onRenewMediaAccess: (suspend () -> HttpUrl?)? = null,
    onLocalPdfFailed: () -> Unit = {},
    onPdfLockPagingChanged: (Boolean) -> Unit = {},
) {
    val localState = localFile?.let(LocalFileState::Ready)
    when (mode) {
        ArtifactPreviewMode.Image -> {
            val resolvedZoom = if (active) zoom ?: rememberZoomState() else null
            val resolvedViewer = resolvedZoom?.let {
                imageViewer ?: rememberArtifactImageViewerState(it.zoomable::viewpoint)
            }
            ImageViewerPage(
                preview = preview,
                model = model,
                description = description,
                zoom = resolvedZoom,
                viewer = resolvedViewer,
                modifier = modifier,
                animationScale = animationScale,
                localFile = localState,
                thumbnail = thumbnail,
                pagingActions = pagingActions,
                focusForPaging = focusForPaging,
                preserveEntryFocus = preserveEntryFocus,
                onViewportFocusRestored = onViewportFocusRestored,
                saveResult = saveResult,
                shareSnackbar = shareSnackbar,
                sharing = sharing,
                startupLoading = startupLoading,
            )
        }
        ArtifactPreviewMode.Video -> {
            val opened = mediaState?.opened ?: rememberArtifactMediaOpened()
            val position = mediaState?.position ?: rememberArtifactMediaPosition()
            VideoViewerPage(
                preview = preview,
                model = requireNotNull(model),
                description = description,
                modifier = modifier,
                active = active,
                paging = paging,
                autoPlay = autoPlay,
                animationScale = animationScale,
                localFile = localState,
                thumbnail = thumbnail,
                pagingActions = pagingActions,
                focusForPaging = focusForPaging,
                preserveEntryFocus = preserveEntryFocus,
                onViewportFocusRestored = onViewportFocusRestored,
                saveResult = saveResult,
                shareSnackbar = shareSnackbar,
                sharing = sharing,
                startupLoading = startupLoading,
                playerOpened = opened,
                playbackPosition = position,
                onRenewMediaAccess = onRenewMediaAccess,
            )
        }
        ArtifactPreviewMode.Pdf -> {
            PdfViewerPage(
                preview = preview,
                model = requireNotNull(model),
                description = description,
                modifier = modifier,
                active = active,
                animationScale = animationScale,
                localFile = localState,
                pagingActions = pagingActions,
                focusForPaging = focusForPaging,
                preserveEntryFocus = preserveEntryFocus,
                onViewportFocusRestored = onViewportFocusRestored,
                saveResult = saveResult,
                shareSnackbar = shareSnackbar,
                sharing = sharing,
                startupLoading = startupLoading,
                onLocalFileFailed = onLocalPdfFailed,
                onLockPagingChanged = onPdfLockPagingChanged,
            )
        }
        ArtifactPreviewMode.Presentation -> {
            val scrollPosition = webScrollPosition ?: rememberArtifactWebScroll()
            PresentationViewerPage(
                preview = preview,
                description = description,
                modifier = modifier,
                active = active,
                animationScale = animationScale,
                pagingActions = pagingActions,
                focusForPaging = focusForPaging,
                preserveEntryFocus = preserveEntryFocus,
                onViewportFocusRestored = onViewportFocusRestored,
                shareSnackbar = shareSnackbar,
                startupLoading = startupLoading,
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
        var sharing by remember { mutableStateOf(false) }
        var pickerFailed by remember { mutableStateOf(false) }
        val actionFailures = remember { mutableStateListOf<FeedbackReceipt<Int>>() }
        var copyResult by remember { mutableStateOf<FeedbackReceipt<Int>?>(null) }
        val activeSaveResult by model.saveResult.collectAsStateWithLifecycle()
        val saveResult = activeSaveResult?.takeIf { it.first == id }
        val saving = activeSaveResult?.second == ArtifactSaveResult.Saving
        ArtifactExportFeedback(
            snackbar,
            actionFailures.firstOrNull(),
            dismissFailure = { actionFailures.remove(it) },
            saveResult = saveResult,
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
        fun beginExport(): Boolean {
            val savingNow = model.saveResult.value?.second == ArtifactSaveResult.Saving
            if (sharing || page.pickerArtifactId != null || savingNow) return false
            model.clearSaveConfirmation()
            return true
        }
        val share: (() -> Unit)? = shareableOriginal?.let { file ->
            {
                if (beginExport()) {
                    sharing = true
                    scope.launch {
                        val result =
                            try {
                                shareArtifactOriginal(context, model, id, file)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                ArtifactSaveResult.Failed
                            } finally {
                                sharing = false
                            }
                        val message =
                            when (result) {
                                ArtifactSaveResult.Denied -> R.string.artifact_share_denied
                                ArtifactSaveResult.Failed -> R.string.artifact_share_failed
                                else -> null
                            }
                        if (message != null) {
                            reportFailure(message)
                        }
                    }
                }
            }
        }
        ArtifactExportControls(
            enabled = !saving && page.pickerArtifactId == null && !sharing,
            sharing = sharing,
            snackbar = snackbar,
            result = if (pickerFailed) ArtifactSaveResult.Failed else saveResult?.second,
            save = { file ->
                if (beginExport()) {
                    page.pickerArtifactId = id
                    pickerFailed = false
                    model.expectSaveConfirmation(id)
                    try {
                        saveLauncher.launch(
                            Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type =
                                    file.contentType.substringBefore(';').takeIf { '/' in it }
                                        ?: "application/octet-stream"
                                putExtra(Intent.EXTRA_TITLE, file.filename)
                            },
                        )
                    } catch (_: ActivityNotFoundException) {
                        page.pickerArtifactId = null
                        pickerFailed = true
                        model.clearSaveConfirmation()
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
                scope.coroutineContext.cancelChildren()
                actionFailures.clear()
                copyResult = null
            },
        )
    }
