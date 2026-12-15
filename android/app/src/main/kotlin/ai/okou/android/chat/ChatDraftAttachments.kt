package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetFeedbackPlacement
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.localVideoFrameRequest
import ai.okou.android.isShortWindowHeight
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberPendingInteraction
import ai.okou.android.showFeedbackResult
import ai.okou.android.state.rememberDraftAttachmentPreview
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ChatAttachmentFileProvider : FileProvider()

internal fun draftVideoFrameRequest(context: Context, file: File): ImageRequest =
    localVideoFrameRequest(context, file)

@Composable
internal fun ChatDraftAttachments(
    model: ChatComposerModel,
    attachments: List<DraftChatAttachment>,
    progress: Map<String, Int>,
    reselect: (DraftChatAttachment) -> Unit,
    openUploaded: ((ChatAttachmentReference) -> Unit)?,
    remoteImages: InlineArtifactImages?,
    threadId: String,
    openLocalImages: (List<String>, Int) -> Unit,
    restoreImage: String?,
    onImageFocusRestored: () -> Unit,
    editAvailable: Boolean = true,
    horizontalContentPadding: Dp = 0.dp,
    dismissToken: Int = 0,
    openLocalFile: ((DraftChatAttachment, LocalFilePreviewKind) -> Unit)? = null,
) {
    val interactive = LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    var requestedKey by rememberPendingInteraction<String>(dismissToken)
    var openFileKey by rememberDraftAttachmentPreview()
    LaunchedEffect(dismissToken) {
        if (dismissToken > 0) openFileKey = null
    }
    val panelFocus = remember { FocusRequester() }
    val fallbackFocus =
        if (resumed && restoreImage != null && attachments.none { it.key == restoreImage })
            Modifier.focusRequester(panelFocus).focusable().onGloballyPositioned {
                if (panelFocus.requestFocus()) onImageFocusRestored()
            }
        else Modifier
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val attachmentWidth = maxWidth - horizontalContentPadding * 2
        LazyRow(
            Modifier.fillMaxWidth().then(fallbackFocus).testTag("chat-draft-attachments"),
            contentPadding = PaddingValues(horizontal = horizontalContentPadding),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(attachments, key = { it.key }) { attachment ->
                val local = attachment.takeIf { it.staged }?.let { model.attachmentFile(it.key) }
                ChatDraftAttachmentCard(
                    attachment,
                    progress[attachment.key],
                    local,
                    attachmentWidth,
                    remoteImages,
                    threadId,
                    open = { requestedKey = attachment.key },
                    restoreFocus = resumed && restoreImage == attachment.key,
                    onFocusRestored = onImageFocusRestored,
                    recover = {
                        if (
                            attachment.failure == AttachmentFailure.UploadFailed &&
                                attachment.staged
                        )
                            model.retryAttachment(attachment.key)
                        else reselect(attachment)
                    },
                    remove = { model.removeAttachment(attachment.key) },
                    editAvailable = editAvailable,
                )
            }
        }
    }
    if (!interactive || !rememberDestinationActivated()) return
    val request = requestedKey
    val previewKey = request ?: openFileKey ?: return
    val preview = attachments.firstOrNull { it.key == previewKey } ?: return
    key(preview.key) {
        val file = model.attachmentFile(preview.key)
        var cached by remember(file) { mutableStateOf<Boolean?>(null) }
        LaunchedWhenInteractive(file, preview) {
            val images =
                if (request != null && preview.staged && preview.contentType.isAttachmentImage)
                    model.readableDraftImages(attachments)
                else null
            val start = images?.indexOf(preview.key) ?: -1
            val localFileSize =
                if (images != null || !preview.staged) null
                else
                    withContext(Dispatchers.IO) {
                        if (file.isFile && file.canRead()) file.length() else null
                    }
            val available = if (images != null) start >= 0 else localFileSize != null
            val previewKind =
                if (request != null && images == null && available) {
                    localFilePreviewKind(
                        contentType = preview.resolvedContentType(),
                        filename = preview.filename,
                        fileSizeBytes = localFileSize,
                    )
                } else null
            if (request != requestedKey) return@LaunchedWhenInteractive
            requestedKey = null
            val reference = preview.reference
            when {
                images != null && available -> openLocalImages(images, start)
                previewKind != null && openLocalFile != null -> openLocalFile(preview, previewKind)
                request != null && !available && reference != null && openUploaded != null ->
                    openUploaded(reference)
                else -> {
                    openFileKey = preview.key
                    cached = available
                }
            }
        }
        cached?.let { available ->
            ChatAttachmentFilePreview(
                preview.filename,
                preview.resolvedContentType(),
                preview.size,
                file,
                available,
                tooLarge = preview.failure == AttachmentFailure.TooLarge,
            ) {
                openFileKey = null
            }
        }
    }
}

private suspend fun ChatComposerModel.readableDraftImages(
    attachments: List<DraftChatAttachment>,
): List<String> =
    withContext(Dispatchers.IO) {
        attachments.mapNotNull { image ->
            if (!image.staged || !image.contentType.isAttachmentImage) return@mapNotNull null
            val file = attachmentFile(image.key)
            image.key.takeIf { file.isFile && file.canRead() }
        }
    }

@Composable
internal fun ChatDraftAttachmentCount(
    attachments: List<DraftChatAttachment>,
    open: () -> Unit,
) {
    val count = attachments.size
    val label = stringResource(R.string.chat_attachment_count, count)
    val color =
        if (attachments.any { it.failure != null }) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.size(48.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = open)
            .semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_folder_open), null, Modifier.size(18.dp), tint = color)
        Text(count.toString(), style = MaterialTheme.typography.bodySmall, color = color)
    }
}

@Composable
internal fun ChatDraftAttachmentsSheet(dismiss: () -> Unit, content: @Composable () -> Unit) {
    SettingsSheet(
        title = stringResource(R.string.chat_attachments),
        onDismiss = dismiss,
        actions = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = dismiss) {
                    Text(stringResource(R.string.chat_attachment_done))
                }
            }
        },
        pinActions = true,
        animateSize = true,
        fullScreenInShortWindow = true,
        onBack = dismiss,
    ) {
        content()
    }
}

@Composable
private fun ChatDraftAttachmentCard(
    attachment: DraftChatAttachment,
    percent: Int?,
    local: File?,
    availableWidth: Dp,
    remoteImages: InlineArtifactImages?,
    threadId: String,
    open: () -> Unit,
    restoreFocus: Boolean,
    onFocusRestored: () -> Unit,
    recover: () -> Unit,
    remove: () -> Unit,
    editAvailable: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val density = LocalDensity.current
    val base = with(density) { 16.sp.toDp() }
    val image = attachment.contentType.isAttachmentImage
    val width = minOf(base * if (image) 8.25f else 12f, availableWidth)
    val card =
        Modifier.width(width)
            .clip(shape)
            .background(colors.surfaceContainerLow)
            .border(1.dp, colors.outlineVariant, shape)
            .testTag("chat-draft-attachment")
    val failed = stringResource(R.string.chat_attachment_failed)
    val retry = stringResource(R.string.retry)
    val retryStatus = "$failed · $retry"
    val reselect = stringResource(R.string.chat_attachment_reselect)
    val oversized = stringResource(R.string.chat_attachment_too_large)
    val retryable = attachment.failure == AttachmentFailure.UploadFailed && attachment.staged
    val recoverable = attachment.failure != null
    val status =
        when (attachment.failure) {
            AttachmentFailure.TooLarge -> oversized
            AttachmentFailure.SourceUnavailable -> reselect
            AttachmentFailure.UploadFailed -> if (retryable) retryStatus else reselect
            null ->
                when {
                    attachment.reference != null ->
                        attachmentSummary(attachment.resolvedContentType(), attachment.size)
                    percent != null -> stringResource(R.string.chat_attachment_uploading, percent)
                    else -> stringResource(R.string.chat_attachment_waiting)
                }
        }
    val summaryColor = if (attachment.failure == null) colors.onSurfaceVariant else colors.error
    val removeLabel = stringResource(R.string.chat_attachment_remove, attachment.filename)
    val primaryAction =
        Modifier.clickable(
                enabled = !recoverable || editAvailable,
                role = Role.Button,
                onClickLabel = if (retryable) retry else reselect.takeIf { recoverable },
                onClick = if (recoverable) recover else open,
            )
            .semantics {
                contentDescription = attachment.filename
                stateDescription = if (retryable) failed else status
            }
    if (image) {
        val showFilename = attachment.failure == AttachmentFailure.TooLarge
        val removeBadgeSize = 24.dp
        val thumbnailInset = 4.dp
        val statusInset = 4.dp
        val focus = remember { FocusRequester() }
        val imageFocus =
            if (restoreFocus)
                Modifier.focusRequester(focus).onGloballyPositioned {
                    if (focus.requestFocus()) onFocusRestored()
                }
            else Modifier
        Box(card) {
            Box(
                Modifier.fillMaxWidth()
                    .padding(thumbnailInset)
                    .heightIn(min = maxOf(72.dp, base * 2 + 32.dp))
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.surfaceContainerHigh)
                    .then(imageFocus)
                    .then(primaryAction),
                contentAlignment = Alignment.Center,
            ) {
                val reference = attachment.reference
                var localFailed by remember(local) { mutableStateOf(false) }
                if (local != null && !localFailed)
                    AsyncImage(
                        model = local,
                        contentDescription = null,
                        modifier = Modifier.matchParentSize().testTag("chat-draft-local-image"),
                        contentScale = ContentScale.Fit,
                        onError = { localFailed = true },
                    )
                else if (reference != null && remoteImages != null)
                    ChatAttachmentImage(
                        reference,
                        remoteImages,
                        threadId,
                        localFile = null,
                        Modifier.matchParentSize(),
                        describe = false,
                    )
                else if (!showFilename)
                    Icon(painterResource(R.drawable.ic_image), null, tint = colors.onSurfaceVariant)
                if (reference == null) {
                    Column(
                        Modifier.align(Alignment.BottomCenter)
                            .padding(statusInset)
                            .fillMaxWidth()
                            .clearAndSetSemantics {},
                    ) {
                        if (showFilename)
                            Text(
                                text = attachment.filename,
                                modifier =
                                    Modifier.padding(
                                        start = 2.dp,
                                        end = 48.dp - thumbnailInset - statusInset,
                                    ),
                                color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        Text(
                            text = status,
                            modifier =
                                Modifier.fillMaxWidth()
                                    .background(
                                        colors.surfaceContainerLow,
                                        RoundedCornerShape(4.dp),
                                    )
                                    .padding(2.dp),
                            color = summaryColor,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            IconButton(
                onClick = remove,
                enabled = editAvailable,
                modifier =
                    Modifier.align(Alignment.TopEnd)
                        .minimumInteractiveComponentSize()
                        .size(removeBadgeSize),
            ) {
                Box(
                    Modifier.size(removeBadgeSize)
                        .background(colors.surfaceContainerLow, CircleShape)
                        .border(1.dp, colors.outlineVariant, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(R.drawable.ic_close), removeLabel, Modifier.size(16.dp))
                }
            }
            AttachmentProgress(percent, Modifier.align(Alignment.BottomCenter))
        }
    } else {
        val videoFrame = attachment.contentType.isAttachmentVideo && local != null
        val leadingWidth = if (videoFrame) 40.dp else 20.dp
        val labelWidth = width - 4.dp * 2 - 48.dp - 8.dp - leadingWidth - 8.dp
        val statusStyle = MaterialTheme.typography.bodySmall
        val measurer = rememberTextMeasurer()
        val recoveryWidth =
            with(density) {
                maxOf(
                        measurer.measure(retryStatus, statusStyle, softWrap = false).size.width,
                        measurer.measure(reselect, statusStyle, softWrap = false).size.width,
                        measurer.measure(oversized, statusStyle, softWrap = false).size.width,
                    )
                    .toDp()
            }
        val statusLines = if (labelWidth < maxOf(base * 6, recoveryWidth)) 2 else 1
        val focus = remember { FocusRequester() }
        val cardFocus =
            if (restoreFocus)
                Modifier.focusRequester(focus).onGloballyPositioned {
                    if (focus.requestFocus()) onFocusRestored()
                }
            else Modifier
        Box(card) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f)
                        .heightIn(min = 48.dp)
                        .then(cardFocus)
                        .then(primaryAction)
                        .padding(start = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (videoFrame) {
                        val context = LocalContext.current
                        val frameRequest =
                            remember(context, local) { draftVideoFrameRequest(context, local) }
                        var failedFrame by remember(local) { mutableStateOf(false) }
                        var frameReady by remember(local) { mutableStateOf(false) }
                        Box(
                            Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (!failedFrame)
                                AsyncImage(
                                    model = frameRequest,
                                    contentDescription = null,
                                    modifier =
                                        Modifier.fillMaxSize().testTag("chat-draft-video-frame"),
                                    contentScale = ContentScale.Fit,
                                    onError = { failedFrame = true },
                                    onSuccess = { frameReady = true },
                                )
                            if (!frameReady)
                                Icon(
                                    painterResource(R.drawable.ic_videocam),
                                    null,
                                    Modifier.size(20.dp),
                                    tint = colors.onSurfaceVariant,
                                )
                        }
                    } else
                        Icon(
                            painterResource(attachmentIcon(attachment.resolvedContentType())),
                            null,
                            Modifier.size(20.dp),
                            tint = colors.onSurfaceVariant,
                        )
                    Column(Modifier.weight(1f)) {
                        Text(
                            attachment.filename,
                            Modifier.clearAndSetSemantics {},
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            status,
                            Modifier.clearAndSetSemantics {},
                            color = summaryColor,
                            style = statusStyle,
                            minLines = statusLines,
                            maxLines = statusLines,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(
                    onClick = remove,
                    enabled = editAvailable,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(painterResource(R.drawable.ic_close), removeLabel, Modifier.size(20.dp))
                }
            }
            AttachmentProgress(percent, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun AttachmentProgress(percent: Int?, modifier: Modifier) {
    if (percent != null)
        LinearProgressIndicator(
            progress = { percent / 100f },
            modifier = modifier.fillMaxWidth().padding(horizontal = 8.dp).height(2.dp),
            color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.secondaryContainer,
            gapSize = 0.dp,
            drawStopIndicator = {},
        )
}

@Composable
internal fun attachmentSummary(type: String, size: Long?): String {
    val label =
        stringResource(
            when {
                type.isAttachmentVideo -> R.string.chat_attachment_type_video
                type.isAttachmentAudio -> R.string.artifact_audio
                type.isAttachmentImage -> R.string.chat_attachment_type_image
                type.isAttachmentPdf -> R.string.chat_attachment_type_pdf
                type.startsWith("text/", ignoreCase = true) -> R.string.chat_attachment_type_text
                else -> R.string.chat_attachment_type_file
            },
        )
    return if (size == null) label
    else
        stringResource(
            R.string.chat_attachment_type_size,
            label,
            Formatter.formatShortFileSize(LocalContext.current, size),
        )
}

internal fun attachmentIcon(type: String) =
    when {
        type.isAttachmentVideo -> R.drawable.ic_videocam
        type.isAttachmentAudio -> R.drawable.ic_audio_file
        type.isAttachmentImage -> R.drawable.ic_image
        type.isAttachmentPdf -> R.drawable.ic_description
        else -> R.drawable.ic_folder
    }

private val ConcreteMediaType = Regex("^[a-z0-9!#\$&^_.+-]+/[a-z0-9!#\$&^_.+-]+$")

@Composable
internal fun ChatAttachmentFilePreview(
    filename: String,
    contentType: String,
    size: Long?,
    file: File,
    cached: Boolean,
    tooLarge: Boolean = false,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val savedMessage = stringResource(R.string.artifact_saved)
    val mediaType =
        contentType.substringBefore(';').trim().lowercase(Locale.ROOT).takeIf {
            ConcreteMediaType.matches(it)
        } ?: "application/octet-stream"
    val safeFilename =
        filename
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .filterNot { it.isISOControl() }
            .trim()
            .takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "attachment"
    var unavailable by remember(cached) { mutableStateOf(!cached) }
    val text by
        produceState<String?>(null, file, cached, mediaType) {
            if (cached && (mediaType.startsWith("text/") || mediaType == "application/json"))
                value =
                    withContext(Dispatchers.IO) {
                        try {
                            file
                                .takeIf { it.isFile && it.length() <= 256 * 1024 }
                                ?.readText()
                                ?.removePrefix("\uFEFF")
                        } catch (_: IOException) {
                            null
                        }
                    }
        }
    val save =
        rememberLauncherForActivityResult(CreateDocument(mediaType)) { uri ->
            if (uri != null)
                scope.launch {
                    unavailable =
                        withContext(Dispatchers.IO) {
                            try {
                                file.inputStream().use { source ->
                                    context.contentResolver.openOutputStream(uri, "wt")?.use {
                                        output ->
                                        source.copyTo(output)
                                    } ?: throw IOException("No writable attachment destination")
                                }
                                false
                            } catch (_: IOException) {
                                true
                            } catch (_: SecurityException) {
                                true
                            }
                        }
                    if (!unavailable) snackbar.showFeedbackResult(savedMessage)
                }
        }
    SettingsSheet(
        title = filename,
        onDismiss = close,
        titleMaxLines = 1,
        pinActions = true,
        fullScreenInShortWindow = true,
        feedback =
            SettingsSheetFeedback(
                snackbar,
                if (isShortWindowHeight()) SettingsSheetFeedbackPlacement.BodyOverlay
                else SettingsSheetFeedbackPlacement.OutsidePanel,
            ),
        actions = {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (cached) {
                    TextButton(
                        onClick = {
                            snackbar.currentSnackbarData?.dismiss()
                            try {
                                save.launch(safeFilename)
                            } catch (_: ActivityNotFoundException) {
                                unavailable = true
                            }
                        },
                    ) {
                        Text(stringResource(R.string.chat_attachment_save))
                    }
                    if (!mediaType.isAttachmentImage)
                        TextButton(
                            onClick = {
                                val uri =
                                    FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.chat-attachments",
                                        file,
                                        safeFilename,
                                    )
                                try {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW)
                                            .setDataAndType(uri, mediaType)
                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                                    )
                                } catch (_: ActivityNotFoundException) {
                                    unavailable = true
                                } catch (_: SecurityException) {
                                    unavailable = true
                                }
                            },
                        ) {
                            Text(stringResource(R.string.chat_attachment_open))
                        }
                }
                TextButton(onClick = close) { Text(stringResource(R.string.updates_close)) }
            }
        },
    ) {
        if (mediaType.isAttachmentImage && !unavailable) {
            val imageRequest =
                remember(file, context) {
                    ImageRequest.Builder(context)
                        .data(file)
                        .memoryCachePolicy(CachePolicy.DISABLED)
                        .diskCachePolicy(CachePolicy.DISABLED)
                        .build()
                }
            AsyncImage(
                model = imageRequest,
                contentDescription = filename,
                modifier = Modifier.fillMaxWidth().aspectRatio(4f / 3f),
                contentScale = ContentScale.Fit,
                onError = { unavailable = true },
            )
        }
        Text(
            attachmentSummary(mediaType, size),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        text?.let {
            Text(
                it,
                Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (tooLarge)
            Text(
                stringResource(R.string.chat_attachment_too_large),
                style = MaterialTheme.typography.bodyMedium,
            )
        else if (unavailable)
            Text(
                stringResource(R.string.chat_attachment_preview_unavailable),
                style = MaterialTheme.typography.bodyMedium,
            )
    }
}
