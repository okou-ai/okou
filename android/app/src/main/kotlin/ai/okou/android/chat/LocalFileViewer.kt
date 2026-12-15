package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactActionFeedback
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.artifacts.ArtifactSavedFeedback
import ai.okou.android.artifacts.AudioArtifactPreview
import ai.okou.android.artifacts.AudioPreviewHeight
import ai.okou.android.artifacts.ImageViewerPage
import ai.okou.android.artifacts.ImageViewerSurface
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.artifacts.MAX_TEXT_BYTES
import ai.okou.android.artifacts.PdfViewerPage
import ai.okou.android.artifacts.PreviewLoading
import ai.okou.android.artifacts.VideoViewerPage
import ai.okou.android.artifacts.artifactFileType
import ai.okou.android.artifacts.isMarkdownDocument
import ai.okou.android.artifacts.isPreviewableDocument
import ai.okou.android.artifacts.shareOriginalFile
import ai.okou.android.artifacts.viewpoint
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.state.rememberArtifactImageViewerState
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberImageViewerExpanded
import ai.okou.android.state.rememberLocalFileSaveTarget
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.panpf.zoomimage.compose.rememberZoomState
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val LocalDocumentAspectRatio = 16f / 9f
private val LocalConcreteMediaType = Regex("^[a-z0-9!#\$&^_.+-]+/[a-z0-9!#\$&^_.+-]+$")

internal enum class LocalFilePreviewKind {
    Image,
    Pdf,
    Video,
    Audio,
    Document;

    val isFullViewport: Boolean
        get() = this == Image || this == Pdf || this == Video
}

internal fun localFilePreviewKind(
    contentType: String,
    filename: String,
    fileSizeBytes: Long? = null,
): LocalFilePreviewKind? {
    val extension = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val resolvedType = artifactFileType(contentType, extension)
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

private fun normalizeLocalMediaType(contentType: String, filename: String): String {
    val resolved =
        artifactFileType(contentType, filename.substringAfterLast('.', "").lowercase(Locale.ROOT))
    return resolved.takeIf { LocalConcreteMediaType.matches(it) } ?: "application/octet-stream"
}

private fun sanitizeLocalFilename(filename: String): String =
    filename
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .filterNot { it.isISOControl() }
        .trim()
        .takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "attachment"

@Composable
internal fun LocalFileViewer(
    accessKey: String,
    kind: LocalFilePreviewKind,
    filename: String,
    contentType: String,
    size: Long?,
    file: File?,
    listPaneWidth: Dp?,
    onBack: () -> Unit,
    loading: Boolean = false,
    unavailable: Boolean = false,
    scopeTitle: String? = null,
    canAccess: () -> Boolean = { true },
) {
    val mediaType =
        remember(contentType, filename) { normalizeLocalMediaType(contentType, filename) }
    val safeFilename = remember(filename) { sanitizeLocalFilename(filename) }
    var localReadable by remember(file) { mutableStateOf(file != null) }
    LaunchedWhenInteractive(file) {
        localReadable =
            file != null && withContext(Dispatchers.IO) { file.isFile && file.canRead() }
    }
    val effectiveUnavailable = !loading && (unavailable || file == null || !localReadable)
    val readableFile = file.takeUnless { loading || effectiveUnavailable }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentAccessKey by rememberUpdatedState(accessKey)
    val currentCanAccess by rememberUpdatedState(canAccess)
    fun canExport(key: String): Boolean = currentAccessKey == key && currentCanAccess()
    var expanded by rememberImageViewerExpanded()
    var writing by remember { mutableStateOf(false) }
    var sharingKey by remember { mutableStateOf<String?>(null) }
    var pickerKey by rememberLocalFileSaveTarget()
    var result by remember { mutableStateOf<Pair<String, ArtifactSaveResult>?>(null) }
    val snackbar = remember(accessKey) { SnackbarHostState() }
    ArtifactSavedFeedback(snackbar, result?.takeIf { it.first == accessKey }) {
        if (result === it) result = null
    }

    val save =
        rememberLauncherForActivityResult(StartActivityForResult()) { response ->
            val key = pickerKey
            pickerKey = null
            val uri = response.data?.data
            if (
                key == accessKey &&
                    response.resultCode == Activity.RESULT_OK &&
                    uri?.scheme == "content"
            ) {
                val targetFile = readableFile
                writing = true
                scope.launch {
                    try {
                        val outcome =
                            when {
                                !canExport(key) -> ArtifactSaveResult.Denied
                                targetFile == null -> ArtifactSaveResult.Failed
                                else ->
                                    copyDraftFile(targetFile) {
                                        context.contentResolver.openOutputStream(uri, "wt")
                                    }
                            }
                        if (outcome != ArtifactSaveResult.Saved || canExport(key)) {
                            result = key to outcome
                        }
                    } finally {
                        writing = false
                    }
                }
            }
        }

    val wide = listPaneWidth != null
    val wideDetail = wide && !expanded
    val activeSaveResult = result?.second?.takeIf { result?.first == accessKey }
    val sharing = sharingKey == accessKey
    ImageViewerSurface(
        wide = wide,
        expanded = expanded,
        setExpanded = { expanded = it },
        onBack = onBack,
        overlayStart = listPaneWidth ?: 0.dp,
        toolbar = { fullWindow, toggle ->
            ImageViewerToolbar(
                backLabel = R.string.back,
                onBack = onBack,
                wide = wide,
                expanded = fullWindow,
                onExpand = toggle,
                saveEnabled = sharingKey == null && !writing && pickerKey == null,
                onSave =
                    readableFile?.let {
                        {
                            if (
                                sharingKey == null &&
                                    !writing &&
                                    pickerKey == null &&
                                    currentCanAccess()
                            ) {
                                pickerKey = accessKey
                                result = null
                                try {
                                    save.launch(
                                        Intent(Intent.ACTION_CREATE_DOCUMENT)
                                            .addCategory(Intent.CATEGORY_OPENABLE)
                                            .setType(mediaType)
                                            .putExtra(Intent.EXTRA_TITLE, safeFilename),
                                    )
                                } catch (_: ActivityNotFoundException) {
                                    pickerKey = null
                                    result = accessKey to ArtifactSaveResult.Failed
                                }
                            }
                        }
                    },
                onShare =
                    readableFile?.let { targetFile ->
                        {
                            if (
                                sharingKey == null &&
                                    !writing &&
                                    pickerKey == null &&
                                    currentCanAccess()
                            ) {
                                val shareKey = accessKey
                                sharingKey = shareKey
                                result = null
                                scope.launch {
                                    try {
                                        val shared =
                                            shareOriginalFile(
                                                context,
                                                safeFilename,
                                                mediaType,
                                            ) { copy ->
                                                if (!canExport(shareKey)) {
                                                    ArtifactSaveResult.Denied
                                                } else {
                                                    val copied =
                                                        copyDraftFile(targetFile) {
                                                            copy.outputStream()
                                                        }
                                                    if (canExport(shareKey)) copied
                                                    else ArtifactSaveResult.Denied
                                                }
                                            }
                                        if (shared != ArtifactSaveResult.Saved) {
                                            result = shareKey to shared
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        result = shareKey to ArtifactSaveResult.Failed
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
                imageActions = kind == LocalFilePreviewKind.Image,
                wideDetailInset = !kind.isFullViewport,
            )
        },
    ) { modifier ->
        key(accessKey, kind) {
            when (kind) {
                LocalFilePreviewKind.Image -> {
                    val zoom = key(effectiveUnavailable) { rememberZoomState() }
                    val viewer =
                        key(effectiveUnavailable) {
                            rememberArtifactImageViewerState(zoom.zoomable::viewpoint)
                        }
                    ImageViewerPage(
                        preview = null,
                        model = null,
                        description = filename,
                        zoom = zoom,
                        viewer = viewer,
                        modifier = modifier,
                        animationScale = rememberSystemAnimationScale(),
                        localFile = readableFile,
                        unavailableLocal = effectiveUnavailable,
                        saveResult = activeSaveResult,
                        shareSnackbar = snackbar,
                        sharing = sharing,
                    )
                }
                LocalFilePreviewKind.Pdf ->
                    PdfViewerPage(
                        preview = null,
                        model = null,
                        description = filename,
                        modifier = modifier,
                        active = true,
                        localFile = readableFile,
                        loadingLocal = loading,
                        unavailableLocal = effectiveUnavailable,
                        saveResult = activeSaveResult,
                        shareSnackbar = snackbar,
                        sharing = sharing,
                    )
                LocalFilePreviewKind.Video ->
                    VideoViewerPage(
                        preview = null,
                        model = null,
                        description = filename,
                        modifier = modifier,
                        active = true,
                        paging = false,
                        autoPlay = false,
                        localFile = readableFile,
                        unavailableLocal = effectiveUnavailable,
                        saveResult = activeSaveResult,
                        shareSnackbar = snackbar,
                        sharing = sharing,
                    )
                LocalFilePreviewKind.Audio ->
                    LocalAudioPreviewPage(
                        filename = filename,
                        mediaType = mediaType,
                        size = size,
                        file = readableFile,
                        loading = loading,
                        unavailable = effectiveUnavailable,
                        wideDetail = wideDetail,
                        saveResult = activeSaveResult,
                        shareSnackbar = snackbar,
                        sharing = sharing,
                        modifier = modifier,
                    )
                LocalFilePreviewKind.Document ->
                    LocalDocumentPreviewPage(
                        filename = filename,
                        mediaType = mediaType,
                        size = size,
                        file = readableFile,
                        loading = loading,
                        unavailable = effectiveUnavailable,
                        wideDetail = wideDetail,
                        saveResult = activeSaveResult,
                        shareSnackbar = snackbar,
                        sharing = sharing,
                        modifier = modifier,
                    )
            }
        }
    }
}

@Composable
private fun LocalReadingPreviewFrame(
    @DrawableRes icon: Int,
    filename: String,
    metadata: String,
    wideDetail: Boolean,
    saveResult: ArtifactSaveResult?,
    shareSnackbar: SnackbarHostState,
    sharing: Boolean,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val scrollState = rememberScrollState()
    val horizontalInset = if (wideDetail) 32.dp else 20.dp
    val feedback =
        when (saveResult) {
            ArtifactSaveResult.Saving -> R.string.artifact_saving
            ArtifactSaveResult.Denied -> R.string.artifact_save_denied
            ArtifactSaveResult.Failed -> R.string.artifact_save_failed
            ArtifactSaveResult.Saved,
            null -> null
        }
    CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 768.dp)
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(
                        start = horizontalInset,
                        end = horizontalInset,
                        top = 16.dp,
                        bottom = 24.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(painterResource(icon), null, Modifier.size(20.dp))
                        Text(
                            filename,
                            Modifier.semantics { heading() }.testTag("artifact_preview_title"),
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        metadata,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
                if (sharing) LocalPreviewFeedback(R.string.artifact_share_preparing)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    content()
                    if (feedback != null) LocalPreviewFeedback(feedback)
                }
            }
            ArtifactActionFeedback(shareSnackbar, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun LocalAudioPreviewPage(
    filename: String,
    mediaType: String,
    size: Long?,
    file: File?,
    loading: Boolean,
    unavailable: Boolean,
    wideDetail: Boolean,
    saveResult: ArtifactSaveResult?,
    shareSnackbar: SnackbarHostState,
    sharing: Boolean,
    modifier: Modifier,
) {
    val opened = rememberArtifactMediaOpened()
    val position = rememberArtifactMediaPosition()
    var playbackFailed by remember(file, unavailable) { mutableStateOf(false) }
    val showUnavailable = !loading && (unavailable || file == null || playbackFailed)
    val showLoading = rememberPreparationSkeleton(loading)
    LocalReadingPreviewFrame(
        icon = R.drawable.ic_audio_file,
        filename = filename,
        metadata = attachmentSummary(mediaType, size),
        wideDetail = wideDetail,
        saveResult = saveResult,
        shareSnackbar = shareSnackbar,
        sharing = sharing,
        modifier = modifier,
    ) {
        Box(Modifier.fillMaxWidth().testTag("artifact_preview_surface")) {
            when {
                loading ->
                    if (showLoading) {
                        PreviewLoading(Modifier.fillMaxWidth().height(AudioPreviewHeight))
                    }
                showUnavailable ->
                    LocalPreviewStatus(R.string.artifact_preview_unavailable, ratio = false)
                else ->
                    AudioArtifactPreview(
                        content = null,
                        active = true,
                        playerOpened = opened,
                        playbackPosition = position,
                        failed = playbackFailed,
                        onPlaybackFailure = { playbackFailed = true },
                        localFile = file,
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
    file: File?,
    loading: Boolean,
    unavailable: Boolean,
    wideDetail: Boolean,
    saveResult: ArtifactSaveResult?,
    shareSnackbar: SnackbarHostState,
    sharing: Boolean,
    modifier: Modifier,
) {
    val context = LocalContext.current
    var loadState by
        remember(file, unavailable, loading) {
            mutableStateOf<LocalDocumentLoadState>(
                when {
                    loading -> LocalDocumentLoadState.Loading
                    unavailable || file == null -> LocalDocumentLoadState.Unavailable
                    else -> LocalDocumentLoadState.Loading
                },
            )
        }
    LaunchedWhenInteractive(file, mediaType, filename, unavailable, loading) {
        if (loading) {
            loadState = LocalDocumentLoadState.Loading
            return@LaunchedWhenInteractive
        }
        if (unavailable || file == null) {
            loadState = LocalDocumentLoadState.Unavailable
            return@LaunchedWhenInteractive
        }
        loadState = LocalDocumentLoadState.Loading
        val read = withContext(Dispatchers.IO) { readBoundedLocalText(file) }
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
    val showLoading = rememberPreparationSkeleton(loadState == LocalDocumentLoadState.Loading)
    LocalReadingPreviewFrame(
        icon = R.drawable.ic_description,
        filename = filename,
        metadata = attachmentSummary(mediaType, size),
        wideDetail = wideDetail,
        saveResult = saveResult,
        shareSnackbar = shareSnackbar,
        sharing = sharing,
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
                Box(surface) { LocalPreviewStatus(R.string.artifact_preview_unavailable) }
            LocalDocumentLoadState.Unsupported ->
                Box(surface) { LocalPreviewStatus(R.string.artifact_preview_unsupported) }
            LocalDocumentLoadState.Loading ->
                if (showLoading) {
                    Box(surface) {
                        PreviewLoading(
                            Modifier.fillMaxWidth().aspectRatio(LocalDocumentAspectRatio),
                        )
                    }
                }
        }
    }
}

@Composable
private fun LocalPreviewFeedback(@StringRes label: Int) {
    Text(
        stringResource(label),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun LocalPreviewStatus(@StringRes label: Int, ratio: Boolean = true) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val height = if (ratio) maxWidth / LocalDocumentAspectRatio else AudioPreviewHeight
        val inset = if (maxWidth >= 600.dp) 32.dp else 16.dp
        Box(
            Modifier.fillMaxWidth().heightIn(min = height).padding(inset),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResource(label),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
