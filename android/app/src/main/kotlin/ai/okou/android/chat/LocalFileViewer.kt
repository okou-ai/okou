package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactDocumentActions
import ai.okou.android.artifacts.ArtifactReadingPreviewFrame
import ai.okou.android.artifacts.ArtifactReadingPreviewHeader
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.artifacts.ArtifactTextPreviewBody
import ai.okou.android.artifacts.AudioMediaPreview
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
import ai.okou.android.artifacts.ViewerMediaSource
import ai.okou.android.artifacts.ViewerPageChrome
import ai.okou.android.artifacts.ViewerPagingFocus
import ai.okou.android.artifacts.copyLocalFileToOutput
import ai.okou.android.artifacts.isMarkdownDocument
import ai.okou.android.artifacts.isPreviewableDocument
import ai.okou.android.artifacts.openDocumentOutputStream
import ai.okou.android.artifacts.rememberLocalPreviewExport
import ai.okou.android.artifacts.shareOriginalFile
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.state.rememberImageViewerExpanded
import ai.okou.android.state.rememberLocalFileSaveTarget
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
    val pickerTargetState = rememberLocalFileSaveTarget()
    val export =
        rememberLocalPreviewExport(
            activeKey = selectedItem.accessKey,
            pickerTarget = pickerTargetState,
            feedbackKey = selectedItem.accessKey,
            canStartExport = ::canExport,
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
                outcome != ArtifactSaveResult.Saved || (key == currentSelectedKey && canExport(key))
            },
            shouldReportShareFailure = { key -> key == currentSelectedKey },
        )

    val wide = listPaneWidth != null
    val wideDetail = wide && !expandedState.value
    var pdfPagingLocked by
        remember(selectedItem.accessKey, selectedItem.kind) { mutableStateOf(false) }
    ImageViewerGroup(
        pager = pager,
        wide = wide,
        back = onBack,
        activeUnavailable = activeUnavailable,
        lockPaging = selectedItem.kind == LocalFilePreviewKind.Pdf && pdfPagingLocked,
        overlayStart = listPaneWidth ?: 0.dp,
        activeKey = selectedItem.accessKey,
        expandedState = expandedState,
        toolbar = { fullWindow, toggle ->
            ImageViewerToolbar(
                backLabel = UiR.string.back,
                onBack = onBack,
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
                                selectedMediaType,
                            )
                        }
                    },
                onShare =
                    activeReadyFile?.let {
                        {
                            val shareKey = selectedItem.accessKey
                            export.share(shareKey) {
                                shareOriginalFile(
                                    context,
                                    selectedSafeFilename,
                                    selectedMediaType,
                                ) { copy ->
                                    val targetFile = targetFileFor(shareKey)
                                    when {
                                        !currentCanAccess(shareKey) -> ArtifactSaveResult.Denied
                                        targetFile == null -> ArtifactSaveResult.Failed
                                        else -> {
                                            val copied =
                                                copyLocalFileToOutput(targetFile) {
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
        val pageSaveResult = export.saveResultFor(item.accessKey)
        val pageSnackbar = export.snackbar.takeIf { index == selectedIndex }
        val pageSharing = export.isSharing(item.accessKey) && index == selectedIndex
        val pageSource = ViewerMediaSource.Local(pageFile)
        val pageChrome =
            ViewerPageChrome(
                saveResult = pageSaveResult,
                sharing = pageSharing,
                shareSnackbar = pageSnackbar,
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
                    )
                LocalFilePreviewKind.Video ->
                    VideoViewerPage(
                        source = pageSource,
                        description = item.filename,
                        modifier = pageModifier,
                        active = index == selectedIndex,
                        paging = pager.isScrollInProgress,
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
                        paging = pager.isScrollInProgress,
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
                        active = index == selectedIndex,
                        wideDetail = wideDetail,
                        saveResult = pageSaveResult,
                        shareSnackbar = pageSnackbar,
                        sharing = pageSharing,
                        onFeedback = export::reportFeedback,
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
    active: Boolean,
    paging: Boolean,
    wideDetail: Boolean,
    saveResult: ArtifactSaveResult?,
    shareSnackbar: SnackbarHostState?,
    sharing: Boolean,
    modifier: Modifier,
) {
    val loading = file is LocalFileState.Loading
    val ready = file is LocalFileState.Ready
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
                    PreviewStatus(R.string.artifact_preview_unavailable, ratio = false)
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
private fun rememberLocalMarkdownActions(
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
        ArtifactDocumentActions(
            media =
                ChatArtifactActions(
                    open = { _, _ ->
                        if (latestInteractive) reportError(R.string.artifact_link_unavailable)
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
                                    reportError(R.string.browser_unavailable)
                                }
                            is ConversationLink.Mail ->
                                if (!openMailLink(context, link.uri)) {
                                    reportError(R.string.mail_app_unavailable)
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
    onFeedback: (CopyFeedbackNotice) -> Unit,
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
    val markdownActions =
        if ((loadState as? LocalDocumentLoadState.Ready)?.markdown != null) {
            rememberLocalMarkdownActions(active = active, onFeedback = onFeedback)
        } else null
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
                ArtifactTextPreviewBody(
                    text = state.text,
                    markdown = state.markdown,
                    interactiveActive = interactiveActive,
                    documentActions = markdownActions,
                    modifier = surface,
                )
            LocalDocumentLoadState.Unavailable ->
                Box(surface) { PreviewStatus(R.string.artifact_preview_unavailable) }
            LocalDocumentLoadState.Unsupported ->
                Box(surface) { PreviewStatus(R.string.artifact_preview_unsupported) }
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
