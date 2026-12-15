package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactExportFeedback
import ai.okou.android.artifacts.ArtifactReadingPreviewFrame
import ai.okou.android.artifacts.ArtifactReadingPreviewHeader
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.artifacts.AudioArtifactPreview
import ai.okou.android.artifacts.AudioPreviewHeight
import ai.okou.android.artifacts.ImageViewerGroup
import ai.okou.android.artifacts.ImageViewerPage
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.MAX_TEXT_BYTES
import ai.okou.android.artifacts.PdfViewerPage
import ai.okou.android.artifacts.PreviewAspectRatio
import ai.okou.android.artifacts.PreviewLoading
import ai.okou.android.artifacts.PreviewStatus
import ai.okou.android.artifacts.VideoViewerPage
import ai.okou.android.artifacts.isMarkdownDocument
import ai.okou.android.artifacts.isPreviewableDocument
import ai.okou.android.artifacts.shareOriginalFile
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberImageViewerExpanded
import ai.okou.android.state.rememberLocalFileSaveTarget
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class LocalFilePreviewKind {
    Image,
    Pdf,
    Video,
    Audio,
    Document;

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
    val targetKey: String,
    val draftKey: String,
    val target: ChatDraftPreviewTarget,
    val restoreKeyboard: Boolean,
)

internal fun localFilePreviewKind(
    contentType: String,
    filename: String,
    fileSizeBytes: Long? = null,
): LocalFilePreviewKind? {
    val resolvedType = resolveAttachmentContentType(contentType, filename)
    return when {
        resolvedType.isAttachmentImage -> LocalFilePreviewKind.Image
        resolvedType.isAttachmentPdf -> LocalFilePreviewKind.Pdf
        resolvedType.isAttachmentVideo -> LocalFilePreviewKind.Video
        resolvedType.isAttachmentAudio -> LocalFilePreviewKind.Audio
        isPreviewableDocument(resolvedType, filename) &&
            (fileSizeBytes == null || fileSizeBytes <= MAX_TEXT_BYTES) ->
            LocalFilePreviewKind.Document
        else -> null
    }
}

@Composable
internal fun ChatDraftPreviewViewer(
    model: ChatComposerModel,
    target: ComposerTarget,
    visit: ChatDraftPreviewVisit,
    attachments: List<DraftChatAttachment>,
    listPaneWidth: Dp?,
    onBack: () -> Unit,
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
        if (visit.target is ChatDraftPreviewTarget.Images) {
            stringResource(R.string.artifact_scope_unsent_images)
        } else null
    LocalFileViewer(
        items = items,
        startIndex = startIndex,
        listPaneWidth = listPaneWidth,
        onBack = onBack,
        scopeTitle = scopeTitle,
        canAccess = { key ->
            model.draftPreviewVisit === visit &&
                model.uiState.value.draftKey(target) == visit.draftKey &&
                model.uiState.value.attachments(target).any { it.key == key && it.staged }
        },
    )
}

@Composable
internal fun LocalFileViewer(
    item: LocalFilePreviewItem,
    listPaneWidth: Dp?,
    onBack: () -> Unit,
    scopeTitle: String? = null,
    canAccess: (String) -> Boolean = { true },
) {
    LocalFileViewer(
        items = listOf(item),
        startIndex = 0,
        listPaneWidth = listPaneWidth,
        onBack = onBack,
        scopeTitle = scopeTitle,
        canAccess = canAccess,
    )
}

@Composable
internal fun LocalFileViewer(
    items: List<LocalFilePreviewItem>,
    listPaneWidth: Dp?,
    onBack: () -> Unit,
    startIndex: Int = 0,
    scopeTitle: String? = null,
    canAccess: (String) -> Boolean = { true },
) {
    if (items.isEmpty()) return
    val pager =
        rememberPagerState(initialPage = startIndex.coerceIn(0, items.lastIndex)) { items.size }
    val selectedIndex = pager.settledPage.coerceIn(0, items.lastIndex)
    val selectedItem = items[selectedIndex]
    val selectedMediaType =
        remember(selectedItem.contentType, selectedItem.filename) {
            normalizeExportMediaType(selectedItem.contentType, selectedItem.filename)
        }
    val selectedSafeFilename =
        remember(selectedItem.filename) { sanitizeAttachmentFilename(selectedItem.filename) }
    val selectedFile = rememberVerifiedLocalFile(selectedItem.file)
    val activeReadyFile = (selectedFile as? LocalFileState.Ready)?.file
    val activeUnavailable = selectedFile is LocalFileState.Unavailable

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentItems by rememberUpdatedState(items)
    val currentSelectedKey by rememberUpdatedState(selectedItem.accessKey)
    val currentActiveReadyFile by rememberUpdatedState(activeReadyFile)
    val currentCanAccess by rememberUpdatedState(canAccess)
    fun targetFileFor(key: String): File? =
        if (key == currentSelectedKey) currentActiveReadyFile
        else
            currentItems
                .firstOrNull { it.accessKey == key }
                ?.let { (it.file as? LocalFileState.Ready)?.file }
    fun canExport(key: String): Boolean = currentCanAccess(key) && targetFileFor(key) != null

    val expandedState = rememberImageViewerExpanded()
    var writing by remember { mutableStateOf(false) }
    var sharingKey by remember { mutableStateOf<String?>(null) }
    var pickerKey by rememberLocalFileSaveTarget()
    var result by remember { mutableStateOf<Pair<String, ArtifactSaveResult>?>(null) }
    val shareFailureState =
        remember(selectedItem.accessKey) { mutableStateOf<FeedbackReceipt<Int>?>(null) }
    val currentShareFailureState by rememberUpdatedState(shareFailureState)
    val snackbar = remember(selectedItem.accessKey) { SnackbarHostState() }
    ArtifactExportFeedback(
        snackbar = snackbar,
        failure = shareFailureState.value,
        dismissFailure = { if (shareFailureState.value === it) shareFailureState.value = null },
        saveResult = result?.takeIf { it.first == selectedItem.accessKey },
        dismissSaved = { consumed -> if (result === consumed) result = null },
        copyResult = null,
        dismissCopied = {},
    )

    val save =
        rememberLauncherForActivityResult(StartActivityForResult()) { response ->
            val key = pickerKey
            pickerKey = null
            val uri = response.data?.data
            if (
                key != null &&
                    currentItems.any { it.accessKey == key } &&
                    response.resultCode == Activity.RESULT_OK &&
                    uri?.scheme == "content"
            ) {
                writing = true
                scope.launch {
                    try {
                        val targetFile = targetFileFor(key)
                        val outcome =
                            when {
                                !currentCanAccess(key) -> ArtifactSaveResult.Denied
                                targetFile == null -> ArtifactSaveResult.Failed
                                else ->
                                    copyLocalFile(targetFile) {
                                        context.contentResolver.openOutputStream(uri, "wt")
                                    }
                            }
                        if (
                            outcome != ArtifactSaveResult.Saved ||
                                (key == currentSelectedKey && canExport(key))
                        ) {
                            result = key to outcome
                        }
                    } finally {
                        writing = false
                    }
                }
            }
        }

    val wide = listPaneWidth != null
    val wideDetail = wide && !expandedState.value
    ImageViewerGroup(
        pager = pager,
        wide = wide,
        back = onBack,
        activeUnavailable = activeUnavailable,
        overlayStart = listPaneWidth ?: 0.dp,
        activeKey = selectedItem.accessKey,
        expandedState = expandedState,
        toolbar = { fullWindow, toggle ->
            ImageViewerToolbar(
                backLabel = R.string.back,
                onBack = onBack,
                wide = wide,
                expanded = fullWindow,
                onExpand = toggle,
                saveEnabled = sharingKey == null && !writing && pickerKey == null,
                onSave =
                    activeReadyFile?.let {
                        {
                            val saveKey = selectedItem.accessKey
                            if (
                                sharingKey == null &&
                                    !writing &&
                                    pickerKey == null &&
                                    canExport(saveKey)
                            ) {
                                pickerKey = saveKey
                                result = null
                                shareFailureState.value = null
                                try {
                                    save.launch(
                                        Intent(Intent.ACTION_CREATE_DOCUMENT)
                                            .addCategory(Intent.CATEGORY_OPENABLE)
                                            .setType(selectedMediaType)
                                            .putExtra(Intent.EXTRA_TITLE, selectedSafeFilename),
                                    )
                                } catch (_: ActivityNotFoundException) {
                                    pickerKey = null
                                    result = saveKey to ArtifactSaveResult.Failed
                                }
                            }
                        }
                    },
                onShare =
                    activeReadyFile?.let {
                        {
                            val shareKey = selectedItem.accessKey
                            if (
                                sharingKey == null &&
                                    !writing &&
                                    pickerKey == null &&
                                    canExport(shareKey)
                            ) {
                                sharingKey = shareKey
                                result = null
                                shareFailureState.value = null
                                scope.launch {
                                    try {
                                        val shared =
                                            shareOriginalFile(
                                                context,
                                                selectedSafeFilename,
                                                selectedMediaType,
                                            ) { copy ->
                                                val targetFile = targetFileFor(shareKey)
                                                when {
                                                    !currentCanAccess(shareKey) ->
                                                        ArtifactSaveResult.Denied
                                                    targetFile == null -> ArtifactSaveResult.Failed
                                                    else -> {
                                                        val copied =
                                                            copyLocalFile(targetFile) {
                                                                copy.outputStream()
                                                            }
                                                        when {
                                                            !currentCanAccess(shareKey) ->
                                                                ArtifactSaveResult.Denied
                                                            targetFileFor(shareKey) == null ->
                                                                ArtifactSaveResult.Failed
                                                            else -> copied
                                                        }
                                                    }
                                                }
                                            }
                                        val failureMessage =
                                            when (shared) {
                                                ArtifactSaveResult.Denied ->
                                                    R.string.artifact_share_denied
                                                ArtifactSaveResult.Failed ->
                                                    R.string.artifact_share_failed
                                                else -> null
                                            }
                                        if (
                                            failureMessage != null && shareKey == currentSelectedKey
                                        ) {
                                            currentShareFailureState.value =
                                                FeedbackReceipt(failureMessage)
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        if (shareKey == currentSelectedKey) {
                                            currentShareFailureState.value =
                                                FeedbackReceipt(R.string.artifact_share_failed)
                                        }
                                    } finally {
                                        sharingKey = null
                                    }
                                }
                            }
                        }
                    },
                onSource = null,
                links = null,
                scopeTitle = scopeTitle,
                imageActions = selectedItem.kind == LocalFilePreviewKind.Image,
                wideDetailInset = !selectedItem.kind.isFullViewport,
            )
        },
    ) { index, zoom, viewer, pagingActions, pageModifier, animationScale ->
        val item = items[index]
        val pageFile = if (items.size == 1) selectedFile else rememberVerifiedLocalFile(item.file)
        val pageMediaType =
            remember(item.contentType, item.filename) {
                normalizeExportMediaType(item.contentType, item.filename)
            }
        val pageSaveResult = result?.second?.takeIf { result?.first == item.accessKey }
        val pageSnackbar = snackbar.takeIf { index == selectedIndex }
        val pageSharing = sharingKey == item.accessKey && index == selectedIndex
        key(item.accessKey, item.kind) {
            when (item.kind) {
                LocalFilePreviewKind.Image ->
                    ImageViewerPage(
                        preview = null,
                        model = null,
                        description = item.filename.takeIf { it.isNotBlank() },
                        zoom = zoom,
                        viewer = viewer,
                        modifier = pageModifier,
                        animationScale = animationScale,
                        localFile = pageFile,
                        pagingActions = pagingActions,
                        saveResult = pageSaveResult,
                        shareSnackbar = pageSnackbar,
                        sharing = pageSharing,
                    )
                LocalFilePreviewKind.Pdf ->
                    PdfViewerPage(
                        preview = null,
                        model = null,
                        description = item.filename,
                        modifier = pageModifier,
                        active = index == selectedIndex,
                        animationScale = animationScale,
                        localFile = pageFile,
                        pagingActions = pagingActions,
                        saveResult = pageSaveResult,
                        shareSnackbar = pageSnackbar,
                        sharing = pageSharing,
                    )
                LocalFilePreviewKind.Video ->
                    VideoViewerPage(
                        preview = null,
                        model = null,
                        description = item.filename,
                        modifier = pageModifier,
                        active = index == selectedIndex,
                        paging = pager.isScrollInProgress,
                        autoPlay = false,
                        animationScale = animationScale,
                        localFile = pageFile,
                        pagingActions = pagingActions,
                        saveResult = pageSaveResult,
                        shareSnackbar = pageSnackbar,
                        sharing = pageSharing,
                    )
                LocalFilePreviewKind.Audio ->
                    LocalAudioPreviewPage(
                        filename = item.filename,
                        mediaType = pageMediaType,
                        size = item.size,
                        file = pageFile,
                        wideDetail = wideDetail,
                        saveResult = pageSaveResult,
                        shareSnackbar = pageSnackbar,
                        sharing = pageSharing,
                        modifier = pageModifier,
                    )
                LocalFilePreviewKind.Document ->
                    LocalDocumentPreviewPage(
                        filename = item.filename,
                        mediaType = pageMediaType,
                        size = item.size,
                        file = pageFile,
                        wideDetail = wideDetail,
                        saveResult = pageSaveResult,
                        shareSnackbar = pageSnackbar,
                        sharing = pageSharing,
                        modifier = pageModifier,
                    )
            }
        }
    }
}

@Composable
private fun rememberVerifiedLocalFile(state: LocalFileState): LocalFileState {
    val ready = (state as? LocalFileState.Ready)?.file
    var readable by remember(ready) { mutableStateOf(ready != null) }
    LaunchedWhenInteractive(ready) {
        readable = ready != null && withContext(Dispatchers.IO) { ready.isFile && ready.canRead() }
    }
    return when (state) {
        LocalFileState.Loading -> LocalFileState.Loading
        LocalFileState.Unavailable -> LocalFileState.Unavailable
        is LocalFileState.Ready -> if (readable) state else LocalFileState.Unavailable
    }
}

@Composable
private fun LocalAudioPreviewPage(
    filename: String,
    mediaType: String,
    size: Long?,
    file: LocalFileState,
    wideDetail: Boolean,
    saveResult: ArtifactSaveResult?,
    shareSnackbar: SnackbarHostState?,
    sharing: Boolean,
    modifier: Modifier,
) {
    val opened = rememberArtifactMediaOpened()
    val position = rememberArtifactMediaPosition()
    var playbackFailed by remember(file) { mutableStateOf(false) }
    val readyFile = (file as? LocalFileState.Ready)?.file
    val loading = file is LocalFileState.Loading
    val showUnavailable = file is LocalFileState.Unavailable || playbackFailed
    val showLoading = rememberPreparationSkeleton(loading)
    ArtifactReadingPreviewFrame(
        header =
            ArtifactReadingPreviewHeader(
                icon = R.drawable.ic_audio_file,
                title = filename,
                metadata = attachmentSummary(mediaType, size),
            ),
        wide = wideDetail,
        saveResult = saveResult,
        sharing = sharing,
        shareSnackbar = shareSnackbar,
        modifier = modifier,
    ) {
        Box(Modifier.fillMaxWidth().testTag("artifact_preview_surface")) {
            when {
                loading ->
                    if (showLoading) {
                        PreviewLoading(Modifier.fillMaxWidth().height(AudioPreviewHeight))
                    }
                showUnavailable || readyFile == null ->
                    PreviewStatus(R.string.artifact_preview_unavailable, ratio = false)
                else ->
                    AudioArtifactPreview(
                        content = null,
                        active = true,
                        playerOpened = opened,
                        playbackPosition = position,
                        failed = playbackFailed,
                        onPlaybackFailure = { playbackFailed = true },
                        localFile = readyFile,
                    )
            }
        }
    }
}

private sealed interface LocalDocumentLoadState {
    data object Loading : LocalDocumentLoadState

    data object Unavailable : LocalDocumentLoadState

    data object Unsupported : LocalDocumentLoadState

    data class Ready(val text: String, val markdown: ArtifactMarkdownDocument?) :
        LocalDocumentLoadState
}

private sealed interface LocalTextRead {
    data object Unavailable : LocalTextRead

    data object TooLarge : LocalTextRead

    data class Ready(val text: String) : LocalTextRead
}

private fun readBoundedLocalText(file: File): LocalTextRead {
    if (!file.isFile || !file.canRead()) return LocalTextRead.Unavailable
    if (file.length() > MAX_TEXT_BYTES) return LocalTextRead.TooLarge
    return try {
        val output = ByteArrayOutputStream()
        file.inputStream().use { input ->
            val chunk = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                val read = input.read(chunk)
                if (read < 0) break
                total += read
                if (total > MAX_TEXT_BYTES) return LocalTextRead.TooLarge
                output.write(chunk, 0, read)
            }
        }
        LocalTextRead.Ready(String(output.toByteArray(), Charsets.UTF_8).removePrefix("\uFEFF"))
    } catch (_: IOException) {
        LocalTextRead.Unavailable
    } catch (_: SecurityException) {
        LocalTextRead.Unavailable
    }
}

@Composable
private fun LocalDocumentPreviewPage(
    filename: String,
    mediaType: String,
    size: Long?,
    file: LocalFileState,
    wideDetail: Boolean,
    saveResult: ArtifactSaveResult?,
    shareSnackbar: SnackbarHostState?,
    sharing: Boolean,
    modifier: Modifier,
) {
    val context = LocalContext.current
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
                        LocalTextRead.TooLarge -> LocalDocumentLoadState.Unsupported
                        is LocalTextRead.Ready -> {
                            val markdown =
                                if (isMarkdownDocument(mediaType, filename)) {
                                    withContext(Dispatchers.Default) {
                                        ArtifactMarkdownDocument(read.text, inlineImages = false) {
                                            markdownTimeFormat(context)
                                        }
                                    }
                                } else null
                            LocalDocumentLoadState.Ready(read.text, markdown)
                        }
                    }
            }
        }
    }
    val showLoading = rememberPreparationSkeleton(loadState == LocalDocumentLoadState.Loading)
    ArtifactReadingPreviewFrame(
        header =
            ArtifactReadingPreviewHeader(
                icon = R.drawable.ic_description,
                title = filename,
                metadata = attachmentSummary(mediaType, size),
            ),
        wide = wideDetail,
        saveResult = saveResult,
        sharing = sharing,
        shareSnackbar = shareSnackbar,
        modifier = modifier,
    ) {
        val surface = Modifier.fillMaxWidth().testTag("artifact_preview_surface")
        when (val state = loadState) {
            is LocalDocumentLoadState.Ready ->
                SelectionContainer(surface) {
                    val style = MaterialTheme.typography.bodyLarge
                    val markup = state.markdown
                    if (markup != null) {
                        markup.Content(style, actions = null)
                    } else {
                        Text(state.text, Modifier.fillMaxWidth(), style = style)
                    }
                }
            LocalDocumentLoadState.Unavailable ->
                Box(surface) { PreviewStatus(R.string.artifact_preview_unavailable) }
            LocalDocumentLoadState.Unsupported ->
                Box(surface) { PreviewStatus(R.string.artifact_preview_unsupported) }
            LocalDocumentLoadState.Loading ->
                if (showLoading) {
                    Box(surface) {
                        PreviewLoading(Modifier.fillMaxWidth().aspectRatio(PreviewAspectRatio))
                    }
                }
        }
    }
}

private suspend fun copyLocalFile(
    file: File,
    destination: () -> OutputStream?,
): ArtifactSaveResult =
    withContext(Dispatchers.IO) {
        try {
            file.inputStream().use { source ->
                val sink = destination() ?: return@withContext ArtifactSaveResult.Failed
                sink.use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val bytes = source.read(buffer)
                        if (bytes < 0) break
                        output.write(buffer, 0, bytes)
                    }
                }
            }
            ArtifactSaveResult.Saved
        } catch (_: IOException) {
            ArtifactSaveResult.Failed
        } catch (_: SecurityException) {
            ArtifactSaveResult.Denied
        }
    }
