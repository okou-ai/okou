package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberAnimationActive
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.registerOnLayoutRectChanged
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** iOS `OkouMotion.shimmerBand`: the band's width as a share of the group's. */
private const val ShimmerBand = 0.4f
/** iOS `OkouMotion.shimmerStrength`: how much the band lifts the grey. */
private const val ShimmerStrength = 0.6f
/** iOS `OkouMotion.shimmerSlant`, in degrees (clockwise). */
private const val ShimmerSlant = 12f
/** The band starts beyond the leading edge and leaves 1.5 bands past the trailing one: a rest. */
private const val ShimmerTravelBands = 2.5f
private const val MaxCachedGroundBrushes = 4

private val ShimmerRadians = ShimmerSlant * PI.toFloat() / 180f
private val ShimmerAcrossX = cos(ShimmerRadians)
private val ShimmerAcrossY = sin(ShimmerRadians)

/**
 * Shared demand-driven shimmer phase clock and gradient-brush cache provided by `OkouTheme`. A
 * single frame loop runs only while at least one animated shimmer placeholder is attached and the
 * lifecycle is at least [Lifecycle.State.STARTED].
 */
internal class OkouShimmerClock {
    private var activeCount = 0
    private val activeFlow = MutableStateFlow(false)
    private var cachedBand = Float.NaN
    private var cachedGround = Color.Unspecified
    private var cachedBrush: ShaderBrush? = null
    private var extraBrushes: HashMap<Color, ShaderBrush>? = null

    internal val phaseState: MutableFloatState = mutableFloatStateOf(0f)

    internal val active: StateFlow<Boolean>
        get() = activeFlow

    internal val subscriberCount: Int
        get() = activeCount

    fun acquire() {
        activeCount++
        if (activeCount == 1) {
            activeFlow.value = true
        }
    }

    fun release() {
        check(activeCount > 0) { "OkouShimmerClock.release() called with no active subscribers" }
        activeCount--
        if (activeCount == 0) {
            activeFlow.value = false
            phaseState.floatValue = 0f
        }
    }

    fun shimmerBrush(band: Float, ground: Color): ShaderBrush {
        if (cachedBand != band) {
            cachedBand = band
            cachedGround = Color.Unspecified
            cachedBrush = null
            extraBrushes?.clear()
        }
        val primary = cachedBrush
        if (primary != null && cachedGround == ground) {
            return primary
        }
        if (primary == null) {
            return createShimmerBrush(band, ground).also {
                cachedGround = ground
                cachedBrush = it
            }
        }
        val map = extraBrushes ?: HashMap<Color, ShaderBrush>(2).also { extraBrushes = it }
        if (map.size >= MaxCachedGroundBrushes && ground !in map) {
            map.clear()
        }
        return map.getOrPut(ground) { createShimmerBrush(band, ground) }
    }
}

internal val LocalOkouShimmerClock = staticCompositionLocalOf<OkouShimmerClock?> { null }

@Composable
internal fun OkouShimmerClockDriver(clock: OkouShimmerClock) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(clock, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            clock.active.collectLatest { isActive ->
                if (isActive) {
                    runShimmerFrameLoop { phase -> clock.phaseState.floatValue = phase }
                }
            }
        }
    }
}

/**
 * iOS `okouShimmer()`: a skeleton group's one motion. A soft band of the page's [ground] at 60 %,
 * slanted 12°, crosses every block left to right every 1.6 s with a short rest, lifting the grey a
 * little without washing it out. The band is at least 96 dp wide and 40 % of the window, which
 * stands in for iOS's group. Every block reads the shared frame clock and draws the band in window
 * coordinates, so separate blocks shimmer as one. With reduced motion nothing animates: blocks hold
 * still with no frame loop.
 */
@Composable
fun Modifier.okouShimmer(ground: Color = MaterialTheme.colorScheme.background): Modifier {
    if (!rememberAnimationActive()) return this
    return this.then(
        OkouShimmerElement(
            ground = ground,
            fillColor = Color.Unspecified,
            cornerRadius = 0.dp,
            animate = true,
            clock = LocalOkouShimmerClock.current,
        ),
    )
}

/**
 * Draws a rounded skeleton surface and its shared shimmer in one pass without a clipping graphics
 * layer. Under reduced motion or below [Lifecycle.State.STARTED], draws only the static rounded
 * [fill] with no frame loop.
 */
@Composable
internal fun Modifier.okouSkeletonSurface(
    fill: Color,
    cornerRadius: Dp,
    ground: Color = MaterialTheme.colorScheme.background,
): Modifier {
    val animate = rememberAnimationActive()
    return this.then(
        OkouShimmerElement(
            ground = ground,
            fillColor = fill,
            cornerRadius = cornerRadius,
            animate = animate,
            clock = if (animate) LocalOkouShimmerClock.current else null,
        ),
    )
}

private suspend fun runShimmerFrameLoop(onPhase: (Float) -> Unit) {
    val period = OkouMotion.shimmerMillis.toLong()
    while (true) {
        withInfiniteAnimationFrameMillis { now -> onPhase((now % period) / period.toFloat()) }
    }
}

private fun createShimmerBrush(band: Float, ground: Color): ShaderBrush {
    val halfX = ShimmerAcrossX * (band / 2f)
    val halfY = ShimmerAcrossY * (band / 2f)
    val shader =
        LinearGradientShader(
            from = Offset(-halfX, -halfY),
            to = Offset(halfX, halfY),
            colors =
                listOf(
                    Color.Transparent,
                    ground.copy(alpha = ShimmerStrength),
                    Color.Transparent,
                ),
            colorStops = listOf(0f, 0.5f, 1f),
            tileMode = TileMode.Clamp,
        )
    return ShaderBrush(shader)
}

private data class OkouShimmerElement(
    val ground: Color,
    val fillColor: Color,
    val cornerRadius: Dp,
    val animate: Boolean,
    val clock: OkouShimmerClock?,
) : ModifierNodeElement<OkouShimmerNode>() {
    override fun create(): OkouShimmerNode =
        OkouShimmerNode(ground, fillColor, cornerRadius, animate, clock)

    override fun update(node: OkouShimmerNode) {
        node.update(ground, fillColor, cornerRadius, animate, clock)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "okouShimmer"
        properties["ground"] = ground
        properties["fillColor"] = fillColor
        properties["cornerRadius"] = cornerRadius
        properties["animate"] = animate
    }
}

private class OkouShimmerNode(
    private var ground: Color,
    private var fillColor: Color,
    private var cornerRadius: Dp,
    private var animate: Boolean,
    private var clock: OkouShimmerClock?,
) :
    Modifier.Node(),
    DrawModifierNode,
    LayoutAwareModifierNode,
    CompositionLocalConsumerModifierNode {
    override val shouldAutoInvalidate: Boolean = false

    private var originX = 0f
    private var originY = 0f
    private var layoutRectHandle: DelegatableNode.RegistrationHandle? = null
    private var subscribedClock: OkouShimmerClock? = null
    private var fallbackJob: Job? = null
    private var localPhaseState: MutableFloatState? = null
    private var fallbackBand = Float.NaN
    private var fallbackGround = Color.Unspecified
    private var fallbackBrush: ShaderBrush? = null

    override fun onAttach() {
        syncSubscription(attached = true)
    }

    override fun onDetach() {
        syncSubscription(attached = false)
        originX = 0f
        originY = 0f
        fallbackBand = Float.NaN
        fallbackGround = Color.Unspecified
        fallbackBrush = null
    }

    fun update(
        ground: Color,
        fillColor: Color,
        cornerRadius: Dp,
        animate: Boolean,
        clock: OkouShimmerClock?,
    ) {
        val visualChanged =
            this.ground != ground ||
                this.fillColor != fillColor ||
                this.cornerRadius != cornerRadius ||
                this.animate != animate ||
                this.clock !== clock
        this.ground = ground
        this.fillColor = fillColor
        this.cornerRadius = cornerRadius
        this.animate = animate
        this.clock = clock
        syncSubscription(attached = isAttached)
        if (visualChanged && isAttached) {
            invalidateDraw()
        }
    }

    override fun onPlaced(coordinates: LayoutCoordinates) {
        val position = coordinates.positionInRoot()
        updateOrigin(position.x, position.y)
    }

    private fun updateOrigin(x: Float, y: Float) {
        if (originX != x || originY != y) {
            originX = x
            originY = y
            if (animate && isAttached) {
                invalidateDraw()
            }
        }
    }

    override fun ContentDrawScope.draw() {
        val radiusPx = if (cornerRadius > 0.dp) cornerRadius.toPx() else 0f
        val corner = if (radiusPx > 0f) CornerRadius(radiusPx, radiusPx) else CornerRadius.Zero
        if (fillColor != Color.Unspecified && !size.isEmpty()) {
            if (radiusPx > 0f) {
                drawRoundRect(color = fillColor, cornerRadius = corner)
            } else {
                drawRect(color = fillColor)
            }
        }
        drawContent()
        if (!animate || size.isEmpty()) return

        val windowWidth = currentValueOf(LocalWindowInfo).containerSize.width.toFloat()
        val band = maxOf(windowWidth * ShimmerBand, (OkouSpace.xxxl * 3).toPx())
        if (band <= 0f) return
        val halfBand = band / 2f
        val travel = windowWidth + band * ShimmerTravelBands
        val phase = (clock?.phaseState ?: localPhaseState)?.floatValue ?: 0f
        // The band's centre line, in this block's coordinates; it leans 12° clockwise.
        val centerX = -halfBand + travel * phase - originX
        val centerY = -originY

        // Both slant unit components are positive, so the block's projection along the band
        // normal is bounded by its top-left (0, 0) and bottom-right (width, height) corners.
        val minProj = -centerX * ShimmerAcrossX - centerY * ShimmerAcrossY
        val maxProj =
            (size.width - centerX) * ShimmerAcrossX + (size.height - centerY) * ShimmerAcrossY
        if (maxProj <= -halfBand || minProj >= halfBand) return

        val brush = resolveShimmerBrush(band, ground)
        translate(left = centerX, top = centerY) {
            val topLeft = Offset(-centerX, -centerY)
            if (radiusPx > 0f) {
                drawRoundRect(
                    brush = brush,
                    topLeft = topLeft,
                    size = size,
                    cornerRadius = corner,
                )
            } else {
                drawRect(brush = brush, topLeft = topLeft, size = size)
            }
        }
    }

    private fun resolveShimmerBrush(band: Float, ground: Color): ShaderBrush {
        val shared = clock
        if (shared != null) {
            return shared.shimmerBrush(band, ground)
        }
        val cached = fallbackBrush
        if (cached != null && fallbackBand == band && fallbackGround == ground) {
            return cached
        }
        return createShimmerBrush(band, ground).also {
            fallbackBand = band
            fallbackGround = ground
            fallbackBrush = it
        }
    }

    private fun syncSubscription(attached: Boolean) {
        val wantsTracking = attached && animate
        if (wantsTracking) {
            if (layoutRectHandle == null) {
                layoutRectHandle =
                    registerOnLayoutRectChanged(0L, 0L) { bounds ->
                        val position = bounds.positionInRoot
                        updateOrigin(position.x.toFloat(), position.y.toFloat())
                    }
            }
        } else {
            layoutRectHandle?.unregister()
            layoutRectHandle = null
        }
        val desiredClock = if (wantsTracking) clock else null
        if (subscribedClock !== desiredClock) {
            subscribedClock?.release()
            desiredClock?.acquire()
            subscribedClock = desiredClock
        }
        // Public `:core:ui` modifiers can be composed under plain `MaterialTheme` without
        // `OkouTheme` (e.g. standalone previews and media viewer tests); run a local frame loop
        // only when no shared `OkouShimmerClock` is provided.
        val needsFallback = wantsTracking && clock == null
        if (needsFallback) {
            if (fallbackJob == null) {
                val state = localPhaseState ?: mutableFloatStateOf(0f)
                localPhaseState = state
                fallbackJob = coroutineScope.launch {
                    runShimmerFrameLoop { phase -> state.floatValue = phase }
                }
            }
        } else {
            fallbackJob?.cancel()
            fallbackJob = null
            localPhaseState?.floatValue = 0f
        }
    }
}
