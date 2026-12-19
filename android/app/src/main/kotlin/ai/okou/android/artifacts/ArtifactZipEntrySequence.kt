package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.chat.ArtifactMarkdownDocument
import ai.okou.android.chat.markdownTimeFormat
import ai.okou.android.chat.normalizeExportMediaType
import ai.okou.android.chat.rememberReadOnlyMarkdownActions
import ai.okou.android.chat.sanitizeAttachmentFilename
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.rememberPagerSettlement
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.state.rememberImageViewerExpanded
import ai.okou.android.state.rememberLocalFileSaveTarget
import android.text.format.Formatter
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
import androidx.compose.ui.res.stringResource
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private sealed interface ZipEntryPrepared {
    data object Loading : ZipEntryPrepared

    data object Encrypted : ZipEntryPrepared

    data object Unsupported : ZipEntryPrepared

    data object TooLarge : ZipEntryPrepared

    data object Unsafe : ZipEntryPrepared

    data object Failed : ZipEntryPrepared

    data class FileReady(val file: File) : ZipEntryPrepared

    data class TextReady(
        val text: String,
        val markdown: ArtifactMarkdownDocument?,
        val structured: ArtifactStructuredText?,
        val truncation: ArtifactTextTruncation? = null,
    ) : ZipEntryPrepared

    data class NestedZipReady(val file: File, val index: ZipArchiveIndex) : ZipEntryPrepared

    data object NestedZipEmpty : ZipEntryPrepared

    data object NestedZipTooManyEntries : ZipEntryPrepared

    data class SqliteReady(val file: File, val index: SqliteDatabaseIndex) : ZipEntryPrepared

    data object SqliteEmpty : ZipEntryPrepared

    data object SqliteInvalid : ZipEntryPrepared
}

private val ZipArchiveEntry.usesFullViewport: Boolean
    get() =
        !isEncrypted &&
            (kind == ZipEntryKind.Image || kind == ZipEntryKind.Pdf || kind == ZipEntryKind.Video)

internal fun ZipEntryOverlay.usesImageTransition(settled: Boolean): Boolean {
    if (initiallyExpanded) return false
    val indexInList = if (settled) settledEntryIndex else initialEntryIndex
    val entry = index.entries.getOrNull(indexInList) ?: return false
    return !entry.isEncrypted && entry.kind == ZipEntryKind.Image
}

@Composable
internal fun ZipEntrySequenceScreen(
    overlay: ZipEntryOverlay,
    wide: Boolean,
    previewOnly: Boolean,
    onBack: () -> Unit,
    onOpenNestedZip:
        (
            archiveName: String,
            archiveFile: File,
            index: ZipArchiveIndex,
            entryIndex: Int,
            expanded: Boolean,
        ) -> Unit,
    onOpenSqliteObject:
        (
            databaseName: String,
            databaseFile: File,
            schemaObject: SqliteSchemaObject,
            canExport: Boolean,
            expanded: Boolean,
        ) -> Unit =
        { _, _, _, _, _ ->
        },
    returnFocus: ZipReturnFocus? = null,
    onConsumeReturnFocus: (ZipReturnFocus) -> Unit = {},
    sqliteReturnFocus: SqliteReturnFocus? = null,
    onConsumeSqliteReturnFocus: (SqliteReturnFocus) -> Unit = {},
    canExportArchive: () -> Boolean = { true },
    isCurrentOverlay: () -> Boolean = { true },
    findStore: PreviewFindStore? = null,
) {
    val entries = overlay.index.entries
    if (entries.isEmpty()) return
    val context = LocalContext.current
    val pager =
        remember(overlay.overlayId) {
            PagerState(overlay.settledEntryIndex.coerceIn(0, entries.lastIndex)) { entries.size }
        }
    val settlement = rememberPagerSettlement(pager)
    val expandedState = rememberImageViewerExpanded(overlay.initiallyExpanded)
    val settledIndex = settlement.settledPage.coerceIn(0, entries.lastIndex)
    val paging = !settlement.isSettled
    val settledEntry = entries[settledIndex]
    val activeFindStore = remember(overlay.overlayId) { findStore ?: PreviewFindStore() }
    val findPageKey = Pair(overlay.overlayId, settledIndex)
    val find = rememberPreviewFindController(pageKey = findPageKey, store = activeFindStore)

    LaunchedEffect(overlay, settledIndex) { overlay.settledEntryIndex = settledIndex }

    var preparedKey by remember(overlay.overlayId) { mutableStateOf<String?>(null) }
    var preparedState by
        remember(overlay.overlayId) { mutableStateOf<ZipEntryPrepared>(ZipEntryPrepared.Loading) }
    val extractedFileRef = remember(overlay.overlayId) { mutableStateOf<File?>(null) }

    // Keyed only on (overlayId, settledIndex) so a nested ZIP file stays intact on disk while a
    // deeper child layer is pushed on top and this layer becomes non-interactive.
    LaunchedEffect(overlay.overlayId, settledIndex) {
        val entry = entries[settledIndex]
        val previousFile = extractedFileRef.value
        if (previousFile != null && preparedKey != entry.key) {
            extractedFileRef.value = null
            withContext(Dispatchers.IO) { previousFile.delete() }
        }
        if (preparedKey == entry.key && preparedState !is ZipEntryPrepared.Loading) {
            return@LaunchedEffect
        }
        preparedKey = entry.key
        preparedState = ZipEntryPrepared.Loading
        val result =
            when {
                entry.isEncrypted -> ZipEntryPrepared.Encrypted
                entry.kind == ZipEntryKind.Other -> ZipEntryPrepared.Unsupported
                entry.kind == ZipEntryKind.Document -> {
                    val extracted =
                        withContext(Dispatchers.IO) {
                            val coroutineContext = currentCoroutineContext()
                            ZipArchiveReader.extractEntryToText(
                                archiveFile = overlay.archiveFile,
                                entry = entry,
                                maxBytes = MAX_ZIP_TEXT_BYTES,
                                checkActive = { coroutineContext.ensureActive() },
                                format = overlay.index.format,
                            )
                        }
                    when (extracted) {
                        is ZipTextExtractResult.Ready -> {
                            val prepared =
                                prepareArtifactDocumentPreview(
                                    contentType = entry.mimeType,
                                    filename = entry.filename,
                                    rawText = extracted.text,
                                    byteTruncated = extracted.truncated,
                                    previewBytes = extracted.previewBytes,
                                    totalBytes = extracted.totalBytes,
                                ) { text ->
                                    ArtifactMarkdownDocument(text, inlineImages = false) {
                                        markdownTimeFormat(context)
                                    }
                                }
                            ZipEntryPrepared.TextReady(
                                text = prepared.text,
                                markdown = prepared.markdown,
                                structured = prepared.structured,
                                truncation = prepared.truncation,
                            )
                        }
                        ZipTextExtractResult.TooLarge -> ZipEntryPrepared.TooLarge
                        ZipTextExtractResult.Unsafe -> ZipEntryPrepared.Unsafe
                        ZipTextExtractResult.Encrypted -> ZipEntryPrepared.Encrypted
                        ZipTextExtractResult.Binary -> ZipEntryPrepared.Unsupported
                        ZipTextExtractResult.Failed -> ZipEntryPrepared.Failed
                    }
                }
                entry.kind == ZipEntryKind.Zip -> {
                    val nestedFormat = archiveFormatForFilename(entry.filename)
                    if (nestedFormat == null) {
                        ZipEntryPrepared.Failed
                    } else {
                        val extracted =
                            withContext(Dispatchers.IO) {
                                val coroutineContext = currentCoroutineContext()
                                ZipArchiveReader.extractEntryToFile(
                                    archiveFile = overlay.archiveFile,
                                    entry = entry,
                                    targetDir = overlay.tempDir,
                                    maxBytes = MAX_ZIP_BYTES,
                                    checkActive = { coroutineContext.ensureActive() },
                                    format = overlay.index.format,
                                )
                            }
                        when (extracted) {
                            is ZipExtractResult.Ready -> {
                                extractedFileRef.value = extracted.file
                                val inspected =
                                    withContext(Dispatchers.IO) {
                                        val coroutineContext = currentCoroutineContext()
                                        ZipArchiveReader.inspect(
                                            file = extracted.file,
                                            format = nestedFormat,
                                            checkActive = { coroutineContext.ensureActive() },
                                            archiveFilename = entry.filename,
                                        )
                                    }
                                when (inspected) {
                                    is ZipInspectResult.Ready ->
                                        ZipEntryPrepared.NestedZipReady(
                                            extracted.file,
                                            inspected.index,
                                        )
                                    ZipInspectResult.Empty -> {
                                        extractedFileRef.value = null
                                        withContext(Dispatchers.IO) { extracted.file.delete() }
                                        ZipEntryPrepared.NestedZipEmpty
                                    }
                                    ZipInspectResult.Oversized -> {
                                        extractedFileRef.value = null
                                        withContext(Dispatchers.IO) { extracted.file.delete() }
                                        ZipEntryPrepared.TooLarge
                                    }
                                    ZipInspectResult.TooManyEntries -> {
                                        extractedFileRef.value = null
                                        withContext(Dispatchers.IO) { extracted.file.delete() }
                                        ZipEntryPrepared.NestedZipTooManyEntries
                                    }
                                    ZipInspectResult.Unsafe -> {
                                        extractedFileRef.value = null
                                        withContext(Dispatchers.IO) { extracted.file.delete() }
                                        ZipEntryPrepared.Unsafe
                                    }
                                    ZipInspectResult.Corrupt -> {
                                        extractedFileRef.value = null
                                        withContext(Dispatchers.IO) { extracted.file.delete() }
                                        ZipEntryPrepared.Failed
                                    }
                                }
                            }
                            ZipExtractResult.TooLarge -> ZipEntryPrepared.TooLarge
                            ZipExtractResult.Unsafe -> ZipEntryPrepared.Unsafe
                            ZipExtractResult.Encrypted -> ZipEntryPrepared.Encrypted
                            ZipExtractResult.Failed -> ZipEntryPrepared.Failed
                        }
                    }
                }
                entry.kind == ZipEntryKind.Database -> {
                    val extracted =
                        withContext(Dispatchers.IO) {
                            val coroutineContext = currentCoroutineContext()
                            ZipArchiveReader.extractEntryToFile(
                                archiveFile = overlay.archiveFile,
                                entry = entry,
                                targetDir = overlay.tempDir,
                                maxBytes = MAX_SQLITE_BYTES,
                                checkActive = { coroutineContext.ensureActive() },
                                format = overlay.index.format,
                            )
                        }
                    when (extracted) {
                        is ZipExtractResult.Ready -> {
                            extractedFileRef.value = extracted.file
                            when (
                                val inspected = SqliteDatabaseReader.inspectSchema(extracted.file)
                            ) {
                                is SqliteInspectResult.Ready ->
                                    ZipEntryPrepared.SqliteReady(extracted.file, inspected.index)
                                SqliteInspectResult.Empty -> {
                                    extractedFileRef.value = null
                                    withContext(Dispatchers.IO) { extracted.file.delete() }
                                    ZipEntryPrepared.SqliteEmpty
                                }
                                SqliteInspectResult.Oversized -> {
                                    extractedFileRef.value = null
                                    withContext(Dispatchers.IO) { extracted.file.delete() }
                                    ZipEntryPrepared.TooLarge
                                }
                                SqliteInspectResult.NotSqlite -> {
                                    extractedFileRef.value = null
                                    withContext(Dispatchers.IO) { extracted.file.delete() }
                                    ZipEntryPrepared.Unsupported
                                }
                                SqliteInspectResult.Corrupt -> {
                                    extractedFileRef.value = null
                                    withContext(Dispatchers.IO) { extracted.file.delete() }
                                    ZipEntryPrepared.SqliteInvalid
                                }
                            }
                        }
                        ZipExtractResult.TooLarge -> ZipEntryPrepared.TooLarge
                        ZipExtractResult.Unsafe -> ZipEntryPrepared.Unsafe
                        ZipExtractResult.Encrypted -> ZipEntryPrepared.Encrypted
                        ZipExtractResult.Failed -> ZipEntryPrepared.Failed
                    }
                }
                else -> {
                    val extracted =
                        withContext(Dispatchers.IO) {
                            val coroutineContext = currentCoroutineContext()
                            ZipArchiveReader.extractEntryToFile(
                                archiveFile = overlay.archiveFile,
                                entry = entry,
                                targetDir = overlay.tempDir,
                                maxBytes = ZipArchiveReader.previewByteLimit(entry.kind),
                                checkActive = { coroutineContext.ensureActive() },
                                format = overlay.index.format,
                            )
                        }
                    when (extracted) {
                        is ZipExtractResult.Ready -> {
                            extractedFileRef.value = extracted.file
                            ZipEntryPrepared.FileReady(extracted.file)
                        }
                        ZipExtractResult.TooLarge -> ZipEntryPrepared.TooLarge
                        ZipExtractResult.Unsafe -> ZipEntryPrepared.Unsafe
                        ZipExtractResult.Encrypted -> ZipEntryPrepared.Encrypted
                        ZipExtractResult.Failed -> ZipEntryPrepared.Failed
                    }
                }
            }
        preparedState = result
    }

    val currentPreviewOnly by rememberUpdatedState(previewOnly)
    val currentCanExportArchive by rememberUpdatedState(canExportArchive)
    val currentIsCurrentOverlay by rememberUpdatedState(isCurrentOverlay)
    val currentSettledKey by rememberUpdatedState(settledEntry.key)
    val entriesByKey = remember(overlay.overlayId) { entries.associateBy { it.key } }

    fun canExportEntryKey(key: String): Boolean {
        val entry = entriesByKey[key] ?: return false
        return !currentPreviewOnly && !entry.isEncrypted && currentCanExportArchive()
    }

    fun canCommitEntry(key: String): Boolean =
        currentIsCurrentOverlay() && key == currentSettledKey && canExportEntryKey(key)

    val archiveExportable = !previewOnly && canExportArchive()
    val canExportSettled = archiveExportable && !settledEntry.isEncrypted
    val safeFilename =
        remember(settledEntry.filename) { sanitizeAttachmentFilename(settledEntry.filename) }
    val settledPrepared =
        if (preparedKey == settledEntry.key) {
            preparedState
        } else {
            when {
                settledEntry.isEncrypted -> ZipEntryPrepared.Encrypted
                settledEntry.kind == ZipEntryKind.Other -> ZipEntryPrepared.Unsupported
                else -> ZipEntryPrepared.Loading
            }
        }
    val demotedNonSqlite =
        settledEntry.kind == ZipEntryKind.Database &&
            settledPrepared == ZipEntryPrepared.Unsupported
    val exportMediaType =
        remember(settledEntry.mimeType, settledEntry.filename, demotedNonSqlite) {
            if (demotedNonSqlite) "application/octet-stream"
            else normalizeExportMediaType(settledEntry.mimeType, settledEntry.filename)
        }
    val openContentType =
        remember(settledEntry.mimeType, exportMediaType, safeFilename) {
            if (requiresPackageInstallConfirmation(settledEntry.mimeType, safeFilename)) {
                settledEntry.mimeType
            } else {
                exportMediaType
            }
        }
    val canOpenSettled =
        canExportSettled &&
            settledPrepared != ZipEntryPrepared.Unsafe &&
            settledPrepared != ZipEntryPrepared.Encrypted

    val pickerTargetState = rememberLocalFileSaveTarget()
    val export =
        rememberLocalPreviewExport(
            activeKey = settledEntry.key,
            pickerTarget = pickerTargetState,
            feedbackKey = "${overlay.overlayId}:${settledEntry.key}",
            canStartExport = ::canExportEntryKey,
            openEnabled = canOpenSettled,
            isCurrentDestination = { currentIsCurrentOverlay() },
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
                    ArtifactSaveResult.Saved -> key == currentSettledKey && canExportEntryKey(key)
                    ArtifactSaveResult.Denied,
                    ArtifactSaveResult.Failed -> key == currentSettledKey
                }
            },
        )

    val openSettledExternally: (() -> Unit)? =
        if (canOpenSettled) {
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
                        onBack()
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
        val pagePrepared =
            if (active && preparedKey == entry.key) {
                preparedState
            } else {
                when {
                    entry.isEncrypted -> ZipEntryPrepared.Encrypted
                    entry.kind == ZipEntryKind.Other -> ZipEntryPrepared.Unsupported
                    else -> ZipEntryPrepared.Loading
                }
            }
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
        val matchingReturn = returnFocus?.takeIf {
            active &&
                it.targetArtifactId == overlay.openerArtifactId &&
                it.targetOverlayId == overlay.overlayId
        }
        val matchingSqliteReturn = sqliteReturnFocus?.takeIf {
            active &&
                it.targetArtifactId == overlay.openerArtifactId &&
                it.targetOverlayId == overlay.overlayId
        }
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
                        onOpenNestedZip = { file, nestedIndex, entryIdx ->
                            export.cancelHandoff()
                            onOpenNestedZip(
                                entry.filename,
                                file,
                                nestedIndex,
                                entryIdx,
                                expandedState.value,
                            )
                        },
                        onOpenSqliteObject = { file, schemaObject ->
                            export.cancelHandoff()
                            onOpenSqliteObject(
                                entry.filename,
                                file,
                                schemaObject,
                                archiveExportable && !entry.isEncrypted,
                                expandedState.value,
                            )
                        },
                        returnFocusKey = matchingReturn?.entryKey,
                        onReturnFocusConsumed = {
                            if (matchingReturn != null) onConsumeReturnFocus(matchingReturn)
                        },
                        sqliteReturnFocusKey = matchingSqliteReturn?.objectKey,
                        onConsumeSqliteReturnFocus = {
                            if (matchingSqliteReturn != null) {
                                onConsumeSqliteReturnFocus(matchingSqliteReturn)
                            }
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
    onOpenNestedZip: (File, ZipArchiveIndex, Int) -> Unit,
    onOpenSqliteObject: (File, SqliteSchemaObject) -> Unit,
    returnFocusKey: String?,
    onReturnFocusConsumed: () -> Unit,
    sqliteReturnFocusKey: String?,
    onConsumeSqliteReturnFocus: () -> Unit,
    find: PreviewFindController?,
    modifier: Modifier,
) {
    val interactiveActive = active && LocalDestinationInteractive.current
    val showLoading = rememberPreparationSkeleton(active && prepared is ZipEntryPrepared.Loading)
    val scrollState = rememberScrollState()
    val markdownActions =
        if ((prepared as? ZipEntryPrepared.TextReady)?.markdown != null) {
            rememberReadOnlyMarkdownActions(active = active, onFeedback = onFeedback)
        } else null
    val supportsFindBranch =
        prepared is ZipEntryPrepared.Loading ||
            prepared is ZipEntryPrepared.TextReady ||
            prepared is ZipEntryPrepared.NestedZipReady
    if (active && !supportsFindBranch) {
        DisablePreviewFind(find)
    }
    val demotedNonSqlite =
        entry.kind == ZipEntryKind.Database && prepared == ZipEntryPrepared.Unsupported
    val headerIcon = if (demotedNonSqlite) UiR.drawable.okou_ic_description else entry.iconRes()
    val headerMetadata =
        if (demotedNonSqlite) {
            val sizeLabel =
                Formatter.formatShortFileSize(LocalContext.current, entry.uncompressedSize)
            stringResource(
                UiR.string.artifact_metadata,
                stringResource(ArtifactsR.string.artifact_file),
                sizeLabel,
            )
        } else {
            zipEntrySubtitle(entry)
        }
    ArtifactReadingPreviewFrame(
        header =
            ArtifactReadingPreviewHeader(
                icon = headerIcon,
                title = entry.filename,
                metadata = headerMetadata,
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
                    text = prepared.text,
                    markdown = prepared.markdown,
                    interactiveActive = interactiveActive,
                    documentActions = markdownActions,
                    modifier = surface,
                    structured = prepared.structured,
                    truncation = prepared.truncation,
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
            is ZipEntryPrepared.NestedZipReady ->
                ArtifactZipArchiveBody(
                    index = prepared.index,
                    active = active,
                    onOpenEntry = { nestedIdx ->
                        onOpenNestedZip(prepared.file, prepared.index, nestedIdx)
                    },
                    modifier = surface,
                    returnFocusKey = returnFocusKey,
                    onReturnFocusConsumed = onReturnFocusConsumed,
                    find = find,
                )
            ZipEntryPrepared.NestedZipEmpty ->
                Box(surface) { PreviewStatus(ArtifactsR.string.artifact_zip_empty) }
            ZipEntryPrepared.NestedZipTooManyEntries ->
                Box(surface) {
                    PreviewStatus(
                        ArtifactsR.string.artifact_zip_too_many_entries,
                        onOpenWith = onOpenWith,
                        openWithEnabled = openWithEnabled,
                        openWithFocusable = interactiveActive,
                    )
                }
            is ZipEntryPrepared.SqliteReady ->
                ArtifactSqliteOverviewBody(
                    index = prepared.index,
                    active = active,
                    onOpenObject = { schemaObject ->
                        onOpenSqliteObject(prepared.file, schemaObject)
                    },
                    modifier = surface,
                    returnFocusKey = sqliteReturnFocusKey,
                    onReturnFocusConsumed = onConsumeSqliteReturnFocus,
                )
            ZipEntryPrepared.SqliteEmpty ->
                Box(surface) { PreviewStatus(ArtifactsR.string.artifact_sqlite_empty) }
            ZipEntryPrepared.SqliteInvalid ->
                Box(surface) {
                    PreviewStatus(
                        ArtifactsR.string.artifact_sqlite_invalid,
                        onOpenWith = onOpenWith,
                        openWithEnabled = openWithEnabled,
                        openWithFocusable = interactiveActive,
                    )
                }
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
                        when (entry.kind) {
                            ZipEntryKind.Zip -> ArtifactsR.string.artifact_zip_too_large
                            ZipEntryKind.Database -> ArtifactsR.string.artifact_sqlite_too_large
                            else -> R.string.artifact_zip_entry_too_large
                        },
                        onOpenWith = onOpenWith,
                        openWithEnabled = openWithEnabled,
                        openWithFocusable = interactiveActive,
                    )
                }
            ZipEntryPrepared.Unsafe ->
                Box(surface) { PreviewStatus(R.string.artifact_zip_entry_unsafe) }
            ZipEntryPrepared.Failed ->
                Box(surface) {
                    PreviewStatus(
                        if (entry.kind == ZipEntryKind.Zip) ArtifactsR.string.artifact_zip_invalid
                        else R.string.artifact_zip_entry_load_failed,
                    )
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
