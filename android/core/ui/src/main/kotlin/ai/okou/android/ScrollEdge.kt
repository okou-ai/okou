package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.invalidateMeasurement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.offset

/** The depth of the soft edge, and the scroll distance over which it appears. */
private val ScrollEdgeDepth = OkouSpace.lg

/**
 * How far a list runs on behind a floating bar ([underFloatingBars]). Its content padding takes as
 * much, so at rest its ends stay clear of the bar.
 */
val ScrollUnderBar = OkouSpace.xxxl

/**
 * Half of a smooth step from the ground to nothing; drawn twice it eases at both ends, where a
 * straight ramp reads as a band with two edges. A single gradient of the whole curve needs more
 * than three stops, and those take down the emulator's software renderer that CI tests on.
 */
private val SoftFadeStops = listOf(0f, 0.7f, 1f)
private const val SoftFadeMidAlpha = 0.07f

/**
 * iOS 26's soft scroll edge, for a page under a bar that shares its [ground] and has no divider:
 * once the content has [scrolled] (in pixels), its first 16 dp dissolve into the ground instead of
 * being cut mid-letter. It follows the finger, so it needs no motion of its own.
 *
 * Goes on the scroll viewport, before `verticalScroll` or on the lazy list.
 */
fun Modifier.topScrollEdge(ground: Color, scrolled: () -> Int): Modifier =
    this then ScrollEdgeElement(ground = ground, top = true, hidden = scrolled)

/**
 * The same edge at the foot of a viewport that ends above the window's, as a sheet's body does over
 * its margin and the gesture bar: the last 16 dp dissolve while content [remaining] below them.
 */
fun Modifier.bottomScrollEdge(ground: Color, remaining: () -> Int): Modifier =
    this then ScrollEdgeElement(ground = ground, top = false, hidden = remaining)

/**
 * iOS's bars over a page: a list passes behind the floating controls instead of ending at their
 * edge, and dissolves into the [ground], read as it draws, on the way. It is laid out
 * [ScrollUnderBar] past its place at each end that has a bar.
 *
 * A bar of 64 dp or more stands over the top, with a title [title] high in its middle; the rows are
 * gone where that text ends. A composer or another opaque control stands under the foot. [above]
 * and [below] are the pixels of content past each bar: at rest nothing clear of a bar is veiled.
 */
fun Modifier.underFloatingBars(
    ground: () -> Color,
    title: Dp? = null,
    above: () -> Int = { Int.MAX_VALUE },
    below: (() -> Int)? = null,
): Modifier {
    if (title == null && below == null) return this
    return this then
        UnderFloatingBarsLayoutElement(hasTop = title != null, hasBottom = below != null) then
        UnderFloatingBarsFadeElement(ground = ground, title = title, above = above, below = below)
}

/** The same edge for a lazy list, whose offset is known only within its first item. */
fun Modifier.topScrollEdge(ground: Color, list: LazyListState): Modifier =
    topScrollEdge(ground) {
        if (list.firstVisibleItemIndex > 0) Int.MAX_VALUE else list.firstVisibleItemScrollOffset
    }

private data class ScrollEdgeElement(
    private val ground: Color,
    private val top: Boolean,
    private val hidden: () -> Int,
) : ModifierNodeElement<ScrollEdgeNode>() {
    override fun create(): ScrollEdgeNode = ScrollEdgeNode(ground, top, hidden)

    override fun update(node: ScrollEdgeNode) {
        node.update(ground, top, hidden)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = if (top) "topScrollEdge" else "bottomScrollEdge"
        properties["ground"] = ground
    }
}

private class ScrollEdgeNode(
    private var ground: Color,
    private var top: Boolean,
    private var hidden: () -> Int,
) : Modifier.Node(), DrawModifierNode {
    override val shouldAutoInvalidate: Boolean = false

    private var cachedGround = Color.Unspecified
    private var cachedTop = false
    private var cachedDepth = Float.NaN
    private var cachedBrush: ShaderBrush? = null

    fun update(ground: Color, top: Boolean, hidden: () -> Int) {
        val changed = this.ground != ground || this.top != top || this.hidden != hidden
        this.ground = ground
        this.top = top
        this.hidden = hidden
        if (changed && isAttached) {
            invalidateDraw()
        }
    }

    override fun onDetach() {
        cachedGround = Color.Unspecified
        cachedDepth = Float.NaN
        cachedBrush = null
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (size.isEmpty()) return
        val depth = ScrollEdgeDepth.toPx()
        val shown = (hidden() / depth).coerceIn(0f, 1f)
        if (shown == 0f) return
        val brush = resolveBrush(ground, top, depth)
        val band = Size(size.width, depth)
        if (top) {
            drawRect(brush, size = band, alpha = shown)
        } else {
            translate(top = size.height - depth) { drawRect(brush, size = band, alpha = shown) }
        }
    }

    private fun resolveBrush(ground: Color, top: Boolean, depth: Float): ShaderBrush {
        val existing = cachedBrush
        if (
            existing != null &&
                cachedGround == ground &&
                cachedTop == top &&
                cachedDepth == depth
        ) {
            return existing
        }
        val fresh =
            verticalGradientBrush(
                fromY = if (top) 0f else depth,
                toY = if (top) depth else 0f,
                colors = listOf(ground, ground.copy(alpha = 0f)),
            )
        cachedGround = ground
        cachedTop = top
        cachedDepth = depth
        cachedBrush = fresh
        return fresh
    }
}

private data class UnderFloatingBarsLayoutElement(
    private val hasTop: Boolean,
    private val hasBottom: Boolean,
) : ModifierNodeElement<UnderFloatingBarsLayoutNode>() {
    override fun create(): UnderFloatingBarsLayoutNode =
        UnderFloatingBarsLayoutNode(hasTop, hasBottom)

    override fun update(node: UnderFloatingBarsLayoutNode) {
        node.update(hasTop, hasBottom)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "underFloatingBarsLayout"
        properties["hasTop"] = hasTop
        properties["hasBottom"] = hasBottom
    }
}

private class UnderFloatingBarsLayoutNode(
    private var hasTop: Boolean,
    private var hasBottom: Boolean,
) : Modifier.Node(), LayoutModifierNode {
    override val shouldAutoInvalidate: Boolean = false

    fun update(hasTop: Boolean, hasBottom: Boolean) {
        if (this.hasTop == hasTop && this.hasBottom == hasBottom) return
        this.hasTop = hasTop
        this.hasBottom = hasBottom
        if (isAttached) {
            invalidateMeasurement()
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val under = ScrollUnderBar.roundToPx()
        val top = if (hasTop) under else 0
        val extra = top + if (hasBottom) under else 0
        val placeable = measurable.measure(constraints.offset(vertical = extra))
        return layout(placeable.width, placeable.height - extra) { placeable.place(0, -top) }
    }
}

private data class UnderFloatingBarsFadeElement(
    private val ground: () -> Color,
    private val title: Dp?,
    private val above: () -> Int,
    private val below: (() -> Int)?,
) : ModifierNodeElement<UnderFloatingBarsFadeNode>() {
    override fun create(): UnderFloatingBarsFadeNode =
        UnderFloatingBarsFadeNode(ground, title, above, below)

    override fun update(node: UnderFloatingBarsFadeNode) {
        node.update(ground, title, above, below)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "underFloatingBars"
        properties["title"] = title
        properties["hasBottom"] = below != null
    }
}

private class UnderFloatingBarsFadeNode(
    private var ground: () -> Color,
    private var title: Dp?,
    private var above: () -> Int,
    private var below: (() -> Int)?,
) : Modifier.Node(), DrawModifierNode {
    override val shouldAutoInvalidate: Boolean = false

    private var topGround = Color.Unspecified
    private var topClear = Float.NaN
    private var topMaxReach = Float.NaN
    private var topBrush: ShaderBrush? = null

    private var bottomGround = Color.Unspecified
    private var bottomReach = Float.NaN
    private var bottomBrush: ShaderBrush? = null

    fun update(ground: () -> Color, title: Dp?, above: () -> Int, below: (() -> Int)?) {
        val changed =
            this.ground != ground ||
                this.title != title ||
                this.above != above ||
                this.below != below
        this.ground = ground
        this.title = title
        this.above = above
        this.below = below
        if (title == null) {
            clearTopBrush()
        }
        if (below == null) {
            clearBottomBrush()
        }
        if (changed && isAttached) {
            invalidateDraw()
        }
    }

    override fun onDetach() {
        clearTopBrush()
        clearBottomBrush()
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (size.isEmpty()) return

        val topTitle = title
        val bottomHidden = below
        val bottomShown =
            if (bottomHidden == null) 0f
            else (bottomHidden() / ScrollEdgeDepth.toPx()).coerceIn(0f, 1f)
        if (topTitle == null && bottomShown == 0f) return

        val groundColor = ground()
        if (topTitle != null) {
            val clear = minOf(topTitle / 2, OkouSpace.xxl).toPx()
            val under = ScrollUnderBar.toPx()
            val maxAbove = ScrollEdgeDepth.roundToPx()
            val maxReach = under + maxAbove
            val reach = under + above().coerceIn(0, maxAbove)
            val brush = resolveTopBrush(groundColor, clear, maxReach)
            if (reach == maxReach) {
                val band = Size(size.width, maxReach)
                repeat(2) { drawRect(brush, size = band) }
            } else {
                val scaleY = (reach - clear) / (maxReach - clear)
                val top = clear - clear / scaleY
                val topLeft = Offset(0f, top)
                val band = Size(size.width, maxReach - top)
                // One rectangle scaled around `clear` keeps the solid 0..clear start seam-free.
                scale(scaleX = 1f, scaleY = scaleY, pivot = Offset(0f, clear)) {
                    repeat(2) { drawRect(brush, topLeft = topLeft, size = band) }
                }
            }
        }
        if (bottomShown > 0f) {
            val reach = (ScrollUnderBar + ScrollEdgeDepth).toPx()
            val brush = resolveBottomBrush(groundColor, reach)
            val band = Size(size.width, reach)
            translate(top = size.height - reach) {
                repeat(2) { drawRect(brush, size = band, alpha = bottomShown) }
            }
        }
    }

    private fun resolveTopBrush(ground: Color, clear: Float, maxReach: Float): ShaderBrush {
        val existing = topBrush
        if (
            existing != null &&
                topGround == ground &&
                topClear == clear &&
                topMaxReach == maxReach
        ) {
            return existing
        }
        val fresh = softFadeBrush(ground, fromY = clear, toY = maxReach)
        topGround = ground
        topClear = clear
        topMaxReach = maxReach
        topBrush = fresh
        return fresh
    }

    private fun resolveBottomBrush(ground: Color, reach: Float): ShaderBrush {
        val existing = bottomBrush
        if (existing != null && bottomGround == ground && bottomReach == reach) {
            return existing
        }
        val fresh = softFadeBrush(ground, fromY = reach, toY = 0f)
        bottomGround = ground
        bottomReach = reach
        bottomBrush = fresh
        return fresh
    }

    private fun clearTopBrush() {
        topGround = Color.Unspecified
        topClear = Float.NaN
        topMaxReach = Float.NaN
        topBrush = null
    }

    private fun clearBottomBrush() {
        bottomGround = Color.Unspecified
        bottomReach = Float.NaN
        bottomBrush = null
    }
}

private fun softFadeBrush(ground: Color, fromY: Float, toY: Float): ShaderBrush =
    verticalGradientBrush(
        fromY = fromY,
        toY = toY,
        colors =
            listOf(
                ground,
                ground.copy(alpha = ground.alpha * SoftFadeMidAlpha),
                ground.copy(alpha = 0f),
            ),
        colorStops = SoftFadeStops,
    )

private fun verticalGradientBrush(
    fromY: Float,
    toY: Float,
    colors: List<Color>,
    colorStops: List<Float>? = null,
): ShaderBrush =
    ShaderBrush(
        LinearGradientShader(
            from = Offset(0f, fromY),
            to = Offset(0f, toY),
            colors = colors,
            colorStops = colorStops,
            tileMode = TileMode.Clamp,
        ),
    )
