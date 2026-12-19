package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouNavDisplay
import ai.okou.android.R
import ai.okou.android.SettingsModal
import ai.okou.android.WorkspacePageDirection
import ai.okou.android.artifacts.ArtifactDocumentActions
import ai.okou.android.artifacts.ArtifactMediaHost
import ai.okou.android.artifacts.ArtifactReadingPreviewFrame
import ai.okou.android.artifacts.ArtifactReadingPreviewHeader
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.artifacts.ArtifactSqliteOverviewBody
import ai.okou.android.artifacts.ArtifactStructuredText
import ai.okou.android.artifacts.ArtifactTextPreviewBody
import ai.okou.android.artifacts.ArtifactTextTruncation
import ai.okou.android.artifacts.ArtifactZipArchiveBody
import ai.okou.android.artifacts.AudioMediaPreview
import ai.okou.android.artifacts.AudioPreviewHeight
import ai.okou.android.artifacts.ChatArtifactDocumentActions
import ai.okou.android.artifacts.DisablePreviewFind
import ai.okou.android.artifacts.ImageViewerGroup
import ai.okou.android.artifacts.ImageViewerPage
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.MAX_SQLITE_BYTES
import ai.okou.android.artifacts.MAX_TEXT_BYTES
import ai.okou.android.artifacts.MAX_ZIP_BYTES
import ai.okou.android.artifacts.PdfViewerPage
import ai.okou.android.artifacts.PreviewAspectRatio
import ai.okou.android.artifacts.PreviewFindController
import ai.okou.android.artifacts.PreviewFindStore
import ai.okou.android.artifacts.PreviewFindToolbarHost
import ai.okou.android.artifacts.PreviewLoading
import ai.okou.android.artifacts.PreviewStatus
import ai.okou.android.artifacts.SqliteDatabaseIndex
import ai.okou.android.artifacts.SqliteDatabaseReader
import ai.okou.android.artifacts.SqliteInspectResult
import ai.okou.android.artifacts.SqliteObjectKind
import ai.okou.android.artifacts.SqliteReturnFocus
import ai.okou.android.artifacts.SqliteSchemaObject
import ai.okou.android.artifacts.SqliteTableDetailScreen
import ai.okou.android.artifacts.SqliteTableOverlay
import ai.okou.android.artifacts.VideoViewerPage
import ai.okou.android.artifacts.ViewerMediaSource
import ai.okou.android.artifacts.ViewerPageChrome
import ai.okou.android.artifacts.ViewerPagingFocus
import ai.okou.android.artifacts.ZipArchiveIndex
import ai.okou.android.artifacts.ZipArchiveReader
import ai.okou.android.artifacts.ZipEntryOverlay
import ai.okou.android.artifacts.ZipEntrySequenceScreen
import ai.okou.android.artifacts.ZipInspectResult
import ai.okou.android.artifacts.ZipReturnFocus
import ai.okou.android.artifacts.artifactPreviewTransition
import ai.okou.android.artifacts.copyLocalFileToOutput
import ai.okou.android.artifacts.decodeBoundedUtf8Text
import ai.okou.android.artifacts.detectArchiveFormat
import ai.okou.android.artifacts.isPreviewableDocument
import ai.okou.android.artifacts.nextZipOverlayId
import ai.okou.android.artifacts.openDocumentOutputStream
import ai.okou.android.artifacts.openOriginalFile
import ai.okou.android.artifacts.prepareArtifactDocumentPreview
import ai.okou.android.artifacts.rememberLocalPreviewExport
import ai.okou.android.artifacts.rememberPreviewFindController
import ai.okou.android.artifacts.rememberReadableFileState
import ai.okou.android.artifacts.requiresPackageInstallConfirmation
import ai.okou.android.artifacts.shareOriginalFile
import ai.okou.android.artifacts.usesImageTransition
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.rememberPagerSettlement
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.state.rememberImageViewerExpanded
import ai.okou.android.state.rememberLocalFileSaveTarget
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private data object LocalViewerRootPage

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
    val selectedMediaType =
        remember(selectedItem.contentType, selectedItem.filename) {
            normalizeExportMediaType(selectedItem.contentType, selectedItem.filename)
        }
    val selectedSafeFilename =
        remember(selectedItem.filename) { sanitizeAttachmentFilename(selectedItem.filename) }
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
    val hasZipItems = items.any { it.kind == LocalFilePreviewKind.Zip }
    val hasDatabaseItems = items.any { it.kind == LocalFilePreviewKind.Database }
    val hasOverlayHost = hasZipItems || hasDatabaseItems
    var zipStack by remember { mutableStateOf<List<ZipEntryOverlay>>(emptyList()) }
    var zipReturnFocus by remember { mutableStateOf<ZipReturnFocus?>(null) }
    val rootFindStore = remember { PreviewFindStore() }
    val zipFindStores = remember { mutableMapOf<Long, PreviewFindStore>() }
    LaunchedEffect(zipStack) {
        val activeIds = zipStack.mapTo(mutableSetOf()) { it.overlayId }
        zipFindStores.keys.retainAll(activeIds)
    }
    var sqliteOverlay by remember { mutableStateOf<SqliteTableOverlay?>(null) }
    var sqliteReturnFocus by remember { mutableStateOf<SqliteReturnFocus?>(null) }
    val currentZipStack by rememberUpdatedState(zipStack)
    val wideDetail = wide && !expandedState.value
    val mediaHost = context.applicationContext as? ArtifactMediaHost
    fun disposeLocalZipOverlays(overlays: List<ZipEntryOverlay>) {
        if (overlays.isEmpty()) return
        val dirs = overlays.map { it.tempDir }
        mediaHost?.deleteZipExtractDirs(dirs) ?: dirs.forEach { it.deleteRecursively() }
    }
    fun createLocalZipTempDir(layerId: Long): File =
        mediaHost?.createZipExtractDir(layerId)
            ?: File(context.cacheDir, "zip_reads/local-layer-$layerId")
    fun clearLocalSqliteOverlay() {
        sqliteOverlay = null
        sqliteReturnFocus = null
    }
    fun clearLocalZipStack() {
        clearLocalSqliteOverlay()
        val current = zipStack
        if (current.isNotEmpty()) {
            zipStack = emptyList()
            disposeLocalZipOverlays(current.asReversed())
        }
        zipReturnFocus = null
    }
    fun openLocalSqliteOverlay(
        accessKey: String,
        parentOverlayId: Long?,
        databaseName: String,
        databaseFile: File,
        schemaObject: SqliteSchemaObject,
        canExport: Boolean,
        initiallyExpanded: Boolean,
    ) {
        if (schemaObject.kind == SqliteObjectKind.VirtualTable) return
        sqliteReturnFocus = null
        sqliteOverlay =
            SqliteTableOverlay(
                openerArtifactId = accessKey,
                parentOverlayId = parentOverlayId,
                databaseName = databaseName,
                databaseFile = databaseFile,
                schemaObject = schemaObject,
                canExport = canExport,
                initiallyExpanded = initiallyExpanded,
            )
    }
    fun popLocalSqliteOverlay(expected: SqliteTableOverlay) {
        val current = sqliteOverlay ?: return
        if (current !== expected) return
        sqliteOverlay = null
        sqliteReturnFocus =
            SqliteReturnFocus(
                targetArtifactId = current.openerArtifactId,
                targetOverlayId = current.parentOverlayId,
                objectKey = current.schemaObject.key,
            )
    }
    fun openLocalRootZipEntry(
        accessKey: String,
        archiveName: String,
        archiveFile: File,
        index: ZipArchiveIndex,
        entryIndex: Int,
    ) {
        if (index.entries.isEmpty()) return
        val overlayId = nextZipOverlayId()
        val tempDir =
            try {
                createLocalZipTempDir(overlayId)
            } catch (_: Exception) {
                return
            }
        clearLocalZipStack()
        zipStack =
            listOf(
                ZipEntryOverlay(
                    depth = 0,
                    openerArtifactId = accessKey,
                    parentOverlayId = null,
                    archiveName = archiveName,
                    archiveFile = archiveFile,
                    index = index,
                    initialEntryIndex = entryIndex.coerceIn(0, index.entries.lastIndex),
                    previewOnly = false,
                    tempDir = tempDir,
                    initiallyExpanded = expandedState.value,
                    overlayId = overlayId,
                ),
            )
    }
    fun pushLocalNestedZipOverlay(
        parent: ZipEntryOverlay,
        archiveName: String,
        archiveFile: File,
        index: ZipArchiveIndex,
        entryIndex: Int,
        initiallyExpanded: Boolean,
    ) {
        if (index.entries.isEmpty() || zipStack.lastOrNull() !== parent) return
        val overlayId = nextZipOverlayId()
        val tempDir =
            try {
                createLocalZipTempDir(overlayId)
            } catch (_: Exception) {
                return
            }
        zipReturnFocus = null
        zipStack =
            zipStack +
                ZipEntryOverlay(
                    depth = zipStack.size,
                    openerArtifactId = parent.openerArtifactId,
                    parentOverlayId = parent.overlayId,
                    archiveName = archiveName,
                    archiveFile = archiveFile,
                    index = index,
                    initialEntryIndex = entryIndex.coerceIn(0, index.entries.lastIndex),
                    previewOnly = false,
                    tempDir = tempDir,
                    initiallyExpanded = initiallyExpanded,
                    overlayId = overlayId,
                )
    }
    fun popLocalZipOverlay(expected: ZipEntryOverlay) {
        val current = zipStack.lastOrNull() ?: return
        if (current !== expected) return
        if (sqliteOverlay?.parentOverlayId == current.overlayId) {
            clearLocalSqliteOverlay()
        }
        val settled = current.index.entries.getOrNull(current.settledEntryIndex)
        zipStack = zipStack.dropLast(1)
        disposeLocalZipOverlays(listOf(current))
        zipReturnFocus = settled?.let {
            ZipReturnFocus(
                targetArtifactId = current.openerArtifactId,
                targetOverlayId = current.parentOverlayId,
                entryKey = it.key,
            )
        }
    }
    DisposableEffect(Unit) { onDispose { disposeLocalZipOverlays(currentZipStack.asReversed()) } }
    LaunchedEffect(selectedItem.accessKey, activeReadyFile) {
        val stack = zipStack
        if (
            stack.isNotEmpty() &&
                (stack.first().openerArtifactId != selectedItem.accessKey ||
                    activeReadyFile == null)
        ) {
            clearLocalZipStack()
        }
        val currentSqlite = sqliteOverlay
        if (
            currentSqlite != null &&
                (currentSqlite.openerArtifactId != selectedItem.accessKey ||
                    activeReadyFile == null)
        ) {
            clearLocalSqliteOverlay()
        }
    }
    val rootViewer: @Composable () -> Unit = {
        var unsafeArchiveKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
        var nonSqliteKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
        val effectiveSelectedMediaType =
            if (selectedItem.accessKey in nonSqliteKeys) "application/octet-stream"
            else selectedMediaType
        val openContentType =
            remember(selectedItem.contentType, effectiveSelectedMediaType, selectedSafeFilename) {
                if (
                    requiresPackageInstallConfirmation(
                        selectedItem.contentType,
                        selectedSafeFilename,
                    )
                ) {
                    selectedItem.contentType
                } else {
                    effectiveSelectedMediaType
                }
            }
        val canOpenSelected =
            activeReadyFile != null && selectedItem.accessKey !in unsafeArchiveKeys
        val atRoot = zipStack.isEmpty() && sqliteOverlay == null
        val export =
            rememberLocalPreviewExport(
                activeKey = selectedItem.accessKey,
                pickerTarget = pickerTargetState,
                feedbackKey = selectedItem.accessKey,
                canStartExport = ::canExport,
                openEnabled = canOpenSelected && atRoot,
                isCurrentDestination = { zipStack.isEmpty() && sqliteOverlay == null },
                acceptSaveDestination = { key -> currentItems.any { it.accessKey == key } },
                writeSave = { key, uri ->
                    val targetFile = targetFileFor(key)
                    when {
                        !currentCanAccess(key) -> ArtifactSaveResult.Denied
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
        fun canCommitSelected(key: String): Boolean =
            zipStack.isEmpty() &&
                sqliteOverlay == null &&
                key == currentSelectedKey &&
                currentCanAccess(key)
        suspend fun copySelectedForHandoff(key: String, copy: File): ArtifactSaveResult {
            val targetFile = targetFileFor(key) ?: return ArtifactSaveResult.Failed
            val copied = copyLocalFileToOutput(targetFile) { copy.outputStream() }
            return if (targetFileFor(key) == null) ArtifactSaveResult.Failed else copied
        }
        val openSelectedExternally: (() -> Unit)? =
            if (canOpenSelected) {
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
                        backLabel = UiR.string.back,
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
                            canExport = pageFile is LocalFileState.Ready,
                            onOpenWith = openSelectedExternally.takeIf { index == selectedIndex },
                            openWithEnabled = export.enabled,
                            onFeedback = export::reportFeedback,
                            find = find.takeIf { index == selectedIndex },
                            modifier = pageModifier,
                        )
                    LocalFilePreviewKind.Zip -> {
                        val matchingReturn = zipReturnFocus?.takeIf {
                            index == selectedIndex &&
                                it.targetArtifactId == item.accessKey &&
                                it.targetOverlayId == null
                        }
                        LocalZipPreviewPage(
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
                            onOpenWith = openSelectedExternally.takeIf { index == selectedIndex },
                            openWithEnabled = export.enabled,
                            onOpenEntry = { readyFile, zipIndex, entryIndex ->
                                export.cancelHandoff()
                                openLocalRootZipEntry(
                                    accessKey = item.accessKey,
                                    archiveName = item.filename,
                                    archiveFile = readyFile,
                                    index = zipIndex,
                                    entryIndex = entryIndex,
                                )
                            },
                            returnFocusKey = matchingReturn?.entryKey,
                            onReturnFocusConsumed = {
                                if (matchingReturn != null && zipReturnFocus == matchingReturn) {
                                    zipReturnFocus = null
                                }
                            },
                            onUnsafeChanged = { unsafe ->
                                unsafeArchiveKeys =
                                    if (unsafe) unsafeArchiveKeys + item.accessKey
                                    else unsafeArchiveKeys - item.accessKey
                            },
                            find = find.takeIf { index == selectedIndex },
                            modifier = pageModifier,
                        )
                    }
                    LocalFilePreviewKind.Database -> {
                        val matchingReturn = sqliteReturnFocus?.takeIf {
                            index == selectedIndex &&
                                it.targetArtifactId == item.accessKey &&
                                it.targetOverlayId == null
                        }
                        LocalSqlitePreviewPage(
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
                            onOpenWith = openSelectedExternally.takeIf { index == selectedIndex },
                            openWithEnabled = export.enabled,
                            onOpenObject = { readyFile, schemaObject ->
                                export.cancelHandoff()
                                openLocalSqliteOverlay(
                                    accessKey = item.accessKey,
                                    parentOverlayId = null,
                                    databaseName = item.filename,
                                    databaseFile = readyFile,
                                    schemaObject = schemaObject,
                                    canExport = canExport(item.accessKey),
                                    initiallyExpanded = expandedState.value,
                                )
                            },
                            returnFocusKey = matchingReturn?.objectKey,
                            onReturnFocusConsumed = {
                                if (matchingReturn != null && sqliteReturnFocus == matchingReturn) {
                                    sqliteReturnFocus = null
                                }
                            },
                            onNonSqliteChanged = { demoted ->
                                nonSqliteKeys =
                                    if (demoted) nonSqliteKeys + item.accessKey
                                    else nonSqliteKeys - item.accessKey
                            },
                            modifier = pageModifier,
                        )
                    }
                }
            }
        }
    }
    if (hasOverlayHost) {
        val currentSqlite = sqliteOverlay
        val backStack: List<Any> = buildList {
            add(LocalViewerRootPage)
            addAll(zipStack)
            if (currentSqlite != null) add(currentSqlite)
        }
        val topZip = zipStack.lastOrNull()
        val overlayBack: (() -> Unit)? =
            when {
                currentSqlite != null -> ({ popLocalSqliteOverlay(currentSqlite) })
                topZip != null -> ({ popLocalZipOverlay(topZip) })
                else -> null
            }
        OkouNavDisplay(
            backStack = backStack,
            modifier = Modifier.fillMaxSize(),
            contentKey = { page ->
                when (page) {
                    is ZipEntryOverlay -> "local-zip:${page.overlayId}"
                    is SqliteTableOverlay -> "local-sqlite:${page.overlayId}"
                    else -> LocalViewerRootPage
                }
            },
            onBack = overlayBack,
            pauseOnDrag = true,
            transition = { from, to, stackDirection ->
                stackDirection?.let { direction ->
                    val image =
                        if (direction == WorkspacePageDirection.Push) {
                            (to as? ZipEntryOverlay)?.usesImageTransition(settled = false) == true
                        } else {
                            (from as? ZipEntryOverlay)?.usesImageTransition(settled = true) == true
                        }
                    artifactPreviewTransition(direction, image)
                }
            },
        ) { entry ->
            when (entry) {
                is SqliteTableOverlay ->
                    SqliteTableDetailScreen(
                        overlay = entry,
                        wide = wide,
                        onBack = { popLocalSqliteOverlay(entry) },
                        canExport = entry.canExport && canExport(entry.openerArtifactId),
                    )
                is ZipEntryOverlay ->
                    ZipEntrySequenceScreen(
                        overlay = entry,
                        wide = wide,
                        previewOnly = false,
                        onBack = { popLocalZipOverlay(entry) },
                        onOpenNestedZip = { name, file, index, entryIndex, expanded ->
                            pushLocalNestedZipOverlay(
                                parent = entry,
                                archiveName = name,
                                archiveFile = file,
                                index = index,
                                entryIndex = entryIndex,
                                initiallyExpanded = expanded,
                            )
                        },
                        onOpenSqliteObject = { name, file, schemaObject, entryCanExport, expanded ->
                            if (zipStack.lastOrNull() === entry) {
                                openLocalSqliteOverlay(
                                    accessKey = entry.openerArtifactId,
                                    parentOverlayId = entry.overlayId,
                                    databaseName = name,
                                    databaseFile = file,
                                    schemaObject = schemaObject,
                                    canExport = entryCanExport,
                                    initiallyExpanded = expanded,
                                )
                            }
                        },
                        returnFocus = zipReturnFocus,
                        onConsumeReturnFocus = { focus ->
                            if (zipReturnFocus == focus) zipReturnFocus = null
                        },
                        sqliteReturnFocus = sqliteReturnFocus,
                        onConsumeSqliteReturnFocus = { focus ->
                            if (sqliteReturnFocus == focus) sqliteReturnFocus = null
                        },
                        canExportArchive = { canExport(entry.openerArtifactId) },
                        isCurrentOverlay = {
                            zipStack.lastOrNull() === entry && sqliteOverlay == null
                        },
                        findStore =
                            if (zipStack.any { it.overlayId == entry.overlayId }) {
                                zipFindStores.getOrPut(entry.overlayId) { PreviewFindStore() }
                            } else null,
                    )
                else -> rootViewer()
            }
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
                                if (!openWebLink(context, link.url)) {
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

private sealed interface LocalZipLoadState {
    data object Loading : LocalZipLoadState

    data object Unavailable : LocalZipLoadState

    data object Oversized : LocalZipLoadState

    data object Empty : LocalZipLoadState

    data object TooManyEntries : LocalZipLoadState

    data object Unsafe : LocalZipLoadState

    data object Invalid : LocalZipLoadState

    data class Ready(val file: File, val index: ZipArchiveIndex) : LocalZipLoadState
}

@Composable
private fun LocalZipPreviewPage(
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
    onOpenWith: (() -> Unit)?,
    openWithEnabled: Boolean,
    onOpenEntry: (File, ZipArchiveIndex, Int) -> Unit,
    returnFocusKey: String?,
    onReturnFocusConsumed: () -> Unit,
    onUnsafeChanged: (Boolean) -> Unit,
    find: PreviewFindController?,
    modifier: Modifier,
) {
    val interactiveActive = active && LocalDestinationInteractive.current
    val latestOnUnsafeChanged by rememberUpdatedState(onUnsafeChanged)
    DisposableEffect(Unit) { onDispose { latestOnUnsafeChanged(false) } }
    var loadState by
        remember(file) {
            mutableStateOf<LocalZipLoadState>(
                when (file) {
                    LocalFileState.Loading -> LocalZipLoadState.Loading
                    LocalFileState.Unavailable -> LocalZipLoadState.Unavailable
                    is LocalFileState.Ready -> LocalZipLoadState.Loading
                },
            )
        }
    LaunchedWhenInteractive(file, mediaType, filename) {
        val nextState =
            when (file) {
                LocalFileState.Loading -> LocalZipLoadState.Loading
                LocalFileState.Unavailable -> LocalZipLoadState.Unavailable
                is LocalFileState.Ready -> {
                    val format = detectArchiveFormat(mediaType, filename)
                    if (format == null) {
                        LocalZipLoadState.Invalid
                    } else {
                        loadState = LocalZipLoadState.Loading
                        latestOnUnsafeChanged(false)
                        withContext(Dispatchers.IO) {
                            val coroutineContext = currentCoroutineContext()
                            if (!file.file.isFile || !file.file.canRead()) {
                                LocalZipLoadState.Unavailable
                            } else if (file.file.length() > MAX_ZIP_BYTES) {
                                LocalZipLoadState.Oversized
                            } else {
                                when (
                                    val inspected =
                                        ZipArchiveReader.inspect(
                                            file = file.file,
                                            format = format,
                                            checkActive = { coroutineContext.ensureActive() },
                                            archiveFilename = filename,
                                        )
                                ) {
                                    is ZipInspectResult.Ready ->
                                        LocalZipLoadState.Ready(file.file, inspected.index)
                                    ZipInspectResult.Empty -> LocalZipLoadState.Empty
                                    ZipInspectResult.Oversized -> LocalZipLoadState.Oversized
                                    ZipInspectResult.TooManyEntries ->
                                        LocalZipLoadState.TooManyEntries
                                    ZipInspectResult.Unsafe -> LocalZipLoadState.Unsafe
                                    ZipInspectResult.Corrupt -> LocalZipLoadState.Invalid
                                }
                            }
                        }
                    }
                }
            }
        loadState = nextState
        latestOnUnsafeChanged(nextState == LocalZipLoadState.Unsafe)
    }
    val showLoading = rememberPreparationSkeleton(loadState == LocalZipLoadState.Loading)
    if (
        active && loadState !is LocalZipLoadState.Loading && loadState !is LocalZipLoadState.Ready
    ) {
        DisablePreviewFind(find)
    }
    ArtifactReadingPreviewFrame(
        header =
            ArtifactReadingPreviewHeader(
                icon = UiR.drawable.okou_ic_folder_zip,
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
        when (val state = loadState) {
            is LocalZipLoadState.Ready ->
                ArtifactZipArchiveBody(
                    index = state.index,
                    active = active,
                    onOpenEntry = { entryIndex ->
                        onOpenEntry(state.file, state.index, entryIndex)
                    },
                    modifier = surface,
                    returnFocusKey = returnFocusKey,
                    onReturnFocusConsumed = onReturnFocusConsumed,
                    find = find,
                )
            LocalZipLoadState.Unavailable ->
                Box(surface) { PreviewStatus(MediaR.string.artifact_preview_unavailable) }
            LocalZipLoadState.Oversized ->
                Box(surface) {
                    PreviewStatus(
                        ArtifactsR.string.artifact_zip_too_large,
                        onOpenWith = onOpenWith,
                        openWithEnabled = openWithEnabled,
                        openWithFocusable = interactiveActive,
                    )
                }
            LocalZipLoadState.Empty ->
                Box(surface) { PreviewStatus(ArtifactsR.string.artifact_zip_empty) }
            LocalZipLoadState.TooManyEntries ->
                Box(surface) {
                    PreviewStatus(
                        ArtifactsR.string.artifact_zip_too_many_entries,
                        onOpenWith = onOpenWith,
                        openWithEnabled = openWithEnabled,
                        openWithFocusable = interactiveActive,
                    )
                }
            LocalZipLoadState.Unsafe ->
                Box(surface) { PreviewStatus(ArtifactsR.string.artifact_zip_invalid) }
            LocalZipLoadState.Invalid ->
                Box(surface) {
                    PreviewStatus(
                        ArtifactsR.string.artifact_zip_invalid,
                        onOpenWith = onOpenWith,
                        openWithEnabled = openWithEnabled,
                        openWithFocusable = interactiveActive,
                    )
                }
            LocalZipLoadState.Loading ->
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

private sealed interface LocalSqliteLoadState {
    data object Loading : LocalSqliteLoadState

    data object Unavailable : LocalSqliteLoadState

    data object Oversized : LocalSqliteLoadState

    data object Empty : LocalSqliteLoadState

    data object NotSqlite : LocalSqliteLoadState

    data object Invalid : LocalSqliteLoadState

    data class Ready(val file: File, val index: SqliteDatabaseIndex) : LocalSqliteLoadState
}

@Composable
private fun LocalSqlitePreviewPage(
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
    onOpenWith: (() -> Unit)?,
    openWithEnabled: Boolean,
    onOpenObject: (File, SqliteSchemaObject) -> Unit,
    returnFocusKey: String?,
    onReturnFocusConsumed: () -> Unit,
    onNonSqliteChanged: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val interactiveActive = active && LocalDestinationInteractive.current
    val latestOnNonSqliteChanged by rememberUpdatedState(onNonSqliteChanged)
    DisposableEffect(Unit) { onDispose { latestOnNonSqliteChanged(false) } }
    var loadState by
        remember(file, mediaType, filename) {
            mutableStateOf<LocalSqliteLoadState>(
                when (file) {
                    LocalFileState.Loading -> LocalSqliteLoadState.Loading
                    LocalFileState.Unavailable -> LocalSqliteLoadState.Unavailable
                    is LocalFileState.Ready -> LocalSqliteLoadState.Loading
                },
            )
        }
    LaunchedWhenInteractive(file, mediaType, filename) {
        if (file is LocalFileState.Ready && loadState !is LocalSqliteLoadState.Loading) {
            latestOnNonSqliteChanged(loadState == LocalSqliteLoadState.NotSqlite)
            return@LaunchedWhenInteractive
        }
        val nextState =
            when (file) {
                LocalFileState.Loading -> LocalSqliteLoadState.Loading
                LocalFileState.Unavailable -> LocalSqliteLoadState.Unavailable
                is LocalFileState.Ready -> {
                    val readable =
                        withContext(Dispatchers.IO) { file.file.isFile && file.file.canRead() }
                    if (!readable) {
                        LocalSqliteLoadState.Unavailable
                    } else if (
                        withContext(Dispatchers.IO) { file.file.length() > MAX_SQLITE_BYTES }
                    ) {
                        LocalSqliteLoadState.Oversized
                    } else {
                        when (val inspected = SqliteDatabaseReader.inspectSchema(file.file)) {
                            is SqliteInspectResult.Ready ->
                                LocalSqliteLoadState.Ready(file.file, inspected.index)
                            SqliteInspectResult.Empty -> LocalSqliteLoadState.Empty
                            SqliteInspectResult.Oversized -> LocalSqliteLoadState.Oversized
                            SqliteInspectResult.NotSqlite -> LocalSqliteLoadState.NotSqlite
                            SqliteInspectResult.Corrupt -> LocalSqliteLoadState.Invalid
                        }
                    }
                }
            }
        loadState = nextState
        latestOnNonSqliteChanged(nextState == LocalSqliteLoadState.NotSqlite)
    }
    val showLoading = rememberPreparationSkeleton(loadState == LocalSqliteLoadState.Loading)
    val demotedNonSqlite = loadState == LocalSqliteLoadState.NotSqlite
    ArtifactReadingPreviewFrame(
        header =
            ArtifactReadingPreviewHeader(
                icon =
                    if (demotedNonSqlite) UiR.drawable.okou_ic_description
                    else UiR.drawable.okou_ic_database,
                title = filename,
                metadata =
                    if (demotedNonSqlite) attachmentSummary("application/octet-stream", size, "")
                    else attachmentSummary(mediaType, size, filename),
            ),
        wide = wideDetail,
        saveResult = saveResult,
        sharing = sharing,
        opening = opening,
        shareSnackbar = shareSnackbar,
        modifier = modifier,
    ) {
        val surface = Modifier.fillMaxWidth().testTag("artifact_preview_surface")
        when (val state = loadState) {
            is LocalSqliteLoadState.Ready ->
                ArtifactSqliteOverviewBody(
                    index = state.index,
                    active = active,
                    onOpenObject = { schemaObject -> onOpenObject(state.file, schemaObject) },
                    modifier = surface,
                    returnFocusKey = returnFocusKey,
                    onReturnFocusConsumed = onReturnFocusConsumed,
                )
            LocalSqliteLoadState.Unavailable ->
                Box(surface) { PreviewStatus(MediaR.string.artifact_preview_unavailable) }
            LocalSqliteLoadState.Oversized ->
                Box(surface) {
                    PreviewStatus(
                        ArtifactsR.string.artifact_sqlite_too_large,
                        onOpenWith = onOpenWith,
                        openWithEnabled = openWithEnabled,
                        openWithFocusable = interactiveActive,
                    )
                }
            LocalSqliteLoadState.Empty ->
                Box(surface) { PreviewStatus(ArtifactsR.string.artifact_sqlite_empty) }
            LocalSqliteLoadState.NotSqlite ->
                Box(surface) {
                    PreviewStatus(
                        MediaR.string.artifact_preview_unsupported,
                        onOpenWith = onOpenWith,
                        openWithEnabled = openWithEnabled,
                        openWithFocusable = interactiveActive,
                    )
                }
            LocalSqliteLoadState.Invalid ->
                Box(surface) {
                    PreviewStatus(
                        ArtifactsR.string.artifact_sqlite_invalid,
                        onOpenWith = onOpenWith,
                        openWithEnabled = openWithEnabled,
                        openWithFocusable = interactiveActive,
                    )
                }
            LocalSqliteLoadState.Loading ->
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
