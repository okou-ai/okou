package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageStatus
import ai.okou.android.artifacts.MessageArtifact
import ai.okou.android.artifacts.MessageArtifactCover
import ai.okou.android.artifacts.MessageCoverRequest
import ai.okou.android.artifacts.MessageCoverStatus
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.artifacts.parseMessageArtifact
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouCoverShape
import ai.okou.android.designsystem.components.content.OkouPreviewState
import ai.okou.android.designsystem.components.content.OkouResultCard
import ai.okou.android.designsystem.components.content.OkouResultTile
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.feature.artifacts.R
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.restoreFocusIfKeyboard
import android.graphics.Bitmap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The result a link names, known from the link as the message writes it. Its card takes its shape
 * from here and never from what loads later, so the row's height does not change.
 */
internal fun messageResult(link: String): MessageResult =
    when (val artifact = parseMessageArtifact(link)) {
        is MessageArtifact.HostedSite -> websiteMessageResult(artifact.url.host)
        is MessageArtifact.PublishedSite -> websiteMessageResult(artifact.url.host)
        is MessageArtifact.Reference -> fileResult(artifact.reference)
        is MessageArtifact.AuthenticatedFile ->
            fileResult(artifact.filenameWithExtension ?: artifact.defaultTitle)
        is MessageArtifact.PublishedFile ->
            fileResult(artifact.filename, artifact.contentType.orEmpty(), artifact.url.host)
        null -> fileResult(link.substringAfterLast('/'))
    }

/**
 * A result in the transcript, as iOS `MessageArtifactCard`: a picture or a video is the fixed tile;
 * a website, slides or a document is its heading over a 16:9 cover; anything else is the heading
 * alone. The whole of it opens the viewer, so it carries no chevron.
 */
@Composable
fun MessageArtifactCard(
    artifact: ReplyArtifact,
    turnKey: String,
    actions: ChatArtifactActions,
    imageKey: String? = null,
) {
    val gallery = actions.openInlineImage
    val focusKey =
        if (gallery != null && imageKey != null) imageKey else artifact.turnFocusKey(turnKey)
    val open = { (gallery ?: actions.open)(artifact.link, focusKey) }
    val written = remember(artifact.link) { messageResult(artifact.link) }
    val focus = Modifier.resultFocus(actions, focusKey)
    if (written.isPicture) PictureResult(artifact, written.kind, actions, focus, open)
    else CardResult(artifact, written, actions, focus, open)
}

@Composable
private fun CardResult(
    artifact: ReplyArtifact,
    written: MessageResult,
    actions: ChatArtifactActions,
    modifier: Modifier,
    open: () -> Unit,
) {
    val coverShape = written.kind.cover
    var visible by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val windowWidthPx = if (coverShape != null) LocalWindowInfo.current.containerSize.width else 0
    val coverWidth =
        if (coverShape == null) 0
        else
            remember(windowWidthPx, density) {
                with(density) {
                    val maxCardPx = OkouControl.resultWidth.roundToPx()
                    val availablePx =
                        if (windowWidthPx > 0)
                            windowWidthPx - (OkouControl.pageInset * 2).roundToPx()
                        else maxCardPx
                    MessageCoverRequest.coverWidthBucket(minOf(availablePx, maxCardPx))
                }
            }
    val coverHeight =
        if (coverShape == OkouCoverShape.Slide) (coverWidth * 9 / 16).coerceAtLeast(1) else null
    val request =
        remember(actions.threadId, artifact.link, coverShape, coverWidth, coverHeight) {
            MessageCoverRequest(
                actions.threadId,
                artifact.link,
                hasPicture = coverShape != null,
                maxWidth = coverWidth,
                maxHeight = coverHeight,
            )
        }
    val covers = actions.images?.covers
    val reading = rememberDestinationResumed() && visible
    val cover =
        remember(covers, request, reading) {
                when {
                    covers == null -> emptyFlow()
                    reading -> covers.observe(request)
                    else -> covers.observeCached(request)
                }
            }
            .collectAsStateWithLifecycle(initialValue = covers?.get(request))
            .value
    val title = artifact.displayTitle(cover)
    val result = written.resolved(cover)
    val interactive by rememberUpdatedState(LocalDestinationInteractive.current)
    val previewLabel = stringResource(R.string.result_preview, title)
    val retryLabel = stringResource(R.string.result_retry_preview)
    OkouResultCard(
        title = title,
        detail = result.detail(title, cover),
        icon = result.kind.icon,
        modifier =
            Modifier.onVisibilityChanged(minFractionVisible = 0.01f) { visible = it }
                .conversationFrame()
                .then(modifier)
                .semantics {
                    onClick(previewLabel, null)
                    if (cover?.status == MessageCoverStatus.Failed) {
                        customActions =
                            listOf(
                                CustomAccessibilityAction(retryLabel) {
                                    covers?.retry(request)
                                    true
                                },
                            )
                    }
                },
        cover =
            when {
                coverShape == null -> null
                cover?.bitmap != null -> rememberPicture(cover.bitmap)
                cover?.status == MessageCoverStatus.Loading -> OkouPreviewState.Loading
                cover?.status == MessageCoverStatus.Missing &&
                    coverShape == OkouCoverShape.Document ->
                    OkouPreviewState.Placeholder(
                        result.kind.icon,
                        stringResource(R.string.result_no_document_cover),
                        R.drawable.okou_document_placeholder,
                    )
                cover?.status == MessageCoverStatus.Denied ->
                    OkouPreviewState.Placeholder(UiR.drawable.okou_ic_lock)
                cover?.status == MessageCoverStatus.Failed ->
                    OkouPreviewState.Placeholder(
                        UiR.drawable.okou_ic_file_warning,
                        stringResource(MediaR.string.chat_attachment_preview_unavailable),
                    )
                else -> OkouPreviewState.Placeholder(result.kind.icon)
            },
        shape = coverShape ?: OkouCoverShape.Page,
        loadingLabel = stringResource(MediaR.string.result_loading_preview),
        onClick = {
            if (interactive) {
                // The detail line of a card whose picture failed says that a tap loads it.
                covers?.retry(request)
                open()
            }
        },
    )
}

/** The picture or video a link names, in the frame every picture of the transcript uses. */
@Composable
private fun PictureResult(
    artifact: ReplyArtifact,
    kind: MessageResult.Kind,
    actions: ChatArtifactActions,
    modifier: Modifier,
    open: () -> Unit,
) {
    val interactive by rememberUpdatedState(LocalDestinationInteractive.current)
    val label = stringResource(R.string.result_preview, artifact.displayTitle(null))
    var visible by remember { mutableStateOf(false) }
    Box(
        Modifier.onVisibilityChanged(minFractionVisible = 0.01f) { visible = it }
            .conversationFrame()
            .then(modifier)
            .resultClick(OkouRadius.chat) { if (interactive) open() }
            .semantics { contentDescription = label },
    ) {
        OkouResultTile(
            rememberPictureState(artifact.link, kind, actions, visible),
            isVideo = kind == MessageResult.Kind.Video,
            loadingLabel = stringResource(MediaR.string.result_loading_preview),
        )
    }
}

/** The tile state of the picture [link] names, read while it is [visible]. */
@Composable
internal fun rememberPictureState(
    link: String,
    kind: MessageResult.Kind,
    actions: ChatArtifactActions,
    visible: Boolean,
): OkouPreviewState {
    val images = actions.images ?: return OkouPreviewState.Placeholder(kind.icon)
    val width = with(LocalDensity.current) { OkouControl.mediaTileWidth.roundToPx() }
    val request =
        remember(actions.threadId, link, width) {
            InlineImageRequest(actions.threadId, inlineImageSource(link) ?: link, width)
        }
    val state = images.visibleImageState(request, fetch = visible)
    val bitmap = state?.bitmap
    return when {
        bitmap != null -> rememberPicture(bitmap)
        state == null || state.status == InlineImageStatus.Loading -> OkouPreviewState.Loading
        else ->
            OkouPreviewState.Placeholder(
                kind.icon,
                stringResource(MediaR.string.chat_attachment_preview_unavailable),
            )
    }
}

@Composable
private fun rememberPicture(bitmap: Bitmap): OkouPreviewState =
    remember(bitmap) { OkouPreviewState.Image(BitmapPainter(bitmap.asImageBitmap())) }

/** The kind the file turned out to have, when the link itself did not say. */
private fun MessageResult.resolved(cover: MessageArtifactCover?): MessageResult {
    val name = cover?.filename
    if (name == null || kind != MessageResult.Kind.File || format.isNotEmpty()) return this
    return fileResult(name, cover.contentType.orEmpty())
}

/** The detail line, or what stands between the reader and the result. */
@Composable
private fun MessageResult.detail(title: String, cover: MessageArtifactCover?): String =
    when (cover?.status) {
        MessageCoverStatus.Failed -> stringResource(R.string.result_load_preview)
        MessageCoverStatus.Unavailable ->
            "${kindDetail()} · ${stringResource(R.string.result_unavailable)}"
        MessageCoverStatus.Denied -> "${kindDetail()} · ${stringResource(R.string.result_denied)}"
        else -> detail(title, cover?.sizeBytes)
    }

@Composable private fun MessageResult.kindDetail(): String = copy(host = null).detail("")

/**
 * The message's own label. A bare link names the result by its address, where the file's own name
 * reads better.
 */
internal fun ReplyArtifact.displayTitle(cover: MessageArtifactCover?): String {
    val label = title.trim()
    val bare =
        label.isEmpty() ||
            label == ObjectReplacement ||
            label == defaultTitle ||
            label.toHttpUrlOrNull() != null
    return if (bare) cover?.filename ?: defaultTitle else label
}

private const val ObjectReplacement = "\uFFFC"

/**
 * Keeps a result out of keyboard focus while its page is behind another, and returns focus to it
 * after the viewer it opened closes.
 */
@Composable
internal fun Modifier.resultFocus(actions: ChatArtifactActions, focusKey: String): Modifier =
    resultFocus(actions, matched = actions.restoreKey == focusKey)

@Composable
internal fun Modifier.resultFocus(
    actions: ChatArtifactActions,
    matches: (String) -> Boolean,
): Modifier = resultFocus(actions, matched = actions.restoreKey?.let(matches) == true)

@Composable
private fun Modifier.resultFocus(actions: ChatArtifactActions, matched: Boolean): Modifier {
    val interactive = LocalDestinationInteractive.current
    if (!interactive) return focusProperties { canFocus = false }
    if (!matched || !rememberDestinationResumed()) return this
    val inputMode = LocalInputModeManager.current
    val latestInteractive by rememberUpdatedState(interactive)
    val focus = remember { FocusRequester() }
    return focusRequester(focus).onGloballyPositioned {
        if (latestInteractive && focus.restoreFocusIfKeyboard(inputMode)) actions.restored()
    }
}

/** The press, focus ring and click of a result that is not a Material card. */
internal fun Modifier.resultClick(corner: Dp, onClick: () -> Unit): Modifier {
    val shape = RoundedCornerShape(corner)
    return clip(shape)
        .clickable(
            interactionSource = null,
            indication = ripple(focusRingShape = shape),
            role = Role.Button,
            onClick = onClick,
        )
}
