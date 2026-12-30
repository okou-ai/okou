package ai.okou.android.chat

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.animate
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.util.lerp
import kotlin.math.roundToInt

/**
 * Android port of the iOS `OkouComposerSurface` geometry, shared by the chat composer and the
 * design system catalog.
 *
 * At one line the surface is a capsule ([OkouControl.composerCompactHeight] tall, fully round),
 * with `+` flush at the leading edge and the trailing actions flush at the trailing edge. Open
 * (focused, or holding text) its corners become [OkouRadius.sheet] and the text takes the full
 * width above a bottom toolbar. Every action target is centred on its corner's arc, so a control
 * sits as far from the side as from the bottom and open `+` lines up with the text: the inset is
 * the corner radius less half the target (0 dp at one line, 4 dp open, for Android's 48 dp target).
 *
 * The slots stay mounted in one layout while it opens or folds, so the editor never loses focus or
 * its IME session, and one progress places all of them: height, text position, minimum text height,
 * insets, corners and the gap below the surface. Android has no Liquid Glass, so the surface is the
 * floating controls' opaque fill and edge, the same focused or not, with no elevation.
 */
object OkouComposerSurfaceDefaults {
    /** iOS: 17 pt above the open text. */
    val OpenTop = 17.dp
    /** iOS: 62 pt below the open text (the toolbar row and its gap). */
    val OpenBottom = 62.dp
    /** iOS: the open surface is at least 116 pt tall. */
    val OpenMinHeight = 116.dp
    val OpenRadius = OkouRadius.sheet
    val CompactRadius: Dp
        get() = OkouControl.composerCompactHeight / 2

    /** The open corner radius less half a target: where the open toolbar's targets sit. */
    val openToolbarInset: Dp
        get() = OpenRadius - OkouControl.minimumTarget / 2

    /** Open text starts where the `+` glyph does, inside its centred target. */
    val openTextInset: Dp
        get() = openToolbarInset + (OkouControl.minimumTarget - OkouIconSize.toolbar) / 2

    private const val ShapeSteps = 16

    private val CachedShapes: Array<RoundedCornerShape> =
        Array(ShapeSteps + 1) { step ->
            RoundedCornerShape(lerp(CompactRadius, OpenRadius, step.toFloat() / ShapeSteps))
        }

    fun radius(expansion: Float): Dp = lerp(CompactRadius, OpenRadius, expansion.coerceIn(0f, 1f))

    fun shape(expansion: Float): RoundedCornerShape =
        CachedShapes[(expansion.coerceIn(0f, 1f) * ShapeSteps).roundToInt()]

    @Composable
    internal fun motion(expanded: Boolean, send: SendMotion? = null): ComposerSurfaceMotion {
        val surface = remember(send) { ComposerSurfaceMotion(expanded, send) }
        val reducedMotion = rememberReducedMotion()
        // A new send interrupts editing. Landing must not interrupt a new edit.
        LaunchedEffect(surface, send?.departures, expanded, reducedMotion) {
            surface.moveTo(expanded, reducedMotion)
        }
        return surface
    }
}

/** A send owns the fold until the editor reopens. Only a new send can take it back. */
internal class ComposerSurfaceMotion(expanded: Boolean, private val send: SendMotion?) {
    private var lastDeparture = 0
    private var followingSend by mutableStateOf(false)
    private var editing by mutableStateOf<ComposerTransition?>(null)
    private val progress = mutableFloatStateOf(if (expanded) 1f else 0f)
    private var local by progress

    val transition: ComposerTransition?
        get() = if (followingSend) send?.flight?.composer else editing

    val expansion = { transition?.expansion ?: local }

    suspend fun moveTo(open: Boolean, reducedMotion: Boolean) {
        val end = if (open) 1f else 0f
        // The draft can survive takeoff for a composition. Wait for it to clear before
        // interpreting an open target as the reader resuming editing.
        if (send?.flight != null && (lastDeparture != send.departures || followingSend && !open)) {
            lastDeparture = send.departures
            followingSend = true
            editing = null
            local = end
            return
        }
        // During a handoff animate both the expansion and the height from the last placement.
        // Outside a handoff the ordinary surface animates just its expansion.
        if (!reducedMotion && transition != null) {
            editing = send?.composerTransition(progress)
            local = 0f
        }
        followingSend = false
        val target = if (editing != null) 1f else end
        if (!reducedMotion && local != target) {
            animate(local, target, animationSpec = OkouMotion.composer()) { value, _ ->
                local = value
            }
        }
        editing = null
        local = end
    }

    fun placed(expansion: Float, height: Int) {
        send?.placeComposer(expansion, height)
    }
}

/**
 * The composer surface's fill and clip, read in the draw phase so opening and folding never
 * recompose the editor inside it.
 */
fun Modifier.okouComposerSurface(
    expansion: () -> Float,
    fill: Color,
): Modifier = graphicsLayer {
    shape = OkouComposerSurfaceDefaults.shape(expansion())
    clip = true
}
    .drawBehind { drawRect(fill) }

/**
 * The gap under the surface, from [compact] to [open] with the surface itself. The content is
 * always measured against the larger gap, so opening never changes its constraints.
 */
internal fun Modifier.composerBottomGap(
    expansion: () -> Float,
    compact: Dp,
    open: Dp,
): Modifier = layout { measurable, constraints ->
    val reserve = maxOf(compact, open).roundToPx()
    val maxHeight =
        if (constraints.hasBoundedHeight) (constraints.maxHeight - reserve).coerceAtLeast(0)
        else Constraints.Infinity
    val placeable =
        measurable.measure(
            constraints.copy(
                minHeight = (constraints.minHeight - reserve).coerceAtLeast(0),
                maxHeight = maxHeight,
            ),
        )
    val gap =
        if (compact == open) compact.roundToPx()
        else lerp(compact, open, expansion().coerceIn(0f, 1f)).roundToPx()
    layout(placeable.width, placeable.height + gap) { placeable.placeRelative(0, 0) }
}

/** Centres the text in the one-line capsule and starts it at the top once the surface is open. */
internal fun composerTextAlignment(expansion: () -> Float) = Alignment { size, space, _ ->
    val centred = (space.height - size.height) / 2
    IntOffset(0, lerp(centred, 0, expansion().coerceIn(0f, 1f)))
}

private enum class SurfaceSlot {
    Leading,
    Content,
    CompactHint,
    OpenHint,
    TrailingOpen,
    Trailing,
    BottomBar,
}

/** Clip from the logical start without changing the native editor's line breaks. */
private class DraftViewport(private val width: Int, private val height: Int) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val left = if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - width
        return Outline.Rectangle(Rect(left, 0f, left + width, height.toFloat()))
    }
}

/** Keep the measured height continuous when a suggestion arrives or disappears in motion. */
private class SurfaceHeights {
    var resting = 0
    private var progress = 0f
    private var height = 0f
    private var followingHint = false

    fun measure(
        compact: Int,
        expanded: Int,
        fraction: Float,
        open: Boolean,
        hasHint: Boolean,
        transitionHeight: Int?,
    ): Int {
        if (transitionHeight != null || fraction == 0f) {
            progress = 0f
            followingHint = false
            return transitionHeight ?: compact
        }
        // Record ordinary frames too. A late suggestion must start from the visible height,
        // including the first frame of a fold while the fraction is still one.
        val settled = open && fraction == 1f
        followingHint = hasHint || (followingHint && !settled)
        height =
            when {
                settled -> expanded.toFloat()
                !followingHint || progress == 0f ->
                    lerp(compact.toFloat(), expanded.toFloat(), fraction)
                fraction > progress ->
                    lerp(height, expanded.toFloat(), (fraction - progress) / (1f - progress))
                fraction < progress -> lerp(compact.toFloat(), height, fraction / progress)
                else -> height
            }
        progress = fraction
        return height.roundToInt()
    }
}

/**
 * Places the composer's `+`, its editor and its trailing actions as the iOS surface does, between
 * the one-line capsule (expansion 0) and the open card (expansion 1).
 *
 * [openTop] and [openBottom] are measured from the content's own edge; an editor that pads its text
 * passes the iOS 17 / 62 less that padding, so the text itself keeps the iOS distances.
 * [compactContentHeight] and [openContentHeight] are the content's minimum heights at both ends.
 * [contentInset] is the open content's distance from both sides. [trailingOpen] sits before
 * [trailing] and is there only while the surface is open.
 *
 * [open] is where [expansion] is heading. While it opens, the surface grows from the height it
 * rested at, so text that arrives in one piece, such as a transcript, does not make it jump.
 *
 * [bottomBar] takes the toolbar's place, or the whole capsule when [hidesContent], as
 * [bottomBarProgress] goes to 1. It shares the toolbar's space unless larger text needs more
 * height.
 */
@Composable
internal fun OkouComposerSurfaceLayout(
    expansion: () -> Float,
    open: Boolean,
    modifier: Modifier = Modifier,
    motion: ComposerSurfaceMotion? = null,
    openTop: Dp = OkouComposerSurfaceDefaults.OpenTop,
    openBottom: Dp = OkouComposerSurfaceDefaults.OpenBottom,
    compactContentHeight: Dp = 0.dp,
    openContentHeight: Dp = 0.dp,
    draftLineHeight: () -> Dp? = { null },
    contentInset: Dp = OkouComposerSurfaceDefaults.openTextInset,
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
    trailingOpen: (@Composable () -> Unit)? = null,
    bottomBar: (@Composable () -> Unit)? = null,
    bottomBarProgress: () -> Float = { 0f },
    hidesContent: Boolean = false,
    followup: (@Composable (expanded: Boolean) -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    // Read and written only while measuring, so it needs no snapshot state.
    val heights = remember { SurfaceHeights() }
    Layout(
        content = {
            Box(Modifier.layoutId(SurfaceSlot.Leading)) { leading() }
            Box(Modifier.layoutId(SurfaceSlot.Content), propagateMinConstraints = true) {
                content()
            }
            if (followup != null) {
                Box(Modifier.layoutId(SurfaceSlot.CompactHint)) { followup(false) }
                Box(Modifier.layoutId(SurfaceSlot.OpenHint)) { followup(true) }
            }
            if (trailingOpen != null)
                Box(Modifier.layoutId(SurfaceSlot.TrailingOpen)) { trailingOpen() }
            Box(Modifier.layoutId(SurfaceSlot.Trailing)) { trailing() }
            if (bottomBar != null)
                Box(
                    // Shield the fading controls underneath without consuming button gestures.
                    Modifier.layoutId(SurfaceSlot.BottomBar).pointerInput(Unit) {},
                    propagateMinConstraints = true,
                ) {
                    bottomBar()
                }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        fun slot(slot: SurfaceSlot) = measurables.firstOrNull { it.layoutId == slot }
        fun required(slot: SurfaceSlot) = measurables.first { it.layoutId == slot }
        val fraction = expansion().coerceIn(0f, 1f)
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val trailing = required(SurfaceSlot.Trailing).measure(loose)
        val openOnly = slot(SurfaceSlot.TrailingOpen)?.measure(loose)
        val width = constraints.maxWidth
        val toolbarInset = OkouComposerSurfaceDefaults.openToolbarInset.roundToPx()
        val textInset = contentInset.roundToPx()
        val leading =
            required(SurfaceSlot.Leading)
                .measure(
                    loose.copy(
                        maxWidth =
                            (width - toolbarInset * 2 - trailing.width - (openOnly?.width ?: 0))
                                .coerceAtLeast(0),
                    ),
                )
        val compactStart = leading.width + OkouSpace.sm.roundToPx()
        val compactEnd = trailing.width + OkouSpace.xs.roundToPx()
        val start = lerp(compactStart, textInset, fraction)
        val openTopPx = openTop.roundToPx()
        // At one line a taller (larger text) editor keeps its actions on the bottom edge.
        val inset = lerp(0, toolbarInset, fraction)
        val bar =
            slot(SurfaceSlot.BottomBar)?.let {
                val barWidth = (width - inset * 2).coerceAtLeast(0)
                it.measure(Constraints(barWidth, barWidth, 0, constraints.maxHeight))
            }
        // A two-line accessible timer can be taller than the toolbar it replaces.
        val barHeight = bar?.height ?: 0
        val openBottomPx =
            openBottom.roundToPx() +
                (barHeight - OkouControl.minimumTarget.roundToPx()).coerceAtLeast(0)
        // Measure the editor at its target width (matching iOS OkouComposerSurface) so open/fold
        // animations do not relayout BasicTextField on every frame.
        val compactWidth = (width - compactStart - compactEnd).coerceAtLeast(0)
        val openWidth = (width - textInset * 2).coerceAtLeast(0)
        val contentWidth = if (open) openWidth else compactWidth
        val contentMaxHeight =
            if (constraints.hasBoundedHeight) {
                val verticalChrome = if (open) openTopPx + openBottomPx else 0
                (constraints.maxHeight - verticalChrome).coerceAtLeast(0)
            } else Constraints.Infinity
        val compactContentHeightPx = compactContentHeight.roundToPx()
        val openContentHeightPx = openContentHeight.roundToPx()
        // Keep compactContentHeight while animating so composerTextAlignment stays vertically
        // continuous; switch to openContentHeight once settled open for the full two-line target.
        val contentMinHeight =
            (if (open && fraction >= 1f) openContentHeightPx else compactContentHeightPx)
                .coerceAtMost(contentMaxHeight)
        val content =
            required(SurfaceSlot.Content)
                .measure(
                    Constraints(contentWidth, contentWidth, contentMinHeight, contentMaxHeight),
                )
        val compactHeight =
            maxOf(
                OkouControl.composerCompactHeight.roundToPx(),
                if (open) heights.resting else content.height,
                leading.height,
                trailing.height,
                barHeight,
            )
        if (!open) heights.resting = content.height
        // Both hints keep their final line breaks, even when folding reverses mid-frame.
        // Only the open measurement includes the downward extension of the Use target.
        val compactHint =
            slot(SurfaceSlot.CompactHint)?.measure(loose.copy(maxWidth = compactWidth))
        val hintTop = OkouComposerSurfaceDefaults.OpenTop.roundToPx()
        val hintPadding = hintTop - openTopPx
        val openHint =
            slot(SurfaceSlot.OpenHint)
                ?.measure(
                    loose
                        .copy(maxWidth = openWidth)
                        .offset(vertical = -(hintTop + openBottomPx + hintPadding)),
                )
        val openHeight =
            maxOf(
                OkouComposerSurfaceDefaults.OpenMinHeight.roundToPx(),
                openTopPx +
                    maxOf(content.height, openContentHeightPx.coerceAtMost(contentMaxHeight)) +
                    openBottomPx,
                if (openHint == null) 0 else hintTop + openHint.height + openBottomPx + hintPadding,
            )
        val transitionHeight =
            motion?.transition?.measure(open, if (open) openHeight else compactHeight)
        val measuredHeight =
            heights.measure(
                compactHeight,
                openHeight,
                fraction,
                open = open,
                hasHint = openHint != null,
                transitionHeight = transitionHeight,
            )
        // A tall keyboard can switch to the capsule while the toolbar is still
        // below the editor. Keep room for the new text and the remaining insets.
        val height =
            (if (transitionHeight != null && !open) {
                    val paddedHeight = openTopPx + content.height + openBottomPx
                    maxOf(measuredHeight, lerp(compactHeight, paddedHeight, fraction))
                } else measuredHeight)
                .coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(width, height) {
            motion?.placed(fraction, height)
            val contentY =
                lerp(
                    ((compactHeight - content.height) / 2).coerceAtLeast(0),
                    openTopPx,
                    fraction,
                )
            val trailingX = width - inset - trailing.width
            val covered = if (bar == null) 0f else bottomBarProgress().coerceIn(0f, 1f)
            val shown = 1f - covered
            val toolbarY = height - inset - trailing.height
            // BasicTextField can draw an edit before the host recomposes. Use the live draft
            // for both the hint and the editor viewport on that first frame.
            val textLine = draftLineHeight()
            val draftLine =
                if (open && fraction < 1f && bar == null && transitionHeight == null)
                    textLine?.roundToPx()
                else null
            val line = draftLine ?: compactHint?.height
            val y =
                if (line == null) contentY else lerp((compactHeight - line) / 2, hintTop, fraction)
            fun revealAfter(bottom: Int): Float {
                val room = openHeight - trailing.height - hintTop - bottom
                if (room <= 0) return fraction
                return ((toolbarY + toolbarInset - y - bottom).toFloat() / room).coerceIn(0f, 1f)
            }
            val modelAlpha = line?.let { revealAfter(it) } ?: fraction
            if (textLine == null && compactHint != null && openHint != null) {
                val target = OkouControl.minimumTarget.roundToPx()
                // The bottom of the button target is empty. Only its visible line needs clearance.
                val lines = openHint.height - (target - compactHint.height).coerceAtLeast(0)
                val reveal = revealAfter(lines)
                // A discarded voice tray can still be fading out when the suggestion returns.
                if (reveal < 1f) {
                    if (bar == null) compactHint.placeRelative(start, y, zIndex = -2f)
                    else
                        compactHint.placeRelativeWithLayer(start, y, zIndex = -2f) { alpha = shown }
                }
                if (reveal > 0f) {
                    // Paint under the caret while blending. Only the settled action takes taps.
                    if (fraction == 1f && open && bar == null)
                        openHint.placeRelative(start, y, zIndex = 1f)
                    else
                        openHint.placeRelativeWithLayer(start, y, zIndex = -1f) {
                            alpha = reveal * shown
                        }
                }
            }
            if (bar == null) {
                if (draftLine != null) {
                    // A paste can replace the hint with several lines in one frame. The first
                    // line fits between the controls until the toolbar has moved below it.
                    val top = if (content.height > compactHeight) y - hintPadding else contentY
                    val firstBottom = y + draftLine
                    val end =
                        if (firstBottom > toolbarY) trailingX - OkouSpace.xs.roundToPx()
                        else width - textInset
                    val viewport =
                        DraftViewport(
                            (end - start).coerceIn(0, content.width),
                            (maxOf(firstBottom, toolbarY) - top).coerceIn(0, content.height),
                        )
                    content.placeRelativeWithLayer(start, top) {
                        shape = viewport
                        clip = true
                    }
                } else content.placeRelative(start, contentY)
                leading.placeRelative(inset, height - inset - leading.height)
                trailing.placeRelative(trailingX, height - inset - trailing.height)
                if (openOnly != null && modelAlpha > 0f) {
                    val openOnlyX = trailingX - OkouSpace.xs.roundToPx() - openOnly.width
                    val openOnlyY = height - inset - openOnly.height
                    if (modelAlpha < 1f) {
                        openOnly.placeRelativeWithLayer(openOnlyX, openOnlyY) { alpha = modelAlpha }
                    } else {
                        openOnly.placeRelative(openOnlyX, openOnlyY)
                    }
                }
            } else {
                if (hidesContent) {
                    content.placeRelativeWithLayer(start, contentY) { alpha = shown }
                } else {
                    content.placeRelative(start, contentY)
                }
                // Fully covered controls are not placed, so neither touch nor TalkBack finds them.
                if (shown > 0f) {
                    leading.placeRelativeWithLayer(inset, height - inset - leading.height) {
                        alpha = shown
                    }
                    trailing.placeRelativeWithLayer(trailingX, height - inset - trailing.height) {
                        alpha = shown
                    }
                    if (openOnly != null && modelAlpha > 0f) {
                        openOnly.placeRelativeWithLayer(
                            trailingX - OkouSpace.xs.roundToPx() - openOnly.width,
                            height - inset - openOnly.height,
                        ) {
                            alpha = modelAlpha * shown
                        }
                    }
                }
                bar.placeRelativeWithLayer(inset, height - inset - bar.height, zIndex = 1f) {
                    alpha = covered
                }
            }
        }
    }
}

/** The complete surface with its own fill, as the catalog and simple hosts use it. */
@Composable
fun OkouComposerSurface(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
    trailingOpen: (@Composable () -> Unit)? = null,
    bottomBar: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val expansion = OkouComposerSurfaceDefaults.motion(expanded).expansion
    val okou = LocalOkouColors.current
    OkouComposerSurfaceLayout(
        expansion = expansion,
        open = expanded,
        modifier =
            modifier.okouComposerSurface(
                expansion = expansion,
                fill = okou.composerFill,
            ),
        leading = leading,
        trailing = trailing,
        trailingOpen = trailingOpen,
        bottomBar = bottomBar,
        bottomBarProgress = { 1f },
        hidesContent = bottomBar != null && !expanded,
        content = content,
    )
}
