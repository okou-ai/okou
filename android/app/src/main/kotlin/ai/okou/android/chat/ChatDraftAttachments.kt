package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetFeedbackPlacement
import ai.okou.android.artifacts.AnimatedImageBadge
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.PreviewHandoffKind
import ai.okou.android.artifacts.copyLocalFileToOutput
import ai.okou.android.artifacts.executeExportOpen
import ai.okou.android.artifacts.localFilePreviewKind
import ai.okou.android.artifacts.localVideoFrameRequest
import ai.okou.android.artifacts.normalizeExportMediaType
import ai.okou.android.artifacts.openDocumentOutputStream
import ai.okou.android.artifacts.openOriginalFile
import ai.okou.android.artifacts.rememberLocalAnimatedImage
import ai.okou.android.artifacts.rememberLocalDocumentSave
import ai.okou.android.artifacts.rememberPackageOpenConfirmation
import ai.okou.android.artifacts.rememberPreviewHandoff
import ai.okou.android.artifacts.sanitizeAttachmentFilename
import ai.okou.android.artifacts.toOpenFailureMessageRes
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.isShortWindowHeight
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberPendingInteraction
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackResult
import ai.okou.android.state.rememberDraftAttachmentPreview
import ai.okou.android.state.rememberLocalFileSaveTarget
import android.content.Context
import android.text.format.Formatter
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalResources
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
import coil3.request.ImageRequest
import java.io.File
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
    openLocalPreview: (ChatDraftPreviewTarget) -> Unit,
    restoreImage: String?,
    onImageFocusRestored: () -> Unit,
    editAvailable: Boolean = true,
    horizontalContentPadding: Dp = 0.dp,
    dismissToken: Int = 0,
    source: String? = null,
) {
    val interactive = LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    var requestedKey by rememberPendingInteraction<String>(dismissToken)
    var openFileKey by rememberDraftAttachmentPreview()
    LaunchedEffect(dismissToken) {
        if (dismissToken > 0) openFileKey = null
    }
    val inputMode = LocalInputModeManager.current
    val panelFocus = remember { FocusRequester() }
    val fallbackFocus =
        if (resumed && restoreImage != null && attachments.none { it.key == restoreImage })
            Modifier.focusRequester(panelFocus).focusable().onGloballyPositioned {
                if (panelFocus.restoreFocusIfKeyboard(inputMode)) onImageFocusRestored()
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
                        if (attachment.canRetryUpload) model.retryAttachment(attachment.key)
                        else reselect(attachment)
                    },
                    remove = { model.removeAttachment(attachment.key, source) },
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
            val resolvedType = preview.resolvedContentType()
            val images =
                if (request != null && preview.staged && resolvedType.isAttachmentImage)
                    model.readableDraftImages(attachments)
                else null
            val start = images?.indexOf(preview.key) ?: -1
            val available =
                if (images != null) start >= 0
                else preview.staged && withContext(Dispatchers.IO) { file.isFile && file.canRead() }
            val previewKind =
                if (request != null && images == null && available) {
                    localFilePreviewKind(
                        contentType = resolvedType,
                        filename = preview.filename,
                    )
                } else null
            if (request != requestedKey) return@LaunchedWhenInteractive
            requestedKey = null
            val reference = preview.reference
            when {
                images != null && available ->
                    openLocalPreview(ChatDraftPreviewTarget.Images(images, start))
                previewKind != null ->
                    openLocalPreview(
                        ChatDraftPreviewTarget.File(
                            key = preview.key,
                            kind = previewKind,
                            filename = preview.filename,
                            contentType = resolvedType,
                            size = preview.size,
                        ),
                    )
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
                filename = preview.filename,
                contentType = preview.resolvedContentType(),
                size = preview.size,
                file = if (available) LocalFileState.Ready(file) else LocalFileState.Unavailable,
                tooLarge = preview.failure == AttachmentFailure.TooLarge,
                close = { openFileKey = null },
            )
        }
    }
}

private suspend fun ChatComposerModel.readableDraftImages(
    attachments: List<DraftChatAttachment>,
): List<String> =
    withContext(Dispatchers.IO) {
        attachments.mapNotNull { image ->
            if (!image.staged || !image.resolvedContentType().isAttachmentImage)
                return@mapNotNull null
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
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.size(48.dp)
            .clip(shape)
            .clickable(
                interactionSource = null,
                indication = ripple(focusRingShape = shape),
                role = Role.Button,
                onClick = open,
            )
            .semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_folder_open), null, Modifier.size(18.dp), tint = color)
        Text(count.toString(), style = MaterialTheme.typography.bodySmall, color = color)
    }
}

/** Keep the full editor width when a draft grows beyond the space above the keyboard. */
@Composable
internal fun ChatDraftAttachmentSummary(
    attachments: List<DraftChatAttachment>,
    voiceCount: Int,
    open: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val count = attachments.size
    val label =
        listOfNotNull(
                if (count > voiceCount)
                    stringResource(R.string.chat_attachment_count, count - voiceCount)
                else null,
                if (voiceCount > 0) "${stringResource(R.string.voice_message)} $voiceCount"
                else null,
            )
            .joinToString(", ")
    val foreground =
        if (attachments.any { it.failure != null }) colors.error else colors.onSurfaceVariant
    val shape = MaterialTheme.shapes.large
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = 8.dp)
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(colors.surfaceContainerHigh)
            .clickable(
                interactionSource = null,
                indication = ripple(focusRingShape = shape),
                role = Role.Button,
                onClick = open,
            )
            .clearAndSetSemantics { contentDescription = label }
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (count > voiceCount) {
            Icon(painterResource(R.drawable.ic_folder_open), null, tint = foreground)
            Text(
                (count - voiceCount).toString(),
                style = MaterialTheme.typography.labelLarge,
                color = foreground,
            )
        }
        if (voiceCount > 0) {
            Icon(painterResource(R.drawable.ic_mic), null, tint = foreground)
            Text(
                voiceCount.toString(),
                style = MaterialTheme.typography.labelLarge,
                color = foreground,
            )
        }
        Spacer(Modifier.weight(1f))
        Icon(painterResource(UiR.drawable.okou_ic_expand_more), null, tint = foreground)
    }
}

@Composable
internal fun ChatDraftAttachmentsSheet(dismiss: () -> Unit, content: @Composable () -> Unit) {
    SettingsSheet(
        title = stringResource(R.string.chat_attachments),
        onDismiss = dismiss,
        actions = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                OkouActionButton(
                    label = stringResource(R.string.chat_attachment_done),
                    onClick = dismiss,
                    treatment = OkouActionTreatment.Text,
                )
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

internal fun attachmentRetryStatus(failed: String, retry: String) = "$failed · $retry"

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
    val resolvedType = attachment.resolvedContentType()
    val image = resolvedType.isAttachmentImage
    val width = minOf(base * if (image) 8.25f else 12f, availableWidth)
    val card =
        Modifier.width(width)
            .clip(shape)
            .background(colors.surfaceContainerLow)
            .border(1.dp, colors.outlineVariant, shape)
            .testTag("chat-draft-attachment")
    val failed = stringResource(R.string.chat_attachment_failed)
    val retry = stringResource(UiR.string.okou_retry)
    val retryStatus = attachmentRetryStatus(failed, retry)
    val reselect = stringResource(R.string.chat_attachment_reselect)
    val oversized = stringResource(R.string.chat_attachment_too_large)
    val retryable = attachment.canRetryUpload
    val recoverable = attachment.failure != null
    val status =
        when (attachment.failure) {
            AttachmentFailure.TooLarge -> oversized
            AttachmentFailure.SourceUnavailable -> reselect
            AttachmentFailure.UploadFailed -> if (retryable) retryStatus else reselect
            null ->
                when {
                    attachment.reference != null ->
                        attachmentSummary(
                            attachment.resolvedContentType(),
                            attachment.size,
                            attachment.filename,
                        )
                    percent != null -> stringResource(R.string.chat_attachment_uploading, percent)
                    else -> stringResource(R.string.chat_attachment_waiting)
                }
        }
    val summaryColor = if (attachment.failure == null) colors.onSurfaceVariant else colors.error
    val removeLabel = stringResource(R.string.chat_attachment_remove, attachment.filename)
    val inputMode = LocalInputModeManager.current
    val actionShape = RoundedCornerShape(8.dp)
    val primaryAction =
        Modifier.clickable(
                interactionSource = null,
                indication = ripple(focusRingShape = actionShape),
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
                    if (focus.restoreFocusIfKeyboard(inputMode)) onFocusRestored()
                }
            else Modifier
        Box(card) {
            Box(
                Modifier.fillMaxWidth()
                    .padding(thumbnailInset)
                    .heightIn(min = maxOf(72.dp, base * 2 + 32.dp))
                    .clip(actionShape)
                    .background(colors.surfaceContainerHigh)
                    .then(imageFocus)
                    .then(primaryAction),
                contentAlignment = Alignment.Center,
            ) {
                val reference = attachment.reference
                var localFailed by remember(local) { mutableStateOf(false) }
                if (local != null && !localFailed) {
                    val localAnimated =
                        rememberLocalAnimatedImage(local.takeIf { reference != null })
                    AsyncImage(
                        model = local,
                        contentDescription = null,
                        modifier = Modifier.matchParentSize().testTag("chat-draft-local-image"),
                        contentScale = ContentScale.Fit,
                        onError = { localFailed = true },
                    )
                    if (localAnimated) {
                        AnimatedImageBadge(
                            modifier =
                                Modifier.align(Alignment.BottomStart)
                                    .padding(6.dp)
                                    .testTag("chat_draft_animated_badge"),
                        )
                    }
                } else if (reference != null && remoteImages != null)
                    ChatAttachmentImage(
                        reference,
                        remoteImages,
                        threadId,
                        localFile = null,
                        Modifier.matchParentSize(),
                        describe = false,
                    )
                else if (!showFilename)
                    Icon(
                        painterResource(UiR.drawable.okou_ic_image),
                        null,
                        tint = colors.onSurfaceVariant,
                    )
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
                    Icon(
                        painterResource(UiR.drawable.okou_ic_close),
                        removeLabel,
                        Modifier.size(16.dp),
                    )
                }
            }
            AttachmentProgress(percent, Modifier.align(Alignment.BottomCenter))
        }
    } else {
        val videoFrame = resolvedType.isAttachmentVideo && local != null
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
                    if (focus.restoreFocusIfKeyboard(inputMode)) onFocusRestored()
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
                        .clip(actionShape)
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
                                    painterResource(MediaR.drawable.okou_ic_videocam),
                                    null,
                                    Modifier.size(20.dp),
                                    tint = colors.onSurfaceVariant,
                                )
                        }
                    } else
                        Icon(
                            painterResource(
                                attachmentIcon(
                                    attachment.resolvedContentType(),
                                    attachment.filename,
                                ),
                            ),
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
                    Icon(
                        painterResource(UiR.drawable.okou_ic_close),
                        removeLabel,
                        Modifier.size(20.dp),
                    )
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
internal fun attachmentSummary(type: String, size: Long?, filename: String = ""): String {
    val label =
        stringResource(
            when {
                type.isAttachmentVideo -> MediaR.string.artifact_video
                type.isAttachmentAudio -> ArtifactsR.string.artifact_audio
                type.isAttachmentImage -> R.string.chat_attachment_type_image
                type.isAttachmentPdf -> ArtifactsR.string.artifact_pdf
                isAttachmentArchive(type, filename) -> ArtifactsR.string.artifact_zip
                isAttachmentSqlite(type, filename) -> ArtifactsR.string.artifact_database
                type.startsWith("text/", ignoreCase = true) -> R.string.chat_attachment_type_text
                else -> ArtifactsR.string.artifact_file
            },
        )
    return if (size == null) label
    else
        stringResource(
            UiR.string.artifact_metadata,
            label,
            Formatter.formatShortFileSize(LocalContext.current, size),
        )
}

internal fun attachmentIcon(type: String, filename: String = "") =
    when {
        type.isAttachmentVideo -> MediaR.drawable.okou_ic_videocam
        type.isAttachmentAudio -> UiR.drawable.okou_ic_audio_file
        type.isAttachmentImage -> UiR.drawable.okou_ic_image
        type.isAttachmentPdf -> UiR.drawable.okou_ic_description
        isAttachmentArchive(type, filename) -> UiR.drawable.okou_ic_folder_zip
        isAttachmentSqlite(type, filename) -> UiR.drawable.okou_ic_database
        else -> UiR.drawable.okou_ic_folder
    }

private const val AttachmentExportKey = "attachment"

@Composable
internal fun ChatAttachmentFilePreview(
    filename: String,
    contentType: String,
    size: Long?,
    file: LocalFileState,
    tooLarge: Boolean = false,
    loadingKey: String? = null,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val savedMessage = stringResource(MediaR.string.artifact_saved)
    val saveDeniedMessage = stringResource(MediaR.string.artifact_save_denied)
    val saveFailedMessage = stringResource(MediaR.string.artifact_save_failed)
    val mediaType = normalizeExportMediaType(contentType, filename)
    val safeFilename = sanitizeAttachmentFilename(filename)
    val readyFile = (file as? LocalFileState.Ready)?.file?.takeUnless { tooLarge }
    val currentReadyFile by rememberUpdatedState(readyFile)
    val loading = !tooLarge && file is LocalFileState.Loading
    val unavailable = !tooLarge && file is LocalFileState.Unavailable
    val openKey = "$safeFilename:$contentType:${readyFile?.path.orEmpty()}"
    val pickerTargetState = rememberLocalFileSaveTarget()
    val documentSave =
        rememberLocalDocumentSave(
            pickerTarget = pickerTargetState,
            writeSave = { _, uri ->
                val targetFile =
                    currentReadyFile ?: return@rememberLocalDocumentSave ArtifactSaveResult.Failed
                copyLocalFileToOutput(targetFile) {
                    context.contentResolver.openDocumentOutputStream(uri)
                }
            },
            onOutcome = { _, outcome ->
                when (outcome) {
                    ArtifactSaveResult.Saved ->
                        scope.launch { snackbar.showFeedbackResult(savedMessage) }
                    ArtifactSaveResult.Denied ->
                        scope.launch { snackbar.showFeedbackFailure(saveDeniedMessage) }
                    ArtifactSaveResult.Failed ->
                        scope.launch { snackbar.showFeedbackFailure(saveFailedMessage) }
                    ArtifactSaveResult.Saving -> Unit
                }
            },
        )
    val currentSaveBusy by rememberUpdatedState(documentSave.busy)
    val isSaveBusyNow: () -> Boolean = { currentSaveBusy || pickerTargetState.value != null }
    val handoff =
        rememberPreviewHandoff(
            activeKey = openKey,
            canStart = { !isSaveBusyNow() && currentReadyFile != null },
            onStarted = { snackbar.currentSnackbarData?.dismiss() },
            onFailure = { _, messageRes ->
                scope.launch { snackbar.showFeedbackFailure(resources.getString(messageRes)) }
            },
        )
    val packageConfirmation =
        rememberPackageOpenConfirmation(
            activeKey = openKey,
            enabled = readyFile != null && !isSaveBusyNow() && !handoff.active,
            canConfirm = { currentReadyFile != null && !isSaveBusyNow() && !handoff.active },
        )
    val actionsEnabled = !isSaveBusyNow() && !handoff.active && !packageConfirmation.active
    val handleClose: () -> Unit = {
        packageConfirmation.dismiss()
        handoff.cancel()
        close()
    }
    SettingsSheet(
        title = filename,
        onDismiss = handleClose,
        titleMaxLines = 1,
        pinActions = true,
        animateSize = true,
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
                if (readyFile != null) {
                    OkouActionButton(
                        label = stringResource(UiR.string.instructions_save),
                        onClick = {
                            if (
                                isSaveBusyNow() ||
                                    handoff.active ||
                                    packageConfirmation.active ||
                                    currentReadyFile == null
                            ) {
                                return@OkouActionButton
                            }
                            snackbar.currentSnackbarData?.dismiss()
                            if (
                                !documentSave.launch(AttachmentExportKey, safeFilename, mediaType)
                            ) {
                                scope.launch { snackbar.showFeedbackFailure(saveFailedMessage) }
                            }
                        },
                        enabled = actionsEnabled,
                        treatment = OkouActionTreatment.Text,
                    )
                    OkouActionButton(
                        label = stringResource(MediaR.string.artifact_open_with),
                        onClick = {
                            packageConfirmation.request(safeFilename, contentType) {
                                allowPackageInstall ->
                                val targetFile = currentReadyFile ?: return@request
                                handoff.start(PreviewHandoffKind.Open, openKey) {
                                    executeExportOpen {
                                        openOriginalFile(
                                            context = context,
                                            filename = safeFilename,
                                            contentType = contentType,
                                            canCommit = {
                                                currentReadyFile == targetFile && !isSaveBusyNow()
                                            },
                                            allowPackageInstall = allowPackageInstall,
                                        ) { copy ->
                                            val copied =
                                                copyLocalFileToOutput(targetFile) {
                                                    copy.outputStream()
                                                }
                                            if (currentReadyFile == targetFile) copied
                                            else ArtifactSaveResult.Failed
                                        }
                                    }
                                        .toOpenFailureMessageRes()
                                }
                            }
                        },
                        enabled = actionsEnabled,
                        treatment = OkouActionTreatment.Text,
                    )
                }
                OkouActionButton(
                    label = stringResource(UiR.string.updates_close),
                    onClick = handleClose,
                    treatment = OkouActionTreatment.Text,
                )
            }
        },
    ) {
        Text(
            attachmentSummary(mediaType, size, filename),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        when {
            tooLarge ->
                Text(
                    stringResource(R.string.chat_attachment_too_large),
                    style = MaterialTheme.typography.bodyMedium,
                )
            unavailable ->
                Text(
                    stringResource(R.string.chat_attachment_preview_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                )
            loading -> ConversationActionSkeleton(loadingKey ?: filename, "mail-part-skeleton")
        }
    }
}
