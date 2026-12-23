package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.artifacts.AnimatedImageBadge
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageStatus
import ai.okou.android.artifacts.VideoPlayBadge
import ai.okou.android.artifacts.attachmentPreviewId
import ai.okou.android.artifacts.fileArtifactKind
import ai.okou.android.artifacts.localVideoFrameRequest
import ai.okou.android.artifacts.rememberLocalAnimatedImage
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.restoreFocusIfKeyboard
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import java.io.File

private const val AttachmentImageAspectRatio = 4f / 3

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

private fun ChatAttachmentReference.artifactKind(): ArtifactKind =
    fileArtifactKind(contentType, filename)

private fun ChatAttachmentReference.resolvedType(): String =
    resolveAttachmentContentType(contentType, filename)

@Composable
internal fun ChatMessageAttachments(
    messageId: String,
    attachments: List<HistoryBlock>,
    actions: ChatArtifactActions?,
    localFiles: Map<String, File>,
) {
    val (visuals, files) =
        attachments
            .mapIndexedNotNull { index, block ->
                block.displayAttachment?.let { IndexedValue(index, it) }
            }
            .partition { (_, file) ->
                val kind = file.artifactKind()
                kind == ArtifactKind.Image || kind == ArtifactKind.Video
            }
    val openPreview = actions?.openPreview
    fun ChatAttachmentReference.previewId(index: Int) =
        attachmentPreviewId(annotated = attachments[index].annotatedFileId != null)

    fun openAttachment(index: Int, selected: ChatAttachmentReference, key: String) {
        if (actions == null) return
        if (openPreview != null) {
            val ordered = visuals + files
            val start = ordered.indexOfFirst { it.index == index }
            val tappedKind = ordered[start].value.artifactKind()
            openPreview(
                ArtifactPreviewVisit(
                    actions.threadId,
                    ordered.map { (position, file) ->
                        val id = file.previewId(position)
                        val kind = file.artifactKind()
                        ArtifactPreviewEntry(
                            id,
                            file.filename,
                            localFile =
                                localFiles[file.id].takeIf {
                                    kind == ArtifactKind.Image ||
                                        kind == ArtifactKind.Video ||
                                        kind == ArtifactKind.Audio ||
                                        kind == ArtifactKind.Pdf
                                },
                            item = ArtifactItem(id, file.filename, kind, null),
                        )
                    },
                    start,
                    autoPlayInitial = tappedKind == ArtifactKind.Video,
                    scopeTitleRes = R.string.artifact_scope_message_attachments,
                ),
                key,
            )
        } else actions.open(selected.previewId(index), key)
    }
    val shape = RoundedCornerShape(8.dp)
    val colors = MaterialTheme.colorScheme

    @Composable
    fun Visual(item: IndexedValue<ChatAttachmentReference>, modifier: Modifier) {
        val (index, visual) = item
        key(actions?.threadId, visual.id) {
            ChatAttachmentImage(
                visual,
                actions?.images,
                actions?.threadId.orEmpty(),
                localFiles[visual.id],
                modifier,
                annotated = attachments[index].annotatedFileId != null,
            ) { retry ->
                Modifier.attachmentAction(messageId, index, visual, actions, shape, retry) {
                    openAttachment(index, visual, it)
                }
            }
        }
    }

    Column(
        Modifier.fillMaxWidth().testTag("chat-message-attachments"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (visuals.size == 1) {
            Visual(
                visuals.single(),
                Modifier.align(Alignment.CenterHorizontally)
                    .widthIn(max = 180.dp * AttachmentImageAspectRatio)
                    .fillMaxWidth()
                    .aspectRatio(AttachmentImageAspectRatio),
            )
        } else {
            visuals.chunked(2).forEach { row ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    row.forEach { item ->
                        Visual(
                            item,
                            Modifier.weight(1f)
                                .heightIn(max = 160.dp)
                                .aspectRatio(AttachmentImageAspectRatio),
                        )
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        files.forEach { (index, file) ->
            val resolvedType = file.resolvedType()
            Row(
                Modifier.fillMaxWidth()
                    .clip(shape)
                    .background(colors.surface)
                    .border(1.dp, colors.outlineVariant, shape)
                    .attachmentAction(messageId, index, file, actions, shape) {
                        openAttachment(index, file, it)
                    }
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painterResource(attachmentIcon(resolvedType, file.filename)),
                    null,
                    Modifier.size(20.dp),
                    tint = colors.onSurfaceVariant,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        file.filename,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        attachmentSummary(resolvedType, file.size, file.filename),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        for (block in attachments) {
            if (!block.runOnly) continue
            Column(
                Modifier.fillMaxWidth()
                    .semantics(mergeDescendants = true) {}
                    .background(colors.surface, shape)
                    .border(1.dp, colors.outlineVariant, shape)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    checkNotNull(block.attachment).filename,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    stringResource(R.string.gmail_run_attachment_scope),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun Modifier.attachmentAction(
    messageId: String,
    index: Int,
    attachment: ChatAttachmentReference,
    actions: ChatArtifactActions?,
    shape: Shape,
    retry: (() -> Unit)? = null,
    open: (String) -> Unit,
): Modifier {
    if (actions == null) return this
    val inputMode = LocalInputModeManager.current
    val key = attachment.attachmentFocusKey(messageId, index)
    val focus = remember { FocusRequester() }
    val interactive = LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    val resumed = rememberDestinationResumed()
    val restoration =
        if (
            interactive &&
                resumed &&
                attachment.matchesAttachmentFocus(actions.restoreKey, messageId, index)
        )
            Modifier.focusRequester(focus).onGloballyPositioned {
                if (latestInteractive && focus.restoreFocusIfKeyboard(inputMode)) actions.restored()
            }
        else Modifier
    return focusProperties { if (!interactive) canFocus = false }
        .then(restoration)
        .clickable(
            interactionSource = null,
            indication = ripple(focusRingShape = shape),
            role = Role.Button,
            onClickLabel = if (retry != null) stringResource(UiR.string.okou_retry) else null,
        ) {
            if (!latestInteractive) return@clickable
            if (retry != null) retry() else open(key)
        }
}

@Composable
internal fun ChatAttachmentImage(
    file: ChatAttachmentReference,
    images: InlineArtifactImages?,
    threadId: String,
    localFile: File?,
    modifier: Modifier,
    describe: Boolean = true,
    annotated: Boolean = false,
    interaction: @Composable ((() -> Unit)?) -> Modifier = { Modifier },
) {
    val isVideo = file.artifactKind() == ArtifactKind.Video
    val shape = RoundedCornerShape(8.dp)
    val colors = MaterialTheme.colorScheme
    var localFailed by remember(localFile) { mutableStateOf(false) }
    BoxWithConstraints(modifier) {
        val hasLocal = localFile != null && !localFailed
        val request =
            if (images == null) null
            else {
                val width = with(LocalDensity.current) { maxWidth.roundToPx() }.coerceAtLeast(1)
                val source = remember(file, annotated) { file.attachmentPreviewId(annotated) }
                remember(threadId, source, width) { InlineImageRequest(threadId, source, width) }
            }
        val remoteState = request?.let { images?.visibleImageState(it, fetch = !hasLocal) }
        val unavailable = remoteState?.status == InlineImageStatus.Unavailable
        val image = remoteState?.bitmap?.takeUnless { unavailable }
        val showLocal = !unavailable && image == null && hasLocal
        val retry: (() -> Unit)? =
            if (
                annotated &&
                    images != null &&
                    request != null &&
                    (unavailable || remoteState?.status == InlineImageStatus.MissingThumbnail)
            ) {
                { images.retry(request) }
            } else null
        val localAnimated = rememberLocalAnimatedImage(localFile.takeIf { showLocal && !isVideo })
        val isAnimated =
            when {
                isVideo -> false
                image != null -> remoteState.isAnimated
                showLocal -> localAnimated
                else -> false
            }
        val imageState =
            when {
                retry != null -> stringResource(MediaR.string.artifact_image_load_failed)
                isAnimated && describe ->
                    stringResource(MediaR.string.artifact_image_animated_state)
                else -> null
            }
        Box(
            Modifier.fillMaxSize()
                .clip(shape)
                .then(
                    if (isVideo)
                        Modifier.background(colors.surface)
                            .border(1.dp, colors.outlineVariant, shape)
                    else Modifier,
                )
                .then(interaction(retry))
                .then(
                    if (describe) {
                        Modifier.semantics {
                            contentDescription = file.filename
                            if (imageState != null) stateDescription = imageState
                        }
                    } else Modifier,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (image != null) {
                Image(
                    remember(image) { image.asImageBitmap() },
                    null,
                    Modifier.matchParentSize().testTag("chat_attachment_image_content"),
                    contentScale = ContentScale.Fit,
                )
                if (isVideo) {
                    VideoPlayBadge(modifier = Modifier.testTag("chat_attachment_video_play_badge"))
                } else if (isAnimated) {
                    AnimatedImageBadge(
                        modifier =
                            Modifier.align(Alignment.BottomStart)
                                .padding(8.dp)
                                .testTag("chat_attachment_animated_badge"),
                    )
                }
            } else if (showLocal) {
                val context = LocalContext.current
                val model =
                    if (isVideo)
                        remember(context, localFile) { localVideoFrameRequest(context, localFile) }
                    else localFile
                AsyncImage(
                    model,
                    null,
                    Modifier.matchParentSize().testTag("chat_attachment_local_image"),
                    contentScale = ContentScale.Fit,
                    onError = { localFailed = true },
                )
                if (isVideo) {
                    VideoPlayBadge(modifier = Modifier.testTag("chat_attachment_video_play_badge"))
                } else if (isAnimated) {
                    AnimatedImageBadge(
                        modifier =
                            Modifier.align(Alignment.BottomStart)
                                .padding(8.dp)
                                .testTag("chat_attachment_animated_badge"),
                    )
                }
            } else if (retry != null) {
                Icon(painterResource(R.drawable.ic_refresh), null, tint = colors.onSurfaceVariant)
            } else if (isVideo) {
                VideoPlayBadge(modifier = Modifier.testTag("chat_attachment_video_play_badge"))
            } else {
                Icon(
                    painterResource(UiR.drawable.okou_ic_image),
                    null,
                    Modifier.testTag("chat_attachment_image_placeholder"),
                    tint = colors.onSurfaceVariant,
                )
            }
        }
    }
}
