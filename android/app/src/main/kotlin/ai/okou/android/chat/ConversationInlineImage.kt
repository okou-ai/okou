package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouMotion
import ai.okou.android.R
import ai.okou.android.artifacts.AnimatedImageBadge
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.InlineImageGrant
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageState
import ai.okou.android.artifacts.InlineImageStatus
import ai.okou.android.artifacts.VideoPlayBadge
import ai.okou.android.artifacts.fileArtifactKind
import ai.okou.android.artifacts.parseMessageArtifact
import ai.okou.android.artifacts.parsePreviewTarget
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberReducedMotion
import ai.okou.android.restoreFocusIfKeyboard
import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

private val imageCorner = 12.dp

@Composable
internal fun InlineArtifactImages.visibleImageState(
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

@Composable
internal fun ConversationInlineImage(
    alt: String,
    source: String?,
    outerLink: String?,
    focusKey: String?,
    artifacts: ChatArtifactActions,
    links: ConversationLinkActions?,
    find: ConversationFindHighlight?,
    gallery: Boolean = false,
    placeholder: Bitmap? = null,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(imageCorner)
    val density = LocalDensity.current
    BoxWithConstraints(
        Modifier.widthIn(max = if (gallery) 480.dp else 240.dp)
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
                remember(artifacts.threadId, source, width, gallery) {
                    InlineImageRequest(
                        artifacts.threadId,
                        source,
                        width,
                        height = if (gallery) width else null,
                    )
                }
            var visible by remember { mutableStateOf(false) }
            val result = if (visible) reader.visibleImageState(request) else reader.get(request)
            VisibleImage(
                result,
                visible,
                Modifier.onVisibilityChanged(minFractionVisible = 0.01f) { visible = it },
            )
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
        val animatedOpacity by
            animateFloatAsState(
                targetOpacity,
                animationSpec =
                    if (shouldAnimate) tween(OkouMotion.Short3, easing = OkouMotion.Enter)
                    else snap(),
                label = "Inline image opacity",
            )
        val imageOpacity = if (shouldAnimate) animatedOpacity else targetOpacity
        val description = inlineMediaDescription(alt, source, grant)
        val outerArtifact = outerLink?.let { parseMessageArtifact(it)?.previewLink }
        val outer = outerLink?.let(::conversationLink)?.takeIf { links?.canOpen(it) == true }
        val action: (() -> Unit)? =
            when {
                grant == null || focusKey == null -> null
                outerArtifact != null -> {
                    { artifacts.open(outerArtifact, focusKey) }
                }
                outer != null && links != null -> {
                    { links.open(outer, focusKey) }
                }
                !artifacts.canOpenInlineMedia -> null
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
        val focus = remember { FocusRequester() }
        val inputMode = LocalInputModeManager.current
        val keyboardMode = inputMode.inputMode == InputMode.Keyboard
        var focused by remember { mutableStateOf(false) }
        val restore =
            focusKey != null && (artifacts.restoreKey == focusKey || links?.restoreKey == focusKey)
        val restored = if (artifacts.restoreKey == focusKey) artifacts.restored else links?.restored
        var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
        // The placeholder and clickable image use different focus nodes.
        val keepFindFocus = remember(action != null) { find != null && focused }
        LaunchedWhenInteractive(action != null) {
            if (keepFindFocus) focus.restoreFocusIfKeyboard(inputMode)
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
        val focusOutline = find?.target?.highlighted == true || (focused && keyboardMode)
        val interactive = LocalDestinationInteractive.current
        val latestInteractive by rememberUpdatedState(interactive)
        val visibility = state?.visibility ?: Modifier
        val activation =
            if (action != null)
                Modifier.clickable(
                    interactionSource = null,
                    indication = ChatPressRipple,
                    role = if (opensLink) null else Role.Button,
                    onClickLabel =
                        actionLabel.takeIf { opensLink || showFallbackAction || isVideo },
                    onClick = { if (latestInteractive) action() },
                )
            else if (find != null) Modifier.focusable() else Modifier
        Box(
            Modifier.fillMaxSize()
                .then(visibility)
                .then(
                    if (restore) Modifier.onGloballyPositioned { coordinates = it } else Modifier,
                )
                .revealFindHit(find, focus)
                .then(if (find != null) Modifier.testTag("conversation_find_hit") else Modifier)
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
                .background(colors.surfaceContainerHigh)
                .border(1.dp, colors.outlineVariant, shape)
                .semantics {
                    contentDescription = description
                    if (tileStateDescription != null) stateDescription = tileStateDescription
                }
                .then(activation),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(
                    remember(bitmap) { bitmap.asImageBitmap() },
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize().graphicsLayer { alpha = imageOpacity },
                    contentScale = ContentScale.Fit,
                )
                if (playableVideo) {
                    VideoPlayBadge(modifier = Modifier.testTag("inline_video_play_badge"))
                } else if (isAnimated) {
                    AnimatedImageBadge(
                        modifier =
                            Modifier.align(Alignment.BottomStart)
                                .padding(8.dp)
                                .graphicsLayer { alpha = imageOpacity }
                                .testTag("inline_image_animated_badge"),
                    )
                }
            } else {
                val base = with(density) { 16.sp.toDp() }
                val narrow = frameWidth - 24.dp < base * 10
                val hideDescription = frameWidth - (if (narrow) 16.dp else 24.dp) < base * 6
                Column(
                    Modifier.padding(if (narrow) 8.dp else 12.dp).clearAndSetSemantics {},
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (playableVideo && showFallbackAction) {
                        VideoPlayBadge(
                            modifier = Modifier.testTag("inline_video_play_badge"),
                            size = if (narrow) 36.dp else 44.dp,
                            iconSize = if (narrow) 20.dp else 22.dp,
                        )
                    } else if (!narrow) {
                        Icon(
                            painterResource(
                                if (isVideo) MediaR.drawable.okou_ic_videocam
                                else UiR.drawable.okou_ic_image,
                            ),
                            null,
                            Modifier.size(20.dp),
                            tint = colors.onSurfaceVariant,
                        )
                    }
                    if (!hideDescription)
                        Text(
                            description,
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = if (narrow) 1 else 2,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    val visibleStatusLabel =
                        if (narrow && status == InlineImageStatus.Loading) {
                            stringResource(R.string.inline_image_loading_short)
                        } else statusLabel
                    if (visibleStatusLabel != null) InlineImageCaption(visibleStatusLabel)
                    if (showFallbackAction && (!playableVideo || !narrow)) {
                        InlineImageCaption(actionLabel, isAction = true)
                    }
                }
            }
            if (externalBadge) {
                Box(
                    Modifier.align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(24.dp)
                        .background(colors.surface, CircleShape),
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
            else ArtifactsR.string.artifact_image,
        )
}

private fun isKnownInlineVideoSource(source: String): Boolean {
    if (parsePreviewTarget(source).isVideo) return true
    val filename = source.substringBefore('#').substringAfterLast('/')
    return fileArtifactKind("", filename) == ArtifactKind.Video
}

private data class VisibleImage(
    val result: InlineImageState?,
    val visible: Boolean,
    val visibility: Modifier,
)

@Composable
private fun InlineImageCaption(label: String, isAction: Boolean = false) {
    Text(
        label,
        style = MaterialTheme.typography.bodySmall,
        color =
            if (isAction) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}
