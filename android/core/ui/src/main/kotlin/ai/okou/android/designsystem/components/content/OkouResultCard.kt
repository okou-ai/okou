package ai.okou.android.designsystem.components.content

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.statusandfeedback.OkouEmptyStateDefaults
import ai.okou.android.designsystem.components.statusandfeedback.OkouEmptyStateMark
import ai.okou.android.designsystem.components.statusandfeedback.okouShimmer
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * What a result's picture area shows (iOS `OkouPreviewState`): the neutral ground under the shimmer
 * while the picture loads, the picture, or a placeholder for the missing preview.
 */
sealed interface OkouPreviewState {
    data object Loading : OkouPreviewState

    data class Image(val painter: Painter) : OkouPreviewState

    data class Placeholder(
        @param:DrawableRes val icon: Int,
        val label: String? = null,
        @param:DrawableRes val illustration: Int? = null,
    ) : OkouPreviewState
}

/** How a result card's picture sits in its one 16:9 cover (iOS `OkouCoverShape`). */
enum class OkouCoverShape {
    /** A website: the top of the page filling the cover. */
    Page,

    /** A deck: the first slide whole, a 4:3 slide centred on the neutral ground. */
    Slide,

    /** A document: the top of the first page filling the cover. */
    Document,
}

/**
 * iOS `OkouResultCard`, the web's `SitePreviewCard`: the transcript card heading (`ChatCardHeader`:
 * the kind's glyph, the title on one line, one detail line such as "Slides · PPTX · 2.3 MB") over
 * one 16:9 cover, at most 400 dp wide. Without a cover the heading is the whole card. Both heights
 * depend only on the text size, so the transcript never moves when the picture arrives.
 */
@Composable
fun OkouResultCard(
    title: String,
    detail: String,
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    cover: OkouPreviewState? = null,
    shape: OkouCoverShape = OkouCoverShape.Page,
    loadingLabel: String? = null,
    onClick: (() -> Unit)? = null,
) {
    ChatCardSurface(modifier.widthIn(max = OkouControl.resultWidth), onClick = onClick) {
        Column {
            ChatCardHeader(
                title,
                icon,
                Modifier.padding(ChatCardDefaults.contentPadding),
                titleMaxLines = 1,
            ) {
                Text(detail, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (cover != null) {
                val okou = LocalOkouColors.current
                Box(
                    Modifier.fillMaxWidth()
                        .aspectRatio(OkouControl.coverAspect)
                        .background(okou.fillHover)
                        .clipToBounds(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    CoverContent(cover, shape, loadingLabel)
                    Box(
                        Modifier.fillMaxWidth()
                            .height(OkouSpace.hairline)
                            .background(okou.tokens.border),
                    )
                }
            }
        }
    }
}

@Composable
private fun CoverContent(state: OkouPreviewState, shape: OkouCoverShape, loadingLabel: String?) {
    when (state) {
        OkouPreviewState.Loading -> OkouPictureLoading(label = loadingLabel)
        is OkouPreviewState.Image ->
            Image(
                state.painter,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale =
                    if (shape == OkouCoverShape.Slide) ContentScale.Fit else ContentScale.Crop,
                alignment =
                    if (shape == OkouCoverShape.Slide) Alignment.Center else Alignment.TopCenter,
            )
        is OkouPreviewState.Placeholder -> OkouPicturePlaceholder(state)
    }
}

/** The label gets its space first at large text sizes. Only the decorative picture shrinks. */
@Composable
fun OkouPicturePlaceholder(
    state: OkouPreviewState.Placeholder,
    modifier: Modifier = Modifier,
    illustrationWidth: Dp = 96.dp,
) {
    Column(
        modifier.fillMaxSize().padding(OkouSpace.sm),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.weight(1f, fill = false)) {
            if (state.illustration != null) {
                Image(
                    painterResource(state.illustration),
                    contentDescription = null,
                    modifier = Modifier.size(illustrationWidth, illustrationWidth * 2 / 3),
                )
            } else {
                OkouEmptyStateMark(state.icon)
            }
        }
        if (state.label != null) {
            Text(
                state.label,
                style =
                    if (state.illustration == null) MaterialTheme.typography.bodySmall
                    else OkouEmptyStateDefaults.descriptionStyle,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * iOS `OkouPictureLoading`: a picture's place while it loads, as media apps draw it — the neutral
 * ground with the skeleton's slanted light crossing it, and nothing that guesses at the picture; a
 * tile adds a faint glyph of its kind. [label] names it for accessibility services.
 */
@Composable
fun OkouPictureLoading(
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int? = null,
    label: String? = null,
) {
    val okou = LocalOkouColors.current
    Box(
        modifier.fillMaxSize().clearAndSetSemantics {
            if (label != null) contentDescription = label
        },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.fillMaxSize().background(okou.fillHover).okouShimmer(okou.tokens.background))
        if (icon != null) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.mediaOverlay).alpha(PictureLoadingDim),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * iOS `OkouResultTile`, the web's Markdown image: one fixed 200 × 180 dp frame with the whole
 * picture fitted inside on the neutral ground, nothing cropped, so a run of them stays even. The
 * chat card corner. A video's frame carries the play mark.
 */
@Composable
fun OkouResultTile(
    state: OkouPreviewState,
    modifier: Modifier = Modifier,
    isVideo: Boolean = false,
    loadingLabel: String? = null,
    isStacked: Boolean = false,
) {
    val okou = LocalOkouColors.current
    val outline = RoundedCornerShape(OkouRadius.chat)
    Box(
        modifier
            .size(OkouControl.mediaTileWidth, OkouControl.cardMediaHeight)
            .clip(outline)
            .background(okou.cardFill),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            OkouPreviewState.Loading ->
                OkouPictureLoading(
                    icon = if (isVideo) R.drawable.okou_ic_video else R.drawable.okou_ic_image,
                    label = loadingLabel,
                )
            is OkouPreviewState.Image ->
                Image(
                    state.painter,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                )
            is OkouPreviewState.Placeholder ->
                OkouPicturePlaceholder(
                    state,
                    if (isStacked && state.label != null)
                        Modifier.padding(bottom = imageStackBadgeHeight())
                    else Modifier,
                )
        }
        if (isVideo && state is OkouPreviewState.Image) OkouPlayMark()
    }
}

/**
 * The play mark on a video's frame: Lucide `circle-play` in the media foreground over a 55 % scrim
 * circle, drawn from the glyph's 24-unit geometry (circle r 10, triangle 10,8 16,12 10,16).
 */
@Composable
fun OkouPlayMark(modifier: Modifier = Modifier, diameter: Dp = OkouIconSize.mediaOverlay) {
    val okou = LocalOkouColors.current
    Canvas(
        modifier
            .size(diameter)
            .background(okou.mediaScrim.copy(alpha = PlayMarkScrim), CircleShape),
    ) {
        val unit = size.minDimension / 24f
        val stroke = Stroke(width = 2f * unit, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawCircle(
            okou.mediaForeground,
            radius = 10f * unit,
            center = Offset(12f * unit, 12f * unit),
            style = stroke,
        )
        val triangle =
            Path().apply {
                moveTo(10f * unit, 8f * unit)
                lineTo(16f * unit, 12f * unit)
                lineTo(10f * unit, 16f * unit)
                close()
            }
        drawPath(triangle, okou.mediaForeground, style = stroke)
    }
}

private const val PictureLoadingDim = 0.7f
private const val PlayMarkScrim = 0.55f
