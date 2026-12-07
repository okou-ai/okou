package ai.okou.android.artifacts

import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.FeedbackReceipt
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.R
import ai.okou.android.WorkspaceTwoPaneLayout
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.committedSearchText
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.state.ArtifactCatalogOpening
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.DirectoryOpeningRow
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.state.rememberArtifactSearchInput
import ai.okou.android.state.rememberImageViewerExpanded
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

@Composable
internal fun ArtifactsRoute(
    model: ArtifactCatalogModel?,
    threads: List<ConfirmedChat>,
    listWidth: Int?,
    onClose: () -> Unit,
    onSource: (ConfirmedChat) -> Unit,
    searchArtifactId: String? = null,
    searchArtifactIsImage: Boolean = false,
    searchArtifactIsVideo: Boolean = false,
    startupRecovery: (@Composable () -> Unit)? = null,
) {
    val modelState = model?.state?.collectAsStateWithLifecycle()
    val state = modelState?.value ?: remember { ArtifactCatalogState() }
    val position = rememberLazyListState()
    val focus = LocalFocusManager.current
    val inputMode = LocalInputModeManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val searchInput = rememberArtifactSearchInput()
    val input = searchInput.state
    val page = rememberArtifactPageState { id ->
        model?.state?.value?.preview(id)?.info?.item?.kind
    }
    val returnFocus = remember(searchArtifactId) { DirectoryReturnFocus() }
    val saveLauncher = model?.let { rememberArtifactSaveLauncher(it, page) }
    val selectedId = searchArtifactId ?: page.selectedId
    val openingIsImage =
        if (searchArtifactId != null) searchArtifactIsImage
        else page.catalogOpening?.isImage == true
    val openingIsVideo =
        if (searchArtifactId != null) searchArtifactIsVideo
        else page.catalogOpening?.isVideo == true
    val openingFullScreenMedia = openingIsImage || openingIsVideo
    val previewStartedDuringStartup = remember(selectedId) { selectedId != null && model == null }
    val startupBackFocus =
        if (previewStartedDuringStartup) remember(selectedId) { ArtifactPreviewBackFocus() }
        else null
    val currentPreview = state.preview?.takeIf { it.id == selectedId }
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

    fun catalogQuery(filter: ArtifactFilter, previousKeyword: String) =
        ArtifactQuery(filter, input.committedSearchText()?.trim() ?: previousKeyword)

    val visibleQuery = catalogQuery(page.filter, state.query.keyword)
    val refreshAnnouncements = remember(model) { PaneReadAnnouncements() }
    LifecycleStartEffect(model, searchArtifactId) {
        model?.setActive(
            true,
            catalogQuery(page.filter, state.query.keyword),
            showCatalog = searchArtifactId == null,
        )
        onStopOrDispose { model?.setActive(false) }
    }
    LaunchedEffect(model, selectedId, gallery) {
        if (gallery == null) model?.select(selectedId)
    }
    key(model, searchArtifactId == null) {
        ObserveCommittedSearchInput(input, searchInput::onComposingChange) { text ->
            searchInput.commit(text)
            if (model != null && searchArtifactId == null) {
                val keyword = text.trim()
                val query = ArtifactQuery(page.filter, keyword)
                if (query != model.state.value.query) {
                    returnFocus.cancel()
                    position.requestScrollToItem(0)
                    model.query(
                        query,
                        debounce = keyword.isNotEmpty(),
                    )
                }
            }
        }
    }

    fun back() {
        focus.clearFocus()
        keyboard?.hide()
        val current = page.selectedId
        if (current == null || searchArtifactId != null) {
            onClose()
        } else {
            val denied = gallery?.edge == ArtifactPreviewEdge.Denied
            val openingQuery = (gallery?.query ?: page.catalogOpening?.query).takeUnless { denied }
            openingQuery?.let {
                page.filter = it.filter
                if (input.committedSearchText()?.trim() != it.keyword) {
                    searchInput.replaceCommitted(it.keyword)
                }
                model?.query(it, debounce = false)
            }
            returnFocus.returningFrom(
                current,
                inputMode.inputMode,
                keyboardOnly = false,
                previousIndex = page.openingRow?.index,
                rowOffset = page.openingRow?.offset.takeUnless { denied },
            )
            page.selectedId = null
            page.openingRow = null
            page.catalogOpening = null
            page.restoreSourceArtifactId = null
            model?.showArtifactVisit(null)
            model?.select(null)
        }
    }

    BackHandler(onBack = ::back)
    val wide = searchArtifactId == null && listWidth != null
    WorkspaceTwoPaneLayout(
        listWidth = listWidth.takeIf { wide },
        showList = wide || selectedId == null,
        showDetail = selectedId != null || wide,
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding(),
        list = { listModifier ->
            val refreshSnackbar =
                rememberArtifactRefreshFeedback(
                    visibleQuery,
                    state.takeIf { searchArtifactId == null },
                    refreshAnnouncements,
                )
            ArtifactCatalogList(
                model,
                state,
                refreshSnackbar,
                input,
                visibleQuery,
                onFilter = { next ->
                    if (page.filter != next) {
                        page.filter = next
                        returnFocus.cancel()
                        position.requestScrollToItem(0)
                        model?.query(
                            catalogQuery(next, state.query.keyword),
                            debounce = false,
                        )
                    }
                },
                position = position,
                startupRecovery = startupRecovery.takeIf { previewRecovery == null },
                selectedId = selectedId,
                returnFocus = returnFocus,
                onSelect = { item, visit ->
                    returnFocus.cancel()
                    val row = position.layoutInfo.visibleItemsInfo.firstOrNull { it.key == item.id }
                    page.openingRow = row?.let { DirectoryOpeningRow(it.index, it.offset) }
                    page.catalogOpening =
                        ArtifactCatalogOpening(
                            visibleQuery,
                            item.kind == ArtifactKind.Image,
                            item.kind == ArtifactKind.Video,
                        )
                    if (!wide || inputMode.inputMode != InputMode.Keyboard) focus.clearFocus()
                    keyboard?.hide()
                    model?.showArtifactVisit(visit)
                    page.selectedId = item.id
                    page.restoreSourceArtifactId = null
                    model?.select(item.id, item)
                },
                onClose = {
                    focus.clearFocus()
                    keyboard?.hide()
                    onClose()
                },
                modifier = listModifier,
            )
        },
        detail = { detailModifier ->
            if (selectedId != null) {
                Column(detailModifier) {
                    val backLabel =
                        if (searchArtifactId == null) R.string.artifact_return_list
                        else R.string.chat_search_close_artifact_preview
                    val openingFilter =
                        gallery?.query?.filter
                            ?: page.catalogOpening?.query?.filter
                            ?: ArtifactFilter.All
                    val scopeTitle =
                        stringResource(
                            when {
                                searchArtifactId != null -> R.string.chat_search_preview_scope
                                openingFilter == ArtifactFilter.All -> R.string.artifact_title
                                else -> openingFilter.label()
                            },
                        )
                    if (model != null && saveLauncher != null && previewRecovery == null) {
                        ArtifactSelectionPreview(
                            model,
                            state,
                            page,
                            selectedId,
                            wide,
                            saveLauncher,
                            onBack = ::back,
                            backLabel = backLabel,
                            threads = threads,
                            onSource = onSource,
                            scopeTitle = scopeTitle,
                            startupLoading = startupPreviewLoading,
                            startupBackFocus = startupBackFocus,
                            openingIsImage = openingIsImage,
                            openingIsVideo = openingIsVideo,
                        )
                    } else {
                        ImageViewerToolbar(
                            backLabel,
                            ::back,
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
                            wideDetailInset = !openingFullScreenMedia,
                            startupBackFocus = startupBackFocus,
                        )
                        if (previewRecovery != null) {
                            Box(Modifier.padding(horizontal = 16.dp)) { previewRecovery() }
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
                                startupLoading = startupPreviewLoading,
                            )
                        }
                    }
                }
            } else {
                Box(
                    detailModifier.padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(R.string.artifact_select_prompt),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    )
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
    state: ArtifactCatalogState,
    page: ArtifactPageState,
    selectedId: String,
    wide: Boolean,
    saveLauncher: ActivityResultLauncher<Intent>,
    onBack: () -> Unit,
    @androidx.annotation.StringRes backLabel: Int,
    threads: List<ConfirmedChat> = emptyList(),
    onSource: ((ConfirmedChat) -> Unit)? = null,
    scopeTitle: String? = null,
    startupLoading: Boolean? = null,
    startupBackFocus: ArtifactPreviewBackFocus? = null,
    openingIsImage: Boolean = false,
    openingIsVideo: Boolean = false,
) {
    val gallery = model.previewVisit?.takeIf { it.initialLink == selectedId }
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
        val restoreSourceFocus = page.restoreSourceArtifactId == id
        val preview = state.preview?.takeIf { it.id == id }
        val original = preview?.access?.save.takeUnless { preview?.problem.isImageUnavailable }
        val imagePreview = preview ?: ArtifactPreviewState(id, null)
        val export =
            rememberArtifactExportControls(
                model,
                state,
                page,
                id,
                saveLauncher,
                original,
            )
        val source =
            preview
                ?.info
                ?.sourceChatId
                ?.takeIf { onSource != null && !preview.problem.isImageUnavailable }
                ?.let { sourceId ->
                    threads.firstOrNull { it.id == sourceId && it.hidden != true }
                }
        val openSource: (ConfirmedChat) -> Unit = {
            export.leavePreview()
            page.restoreSourceArtifactId = id
            onSource?.invoke(it)
        }
        ArtifactLinkControls(
            preview?.linkSource.takeUnless { preview?.problem.isImageUnavailable },
            preview?.item?.title.orEmpty(),
            model,
            export.onLinkCopied,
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
                    onSourceFocusRestored = { page.restoreSourceArtifactId = null },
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
                    onSourceFocusRestored = { page.restoreSourceArtifactId = null },
                    scopeTitle = scopeTitle,
                    startupLoading = startupLoading,
                    startupBackFocus = startupBackFocus,
                    onRenewMediaAccess = { model.renewMediaAccess(id) },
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
                ArtifactDocumentLayers(model, preview, wide, expanded, export.leavePreview) {
                    documentActions ->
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
                            onSourceFocusRestored = { page.restoreSourceArtifactId = null },
                            onSource = openSource,
                            saveResult = export.result,
                            sharing = export.sharing,
                            shareSnackbar = export.snackbar,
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
        val restore = remember { isFocused }
        val requester = remember { FocusRequester() }
        LaunchedEffect(requester) {
            if (restore) requester.requestFocus()
        }
        return focusRequester(requester).onFocusChanged { isFocused = it.isFocused }
    }
}

internal data class ArtifactExportControls(
    val enabled: Boolean,
    val sharing: Boolean,
    val snackbar: SnackbarHostState,
    val result: ArtifactSaveResult?,
    val save: (ArtifactSave) -> Unit,
    val share: (() -> Unit)?,
    val onLinkCopied: (Int) -> Unit,
    val leavePreview: () -> Unit,
)

@Composable
internal fun rememberArtifactExportControls(
    model: ArtifactCatalogModel,
    state: ArtifactCatalogState,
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
        val shareFailures = remember { mutableStateListOf<FeedbackReceipt<Int>>() }
        var copyResult by remember { mutableStateOf<FeedbackReceipt<Int>?>(null) }
        val saveResult = state.saveResult?.takeIf { it.first == id }
        ArtifactExportFeedback(
            snackbar,
            shareFailures.firstOrNull(),
            dismissFailure = { shareFailures.remove(it) },
            saveResult = saveResult,
            dismissSaved = model::dismissSaveSuccess,
            copyResult = copyResult,
            dismissCopied = { if (copyResult === it) copyResult = null },
        )
        fun beginExport(): Boolean {
            val current = model.state.value
            if (sharing || page.pickerArtifactId != null || current.saving) return false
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
                            shareFailures.add(FeedbackReceipt(message))
                        }
                    }
                }
            }
        }
        ArtifactExportControls(
            enabled = !state.saving && page.pickerArtifactId == null && !sharing,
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
            onLinkCopied = { copyResult = FeedbackReceipt(it) },
            leavePreview = {
                model.clearSaveConfirmation()
                scope.coroutineContext.cancelChildren()
                shareFailures.clear()
                copyResult = null
            },
        )
    }
