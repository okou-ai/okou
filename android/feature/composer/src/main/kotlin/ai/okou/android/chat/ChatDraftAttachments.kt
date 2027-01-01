package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.SettingsSheet
import ai.okou.android.artifacts.AnimatedImageBadge
import ai.okou.android.artifacts.LocalFileState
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
import ai.okou.android.feature.composer.R
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberPendingInteraction
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.state.rememberSavedKey
import android.content.Context
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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

fun draftVideoFrameRequest(context: Context, file: File): ImageRequest =
    localVideoFrameRequest(context, file)

@Composable
fun ChatDraftAttachments(
    model: ChatComposerModel,
    attachments: List<DraftChatAttachment>,
    progress: Map<String, Int>,
    reselect: (DraftChatAttachment) -> Unit,
    previews: ComposerAttachmentPreviews?,
    openLocalPreview: ((ChatDraftPreviewTarget) -> Unit)?,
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
    var openFileKey by rememberSavedKey()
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
                    previews?.uploadedImageThumbnail,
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
            val canPreviewFile =
                request != null &&
                    images == null &&
                    available &&
                    previews?.canPreviewLocalFile(resolvedType, preview.filename) == true
            if (request != requestedKey || (request == null && openFileKey != preview.key)) {
                return@LaunchedWhenInteractive
            }
            requestedKey = null
            val reference = preview.reference
            val openUploaded = previews?.openUploaded
            when {
                images != null && available && openLocalPreview != null ->
                    openLocalPreview(ChatDraftPreviewTarget.Images(images, start))
                canPreviewFile && openLocalPreview != null ->
                    openLocalPreview(
                        ChatDraftPreviewTarget.File(
                            key = preview.key,
                            filename = preview.filename,
                            contentType = resolvedType,
                            size = preview.size,
                        ),
                    )
                request != null && !available && reference != null && openUploaded != null ->
                    openUploaded(reference)
                previews != null -> {
                    openFileKey = preview.key
                    cached = available
                }
            }
        }
        cached?.let { available ->
            previews?.UnsupportedFileSheet(
                filename = preview.filename,
                contentType = preview.resolvedContentType(),
                size = preview.size,
                file = if (available) LocalFileState.Ready(file) else LocalFileState.Unavailable,
                tooLarge = preview.failure == AttachmentFailure.TooLarge,
                onClose = { openFileKey = null },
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
fun ChatDraftAttachmentCount(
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
        title = stringResource(MediaR.string.chat_attachments),
        onDismiss = dismiss,
        actions = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                OkouActionButton(
                    label = stringResource(UiR.string.chat_attachment_done),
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
 * Unified 36 dp single-row composer item chip aligned with Web (32 px) and iOS (36 pt):
 * - Visual media (image / video): 24 dp thumbnail + embedded trailing close button.
 * - Files: 24 dp leading icon/progress + single-line middle-ellipsized filename + optional upload
 *   percent + embedded trailing close button.
 * - Failures: single-row destructive chip (never expands vertically) with retry/reselect action and
 *   embedded trailing close button.
 */
@Composable
private fun ChatDraftAttachmentCard(
    attachment: DraftChatAttachment,
    percent: Int?,
    local: File?,
    availableWidth: Dp,
    uploadedImageThumbnail: (@Composable (ChatAttachmentReference, Modifier) -> Unit)?,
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
    val maxChipWidth = minOf(with(LocalDensity.current) { ChipMaxWidth.toDp() }, availableWidth)
    val uploading = attachment.failure == null && attachment.reference == null
    val type = attachment.resolvedContentType()
    val isVisualMedia = type.isAttachmentImage || type.isAttachmentVideo
    val detail =
        when {
            uploading && percent == null -> stringResource(R.string.chat_attachment_waiting)
            uploading && percent == 100 -> stringResource(R.string.chat_attachment_checking)
            uploading -> stringResource(R.string.chat_attachment_uploading, percent ?: 0)
            else ->
                attachment.size?.let {
                    Formatter.formatShortFileSize(LocalContext.current, it)
                } ?: attachmentSummary(type, null, attachment.filename)
        }
    val failure = attachment.failure?.let { stringResource(it.messageRes()) }
    val failed = failure != null
    val focus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    val previewFocus =
        if (restoreFocus)
            Modifier.focusRequester(focus).onGloballyPositioned {
                if (focus.restoreFocusIfKeyboard(inputMode)) onFocusRestored()
            }
        else Modifier
    val chipShape = RoundedCornerShape(OkouRadius.chip)
    val previewShape = RoundedCornerShape(OkouRadius.thumbnail)
    val containerModifier =
        if (failed) {
            Modifier.background(MaterialTheme.colorScheme.errorContainer, chipShape)
                .border(
                    BorderStroke(
                        OkouSpace.hairline,
                        MaterialTheme.colorScheme.error.copy(alpha = 0.36f),
                    ),
                    chipShape,
                )
        } else {
            Modifier.okouFloatingContainer(chipShape)
        }
    Row(
        Modifier.widthIn(max = maxChipWidth)
            .heightIn(min = OkouControl.composerItemHeight)
            .then(containerModifier)
            .testTag("chat-draft-attachment")
            .padding(start = OkouSpace.six, end = OkouSpace.xs),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (failed) {
            val actionLabel =
                when (attachment.failure) {
                    AttachmentFailure.UploadFailed -> stringResource(R.string.chat_attachment_retry)
                    AttachmentFailure.SourceUnavailable ->
                        stringResource(R.string.chat_attachment_reselect)
                    else -> null
                }
            val primaryAction = if (actionLabel != null) recover else open
            val actionEnabled = if (actionLabel != null) editAvailable else true
            Row(
                Modifier.weight(1f, fill = false)
                    .heightIn(min = OkouControl.composerItemHeight)
                    .clip(previewShape)
                    .then(previewFocus)
                    .clickable(
                        enabled = actionEnabled,
                        interactionSource = null,
                        indication = ripple(focusRingShape = previewShape),
                        role = Role.Button,
                        onClick = primaryAction,
                    )
                    .semantics {
                        contentDescription = attachment.filename
                        stateDescription = failure
                    },
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.six),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(OkouControl.composerItemThumbnail),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(
                            if (attachment.canRetryUpload) UiR.drawable.okou_ic_update
                            else UiR.drawable.okou_ic_circle_alert,
                        ),
                        null,
                        Modifier.size(OkouIconSize.badge),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    actionLabel ?: failure,
                    color =
                        MaterialTheme.colorScheme.error.copy(
                            alpha = if (actionEnabled) 1f else DisabledActionAlpha,
                        ),
                    style = typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    attachment.filename,
                    Modifier.weight(1f, fill = false).semantics { hideFromAccessibility() },
                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.78f),
                    style = typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
        } else if (isVisualMedia) {
            Box(
                Modifier.heightIn(min = OkouControl.composerItemHeight)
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
                        stateDescription = detail
                    },
                contentAlignment = Alignment.Center,
            ) {
                AttachmentThumbnail(attachment, local, uploading, percent, uploadedImageThumbnail)
            }
        } else {
            Row(
                Modifier.weight(1f, fill = false)
                    .heightIn(min = OkouControl.composerItemHeight)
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
                        stateDescription = detail
                    },
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.six),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AttachmentThumbnail(attachment, local, uploading, percent, uploadedImageThumbnail)
                Text(
                    attachment.filename,
                    Modifier.weight(1f, fill = false).semantics { hideFromAccessibility() },
                    color = MaterialTheme.colorScheme.onSurface,
                    style = typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
                if (uploading && percent != null && percent < 100) {
                    Text(
                        "$percent%",
                        Modifier.semantics { hideFromAccessibility() },
                        color = muted,
                        style = typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                    )
                }
            }
        }
        val removeLabel = stringResource(R.string.chat_attachment_remove, attachment.filename)
        Box(
            Modifier.size(width = 28.dp, height = OkouControl.composerItemHeight)
                .clip(previewShape)
                .clickable(
                    enabled = editAvailable,
                    interactionSource = null,
                    indication = ripple(focusRingShape = previewShape),
                    role = Role.Button,
                    onClick = remove,
                )
                .semantics { contentDescription = removeLabel },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(UiR.drawable.okou_ic_close),
                null,
                Modifier.size(OkouIconSize.badge),
                tint =
                    (if (failed) MaterialTheme.colorScheme.error else muted).copy(
                        alpha = if (editAvailable) 1f else DisabledActionAlpha,
                    ),
            )
        }
    }
}

/** Max width for text-bearing chips at default scale; media chips wrap tightly around thumb + ×. */
private val ChipMaxWidth = 220.sp

@StringRes
internal fun AttachmentFailure.messageRes(): Int =
    when (this) {
        AttachmentFailure.TooLarge -> MediaR.string.chat_attachment_too_large
        AttachmentFailure.SourceUnavailable -> R.string.chat_attachment_unavailable
        AttachmentFailure.UploadFailed -> R.string.chat_attachment_failed
    }

/** The chip's 24 dp square: the picture cropped, a video's first frame, or the file's icon. */
@Composable
private fun AttachmentThumbnail(
    attachment: DraftChatAttachment,
    local: File?,
    uploading: Boolean,
    percent: Int?,
    uploadedImageThumbnail: (@Composable (ChatAttachmentReference, Modifier) -> Unit)?,
) {
    val okou = LocalOkouColors.current
    val type = attachment.resolvedContentType()
    val reference = attachment.reference
    val isVisualMedia = type.isAttachmentImage || type.isAttachmentVideo
    Box(
        Modifier.size(OkouControl.composerItemThumbnail)
            .clip(RoundedCornerShape(OkouRadius.thumbnail)),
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
            type.isAttachmentImage && reference != null && uploadedImageThumbnail != null ->
                uploadedImageThumbnail(reference, Modifier.matchParentSize())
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
                        Modifier.size(OkouIconSize.badge),
                        tint = okou.tokens.mutedForeground,
                    )
            }
        }
        if (uploading) {
            val ringColor =
                if (isVisualMedia) okou.mediaForeground else MaterialTheme.colorScheme.onSurface
            val trackColor =
                if (isVisualMedia) okou.mediaForeground.copy(alpha = 0.3f)
                else MaterialTheme.colorScheme.outlineVariant
            Box(
                Modifier.matchParentSize()
                    .background(
                        if (isVisualMedia) okou.mediaScrim.copy(alpha = UploadScrim)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.9f),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (percent != null && percent in 1..99) {
                    Canvas(Modifier.size(OkouIconSize.badge)) {
                        val stroke = OkouSpace.two.toPx()
                        val diameter = (size.minDimension - stroke).coerceAtLeast(0f)
                        val topLeft =
                            Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
                        val arcSize = Size(diameter, diameter)
                        drawArc(
                            color = trackColor,
                            startAngle = 0f,
                            sweepAngle = 360f,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(stroke),
                        )
                        drawArc(
                            color = ringColor,
                            startAngle = -90f,
                            sweepAngle = 360f * (percent / 100f),
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(stroke, cap = StrokeCap.Round),
                        )
                    }
                } else {
                    OkouCircularProgressIndicator(
                        Modifier.size(OkouIconSize.badge).clearAndSetSemantics {},
                        color = ringColor,
                        strokeWidth = OkouSpace.two,
                    )
                }
            }
        } else if (video && frameReady) {
            Box(
                Modifier.matchParentSize().background(okou.mediaScrim.copy(alpha = 0.25f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(MediaR.drawable.okou_ic_play_arrow),
                    null,
                    Modifier.size(10.dp),
                    tint = okou.mediaForeground,
                )
            }
        }
    }
}

private const val UploadScrim = 0.55f
private const val DisabledActionAlpha = 0.38f
