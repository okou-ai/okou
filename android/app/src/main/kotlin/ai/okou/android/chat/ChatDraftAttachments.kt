package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.artifacts.AnimatedImageBadge
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.localFilePreviewKind
import ai.okou.android.artifacts.localVideoFrameRequest
import ai.okou.android.artifacts.rememberLocalAnimatedImage
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.okouFloatingContainer
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberPendingInteraction
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.state.rememberDraftAttachmentPreview
import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import java.io.File
import kotlinx.coroutines.Dispatchers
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
        Icon(
            painterResource(UiR.drawable.okou_ic_paperclip),
            null,
            Modifier.size(OkouIconSize.inline),
            tint = color,
        )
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

/**
 * iOS `ChatAttachmentChips`: every attachment is the same chip above the composer, 240 dp wide with
 * a 40 dp picture or the file icon, its name and one line of detail. A failure adds its message and
 * a way to recover below, so neither covers the picture.
 */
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
    val okou = LocalOkouColors.current
    val typography = MaterialTheme.typography
    val muted = okou.tokens.mutedForeground
    val width = minOf(with(LocalDensity.current) { ChipWidth.toDp() }, availableWidth)
    val uploading = attachment.failure == null && attachment.reference == null
    val detail =
        when {
            uploading && percent == null -> stringResource(R.string.chat_attachment_waiting)
            uploading && percent == 100 -> stringResource(R.string.chat_attachment_checking)
            uploading -> stringResource(R.string.chat_attachment_uploading, percent ?: 0)
            else ->
                attachment.size?.let {
                    Formatter.formatShortFileSize(LocalContext.current, it)
                } ?: attachmentSummary(attachment.resolvedContentType(), null, attachment.filename)
        }
    val failure =
        when (attachment.failure) {
            AttachmentFailure.TooLarge -> stringResource(R.string.chat_attachment_too_large)
            AttachmentFailure.SourceUnavailable,
            AttachmentFailure.UploadFailed -> stringResource(R.string.chat_attachment_failed)
            null -> null
        }
    val focus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    val previewFocus =
        if (restoreFocus)
            Modifier.focusRequester(focus).onGloballyPositioned {
                if (focus.restoreFocusIfKeyboard(inputMode)) onFocusRestored()
            }
        else Modifier
    val previewShape = RoundedCornerShape(OkouRadius.thumbnail)
    Column(
        Modifier.width(width)
            .okouFloatingContainer(RoundedCornerShape(OkouRadius.control))
            .testTag("chat-draft-attachment")
            .padding(OkouSpace.ten),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.six),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f)
                    .heightIn(min = OkouControl.minimumTarget)
                    .clip(previewShape)
                    .then(previewFocus)
                    .clickable(
                        interactionSource = null,
                        indication = ripple(focusRingShape = previewShape),
                        role = Role.Button,
                        onClick = open,
                    )
                    .semantics {
                        contentDescription = attachment.filename
                        stateDescription = failure ?: detail
                    },
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AttachmentThumbnail(attachment, local, uploading, remoteImages, threadId)
                Column(
                    Modifier.weight(1f).semantics { hideFromAccessibility() },
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.two),
                ) {
                    Text(
                        attachment.filename,
                        color = MaterialTheme.colorScheme.onSurface,
                        style = typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                    Text(
                        detail,
                        color = muted,
                        style = typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(
                onClick = remove,
                enabled = editAvailable,
                modifier = Modifier.size(OkouControl.minimumTarget),
            ) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_circle_x),
                    stringResource(R.string.chat_attachment_remove, attachment.filename),
                    Modifier.size(OkouIconSize.toolbar),
                    tint = muted,
                )
            }
        }
        if (failure != null) {
            Text(
                failure,
                Modifier.semantics { hideFromAccessibility() },
                color = MaterialTheme.colorScheme.error,
                style = typography.labelSmall,
            )
            // iOS sets the action on the chip's leading edge, under the message.
            Box(
                Modifier.fillMaxWidth()
                    .heightIn(min = OkouControl.minimumTarget)
                    .clip(previewShape)
                    .clickable(
                        enabled = editAvailable,
                        interactionSource = null,
                        indication = ripple(focusRingShape = previewShape),
                        role = Role.Button,
                        onClick = recover,
                    ),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    stringResource(
                        if (attachment.canRetryUpload) R.string.chat_attachment_retry
                        else R.string.chat_attachment_reselect,
                    ),
                    color =
                        MaterialTheme.colorScheme.onSurface.copy(
                            alpha = if (editAvailable) 1f else DisabledActionAlpha,
                        ),
                    style = typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}

/** 240 at the default text size; it grows with the text beside the picture. */
private val ChipWidth = 240.sp

/** The chip's 40 dp square: the picture cropped, a video's first frame, or the file's icon. */
@Composable
private fun AttachmentThumbnail(
    attachment: DraftChatAttachment,
    local: File?,
    uploading: Boolean,
    remoteImages: InlineArtifactImages?,
    threadId: String,
) {
    val okou = LocalOkouColors.current
    val type = attachment.resolvedContentType()
    val reference = attachment.reference
    Box(
        Modifier.size(40.dp).clip(RoundedCornerShape(OkouRadius.thumbnail)),
        contentAlignment = Alignment.Center,
    ) {
        var localFailed by remember(local) { mutableStateOf(false) }
        var frameReady by remember(local) { mutableStateOf(false) }
        val video = type.isAttachmentVideo
        when {
            type.isAttachmentImage && local != null && !localFailed -> {
                val animated = rememberLocalAnimatedImage(local.takeIf { reference != null })
                AsyncImage(
                    model = local,
                    contentDescription = null,
                    modifier = Modifier.matchParentSize().testTag("chat-draft-local-image"),
                    contentScale = ContentScale.Crop,
                    onError = { localFailed = true },
                )
                if (animated)
                    AnimatedImageBadge(
                        Modifier.align(Alignment.BottomStart).testTag("chat_draft_animated_badge"),
                    )
            }
            type.isAttachmentImage && reference != null && remoteImages != null ->
                ChatAttachmentImage(
                    reference,
                    remoteImages,
                    threadId,
                    localFile = null,
                    Modifier.matchParentSize(),
                    describe = false,
                )
            else -> {
                if (video && local != null && !localFailed) {
                    val context = LocalContext.current
                    AsyncImage(
                        model = remember(context, local) { draftVideoFrameRequest(context, local) },
                        contentDescription = null,
                        modifier = Modifier.matchParentSize().testTag("chat-draft-video-frame"),
                        contentScale = ContentScale.Crop,
                        onError = { localFailed = true },
                        onSuccess = { frameReady = true },
                    )
                }
                if (!frameReady)
                    Icon(
                        painterResource(attachmentIcon(type, attachment.filename)),
                        null,
                        Modifier.size(OkouIconSize.standard),
                        tint = okou.tokens.mutedForeground,
                    )
            }
        }
        if (uploading)
            Box(
                Modifier.matchParentSize().background(okou.mediaScrim.copy(alpha = UploadScrim)),
                contentAlignment = Alignment.Center,
            ) {
                OkouCircularProgressIndicator(
                    Modifier.size(OkouIconSize.inline).clearAndSetSemantics {},
                    color = okou.mediaForeground,
                    strokeWidth = OkouSpace.two,
                )
            }
    }
}

private const val UploadScrim = 0.55f
private const val DisabledActionAlpha = 0.38f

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
        else -> UiR.drawable.okou_ic_file
    }
