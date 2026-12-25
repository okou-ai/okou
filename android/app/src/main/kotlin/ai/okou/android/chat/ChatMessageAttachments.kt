package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.artifacts.AnimatedImageBadge
import ai.okou.android.artifacts.localVideoFrameRequest
import ai.okou.android.artifacts.rememberLocalAnimatedImage
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouImageStack
import ai.okou.android.designsystem.components.content.OkouPlayMark
import ai.okou.android.designsystem.components.content.OkouPreviewState
import ai.okou.android.designsystem.components.content.OkouResultCard
import ai.okou.android.designsystem.components.content.OkouResultTile
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.restoreFocusIfKeyboard
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import java.io.File

internal fun attachmentFocusMessage(key: String?): String? =
    key?.takeIf { it.startsWith("chat-attachment/") }?.substringAfter('/')?.substringBefore('/')

internal fun ChatAttachmentReference.matchesAttachmentFocus(
    focus: String?,
    messageId: String,
    index: Int,
): Boolean =
    focus == "chat-attachment/$messageId/$index" || focus == attachmentFocusKey(messageId, index)

private fun ChatAttachmentReference.attachmentFocusKey(messageId: String, index: Int) =
    "chat-attachment/$messageId/$index/$id"

private fun ChatAttachmentReference.resolvedType(): String =
    resolveAttachmentContentType(contentType, filename)

private val ChatAttachmentReference.isImage: Boolean
    get() = resolvedType().isAttachmentImage

private val ChatAttachmentReference.isVideo: Boolean
    get() = resolvedType().isAttachmentVideo

private val ChatAttachmentReference.isPicture: Boolean
    get() = isImage || isVideo

/**
 * The files of a sent message, as iOS `MessageAttachmentsView`: each keeps its place in the order
 * the user added them. Two or more pictures in a row become one stack; one picture or video is the
 * transcript's tile, and any other file is a result card's heading ("Slides · PPTX · 2 MB").
 */
@Composable
internal fun ChatMessageAttachments(
    messageId: String,
    attachments: List<ChatAttachmentReference>,
    artifacts: ConversationArtifactPresentation?,
    localFiles: Map<String, File>,
) {
    val visuals = artifacts?.visualSource
    Column(
        Modifier.fillMaxWidth().testTag("chat-message-attachments"),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        for (run in remember(attachments) { attachments.pictureRuns() }) {
            val index = run.first
            val file = attachments[index]
            val focus = remember(file.id) { FocusRequester() }
            val action =
                Modifier.clip(ResultShape).focusRequester(focus).attachmentAction(
                    messageId,
                    run,
                    attachments,
                    artifacts,
                    ResultShape,
                ) { key ->
                    artifacts?.openMessageAttachments(attachments, index, localFiles, key)
                }
            if (run.first < run.last) {
                val count = run.count()
                val label = pluralStringResource(R.plurals.result_images, count, count)
                OkouImageStack(
                    count,
                    Modifier.testTag("chat-attachment-stack").then(action).semantics {
                        contentDescription = label
                    },
                ) { offset ->
                    val picture = attachments[index + offset]
                    AttachmentTile(picture, visuals, localFiles[picture.id])
                }
            } else if (file.isPicture) {
                AttachmentTile(file, visuals, localFiles[file.id], action, focus)
            } else {
                val result = remember(file) { fileResult(file.filename, file.resolvedType()) }
                OkouResultCard(
                    title = file.filename,
                    detail = result.detail(file.filename, file.size),
                    icon = result.kind.icon,
                    modifier = action,
                )
            }
        }
    }
}

/** The attachments in order, with neighbouring images in one run. */
private fun List<ChatAttachmentReference>.pictureRuns(): List<IntRange> = buildList {
    for (index in this@pictureRuns.indices) {
        val previous = lastOrNull()
        val joins =
            previous != null &&
                this@pictureRuns[index].isImage &&
                this@pictureRuns[previous.last].isImage
        if (joins) set(lastIndex, previous.first..index) else add(index..index)
    }
}

/** A file that can only be named, such as one shared with a single run. */
@Composable
internal fun ChatAttachmentLabel(block: HistoryBlock) {
    Column(
        Modifier.widthIn(max = OkouControl.mediaTileWidth)
            .semantics(mergeDescendants = true) {}
            .background(LocalOkouColors.current.cardFill, ResultShape)
            .padding(OkouSpace.md),
    ) {
        Text(
            block.title ?: stringResource(R.string.history_reference),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (block.runOnly)
            Text(
                stringResource(R.string.gmail_run_attachment_scope),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
    }
}

@Composable
private fun Modifier.attachmentAction(
    messageId: String,
    run: IntRange,
    attachments: List<ChatAttachmentReference>,
    artifacts: ConversationArtifactPresentation?,
    shape: Shape,
    open: (String) -> Unit,
): Modifier {
    if (artifacts == null) return this
    val inputMode = LocalInputModeManager.current
    val key = attachments[run.first].attachmentFocusKey(messageId, run.first)
    val focus = remember { FocusRequester() }
    val interactive = LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    val resumed = rememberDestinationResumed()
    val restoration =
        if (
            interactive &&
                resumed &&
                run.any {
                    attachments[it].matchesAttachmentFocus(artifacts.restoreKey, messageId, it)
                }
        )
            Modifier.focusRequester(focus).onGloballyPositioned {
                if (latestInteractive && focus.restoreFocusIfKeyboard(inputMode)) {
                    artifacts.restored()
                }
            }
        else Modifier
    return focusProperties { if (!interactive) canFocus = false }
        .then(restoration)
        .clickable(
            interactionSource = null,
            indication = ripple(focusRingShape = shape),
            role = Role.Button,
        ) {
            if (latestInteractive) open(key)
        }
}

/** What an attachment's picture shows, from the staged file until the uploaded one can be read. */
private class AttachmentPicture(
    val state: OkouPreviewState,
    val isAnimated: Boolean,
    val failed: Boolean = false,
)

@Composable
private fun rememberAttachmentPicture(
    file: ChatAttachmentReference,
    visuals: ConversationAttachmentVisualSource?,
    localFile: File?,
    width: Int,
): AttachmentPicture {
    val isVideo = file.isVideo
    var localFailed by remember(localFile) { mutableStateOf(false) }
    val hasLocal =
        localFile != null &&
            !localFailed &&
            (isVideo || visuals == null || visuals.canUseUploadedVisual(file))
    val remote = visuals?.observeRemoteVisual(file, widthPx = width, fetch = !hasLocal)
    val unavailable = remote?.status == ConversationRemoteVisualStatus.Unavailable
    val image = remote?.bitmap?.takeUnless { unavailable }
    val showLocal = !unavailable && image == null && hasLocal
    val localAnimated = rememberLocalAnimatedImage(localFile.takeIf { showLocal && !isVideo })
    if (image != null) {
        val state = remember(image) { OkouPreviewState.Image(BitmapPainter(image.asImageBitmap())) }
        return AttachmentPicture(state, isAnimated = !isVideo && remote.isAnimated)
    }
    if (showLocal) {
        val context = LocalContext.current
        val model =
            remember(context, localFile, isVideo, width) {
                val request =
                    if (isVideo) localVideoFrameRequest(context, localFile).newBuilder(context)
                    else ImageRequest.Builder(context).data(localFile)
                request.size(width).build()
            }
        val painter = rememberAsyncImagePainter(model, onError = { localFailed = true })
        return AttachmentPicture(OkouPreviewState.Image(painter), localAnimated && !isVideo)
    }
    val failed = !isVideo && remote?.status == ConversationRemoteVisualStatus.Failed
    val loading =
        visuals != null &&
            (remote == null || remote.status == ConversationRemoteVisualStatus.Loading)
    return AttachmentPicture(
        if (loading) OkouPreviewState.Loading
        else
            OkouPreviewState.Placeholder(
                if (failed) UiR.drawable.okou_ic_update else UiR.drawable.okou_ic_circle_arrow_down,
            ),
        isAnimated = false,
        failed = failed,
    )
}

/**
 * A sent picture or video in the frame every picture of the transcript uses. With [retryFocus], the
 * focus of the tile's own action, a failed thumbnail can be tried again in place. A stack is one
 * control, so its tiles have none: opening a picture repairs its thumbnail.
 */
@Composable
private fun AttachmentTile(
    file: ChatAttachmentReference,
    visuals: ConversationAttachmentVisualSource?,
    localFile: File?,
    modifier: Modifier = Modifier,
    retryFocus: FocusRequester? = null,
) {
    val isVideo = file.isVideo
    val width = with(LocalDensity.current) { OkouControl.mediaTileWidth.roundToPx() }
    val picture = rememberAttachmentPicture(file, visuals, localFile, width)
    val state =
        when (picture.state) {
            is OkouPreviewState.Placeholder if picture.failed ->
                stringResource(MediaR.string.artifact_image_load_failed)
            OkouPreviewState.Loading -> stringResource(R.string.result_loading_preview)
            is OkouPreviewState.Placeholder -> stringResource(R.string.result_download_preview)
            is OkouPreviewState.Image ->
                if (picture.isAnimated) stringResource(MediaR.string.artifact_image_animated_state)
                else null
        }
    Box(
        modifier.semantics {
            contentDescription = file.filename
            if (state != null) stateDescription = state
        },
    ) {
        OkouResultTile(
            picture.state,
            if (picture.state is OkouPreviewState.Image)
                Modifier.testTag("chat_attachment_image_content")
            else Modifier,
            isVideo = isVideo,
        )
        if (picture.failed && visuals != null && retryFocus != null) {
            val inputMode = LocalInputModeManager.current
            val retry = stringResource(UiR.string.okou_retry)
            // Lies over the tile's own refresh glyph; the rest of the tile opens the viewer.
            IconButton(
                onClick = {
                    retryFocus.restoreFocusIfKeyboard(inputMode)
                    visuals.retryFailedVisual(file)
                },
                modifier =
                    Modifier.align(Alignment.Center).semantics { contentDescription = retry },
                enabled = LocalDestinationInteractive.current,
            ) {}
        }
        if (picture.isAnimated) AttachmentAnimatedBadge()
    }
}

@Composable
private fun BoxScope.AttachmentAnimatedBadge() {
    AnimatedImageBadge(
        modifier =
            Modifier.align(Alignment.BottomStart)
                .padding(OkouSpace.sm)
                .testTag("chat_attachment_animated_badge"),
    )
}

/** An uploaded picture filling [modifier]'s bounds, for the composer's own thumbnail frame. */
@Composable
internal fun ChatAttachmentImage(
    file: ChatAttachmentReference,
    visuals: ConversationAttachmentVisualSource?,
    localFile: File?,
    modifier: Modifier,
    describe: Boolean = true,
) {
    val isVideo = file.isVideo
    BoxWithConstraints(modifier) {
        val width = with(LocalDensity.current) { maxWidth.roundToPx() }.coerceAtLeast(1)
        val picture = rememberAttachmentPicture(file, visuals, localFile, width)
        val animatedState =
            if (picture.isAnimated && describe)
                stringResource(MediaR.string.artifact_image_animated_state)
            else null
        Box(
            Modifier.fillMaxSize()
                .then(
                    if (describe) {
                        Modifier.semantics {
                            contentDescription = file.filename
                            if (animatedState != null) stateDescription = animatedState
                        }
                    } else Modifier,
                ),
            contentAlignment = Alignment.Center,
        ) {
            when (val state = picture.state) {
                is OkouPreviewState.Image ->
                    Image(
                        state.painter,
                        null,
                        Modifier.matchParentSize().testTag("chat_attachment_image_content"),
                        contentScale = ContentScale.Fit,
                    )
                else ->
                    if (!isVideo)
                        Icon(
                            painterResource(UiR.drawable.okou_ic_image),
                            null,
                            Modifier.testTag("chat_attachment_image_placeholder"),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
            }
            if (isVideo) OkouPlayMark(Modifier.testTag("chat_attachment_video_play_badge"))
            if (picture.isAnimated) AttachmentAnimatedBadge()
        }
    }
}

private val ResultShape = RoundedCornerShape(OkouRadius.chat)
