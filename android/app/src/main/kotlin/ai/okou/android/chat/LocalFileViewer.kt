package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.SettingsModal
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactDocumentActions
import ai.okou.android.artifacts.ArtifactMediaHost
import ai.okou.android.artifacts.ArtifactReadingPreviewFrame
import ai.okou.android.artifacts.ArtifactReadingPreviewHeader
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.artifacts.ArtifactStructuredText
import ai.okou.android.artifacts.ArtifactTextPreviewBody
import ai.okou.android.artifacts.ArtifactTextTruncation
import ai.okou.android.artifacts.AudioMediaPreview
import ai.okou.android.artifacts.AudioPreviewHeight
import ai.okou.android.artifacts.ChatArtifactDocumentActions
import ai.okou.android.artifacts.DisablePreviewFind
import ai.okou.android.artifacts.FilePreviewBody
import ai.okou.android.artifacts.ImageViewerGroup
import ai.okou.android.artifacts.ImageViewerPage
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.MAX_TEXT_BYTES
import ai.okou.android.artifacts.PdfViewerPage
import ai.okou.android.artifacts.PreviewAspectRatio
import ai.okou.android.artifacts.PreviewFileFormat
import ai.okou.android.artifacts.PreviewFindController
import ai.okou.android.artifacts.PreviewFindStore
import ai.okou.android.artifacts.PreviewFindToolbarHost
import ai.okou.android.artifacts.PreviewLoading
import ai.okou.android.artifacts.PreviewOverlayHost
import ai.okou.android.artifacts.PreviewOverlayStack
import ai.okou.android.artifacts.PreviewStatus
import ai.okou.android.artifacts.SqliteSchemaObject
import ai.okou.android.artifacts.VideoViewerPage
import ai.okou.android.artifacts.ViewerMediaSource
import ai.okou.android.artifacts.ViewerPageChrome
import ai.okou.android.artifacts.ViewerPagingFocus
import ai.okou.android.artifacts.copyLocalFileToOutput
import ai.okou.android.artifacts.decodeBoundedUtf8Text
import ai.okou.android.artifacts.detectArchiveFormat
import ai.okou.android.artifacts.genericFileType
import ai.okou.android.artifacts.isPreviewableDocument
import ai.okou.android.artifacts.normalizeExportMediaType
import ai.okou.android.artifacts.openDocumentOutputStream
import ai.okou.android.artifacts.openOriginalFile
import ai.okou.android.artifacts.prepareArtifactDocumentPreview
import ai.okou.android.artifacts.rememberLocalPreviewExport
import ai.okou.android.artifacts.rememberPreviewFileExport
import ai.okou.android.artifacts.rememberPreviewFindController
import ai.okou.android.artifacts.rememberReadableFileState
import ai.okou.android.artifacts.shareOriginalFile
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.rememberPagerSettlement
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.state.rememberImageViewerExpanded
import ai.okou.android.state.rememberLocalFileSaveTarget
import ai.okou.android.web.LocalAuthenticatedWebOpener
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class LocalFilePreviewKind {
    Image,
    Pdf,
    Video,
    Audio,
    Document,
    Zip,
    Database;

    val isFullViewport: Boolean
        get() = this == Image || this == Pdf || this == Video
}

internal data class LocalFilePreviewItem(
    val accessKey: String,
    val kind: LocalFilePreviewKind,
    val filename: String,
    val contentType: String,
    val size: Long?,
    val file: LocalFileState,
)

internal sealed interface ChatDraftPreviewTarget {
    val returnKey: String

    data class Images(val keys: List<String>, val start: Int) : ChatDraftPreviewTarget {
        override val returnKey: String
            get() = keys[start]
    }

    data class File(
        val key: String,
        val kind: LocalFilePreviewKind,
        val filename: String,
        val contentType: String,
        val size: Long?,
    ) : ChatDraftPreviewTarget {
        override val returnKey: String
            get() = key
    }
}

internal data class ChatDraftPreviewVisit(
    val composerTarget: ComposerTarget = ComposerTarget(),
    val targetKey: String = composerTarget.key,
    val draftKey: String,
    val target: ChatDraftPreviewTarget,
    val restoreKeyboard: Boolean,
    val inModal: Boolean = false,
)

internal data class ChatDraftPreviewReturn(
    val targetKey: String,
    val draftKey: String,
    val returnKey: String,
    val restoreKeyboard: Boolean,
)

internal fun localFilePreviewKind(
    contentType: String,
    filename: String,
): LocalFilePreviewKind? {
    val resolvedType = resolveAttachmentContentType(contentType, filename)
    return when {
        resolvedType.isAttachmentImage -> LocalFilePreviewKind.Image
        resolvedType.isAttachmentPdf -> LocalFilePreviewKind.Pdf
        resolvedType.isAttachmentVideo -> LocalFilePreviewKind.Video
        resolvedType.isAttachmentAudio -> LocalFilePreviewKind.Audio
        isAttachmentArchive(resolvedType, filename) -> LocalFilePreviewKind.Zip
        isAttachmentSqlite(resolvedType, filename) -> LocalFilePreviewKind.Database
        isPreviewableDocument(resolvedType, filename) -> LocalFilePreviewKind.Document
        else -> null
    }
}

@Composable
internal fun ChatDraftPreviewViewer(
    model: ChatComposerModel,
    target: ComposerTarget,
    visit: ChatDraftPreviewVisit,
    attachments: List<DraftChatAttachment>,
    wide: Boolean,
    onBack: () -> Unit,
    handleSystemBack: Boolean = true,
) {
    val byKey = remember(attachments) { attachments.filter { it.staged }.associateBy { it.key } }
    val items =
        remember(model, visit, byKey) {
            when (val preview = visit.target) {
                is ChatDraftPreviewTarget.Images ->
                    preview.keys.map { key ->
                        val image = byKey[key]
                        LocalFilePreviewItem(
                            accessKey = key,
                            kind = LocalFilePreviewKind.Image,
                            filename = image?.filename.orEmpty(),
                            contentType = image?.resolvedContentType() ?: "image/*",
                            size = image?.size,
                            file =
                                image?.let { LocalFileState.Ready(model.attachmentFile(it.key)) }
                                    ?: LocalFileState.Unavailable,
                        )
                    }
                is ChatDraftPreviewTarget.File -> {
                    val active = byKey[preview.key]
                    listOf(
                        LocalFilePreviewItem(
                            accessKey = preview.key,
                            kind = preview.kind,
                            filename = active?.filename ?: preview.filename,
                            contentType = active?.resolvedContentType() ?: preview.contentType,
                            size = active?.size ?: preview.size,
                            file =
                                active?.let { LocalFileState.Ready(model.attachmentFile(it.key)) }
                                    ?: LocalFileState.Unavailable,
                        ),
                    )
                }
            }
        }
    val startIndex = (visit.target as? ChatDraftPreviewTarget.Images)?.start ?: 0
    val scopeTitle =
        stringResource(
            if (visit.target is ChatDraftPreviewTarget.Images) {
                R.string.artifact_scope_unsent_images
            } else {
                R.string.chat_attachments
            },
        )
    LocalFileViewer(
        items = items,
        startIndex = startIndex,
        wide = wide,
        onBack = onBack,
        scopeTitle = scopeTitle,
        canAccess = { key ->
            model.draftPreviewVisit === visit &&
                model.uiState.value.draftKey(target) == visit.draftKey &&
                model.uiState.value.attachments(target).any { it.key == key && it.staged }
        },
        handleSystemBack = handleSystemBack,
    )
}

@Composable
internal fun LocalFileViewer(
    item: LocalFilePreviewItem,
    wide: Boolean,
    onBack: () -> Unit,
    scopeTitle: String? = null,
    canAccess: (String) -> Boolean = { true },
    handleSystemBack: Boolean = true,
) {
    LocalFileViewer(
        items = listOf(item),
        startIndex = 0,
        wide = wide,
        onBack = onBack,
        scopeTitle = scopeTitle,
        canAccess = canAccess,
        handleSystemBack = handleSystemBack,
    )
}

@Composable
internal fun LocalFileViewer(
    items: List<LocalFilePreviewItem>,
    wide: Boolean,
    onBack: () -> Unit,
    startIndex: Int = 0,
    scopeTitle: String? = null,
    canAccess: (String) -> Boolean = { true },
    handleSystemBack: Boolean = true,
) {
    if (items.isEmpty()) return
    val pager =
        rememberPagerState(initialPage = startIndex.coerceIn(0, items.lastIndex)) { items.size }
    val settlement = rememberPagerSettlement(pager)
    val selectedIndex = settlement.settledPage.coerceIn(0, items.lastIndex)
    val paging = !settlement.isSettled
    val selectedItem = items[selectedIndex]
    val verifiedFiles = items.map { item ->
        key(item.accessKey) { rememberVerifiedLocalFile(item.file) }
    }
    val selectedFile = verifiedFiles[selectedIndex]
    val activeReadyFile = (selectedFile as? LocalFileState.Ready)?.file
    val activeUnavailable = selectedFile is LocalFileState.Unavailable

    val context = LocalContext.current
    val currentItems by rememberUpdatedState(items)
    val currentVerifiedFiles by rememberUpdatedState(verifiedFiles)
    val currentSelectedKey by rememberUpdatedState(selectedItem.accessKey)
    val currentCanAccess by rememberUpdatedState(canAccess)
    fun targetFileFor(key: String): File? {
        val index = currentItems.indexOfFirst { it.accessKey == key }
        return when (val verified = currentVerifiedFiles.getOrNull(index)) {
            is LocalFileState.Ready -> verified.file
            LocalFileState.Loading ->
                (currentItems.getOrNull(index)?.file as? LocalFileState.Ready)?.file
            LocalFileState.Unavailable,
            null -> null
        }
    }
    fun canExport(key: String): Boolean = currentCanAccess(key) && targetFileFor(key) != null

    val expandedState = rememberImageViewerExpanded()
    val pickerTargetState = rememberLocalFileSaveTarget()
    val hasOverlayHost = items.any {
        it.kind == LocalFilePreviewKind.Zip || it.kind == LocalFilePreviewKind.Database
    }
    val rootFindStore = remember { PreviewFindStore() }
    val wideDetail = wide && !expandedState.value
    val overlays =
        remember(context, selectedItem, activeReadyFile) {
            val mediaHost = context.applicationContext as? ArtifactMediaHost
            PreviewOverlayStack(
                createDir = { id ->
                    mediaHost?.createZipExtractDir(id)
                        ?: File(context.cacheDir, "zip_reads/local-layer-$id")
                },
                deleteDirs = { dirs ->
                    mediaHost?.deleteZipExtractDirs(dirs) ?: dirs.forEach { it.deleteRecursively() }
                },
            )
        }
    DisposableEffect(overlays) { onDispose { overlays.clear() } }

    // The root page can leave composition while a child is on top. Keep the result with its file.
    val inspection = rememberFileInspection(selectedItem, activeReadyFile)
    val rootViewer: @Composable () -> Unit = {
        val fileExport =
            rememberPreviewFileExport(
                selectedItem.contentType,
                selectedItem.filename,
                inspection,
                archive = selectedItem.kind == LocalFilePreviewKind.Zip,
            )
        val selectedSafeFilename = fileExport.filename
        val effectiveSelectedMediaType = fileExport.mediaType
        val openContentType = fileExport.openType
        val canOpenSelected = activeReadyFile != null && openContentType != null
        val atRoot = overlays.atRoot
        fun isCurrentItem(key: String) = overlays.atRoot && key == currentSelectedKey
        fun canCommitSelected(key: String) = isCurrentItem(key) && currentCanAccess(key)
        val export =
            rememberLocalPreviewExport(
                activeKey = selectedItem.accessKey,
                pickerTarget = pickerTargetState,
                feedbackKey = selectedItem.accessKey,
                canStartExport = ::canExport,
                openEnabled = canOpenSelected && atRoot,
                isCurrentDestination = { overlays.atRoot },
                acceptSaveDestination = ::isCurrentItem,
                writeSave = { key, uri ->
                    val targetFile = targetFileFor(key)
                    when {
                        !canCommitSelected(key) -> ArtifactSaveResult.Denied
                        targetFile == null -> ArtifactSaveResult.Failed
                        else ->
                            copyLocalFileToOutput(targetFile) {
                                context.contentResolver.openDocumentOutputStream(uri)
                            }
                    }
                },
                shouldPublishSaveResult = { key, outcome ->
                    when (outcome) {
                        ArtifactSaveResult.Saving -> true
                        ArtifactSaveResult.Saved -> key == currentSelectedKey && canExport(key)
                        ArtifactSaveResult.Denied,
                        ArtifactSaveResult.Failed -> key == currentSelectedKey
                    }
                },
            )
        var pdfPagingLocked by
            remember(selectedItem.accessKey, selectedItem.kind) { mutableStateOf(false) }
        val findPageKey = Pair(selectedItem.accessKey, selectedIndex)
        val find = rememberPreviewFindController(pageKey = findPageKey, store = rootFindStore)
        val handleBack: () -> Unit = {
            export.cancelHandoff()
            onBack()
        }
        LiveDestinationBackHandler(
            enabled = handleSystemBack && atRoot,
            onBack = handleBack,
        )
        suspend fun copySelectedForHandoff(key: String, copy: File): ArtifactSaveResult {
            val targetFile = targetFileFor(key) ?: return ArtifactSaveResult.Failed
            val copied = copyLocalFileToOutput(targetFile) { copy.outputStream() }
            return if (targetFileFor(key) == null) ArtifactSaveResult.Failed else copied
        }
        val openSelectedExternally: (() -> Unit)? =
            if (openContentType != null && activeReadyFile != null) {
                {
                    val openKey = selectedItem.accessKey
                    export.openWith(openKey, selectedSafeFilename, openContentType) {
                        allowPackageInstall ->
                        openOriginalFile(
                            context = context,
                            filename = selectedSafeFilename,
                            contentType = openContentType,
                            canCommit = { canCommitSelected(openKey) },
                            allowPackageInstall = allowPackageInstall,
                        ) { copy ->
                            copySelectedForHandoff(openKey, copy)
                        }
                    }
                }
            } else null
        ImageViewerGroup(
            pager = pager,
            wide = wide,
            activeUnavailable = activeUnavailable,
            lockPaging = selectedItem.kind == LocalFilePreviewKind.Pdf && pdfPagingLocked,
            settlement = settlement,
            activeKey = selectedItem.accessKey,
            expandedState = expandedState,
            toolbar = { fullWindow, toggle ->
                PreviewFindToolbarHost(
                    find = find,
                    wide = wide,
                    expanded = fullWindow,
                    wideDetailInset = !selectedItem.kind.isFullViewport,
                    resetKey = findPageKey,
                ) { onFind ->
                    ImageViewerToolbar(
                        backLabel = UiR.string.okou_back,
                        onBack = handleBack,
                        wide = wide,
                        expanded = fullWindow,
                        onExpand = toggle,
                        saveEnabled = export.enabled,
                        onSave =
                            activeReadyFile?.let {
                                {
                                    export.save(
                                        selectedItem.accessKey,
                                        selectedSafeFilename,
                                        effectiveSelectedMediaType,
                                    )
                                }
                            },
                        onShare =
                            activeReadyFile?.let {
                                {
                                    val shareKey = selectedItem.accessKey
                                    export.share(shareKey) {
                                        shareOriginalFile(
                                            context = context,
                                            filename = selectedSafeFilename,
                                            contentType = effectiveSelectedMediaType,
                                            canCommit = { canCommitSelected(shareKey) },
                                        ) { copy ->
                                            copySelectedForHandoff(shareKey, copy)
                                        }
                                    }
                                }
                            },
                        onSource = null,
                        links = null,
                        restoreSourceFocus = find.pendingRestoreTriggerFocus,
                        onSourceFocusRestored = find::consumeRestoreTriggerFocus,
                        scopeTitle = scopeTitle,
                        imageActions = selectedItem.kind == LocalFilePreviewKind.Image,
                        wideDetailInset = !selectedItem.kind.isFullViewport,
                        onOpenWith = openSelectedExternally,
                        onFind = onFind,
                    )
                }
            },
        ) { index, zoom, viewer, pagingActions, pageModifier, animationScale ->
            val item = items[index]
            val pageFile = verifiedFiles[index]
            val pageMediaType =
                remember(item.contentType, item.filename) {
                    normalizeExportMediaType(item.contentType, item.filename)
                }
            val pageSaveResult = export.saveResultFor(item.accessKey)
            val pageSnackbar = export.snackbar.takeIf { index == selectedIndex }
            val pageSharing = export.isSharing(item.accessKey) && index == selectedIndex
            val pageOpening = export.isOpening(item.accessKey) && index == selectedIndex
            val pageSource = ViewerMediaSource.Local(pageFile)
            val pageChrome =
                ViewerPageChrome(
                    saveResult = pageSaveResult,
                    sharing = pageSharing,
                    opening = pageOpening,
                    shareSnackbar = pageSnackbar,
                    onFeedback = export::reportFeedback.takeIf { index == selectedIndex },
                )
            val pagePagingFocus = ViewerPagingFocus(actions = pagingActions)
            key(item.accessKey, item.kind) {
                when (item.kind) {
                    LocalFilePreviewKind.Image ->
                        ImageViewerPage(
                            source = pageSource,
                            description = item.filename.takeIf { it.isNotBlank() },
                            zoom = zoom,
                            viewer = viewer,
                            modifier = pageModifier,
                            animationScale = animationScale,
                            pagingFocus = pagePagingFocus,
                            chrome = pageChrome,
                        )
                    LocalFilePreviewKind.Pdf ->
                        PdfViewerPage(
                            source = pageSource,
                            description = item.filename,
                            modifier = pageModifier,
                            active = index == selectedIndex,
                            animationScale = animationScale,
                            pagingFocus = pagePagingFocus,
                            chrome = pageChrome,
                            onLockPagingChanged = { locked ->
                                if (index == selectedIndex) pdfPagingLocked = locked
                            },
                            find = find.takeIf { index == selectedIndex },
                        )
                    LocalFilePreviewKind.Video ->
                        VideoViewerPage(
                            source = pageSource,
                            description = item.filename,
                            modifier = pageModifier,
                            active = index == selectedIndex,
                            paging = paging,
                            autoPlay = false,
                            animationScale = animationScale,
                            pagingFocus = pagePagingFocus,
                            chrome = pageChrome,
                        )
                    LocalFilePreviewKind.Audio ->
                        LocalAudioPreviewPage(
                            filename = item.filename,
                            mediaType = pageMediaType,
                            size = item.size,
                            file = pageFile,
                            active = index == selectedIndex,
                            paging = paging,
                            wideDetail = wideDetail,
                            saveResult = pageSaveResult,
                            shareSnackbar = pageSnackbar,
                            sharing = pageSharing,
                            opening = pageOpening,
                            modifier = pageModifier,
                        )
                    LocalFilePreviewKind.Document ->
                        LocalDocumentPreviewPage(
                            filename = item.filename,
                            mediaType = pageMediaType,
                            size = item.size,
                            file = pageFile,
                            active = index == selectedIndex,
                            wideDetail = wideDetail,
                            saveResult = pageSaveResult,
                            shareSnackbar = pageSnackbar,
                            sharing = pageSharing,
                            opening = pageOpening,
                            canExport = canExport(item.accessKey),
                            onOpenWith = openSelectedExternally.takeIf { index == selectedIndex },
                            openWithEnabled = export.enabled,
                            onFeedback = export::reportFeedback,
                            find = find.takeIf { index == selectedIndex },
                            modifier = pageModifier,
                        )
                    LocalFilePreviewKind.Zip,
                    LocalFilePreviewKind.Database -> {
                        val active = index == selectedIndex
                        val focus = if (active) overlays.returnFocusFor(item.accessKey) else null
                        LocalInspectedFilePage(
                            item = item,
                            mediaType = pageMediaType,
                            file = pageFile,
                            inspection = inspection.takeIf { active },
                            active = active,
                            wideDetail = wideDetail,
                            chrome = pageChrome,
                            onOpenWith = openSelectedExternally.takeIf { active },
                            openWithEnabled = export.enabled,
                            onOpenEntry = { archive, entryIndex ->
                                export.cancelHandoff()
                                overlays.openArchive(
                                    item.accessKey,
                                    item.filename,
                                    archive,
                                    entryIndex,
                                    previewOnly = false,
                                    initiallyExpanded = expandedState.value,
                                )
                            },
                            onOpenObject = { database, schemaObject ->
                                export.cancelHandoff()
                                overlays.openTable(
                                    item.accessKey,
                                    database,
                                    schemaObject.key,
                                    canExport = canExport(item.accessKey),
                                    initiallyExpanded = expandedState.value,
                                )
                            },
                            returnFocusKey = focus?.key,
                            onReturnFocusConsumed = {
                                if (focus != null) overlays.consumeReturnFocus(focus)
                            },
                            find = find.takeIf { active },
                            modifier = pageModifier,
                        )
                    }
                }
            }
        }
    }
    if (hasOverlayHost) {
        PreviewOverlayHost(
            overlays = overlays,
            wide = wide,
            exportAccess = { key -> { canExport(key) } },
        ) {
            rootViewer()
        }
    } else {
        rootViewer()
    }
}

@Composable
private fun rememberVerifiedLocalFile(state: LocalFileState): LocalFileState =
    when (state) {
        LocalFileState.Loading -> LocalFileState.Loading
        LocalFileState.Unavailable -> LocalFileState.Unavailable
        is LocalFileState.Ready ->
            rememberReadableFileState(state.file) ?: LocalFileState.Unavailable
    }

@Composable
internal fun ModalLocalFileViewerDialog(
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    SettingsModal(onDismiss = onBack, fullScreen = true) {
        val dialogBackOwner = LocalView.current.findViewTreeOnBackPressedDispatcherOwner()
        if (dialogBackOwner != null) {
            CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides dialogBackOwner) {
                content()
            }
        } else {
            content()
        }
    }
}

@Composable
private fun LocalAudioPreviewPage(
    filename: String,
    mediaType: String,
    size: Long?,
    file: LocalFileState,
    active: Boolean,
    paging: Boolean,
    wideDetail: Boolean,
    saveResult: ArtifactSaveResult?,
    shareSnackbar: SnackbarHostState?,
    sharing: Boolean,
    opening: Boolean,
    modifier: Modifier,
) {
    val loading = file is LocalFileState.Loading
    val ready = file is LocalFileState.Ready
    val showLoading = rememberPreparationSkeleton(loading)
    ArtifactReadingPreviewFrame(
        header =
            ArtifactReadingPreviewHeader(
                icon = UiR.drawable.okou_ic_audio_file,
                title = filename,
                metadata = attachmentSummary(mediaType, size, filename),
            ),
        wide = wideDetail,
        saveResult = saveResult,
        sharing = sharing,
        opening = opening,
        shareSnackbar = shareSnackbar,
        modifier = modifier,
    ) {
        val surface = Modifier.fillMaxWidth().testTag("artifact_preview_surface")
        when {
            loading ->
                Box(surface) {
                    if (showLoading) {
                        PreviewLoading(
                            Modifier.fillMaxWidth().height(AudioPreviewHeight),
                            announce = active && LocalDestinationInteractive.current,
                        )
                    }
                }
            !ready ->
                Box(surface) {
                    PreviewStatus(MediaR.string.artifact_preview_unavailable, ratio = false)
                }
            else ->
                AudioMediaPreview(
                    source = ViewerMediaSource.Local(file),
                    active = active,
                    paging = paging,
                    problem = null,
                    mediaState = null,
                    modifier = surface,
                )
        }
    }
}

private sealed interface LocalDocumentLoadState {
    data object Loading : LocalDocumentLoadState

    data object Unavailable : LocalDocumentLoadState

    data object Unsupported : LocalDocumentLoadState

    data class Ready(
        val text: String,
        val markdown: ArtifactMarkdownDocument?,
        val structured: ArtifactStructuredText? = null,
        val truncation: ArtifactTextTruncation? = null,
    ) : LocalDocumentLoadState
}

private sealed interface LocalTextRead {
    data object Unavailable : LocalTextRead

    data object Binary : LocalTextRead

    data class Ready(
        val text: String,
        val truncated: Boolean,
        val previewBytes: Long,
        val totalBytes: Long?,
    ) : LocalTextRead
}

private fun readBoundedLocalText(file: File): LocalTextRead {
    if (!file.isFile || !file.canRead()) return LocalTextRead.Unavailable
    return try {
        val fileLength = file.length().takeIf { it >= 0L }
        val probeLimit = MAX_TEXT_BYTES + 1L
        val output = ByteArrayOutputStream()
        var kept = 0L
        var totalRead = 0L
        file.inputStream().use { input ->
            val chunk = ByteArray(DEFAULT_BUFFER_SIZE)
            while (totalRead < probeLimit) {
                val toRead = minOf(chunk.size.toLong(), probeLimit - totalRead).toInt()
                val read = input.read(chunk, 0, toRead)
                if (read < 0) break
                if (read > 0) {
                    val keep = minOf(read.toLong(), MAX_TEXT_BYTES - kept).toInt()
                    if (keep > 0) {
                        output.write(chunk, 0, keep)
                        kept += keep
                    }
                    totalRead += read
                }
            }
        }
        val truncated = totalRead > MAX_TEXT_BYTES
        val bytes = output.toByteArray()
        val text = decodeBoundedUtf8Text(bytes, truncated) ?: return LocalTextRead.Binary
        LocalTextRead.Ready(
            text = text,
            truncated = truncated,
            previewBytes = bytes.size.toLong(),
            totalBytes = fileLength?.takeIf { it >= totalRead },
        )
    } catch (_: IOException) {
        LocalTextRead.Unavailable
    } catch (_: SecurityException) {
        LocalTextRead.Unavailable
    }
}

@Composable
internal fun rememberReadOnlyMarkdownActions(
    active: Boolean,
    onFeedback: (CopyFeedbackNotice) -> Unit,
): ArtifactDocumentActions {
    val context = LocalContext.current
    val latestWebOpener by rememberUpdatedState(LocalAuthenticatedWebOpener.current)
    val latestInteractive by rememberUpdatedState(active && LocalDestinationInteractive.current)
    val latestFeedback by rememberUpdatedState(onFeedback)
    fun reportError(@StringRes message: Int) {
        latestFeedback(CopyFeedbackNotice(message, isError = true))
    }
    return remember(context) {
        ChatArtifactDocumentActions(
            media =
                ChatArtifactActions(
                    open = { _, _ ->
                        if (latestInteractive)
                            reportError(ArtifactsR.string.artifact_link_unavailable)
                    },
                    restoreKey = null,
                    restored = {},
                    canOpenInlineMedia = false,
                ),
            links =
                ConversationLinkActions(
                    open = { link, _ ->
                        if (!latestInteractive) return@ConversationLinkActions
                        when (link) {
                            is ConversationLink.Web ->
                                if (!openWebLink(context, link.url, latestWebOpener)) {
                                    reportError(UiR.string.browser_unavailable)
                                }
                            is ConversationLink.Mail ->
                                if (!openMailLink(context, link.uri)) {
                                    reportError(UiR.string.mail_app_unavailable)
                                }
                            is ConversationLink.Chat,
                            is ConversationLink.Workflow ->
                                reportError(R.string.conversation_link_unavailable)
                        }
                    },
                    restoreKey = null,
                    restored = {},
                ),
            code =
                ConversationCodeActions(
                    open = null,
                    returning = null,
                    restored = {},
                    feedback = { if (latestInteractive) latestFeedback(it) },
                    mermaid = null,
                ),
        )
    }
}

@Composable
private fun LocalDocumentPreviewPage(
    filename: String,
    mediaType: String,
    size: Long?,
    file: LocalFileState,
    active: Boolean,
    wideDetail: Boolean,
    saveResult: ArtifactSaveResult?,
    shareSnackbar: SnackbarHostState?,
    sharing: Boolean,
    opening: Boolean,
    canExport: Boolean,
    onOpenWith: (() -> Unit)?,
    openWithEnabled: Boolean,
    onFeedback: (CopyFeedbackNotice) -> Unit,
    find: PreviewFindController?,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val interactiveActive = active && LocalDestinationInteractive.current
    var loadState by
        remember(file) {
            mutableStateOf<LocalDocumentLoadState>(
                when (file) {
                    LocalFileState.Loading -> LocalDocumentLoadState.Loading
                    LocalFileState.Unavailable -> LocalDocumentLoadState.Unavailable
                    is LocalFileState.Ready -> LocalDocumentLoadState.Loading
                },
            )
        }
    LaunchedWhenInteractive(file, mediaType, filename) {
        when (file) {
            LocalFileState.Loading -> loadState = LocalDocumentLoadState.Loading
            LocalFileState.Unavailable -> loadState = LocalDocumentLoadState.Unavailable
            is LocalFileState.Ready -> {
                loadState = LocalDocumentLoadState.Loading
                val read = withContext(Dispatchers.IO) { readBoundedLocalText(file.file) }
                loadState =
                    when (read) {
                        LocalTextRead.Unavailable -> LocalDocumentLoadState.Unavailable
                        LocalTextRead.Binary -> LocalDocumentLoadState.Unsupported
                        is LocalTextRead.Ready -> {
                            val prepared =
                                prepareArtifactDocumentPreview(
                                    contentType = mediaType,
                                    filename = filename,
                                    rawText = read.text,
                                    byteTruncated = read.truncated,
                                    previewBytes = read.previewBytes,
                                    totalBytes = read.totalBytes ?: size,
                                ) { text ->
                                    ArtifactMarkdownDocument(text, inlineImages = false) {
                                        markdownTimeFormat(context)
                                    }
                                }
                            LocalDocumentLoadState.Ready(
                                text = prepared.text,
                                markdown = prepared.markdown,
                                structured = prepared.structured,
                                truncation = prepared.truncation,
                            )
                        }
                    }
            }
        }
    }
    val showLoading = rememberPreparationSkeleton(loadState == LocalDocumentLoadState.Loading)
    val markdownActions =
        if ((loadState as? LocalDocumentLoadState.Ready)?.markdown != null) {
            rememberReadOnlyMarkdownActions(active = active, onFeedback = onFeedback)
        } else null
    if (
        active &&
            loadState !is LocalDocumentLoadState.Loading &&
            loadState !is LocalDocumentLoadState.Ready
    ) {
        DisablePreviewFind(find)
    }
    ArtifactReadingPreviewFrame(
        header =
            ArtifactReadingPreviewHeader(
                icon = UiR.drawable.okou_ic_description,
                title = filename,
                metadata = attachmentSummary(mediaType, size, filename),
            ),
        wide = wideDetail,
        saveResult = saveResult,
        sharing = sharing,
        opening = opening,
        shareSnackbar = shareSnackbar,
        structured = (loadState as? LocalDocumentLoadState.Ready)?.structured,
        active = active,
        modifier = modifier,
    ) {
        val surface = Modifier.fillMaxWidth().testTag("artifact_preview_surface")
        when (val state = loadState) {
            is LocalDocumentLoadState.Ready ->
                ArtifactTextPreviewBody(
                    text = state.text,
                    markdown = state.markdown,
                    interactiveActive = interactiveActive,
                    documentActions = markdownActions,
                    modifier = surface,
                    structured = state.structured,
                    truncation = state.truncation,
                    canExport = canExport,
                    onCopyFeedback = onFeedback,
                    active = active,
                    find = find,
                )
            LocalDocumentLoadState.Unavailable ->
                Box(surface) { PreviewStatus(MediaR.string.artifact_preview_unavailable) }
            LocalDocumentLoadState.Unsupported ->
                Box(surface) {
                    PreviewStatus(
                        MediaR.string.artifact_preview_unsupported,
                        onOpenWith = onOpenWith,
                        openWithEnabled = openWithEnabled,
                        openWithFocusable = interactiveActive,
                    )
                }
            LocalDocumentLoadState.Loading ->
                if (showLoading) {
                    Box(surface) {
                        PreviewLoading(
                            Modifier.fillMaxWidth().aspectRatio(PreviewAspectRatio),
                            announce = interactiveActive,
                        )
                    }
                }
        }
    }
}

@Composable
private fun rememberFileInspection(
    item: LocalFilePreviewItem,
    file: File?,
): ArtifactContent.FilePreview? {
    if (
        file == null ||
            (item.kind != LocalFilePreviewKind.Zip && item.kind != LocalFilePreviewKind.Database)
    )
        return null
    var result by remember(item, file) { mutableStateOf<ArtifactContent.FilePreview?>(null) }
    LaunchedWhenInteractive(item, file) {
        val format =
            if (item.kind == LocalFilePreviewKind.Database) {
                PreviewFileFormat.Database
            } else {
                val type = normalizeExportMediaType(item.contentType, item.filename)
                detectArchiveFormat(type, item.filename)?.let { PreviewFileFormat.Archive(it) }
            }
        result = format?.inspect(file, item.filename) ?: ArtifactContent.ZipInvalid
    }
    return result
}

@Composable
private fun LocalInspectedFilePage(
    item: LocalFilePreviewItem,
    mediaType: String,
    file: LocalFileState,
    inspection: ArtifactContent.FilePreview?,
    active: Boolean,
    wideDetail: Boolean,
    chrome: ViewerPageChrome,
    onOpenWith: (() -> Unit)?,
    openWithEnabled: Boolean,
    onOpenEntry: (ArtifactContent.Zip, Int) -> Unit,
    onOpenObject: (ArtifactContent.Sqlite, SqliteSchemaObject) -> Unit,
    returnFocusKey: String?,
    onReturnFocusConsumed: () -> Unit,
    find: PreviewFindController?,
    modifier: Modifier,
) {
    val showLoading =
        rememberPreparationSkeleton(inspection == null && file != LocalFileState.Unavailable)
    if (
        active &&
            inspection !is ArtifactContent.Zip &&
            (inspection != null || file is LocalFileState.Unavailable)
    ) {
        DisablePreviewFind(find)
    }
    val generic = inspection.genericFileType
    ArtifactReadingPreviewFrame(
        header =
            ArtifactReadingPreviewHeader(
                icon =
                    when {
                        generic != null -> UiR.drawable.okou_ic_description
                        item.kind == LocalFilePreviewKind.Zip -> UiR.drawable.okou_ic_folder_zip
                        else -> UiR.drawable.okou_ic_database
                    },
                title = item.filename,
                metadata =
                    if (generic != null) attachmentSummary(generic, item.size)
                    else attachmentSummary(mediaType, item.size, item.filename),
            ),
        wide = wideDetail,
        saveResult = chrome.saveResult,
        sharing = chrome.sharing,
        opening = chrome.opening,
        shareSnackbar = chrome.shareSnackbar,
        modifier = modifier,
    ) {
        val surface = Modifier.fillMaxWidth().testTag("artifact_preview_surface")
        when {
            inspection != null ->
                FilePreviewBody(
                    content = inspection,
                    active = active,
                    modifier = surface,
                    onOpenEntry = onOpenEntry,
                    onOpenObject = onOpenObject,
                    returnFocusKey = returnFocusKey,
                    onReturnFocusConsumed = onReturnFocusConsumed,
                    find = find,
                    onOpenWith = onOpenWith,
                    openWithEnabled = openWithEnabled,
                )
            file is LocalFileState.Unavailable ->
                Box(surface) { PreviewStatus(MediaR.string.artifact_preview_unavailable) }
            showLoading ->
                Box(surface) {
                    PreviewLoading(
                        Modifier.fillMaxWidth().aspectRatio(PreviewAspectRatio),
                        announce = active && LocalDestinationInteractive.current,
                    )
                }
        }
    }
}
