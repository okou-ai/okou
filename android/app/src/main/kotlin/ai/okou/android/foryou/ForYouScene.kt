package ai.okou.android.foryou

import ai.okou.android.R
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.ceil

/**
 * What the page shares with its app bar: how far the direction input stands open, and the one
 * ground both are drawn on.
 *
 * Opening the input moves many things (the card shrinks to its heading, its directions and the deck
 * fade, the dock gives way to the input, the ground recedes). They all read [progress], so they
 * move as one, and closing runs the same way back.
 */
@Stable
internal class ForYouScene(direction: ForYouDirection?) {
    private val open = Animatable(if (direction == null) 0f else 1f)

    /** The direction last written, kept on screen while its input folds back into the dock. */
    var closing by mutableStateOf<ForYouDirection?>(null)
        private set

    /** 0 while the cards stand alone, 1 with the direction input open. */
    val progress: Float
        get() = open.value.coerceIn(0f, 1f)

    /** [progress] for one card: the card that follows a sent direction stands whole at once. */
    fun progressFor(cardId: String, direction: ForYouDirection?): Float =
        if ((direction ?: closing)?.cardId == cardId) progress else 0f

    internal suspend fun follow(direction: ForYouDirection?, reduced: Boolean) {
        if (direction != null) closing = direction
        val target = if (direction == null) 0f else 1f
        if (reduced) open.snapTo(target) else open.animateTo(target, forYouDockSpring())
        if (direction == null) closing = null
    }
}

@Composable
internal fun rememberForYouScene(state: State<ForYouState>?): ForYouScene {
    val direction by
        remember(state) {
            derivedStateOf {
                state?.value?.let { now ->
                    now.direction?.takeIf { it.cardId == now.current?.id }
                }
            }
        }
    val reduced = rememberReducedMotion()
    val scene = remember { ForYouScene(direction) }
    LaunchedEffect(scene, direction, reduced) { scene.follow(direction, reduced) }
    return scene
}

/** The header's second line, a step behind the title, as iOS `ForYouHeader`. */
@Composable
internal fun ForYouSubtitle() {
    Text(
        stringResource(R.string.for_you_subtitle),
        Modifier.padding(top = OkouSpace.two),
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
        style = MaterialTheme.typography.bodySmall,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * The page's single ground behind both its clear app bar and its body, as iOS `ForYouCover`: the
 * grouped ground the white card stands on, warmed at the top by a wash of the brand's subtle amber
 * that fades out down the page, with the brand's line texture round its four corners. While a
 * direction is written the ground recedes under the page's canvas, so the composer and keyboard
 * read plain.
 */
@Composable
internal fun Modifier.forYouGround(scene: ForYouScene): Modifier {
    val okou = LocalOkouColors.current
    val ground = okou.groupedBackground
    val warmth = okou.tokens.brandSubtle
    val canvas = MaterialTheme.colorScheme.background
    val texture = painterResource(ConversationR.drawable.okou_thinking_texture)
    val ink = remember(okou.primaryAction) { ColorFilter.tint(okou.primaryAction) }
    val inkAlpha = if (okou.dark) NightInk else DayInk
    val brushCache = remember(texture) { CornerBrushCache() }
    return drawWithCache {
        if (size.minDimension <= 0f) return@drawWithCache onDrawBehind {}
        val wash =
            Brush.verticalGradient(
                0f to warmth.copy(alpha = 0.55f),
                0.42f to warmth.copy(alpha = 0.25f),
                1f to warmth.copy(alpha = 0f),
                startY = 0f,
                endY = size.height,
            )
        val side = size.width * BrushShare
        val cornerBrush = brushCache.obtain(side, texture, this, layoutDirection)
        // Its own layer: the marks are masked once, and only the veil over them moves.
        val marks =
            obtainGraphicsLayer().apply {
                compositingStrategy = CompositingStrategy.Offscreen
                alpha = inkAlpha
                record { cornerMarks(size, cornerBrush, ink) }
            }
        onDrawBehind {
            drawRect(ground)
            drawRect(wash)
            drawLayer(marks)
            val veil = Veil * scene.progress
            if (veil > 0f) drawRect(canvas.copy(alpha = veil))
        }
    }
}

/**
 * Caches one radially faded untinted corner brush by its pixel width so all four rotated corners
 * (and vertical-only resizes) reuse a single vector rasterization without nested `saveLayer`s.
 */
private class CornerBrushCache {
    private var sidePx: Int = 0
    private var bitmap: ImageBitmap? = null

    fun obtain(
        side: Float,
        texture: Painter,
        density: Density,
        layoutDirection: LayoutDirection,
    ): ImageBitmap {
        val widthPx = ceil(side).toInt().coerceAtLeast(1)
        val cached = bitmap
        if (cached != null && sidePx == widthPx) return cached
        val square = Size(side, side * BrushAspect)
        val heightPx = ceil(square.height).toInt().coerceAtLeast(1)
        val fresh = ImageBitmap(widthPx, heightPx)
        CanvasDrawScope().draw(density, layoutDirection, Canvas(fresh), square) {
            with(texture) { draw(square) }
            drawRect(
                Brush.radialGradient(
                    0f to Color.Black,
                    0.55f to Color.Black.copy(alpha = 0.7f),
                    1f to Color.Transparent,
                    center = square.center,
                    radius = side / 2f,
                ),
                size = square,
                blendMode = BlendMode.DstIn,
            )
        }
        sidePx = widthPx
        bitmap = fresh
        return fresh
    }
}

/**
 * The thinking mark's brush in each corner, turned a quarter from the last so its lines run round
 * the page, set half off the edges and gone well before the middle, where the card is.
 */
private fun DrawScope.cornerMarks(page: Size, brush: ImageBitmap, ink: ColorFilter) {
    val side = page.width * BrushShare
    val square = Size(side, side * BrushAspect)
    val near = Offset(side * 0.3f, side * 0.35f)
    stampCorner(brush, ink, square, near, degrees = 0f)
    stampCorner(brush, ink, square, Offset(page.width - near.x, near.y), degrees = 90f)
    stampCorner(brush, ink, square, Offset(near.x, page.height - near.y), degrees = 270f)
    stampCorner(
        brush,
        ink,
        square,
        Offset(page.width - near.x, page.height - near.y),
        degrees = 180f,
    )
    // The mask is an ellipse in the page's own proportions: a circle across its width, stretched.
    scale(1f, page.height / page.width, pivot = page.center) {
        drawRect(
            Brush.radialGradient(
                0f to Color.Transparent,
                0.42f to Color.Transparent,
                0.62f to Color.Black.copy(alpha = 0.6f),
                0.8f to Color.Black,
                center = page.center,
                radius = page.width * 0.75f,
            ),
            topLeft = Offset(0f, page.center.y - page.width / 2f),
            size = Size(page.width, page.width),
            blendMode = BlendMode.DstIn,
        )
    }
}

/** One pre-masked brush stamped in a corner at [degrees]. */
private fun DrawScope.stampCorner(
    brush: ImageBitmap,
    ink: ColorFilter,
    square: Size,
    center: Offset,
    degrees: Float,
) {
    withTransform({
        translate(center.x - square.width / 2f, center.y - square.height / 2f)
        rotate(degrees, pivot = square.center)
    }) {
        drawImage(brush, colorFilter = ink)
    }
}

/** The brush's ink: faint, so it reads as texture rather than drawing. */
private const val DayInk = 0.12f
private const val NightInk = 0.08f
/** Each brush is this share of the page's width, small enough that its marks read as lines. */
private const val BrushShare = 0.55f
private const val BrushAspect = 803f / 800f
/** How much of the page's canvas lies over the ground while a direction is written. */
private const val Veil = 0.8f
