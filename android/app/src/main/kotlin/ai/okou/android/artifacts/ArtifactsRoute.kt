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
import ai.okou.android.retainLivePageContent
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberImageViewerExpanded
import android.app.Activity
import android.content.ActivityNotFoundException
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
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

@Composable
internal fun ArtifactVisibilityLifecycle(model: ArtifactCatalogModel?) {
    if (model == null) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, model) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) model.pause()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> model.resume()
                Lifecycle.Event.ON_STOP -> model.pause()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            model.pause()
        }
    }
}

@Composable
internal fun ArtifactDetailPane(
    model: ArtifactCatalogModel?,
    page: ArtifactPageState,
    selectedId: String?,
    fromAllSearch: Boolean,
    openingIsImage: Boolean,
    openingIsVideo: Boolean,
    wide: Boolean,
    saveLauncher: ActivityResultLauncher<Intent>?,
    threads: List<ConfirmedChat>,
    onBack: () -> Unit,
    onSource: (ConversationLink.Chat) -> Unit,
    modifier: Modifier = Modifier,
    openingIsPdf: Boolean = false,
    openingIsPresentation: Boolean = false,
    startupRecovery: (@Composable () -> Unit)? = null,
) {
    val openingFullScreenMedia = openingIsImage || openingIsVideo || openingIsPdf
    val openingFullViewport = openingFullScreenMedia || openingIsPresentation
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
                    openingIsImage = openingIsImage,
                    openingIsVideo = openingIsVideo,
                    openingIsPdf = openingIsPdf,
                    openingIsPresentation = openingIsPresentation,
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
                    imageActions = openingIsImage,
                    wideDetailInset = !openingFullViewport,
                    startupBackFocus = startupBackFocus,
                )
                if (previewRecovery != null) {
                    if (!wide) Box(Modifier.padding(horizontal = 16.dp)) { previewRecovery() }
                } else if (openingIsImage) {
                    ArtifactImageStartupPlaceholder(
                        startupPreviewLoading == true,
                        Modifier.weight(1f).fillMaxSize(),
                    )
                } else if (openingIsVideo) {
                    ArtifactVideoStartupPlaceholder(
                        startupPreviewLoading == true,
                        Modifier.weight(1f).fillMaxSize(),
                    )
                } else if (openingIsPdf) {
                    ArtifactPdfStartupPlaceholder(
                        startupPreviewLoading == true,
                        Modifier.weight(1f).fillMaxSize(),
                    )
                } else if (openingIsPresentation) {
                    ArtifactPresentationStartupPlaceholder(
                        startupPreviewLoading == true,
                        Modifier.weight(1f).fillMaxSize(),
                    )
                } else {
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
    onSource: ((ConversationLink.Chat) -> Unit)? = null,
    scopeTitle: String? = null,
    startupLoading: Boolean? = null,
    startupBackFocus: ArtifactPreviewBackFocus? = null,
    openingIsImage: Boolean = false,
    openingIsVideo: Boolean = false,
    openingIsPdf: Boolean = false,
    openingIsPresentation: Boolean = false,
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
            val unavailableChat =
                model.documentReturn?.takeIf { it.chatUnavailable && it.artifactId == id }
            LaunchedWhenInteractive(unavailableChat) {
                if (unavailableChat != null) {
                    export.onLinkCopyFeedback(
                        CopyFeedbackNotice(R.string.conversation_link_unavailable, isError = true),
                    )
                    model.consumeDocumentChatUnavailable(id)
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
                model.openDocumentSourceChat(id)
                onSource?.invoke(ConversationLink.Chat(it.id, null))
            }
            val finishSourceReturn: () -> Unit = {
                if (page.restoreSourceArtifactId == id) page.restoreSourceArtifactId = null
                model.clearDocumentSourceChat(id)
            }
            ArtifactLinkControls(
                id,
                preview?.linkSource.takeUnless { preview?.problem.isImageUnavailable },
                preview?.item?.title.orEmpty(),
                model,
                export.onLinkCopyFeedback,
            ) { links ->
                if (
                    imagePreview.isImage ||
                        isChatAttachmentImage(id) ||
                        (preview?.item == null && openingIsImage)
                ) {
                    ArtifactImageViewer(
                        preview = imagePreview,
                        model = model,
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
                        onSource = source?.let { { openSource(it) } },
                        restoreSourceFocus = restoreSourceFocus,
                        onSourceFocusRestored = finishSourceReturn,
                        scopeTitle = scopeTitle,
                        startupLoading = startupLoading,
                        startupBackFocus = startupBackFocus,
                    )
                } else if (
                    imagePreview.isVideo ||
                        isChatAttachmentVideo(id) ||
                        (preview?.item == null && openingIsVideo)
                ) {
                    ArtifactVideoViewer(
                        preview = imagePreview,
                        model = model,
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
                        onSource = source?.let { { openSource(it) } },
                        restoreSourceFocus = restoreSourceFocus,
                        onSourceFocusRestored = finishSourceReturn,
                        scopeTitle = scopeTitle,
                        startupLoading = startupLoading,
                        startupBackFocus = startupBackFocus,
                        onRenewMediaAccess = { model.renewMediaAccess(id) },
                    )
                } else if (
                    imagePreview.isPdf ||
                        isChatAttachmentPdf(id) ||
                        (preview?.item == null && openingIsPdf)
                ) {
                    ArtifactPdfViewer(
                        preview = imagePreview,
                        model = model,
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
                        onSource = source?.let { { openSource(it) } },
                        restoreSourceFocus = restoreSourceFocus,
                        onSourceFocusRestored = finishSourceReturn,
                        scopeTitle = scopeTitle,
                        startupLoading = startupLoading,
                        startupBackFocus = startupBackFocus,
                    )
                } else if (
                    imagePreview.isHosted || (preview?.item == null && openingIsPresentation)
                ) {
                    ArtifactPresentationViewer(
                        preview = imagePreview,
                        wide = wide,
                        backLabel = backLabel,
                        onBack = onBack,
                        shareSnackbar = export.snackbar,
                        links = links,
                        onSource = source?.let { { openSource(it) } },
                        restoreSourceFocus = restoreSourceFocus,
                        onSourceFocusRestored = finishSourceReturn,
                        onBrowserLaunchFailure = export.onBrowserLaunchFailure,
                        scopeTitle = scopeTitle,
                        startupLoading = startupLoading,
                        startupBackFocus = startupBackFocus,
                    )
                } else {
                    var expanded by rememberImageViewerExpanded()
                    val position = rememberScrollState()
                    val mediaOpened = rememberArtifactMediaOpened()
                    val mediaPosition = rememberArtifactMediaPosition()
                    val mediaState =
                        remember(mediaOpened, mediaPosition) {
                            ArtifactPreviewMediaState(mediaOpened, mediaPosition)
                        }
                    val markdown = (preview?.content as? ArtifactContent.Text)?.markdown
                    if (contentInteractive && markdown?.hasInlineMedia == true) {
                        key(model, id) {
                            LifecycleEventEffect(Lifecycle.Event.ON_START) {
                                model.inlineImages.revisit(artifactDocumentImageScope(id))
                            }
                        }
                    }
                    val documentActions =
                        if (markdown != null)
                            rememberDocumentActions(
                                model = model,
                                id = id,
                                revision = markdown.revision,
                                expanded = expanded,
                                export = export,
                                threads = threads,
                                onSource = onSource,
                                active = true,
                            )
                        else null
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
                                export.enabled,
                                original?.let { { export.save(it) } },
                                export.share,
                                onSource = null,
                                links = links,
                                scopeTitle = scopeTitle,
                                imageActions = false,
                                wideDetailInset = true,
                                startupBackFocus = startupBackFocus,
                            )
                        },
                    ) { modifier ->
                        ArtifactPreview(
                            preview,
                            position,
                            wide && !expanded,
                            source,
                            restoreSourceFocus = restoreSourceFocus,
                            onSourceFocusRestored = finishSourceReturn,
                            onSource = openSource,
                            saveResult = export.result,
                            sharing = export.sharing,
                            shareSnackbar = export.snackbar,
                            onBrowserLaunchFailure = export.onBrowserLaunchFailure,
                            modifier = modifier,
                            documentActions = documentActions,
                            startupLoading = startupLoading,
                            mediaState = mediaState,
                            onRenewMediaAccess = { model.renewMediaAccess(id) },
                        )
                    }
                }
            }
        }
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
