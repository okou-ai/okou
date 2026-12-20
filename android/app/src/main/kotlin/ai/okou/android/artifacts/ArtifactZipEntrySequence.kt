package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.chat.ArtifactMarkdownDocument
import ai.okou.android.chat.markdownTimeFormat
import ai.okou.android.chat.rememberReadOnlyMarkdownActions
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.rememberPagerSettlement
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.state.rememberImageViewerExpanded
import ai.okou.android.state.rememberLocalFileSaveTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private val ZipArchiveEntry.usesFullViewport: Boolean
    get() =
        !isEncrypted &&
            (kind == ZipEntryKind.Image || kind == ZipEntryKind.Pdf || kind == ZipEntryKind.Video)

internal fun ZipEntryOverlay.usesImageTransition(settled: Boolean): Boolean {
    if (initiallyExpanded) return false
    val indexInList = if (settled) selection.index else initialEntryIndex
    val entry = index.entries.getOrNull(indexInList) ?: return false
    return !entry.isEncrypted && entry.kind == ZipEntryKind.Image
}

@Composable
internal fun ZipEntrySequenceScreen(
    overlays: PreviewOverlayStack,
    overlay: ZipEntryOverlay,
    wide: Boolean,
    canExportArchive: () -> Boolean,
) {
    val entries = overlay.index.entries
    val context = LocalContext.current
    val selection = overlay.selection
    val isTop = overlays.topArchive === overlay
    // An outgoing scene can stay composed through a quick Back. Drop its in-flight scroll.
    val pager = remember(overlay, isTop) { PagerState(selection.index) { entries.size } }
    val settlement = rememberPagerSettlement(pager)
    if (isTop) {
        LaunchedEffect(pager, settlement.settledPage) {
            overlays.prepareEntry(overlay, settlement.settledPage) { text ->
                ArtifactMarkdownDocument(text, inlineImages = false) { markdownTimeFormat(context) }
            }
        }
    }

    val expandedState = rememberImageViewerExpanded(overlay.initiallyExpanded)
    val settledIndex = selection.index
    val settledEntry = overlay.selectedEntry
    val settledPrepared = selection.prepared
    val paging = !settlement.isSettled
    val findPageKey = Pair(overlay.overlayId, settledIndex)
    val find = rememberPreviewFindController(pageKey = findPageKey, store = overlay.findStore)
    val returnFocus = overlays.returnFocusFor(overlay.openerArtifactId, overlay.overlayId)
    val currentCanExportArchive by rememberUpdatedState(canExportArchive)
    val entriesByKey = remember(overlay.overlayId) { entries.associateBy { it.key } }

    fun canExportEntryKey(key: String): Boolean {
        val entry = entriesByKey[key] ?: return false
        return !overlay.previewOnly && !entry.isEncrypted && currentCanExportArchive()
    }

    fun canCommitEntry(key: String): Boolean =
        overlays.topArchive === overlay &&
            key == overlay.selectedEntry.key &&
            canExportEntryKey(key)

    val archiveExportable = !overlay.previewOnly && canExportArchive()
    val canExportSettled = archiveExportable && !settledEntry.isEncrypted
    val fileExport =
        rememberPreviewFileExport(
            settledEntry.mimeType,
            settledEntry.filename,
            settledPrepared.inspection,
            archive = settledEntry.kind == ZipEntryKind.Zip,
            blocked =
                settledPrepared == ZipEntryPrepared.Unsafe ||
                    settledPrepared == ZipEntryPrepared.Encrypted,
        )
    val safeFilename = fileExport.filename
    val exportMediaType = fileExport.mediaType
    val openContentType = fileExport.openType

    val pickerTargetState = rememberLocalFileSaveTarget()
    val export =
        rememberLocalPreviewExport(
            activeKey = settledEntry.key,
            pickerTarget = pickerTargetState,
            feedbackKey = "${overlay.overlayId}:${settledEntry.key}",
            canStartExport = ::canExportEntryKey,
            openEnabled = canExportSettled && openContentType != null,
            isCurrentDestination = { overlays.topArchive === overlay },
            acceptSaveDestination = { key -> key in entriesByKey },
            writeSave = { key, uri ->
                val target = entriesByKey[key]
                when {
                    target == null -> ArtifactSaveResult.Failed
                    !canExportEntryKey(key) -> ArtifactSaveResult.Denied
                    else ->
                        streamZipEntryToExport(overlay, target) {
                            context.contentResolver.openDocumentOutputStream(uri)
                        }
                }
            },
            shouldPublishSaveResult = { key, outcome ->
                when (outcome) {
                    ArtifactSaveResult.Saving -> true
                    ArtifactSaveResult.Saved ->
                        key == overlay.selectedEntry.key && canExportEntryKey(key)
                    ArtifactSaveResult.Denied,
                    ArtifactSaveResult.Failed -> key == overlay.selectedEntry.key
                }
            },
        )

    val openSettledExternally: (() -> Unit)? =
        if (canExportSettled && openContentType != null) {
            {
                val openKey = settledEntry.key
                val openEntry = settledEntry
                export.openWith(openKey, safeFilename, openContentType) { allowPackageInstall ->
                    openOriginalFile(
                        context = context,
                        filename = safeFilename,
                        contentType = openContentType,
                        canCommit = { canCommitEntry(openKey) },
                        allowPackageInstall = allowPackageInstall,
                    ) { copy ->
                        streamZipEntryToExport(overlay, openEntry) { copy.outputStream() }
                    }
                }
            }
        } else null
    val settledUsesFullViewport =
        settledEntry.usesFullViewport &&
            (settledPrepared is ZipEntryPrepared.FileReady ||
                settledPrepared is ZipEntryPrepared.Loading)
    val settledImageReady =
        settledUsesFullViewport &&
            settledEntry.kind == ZipEntryKind.Image &&
            settledPrepared is ZipEntryPrepared.FileReady
    var pdfPagingLocked by remember(overlay.overlayId, settledIndex) { mutableStateOf(false) }
    val wideDetail = wide && !expandedState.value

    ImageViewerGroup(
        pager = pager,
        wide = wide,
        activeUnavailable = !settledImageReady,
        mixedTypes = true,
        keepNeighbors = entries.size > 1,
        lockPaging = settledEntry.kind == ZipEntryKind.Pdf && pdfPagingLocked,
        settlement = settlement,
        activeKey = settledEntry.key,
        expandedState = expandedState,
        toolbar = { fullWindow, toggle ->
            PreviewFindToolbarHost(
                find = find,
                wide = wide,
                expanded = fullWindow,
                wideDetailInset = !settledUsesFullViewport,
                resetKey = findPageKey,
            ) { onFind ->
                ImageViewerToolbar(
                    backLabel = R.string.artifact_zip_back,
                    onBack = {
                        export.cancelHandoff()
                        overlays.popZipOverlay(overlay)
                    },
                    wide = wide,
                    expanded = fullWindow,
                    onExpand = toggle,
                    saveEnabled = export.enabled,
                    onSave =
                        if (canExportSettled) {
                            { export.save(settledEntry.key, safeFilename, exportMediaType) }
                        } else null,
                    onShare =
                        if (canExportSettled) {
                            {
                                val shareKey = settledEntry.key
                                val shareEntry = settledEntry
                                export.share(shareKey) {
                                    shareOriginalFile(
                                        context = context,
                                        filename = safeFilename,
                                        contentType = exportMediaType,
                                        canCommit = { canCommitEntry(shareKey) },
                                    ) { copy ->
                                        streamZipEntryToExport(overlay, shareEntry) {
                                            copy.outputStream()
                                        }
                                    }
                                }
                            }
                        } else null,
                    onSource = null,
                    links = null,
                    restoreSourceFocus = find.pendingRestoreTriggerFocus,
                    onSourceFocusRestored = find::consumeRestoreTriggerFocus,
                    scopeTitle = overlay.archiveName,
                    imageActions =
                        settledUsesFullViewport && settledEntry.kind == ZipEntryKind.Image,
                    wideDetailInset = !settledUsesFullViewport,
                    onOpenWith = openSettledExternally,
                    onFind = onFind,
                )
            }
        },
    ) { index, zoom, viewer, pagingActions, pageModifier, animationScale ->
        val entry = entries[index]
        val active = index == settledIndex
        val pagePrepared = if (active) settledPrepared else entry.previewPlaceholder
        val pageSaveResult = export.saveResultFor(entry.key).takeIf { active }
        val pageSnackbar = export.snackbar.takeIf { active }
        val pageSharing = active && export.isSharing(entry.key)
        val pageOpening = active && export.isOpening(entry.key)
        val pageChrome =
            ViewerPageChrome(
                saveResult = pageSaveResult,
                sharing = pageSharing,
                opening = pageOpening,
                shareSnackbar = pageSnackbar,
                onFeedback = export::reportFeedback.takeIf { active },
            )
        val pagePagingFocus = ViewerPagingFocus(actions = pagingActions)
        val matchingReturn = returnFocus.takeIf { active }
        key(overlay.overlayId, entry.key) {
            when {
                entry.usesFullViewport &&
                    (pagePrepared is ZipEntryPrepared.FileReady ||
                        pagePrepared is ZipEntryPrepared.Loading) -> {
                    val localFileState =
                        when (pagePrepared) {
                            is ZipEntryPrepared.FileReady -> LocalFileState.Ready(pagePrepared.file)
                            ZipEntryPrepared.Loading -> LocalFileState.Loading
                        }
                    val mediaSource = ViewerMediaSource.Local(localFileState)
                    when (entry.kind) {
                        ZipEntryKind.Image ->
                            ImageViewerPage(
                                source = mediaSource,
                                description = entry.filename,
                                zoom = zoom,
                                viewer = viewer,
                                modifier = pageModifier,
                                animationScale = animationScale,
                                pagingFocus = pagePagingFocus,
                                chrome = pageChrome,
                            )
                        ZipEntryKind.Pdf ->
                            PdfViewerPage(
                                source = mediaSource,
                                description = entry.filename,
                                modifier = pageModifier,
                                active = active,
                                animationScale = animationScale,
                                pagingFocus = pagePagingFocus,
                                chrome = pageChrome,
                                onLockPagingChanged = { locked ->
                                    if (active) pdfPagingLocked = locked
                                },
                                find = find.takeIf { active },
                            )
                        ZipEntryKind.Video ->
                            VideoViewerPage(
                                source = mediaSource,
                                description = entry.filename,
                                modifier = pageModifier,
                                active = active,
                                paging = paging,
                                autoPlay = false,
                                animationScale = animationScale,
                                pagingFocus = pagePagingFocus,
                                chrome = pageChrome,
                            )
                        else -> Unit
                    }
                }
                else ->
                    ZipEntryReadingPage(
                        entry = entry,
                        prepared = pagePrepared,
                        active = active,
                        paging = paging,
                        wideDetail = wideDetail,
                        saveResult = pageSaveResult,
                        shareSnackbar = pageSnackbar,
                        sharing = pageSharing,
                        opening = pageOpening,
                        canExport = archiveExportable && !entry.isEncrypted,
                        onOpenWith = openSettledExternally.takeIf { active },
                        openWithEnabled = export.enabled,
                        onFeedback = export::reportFeedback,
                        onOpenNestedZip = { entryIndex ->
                            if (
                                overlays.openNestedArchive(
                                    selection,
                                    entryIndex,
                                    expandedState.value,
                                )
                            ) {
                                export.cancelHandoff()
                            }
                        },
                        onOpenSqliteObject = { objectKey ->
                            if (
                                overlays.openNestedTable(
                                    selection,
                                    objectKey,
                                    archiveExportable,
                                    expandedState.value,
                                )
                            ) {
                                export.cancelHandoff()
                            }
                        },
                        returnFocusKey = matchingReturn?.key,
                        onReturnFocusConsumed = {
                            if (matchingReturn != null) overlays.consumeReturnFocus(matchingReturn)
                        },
                        find = find.takeIf { active },
                        modifier = pageModifier,
                    )
            }
        }
    }
}

@Composable
private fun ZipEntryReadingPage(
    entry: ZipArchiveEntry,
    prepared: ZipEntryPrepared,
    active: Boolean,
    paging: Boolean,
    wideDetail: Boolean,
    saveResult: ArtifactSaveResult?,
    shareSnackbar: SnackbarHostState?,
    sharing: Boolean,
    opening: Boolean,
    canExport: Boolean,
    onOpenWith: (() -> Unit)?,
    openWithEnabled: Boolean,
    onFeedback: (CopyFeedbackNotice) -> Unit,
    onOpenNestedZip: (Int) -> Unit,
    onOpenSqliteObject: (String) -> Unit,
    returnFocusKey: String?,
    onReturnFocusConsumed: () -> Unit,
    find: PreviewFindController?,
    modifier: Modifier,
) {
    val interactiveActive = active && LocalDestinationInteractive.current
    val showLoading = rememberPreparationSkeleton(active && prepared is ZipEntryPrepared.Loading)
    val scrollState = rememberScrollState()
    val markdownActions =
        if ((prepared as? ZipEntryPrepared.TextReady)?.document?.markdown != null) {
            rememberReadOnlyMarkdownActions(active = active, onFeedback = onFeedback)
        } else null
    val inspection = prepared.inspection
    val supportsFindBranch =
        prepared is ZipEntryPrepared.Loading ||
            prepared is ZipEntryPrepared.TextReady ||
            inspection is ArtifactContent.Zip
    if (active && !supportsFindBranch) {
        DisablePreviewFind(find)
    }
    val headerEntry =
        if (inspection.genericFileType != null) entry.copy(kind = ZipEntryKind.Other) else entry
    ArtifactReadingPreviewFrame(
        header =
            ArtifactReadingPreviewHeader(
                icon = headerEntry.iconRes(),
                title = entry.filename,
                metadata = zipEntrySubtitle(headerEntry),
            ),
        wide = wideDetail,
        saveResult = saveResult,
        sharing = sharing,
        opening = opening,
        shareSnackbar = shareSnackbar,
        scrollState = scrollState,
        modifier = modifier,
    ) {
        val surface = Modifier.fillMaxWidth().testTag("artifact_preview_surface")
        when (prepared) {
            is ZipEntryPrepared.TextReady ->
                ArtifactTextPreviewBody(
                    text = prepared.document.text,
                    markdown = prepared.document.markdown,
                    interactiveActive = interactiveActive,
                    documentActions = markdownActions,
                    modifier = surface,
                    structured = prepared.document.structured,
                    truncation = prepared.document.truncation,
                    canExport = canExport,
                    onCopyFeedback = onFeedback,
                    active = active,
                    find = find,
                )
            is ZipEntryPrepared.FileReady ->
                if (entry.kind == ZipEntryKind.Audio) {
                    AudioMediaPreview(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(prepared.file)),
                        active = active,
                        paging = paging,
                        problem = null,
                        mediaState = null,
                        modifier = surface,
                    )
                } else {
                    Box(surface) {
                        PreviewStatus(
                            MediaR.string.artifact_preview_unsupported,
                            onOpenWith = onOpenWith,
                            openWithEnabled = openWithEnabled,
                            openWithFocusable = interactiveActive,
                        )
                    }
                }
            is ZipEntryPrepared.Inspected ->
                FilePreviewBody(
                    content = prepared.preview,
                    active = active,
                    modifier = surface,
                    onOpenEntry = { _, index -> onOpenNestedZip(index) },
                    onOpenObject = { _, schema -> onOpenSqliteObject(schema.key) },
                    returnFocusKey = returnFocusKey,
                    onReturnFocusConsumed = onReturnFocusConsumed,
                    find = find,
                    onOpenWith =
                        onOpenWith.takeUnless { prepared.preview == ArtifactContent.ZipInvalid },
                    openWithEnabled = openWithEnabled,
                    unsafeLabel = R.string.artifact_zip_entry_unsafe,
                )
            ZipEntryPrepared.Encrypted ->
                Box(surface) { PreviewStatus(R.string.artifact_zip_entry_encrypted) }
            ZipEntryPrepared.Unsupported ->
                Box(surface) {
                    PreviewStatus(
                        MediaR.string.artifact_preview_unsupported,
                        onOpenWith = onOpenWith,
                        openWithEnabled = openWithEnabled,
                        openWithFocusable = interactiveActive,
                    )
                }
            ZipEntryPrepared.TooLarge ->
                Box(surface) {
                    PreviewStatus(
                        R.string.artifact_zip_entry_too_large,
                        onOpenWith = onOpenWith,
                        openWithEnabled = openWithEnabled,
                        openWithFocusable = interactiveActive,
                    )
                }
            ZipEntryPrepared.Unsafe ->
                Box(surface) { PreviewStatus(R.string.artifact_zip_entry_unsafe) }
            ZipEntryPrepared.Failed ->
                Box(surface) {
                    PreviewStatus(R.string.artifact_zip_entry_load_failed)
                }
            ZipEntryPrepared.Loading ->
                if (showLoading) {
                    Box(surface) {
                        PreviewLoading(
                            Modifier.fillMaxWidth()
                                .then(
                                    if (entry.kind == ZipEntryKind.Audio) {
                                        Modifier.height(AudioPreviewHeight)
                                    } else {
                                        Modifier.aspectRatio(PreviewAspectRatio)
                                    },
                                ),
                            announce = interactiveActive,
                        )
                    }
                }
        }
    }
}

private suspend fun streamZipEntryToExport(
    overlay: ZipEntryOverlay,
    entry: ZipArchiveEntry,
    openOutput: () -> java.io.OutputStream?,
): ArtifactSaveResult =
    withContext(Dispatchers.IO) {
        try {
            val sink = openOutput() ?: return@withContext ArtifactSaveResult.Failed
            val coroutineContext = currentCoroutineContext()
            val result = sink.use { output ->
                ZipArchiveReader.extractEntryToStream(
                    archiveFile = overlay.archiveFile,
                    entry = entry,
                    maxBytes = MAX_ZIP_ENTRY_EXTRACT_BYTES,
                    output = output,
                    checkActive = { coroutineContext.ensureActive() },
                    format = overlay.index.format,
                )
            }
            when (result) {
                is ZipStreamResult.Ready -> ArtifactSaveResult.Saved
                ZipStreamResult.Encrypted -> ArtifactSaveResult.Denied
                ZipStreamResult.TooLarge,
                ZipStreamResult.Unsafe,
                ZipStreamResult.Failed -> ArtifactSaveResult.Failed
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            ArtifactSaveResult.Denied
        } catch (_: Exception) {
            ArtifactSaveResult.Failed
        }
    }
