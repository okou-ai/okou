package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.artifacts.AnimatedImageBadge
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.InlineImageGrant
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageState
import ai.okou.android.artifacts.InlineImageStatus
import ai.okou.android.artifacts.fileArtifactKind
import ai.okou.android.artifacts.parseMessageArtifact
import ai.okou.android.artifacts.parsePreviewTarget
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.okouFloatingContainer
import ai.okou.android.designsystem.components.content.OkouPictureLoading
import ai.okou.android.designsystem.components.content.OkouPlayMark
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberReducedMotion
import ai.okou.android.restoreFocusIfKeyboard
import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

// iOS `OkouResultTile`: one fixed 200 × 180 frame at the chat card corner with a hairline, the
// whole picture fitted on the neutral hover ground.
private val imageCorner = OkouRadius.chat
private val imagePressRipple = ripple(enableHoverIndication = false, enableFocusIndication = false)

/** Observe cached changes, including revocation, even when this destination cannot start reads. */
@Composable
fun InlineArtifactImages.visibleImageState(
    request: InlineImageRequest,
    fetch: Boolean = true,
): InlineImageState? {
    val resumed = rememberDestinationResumed()
    return remember(this, request, resumed, fetch) {
            if (resumed && fetch) observe(request) else observeCached(request)
        }
        .collectAsStateWithLifecycle(initialValue = get(request))
        .value
}

class InlineImageFocus(
    val isHighlighted: () -> Boolean,
    val modifier: @Composable (FocusRequester) -> Modifier,
)

@Composable
fun ReplyInlineImage(
    image: MarkdownInsert.Image,
    focusKey: String?,
    artifacts: ChatArtifactActions,
    links: ConversationLinkActions?,
    focus: InlineImageFocus?,
) {
    key(image.ordinal, image.source) {
        InlineMediaTile(
            image.description,
            image.source,
            image.outerLink,
            focusKey,
            artifacts,
            links,
            focus,
        )
    }
}

internal data class InlineGalleryPage(
    val visible: Boolean,
    val selected: Boolean,
    val imageRatio: Float?,
    val placeholder: Bitmap?,
    val layout: MarkdownImageLayout = MarkdownImageLayout.Gallery,
    val mixed: Boolean = false,
)

@Composable
internal fun InlineMediaTile(
    alt: String,
    source: String?,
    outerLink: String?,
    focusKey: String?,
    artifacts: ChatArtifactActions,
    links: ConversationLinkActions?,
    focusDecoration: InlineImageFocus? = null,
    page: InlineGalleryPage? = null,
) {
    val gallery = page != null
    val mixed = page?.mixed == true
    val selected = page?.selected != false
    val imageRatio = page?.imageRatio
    val placeholder = page?.placeholder
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(imageCorner)
    val density = LocalDensity.current
    BoxWithConstraints(
        (if (gallery) Modifier else Modifier.widthIn(max = OkouControl.mediaTileWidth))
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .then(if (gallery) Modifier else Modifier.aspectRatio(10f / 9))
            .conversationFrame(),
    ) {
        val frameWidth = maxWidth
        val width = with(density) { frameWidth.roundToPx().coerceIn(1, 2048) }
        val reader = checkNotNull(artifacts.images)
        val state = source?.let {
            val request =
                remember(artifacts.threadId, source, width, gallery, imageRatio) {
                    if (gallery && imageRatio != null && imageRatio < 640f / 2048) {
                        val height = InlineImageRequest.PAGE_HEIGHT
                        val pageWidth = (height * imageRatio).toInt().coerceIn(1, minOf(width, 640))
                        InlineImageRequest(artifacts.threadId, source, pageWidth, height)
                    } else {
                        InlineImageRequest(
                            artifacts.threadId,
                            source,
                            width,
                            height = if (gallery) 2048 else null,
                        )
                    }
                }
            // Adjacent pages are outside the horizontal viewport. The pager
            // owns visibility so a swipe can reuse the same frame subscription.
            var tileVisible by remember { mutableStateOf(false) }
            val visible = page?.visible ?: tileVisible
            val result = if (visible) reader.visibleImageState(request) else reader.get(request)
            val visibility =
                if (gallery) Modifier
                else Modifier.onVisibilityChanged(minFractionVisible = 0.01f) { tileVisible = it }
            VisibleImage(result, visible, visibility)
        }
        val status =
            if (source == null) InlineImageStatus.Unavailable
            else state?.result?.status ?: InlineImageStatus.Loading
        val grant = state?.result?.grant
        val bitmap =
            state?.result?.bitmap ?: placeholder?.takeIf { status == InlineImageStatus.Loading }
        val isVideo = grant?.isVideo == true || (source != null && isKnownInlineVideoSource(source))
        val isAnimated = state?.result?.isAnimated == true && !isVideo
        val reducedMotion = rememberReducedMotion()
        val targetOpacity = if (bitmap != null) 1f else 0f
        val shouldAnimate =
            placeholder == null &&
                !reducedMotion &&
                state?.visible == true &&
                state.result?.newlyLoaded == true
        val animatedOpacity =
            animateFloatAsState(
                targetOpacity,
                animationSpec = if (shouldAnimate) OkouMotion.press() else snap(),
                label = "Inline image opacity",
            )
        val description = inlineMediaDescription(alt, source, grant)
        val outerArtifact = outerLink?.let { parseMessageArtifact(it)?.previewLink }
        val outer = outerLink?.let(::conversationLink)?.takeIf { links?.canOpen(it) == true }
        val openGalleryItem = artifacts.openGalleryItem
        val action: (() -> Unit)? =
            when {
                !selected || grant == null || focusKey == null -> null
                outerArtifact != null -> {
                    { artifacts.open(outerArtifact, focusKey) }
                }
                outer != null && links != null -> {
                    { links.open(outer, focusKey) }
                }
                !artifacts.canOpenInlineMedia -> null
                gallery && openGalleryItem != null -> {
                    { openGalleryItem(grant.previewId, focusKey, isVideo) }
                }
                isVideo -> {
                    {
                        (artifacts.openInlineVideo ?: artifacts.openInlineImage ?: artifacts.open)(
                            grant.previewId,
                            focusKey,
                        )
                    }
                }
                else -> {
                    { (artifacts.openInlineImage ?: artifacts.open)(grant.previewId, focusKey) }
                }
            }
        val opensLink = outerArtifact != null || (outer != null && links != null)
        val externalBadge =
            outerArtifact == null &&
                (outer is ConversationLink.Web || outer is ConversationLink.Mail) &&
                links != null &&
                action != null
        val statusLabel =
            when (status) {
                InlineImageStatus.Loading ->
                    stringResource(
                        if (isVideo) MediaR.string.inline_video_loading
                        else MediaR.string.artifact_image_loading,
                    )
                InlineImageStatus.Ready -> null
                InlineImageStatus.MissingThumbnail ->
                    if (isVideo) null else stringResource(R.string.inline_image_no_thumbnail)
                InlineImageStatus.Unavailable ->
                    stringResource(
                        if (isVideo) MediaR.string.inline_video_unavailable
                        else MediaR.string.artifact_image_unavailable,
                    )
            }
        val animatedStateDescription =
            if (isAnimated && bitmap != null && status == InlineImageStatus.Ready) {
                stringResource(MediaR.string.artifact_image_animated_state)
            } else null
        val tileStateDescription = statusLabel ?: animatedStateDescription
        val actionLabel =
            when {
                opensLink -> stringResource(R.string.inline_image_open_link)
                isVideo -> stringResource(MediaR.string.artifact_play)
                else -> stringResource(R.string.inline_image_view_original)
            }
        val showFallbackAction = status == InlineImageStatus.MissingThumbnail && action != null
        val playableVideo = isVideo && !opensLink && action != null
        // iOS draws no words in a picture's place: TalkBack reads the state set on the frame.
        val kindGlyph = if (isVideo) UiR.drawable.okou_ic_video else UiR.drawable.okou_ic_image
        val focus = remember { FocusRequester() }
        val inputMode = LocalInputModeManager.current
        val keyboardMode = inputMode.inputMode == InputMode.Keyboard
        var focused by remember { mutableStateOf(false) }
        val restore =
            selected &&
                focusKey != null &&
                (artifacts.restoreKey == focusKey || links?.restoreKey == focusKey)
        val restored = if (artifacts.restoreKey == focusKey) artifacts.restored else links?.restored
        var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
        // The placeholder and clickable image use different focus nodes.
        val keepFocus = remember(action != null) { focusDecoration != null && focused }
        LaunchedWhenInteractive(action != null) {
            if (keepFocus) focus.restoreFocusIfKeyboard(inputMode)
        }
        LaunchedWhileInteractive(restore, action != null, status) {
            if (!restore) return@LaunchedWhileInteractive
            if (action != null) {
                snapshotFlow { coordinates?.takeIf { it.isAttached } }.filterNotNull().first()
                if (focus.restoreFocusIfKeyboard(inputMode)) restored?.invoke()
            } else if (status != InlineImageStatus.Loading) {
                artifacts.restoreReply()
            }
        }
        val focusOutline =
            focusDecoration?.isHighlighted?.invoke() == true || (focused && keyboardMode)
        val interactive = LocalDestinationInteractive.current
        val latestInteractive by rememberUpdatedState(interactive)
        val visibility = state?.visibility ?: Modifier
        val activation =
            if (action != null)
                Modifier.clickable(
                    interactionSource = null,
                    indication = imagePressRipple,
                    role = if (opensLink) null else Role.Button,
                    onClickLabel =
                        actionLabel.takeIf { opensLink || showFallbackAction || isVideo },
                    onClick = { if (latestInteractive) action() },
                )
            else if (focusDecoration != null) Modifier.focusable() else Modifier
        Box(
            Modifier.fillMaxSize()
                .then(visibility)
                .then(
                    if (restore) Modifier.onGloballyPositioned { coordinates = it } else Modifier,
                )
                .then(focusDecoration?.modifier?.invoke(focus) ?: Modifier)
                .focusProperties { if (!interactive) canFocus = false }
                .focusRequester(focus)
                .onFocusChanged { focused = it.isFocused }
                .drawBehind {
                    if (focusOutline) {
                        val outer = 3.dp.toPx()
                        drawRoundRect(
                            color = colors.onSurface,
                            topLeft = Offset(-outer, -outer),
                            size = Size(size.width + outer * 2, size.height + outer * 2),
                            cornerRadius = CornerRadius(imageCorner.toPx() + outer),
                            style = Stroke(2.dp.toPx()),
                        )
                    }
                }
                .clip(shape)
                .then(
                    when {
                        mixed -> Modifier.background(colors.surfaceVariant)
                        gallery && bitmap != null -> Modifier
                        else ->
                            Modifier.background(colors.surfaceContainerHigh)
                                .border(OkouSpace.hairline, colors.outlineVariant, shape)
                    },
                )
                .then(
                    if (selected)
                        Modifier.semantics {
                            contentDescription = description
                            if (tileStateDescription != null)
                                stateDescription = tileStateDescription
                        }
                    else Modifier,
                )
                .then(activation),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                val ratio = bitmap.width.toFloat() / bitmap.height
                val list = page?.layout == MarkdownImageLayout.List
                val fitToBitmap = page?.layout == MarkdownImageLayout.Gallery && !mixed
                val topCrop = fitToBitmap && !isVideo && ratio < MinimumGalleryRatio.toFloat()
                val image =
                    if (fitToBitmap)
                        Modifier.aspectRatio(ratio.coerceAtLeast(MinimumGalleryRatio.toFloat()))
                            .align(if (isVideo) Alignment.Center else Alignment.CenterStart)
                            .clip(shape)
                    else Modifier.fillMaxSize()
                Image(
                    remember(bitmap) { bitmap.asImageBitmap() },
                    contentDescription = null,
                    modifier =
                        image.graphicsLayer {
                            alpha = if (shouldAnimate) animatedOpacity.value else targetOpacity
                        },
                    contentScale = if (topCrop || list) ContentScale.Crop else ContentScale.Fit,
                    alignment = if (topCrop) Alignment.TopCenter else Alignment.Center,
                )
                if (playableVideo) {
                    OkouPlayMark(Modifier.testTag("inline_video_play_badge"))
                } else if (isAnimated) {
                    AnimatedImageBadge(
                        modifier =
                            Modifier.align(Alignment.BottomStart)
                                .padding(8.dp)
                                .graphicsLayer {
                                    alpha =
                                        if (shouldAnimate) animatedOpacity.value else targetOpacity
                                }
                                .testTag("inline_image_animated_badge"),
                    )
                }
            } else if (status == InlineImageStatus.Loading) {
                OkouPictureLoading(Modifier.testTag("inline_image_loading"), icon = kindGlyph)
            } else {
                Icon(
                    painterResource(kindGlyph),
                    null,
                    Modifier.size(OkouIconSize.mediaOverlay).testTag("inline_image_placeholder"),
                    tint = colors.onSurfaceVariant,
                )
            }
            if (externalBadge) {
                Box(
                    Modifier.align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(24.dp)
                        .okouFloatingContainer(),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_open_in_new),
                        null,
                        Modifier.size(16.dp),
                        tint = colors.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
internal fun inlineMediaDescription(
    alt: String,
    source: String?,
    grant: InlineImageGrant?,
): String = alt.ifBlank {
    grant?.filename
        ?: stringResource(
            if (source != null && isKnownInlineVideoSource(source)) MediaR.string.artifact_video
            else MediaR.string.artifact_image,
        )
}

internal fun isKnownInlineVideoSource(source: String): Boolean {
    if (parsePreviewTarget(source).isVideo) return true
    val filename = source.substringBefore('#').substringAfterLast('/')
    return fileArtifactKind("", filename) == ArtifactKind.Video
}

private data class VisibleImage(
    val result: InlineImageState?,
    val visible: Boolean,
    val visibility: Modifier,
)
