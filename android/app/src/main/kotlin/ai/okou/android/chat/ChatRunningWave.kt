package ai.okou.android.chat

import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlinx.coroutines.flow.collectLatest

internal const val STATIC_RUNNING_FRAME = -1L
private const val WAVE_ROWS = 12
private const val ROW_DELAY_NANOS = 200_000_000L
private const val CYCLE_NANOS = WAVE_ROWS * ROW_DELAY_NANOS
private const val CONVERSATION_CYCLE_NANOS = 1_600_000_000L

// Chat list breathing hollow ring + exhale-only soft ripple inside the 16 x 16dp slot.
private const val BREATH_PI = PI.toFloat()
private const val BREATH_INHALE_END = 0.42f
private const val BREATH_EXHALE_SPAN = 1f - BREATH_INHALE_END
private const val BREATH_INNER_RADIUS_MIN_DP = 2.95f
private const val BREATH_INNER_RADIUS_SPAN_DP = 0.80f
private const val BREATH_INNER_STROKE_DP = 1.58f
private const val BREATH_INNER_ALPHA_MIN = 0.88f
private const val BREATH_INNER_ALPHA_SPAN = 1f - BREATH_INNER_ALPHA_MIN
private const val EXHALE_RIPPLE_START = 0.36f
private const val EXHALE_RIPPLE_END = 0.94f
private const val EXHALE_RIPPLE_SPAN = EXHALE_RIPPLE_END - EXHALE_RIPPLE_START
private const val EXHALE_RIPPLE_RADIUS_START_DP = 3.80f
private const val EXHALE_RIPPLE_RADIUS_SPAN_DP = 3.60f
private const val EXHALE_RIPPLE_STROKE_START_DP = 1.15f
private const val EXHALE_RIPPLE_STROKE_TAPER_DP = 0.42f
private const val EXHALE_RIPPLE_CURVE_EXPONENT = 1.6f
private const val EXHALE_RIPPLE_ALPHA_PEAK = 0.46f
private const val STATIC_INNER_RADIUS_DP = 3.2f
private const val STATIC_INNER_STROKE_DP = 1.60f
private const val STATIC_OUTER_RADIUS_DP = 6.1f
private const val STATIC_OUTER_STROKE_DP = 1.15f
private const val STATIC_OUTER_ALPHA = 0.50f

// Official okou_logomark.xml outer contour centered at (400, 401.5) and normalized by 401.5.
private const val LOGO_CENTER_X = 400f
private const val LOGO_CENTER_Y = 401.5f
private const val LOGO_HALF_EXTENT = 401.5f
private const val OUTER_RADIUS_DP = 7.62f
private const val INNER_TILT_DEGREES = 24.59f
private const val INNER_MAJOR_RATIO = 0.475f
private const val INNER_MINOR_RATIO = 0.320f

internal class ConversationRunningMarkPaths {
    val unitOuter: Path = buildUnitOuterMarkPath()
    val mark: Path = Path().apply { fillType = PathFillType.EvenOdd }
    val inner: Path = Path()
    val matrix: Matrix = Matrix()
}

@Composable
internal fun rememberRunningWaveFrame(
    listState: LazyListState,
    runningKeys: Set<String>,
): LongState {
    val frame = remember { mutableLongStateOf(STATIC_RUNNING_FRAME) }
    val keys = rememberUpdatedState(runningKeys)
    val reducedMotion = rememberUpdatedState(rememberReducedMotion())
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(listState, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            snapshotFlow {
                val active = keys.value
                !reducedMotion.value &&
                    active.isNotEmpty() &&
                    listState.layoutInfo.visibleItemsInfo.any { it.key in active }
            }
                .collectLatest { animate ->
                    if (animate) {
                        try {
                            while (true) withInfiniteAnimationFrameNanos { frame.longValue = it }
                        } finally {
                            frame.longValue = STATIC_RUNNING_FRAME
                        }
                    }
                }
        }
    }
    return frame
}

internal fun runningWavePhase(frameNanos: Long, row: Int): Float {
    val rowDelay = row % WAVE_ROWS * ROW_DELAY_NANOS
    return Math.floorMod(frameNanos % CYCLE_NANOS - rowDelay, CYCLE_NANOS).toFloat() / CYCLE_NANOS
}

@Composable
internal fun ChatRunningWave(frame: LongState, row: Int) {
    val colors = MaterialTheme.colorScheme
    Canvas(Modifier.size(16.dp)) { drawRunningWave(colors, frame.longValue, row) }
}

internal fun DrawScope.drawRunningWave(colors: ColorScheme, frameNanos: Long, row: Int) {
    if (frameNanos == STATIC_RUNNING_FRAME) {
        drawCircle(
            color = colors.primary.copy(alpha = STATIC_OUTER_ALPHA),
            radius = STATIC_OUTER_RADIUS_DP.dp.toPx(),
            style = Stroke(width = STATIC_OUTER_STROKE_DP.dp.toPx()),
        )
        drawCircle(
            color = colors.primary,
            radius = STATIC_INNER_RADIUS_DP.dp.toPx(),
            style = Stroke(width = STATIC_INNER_STROKE_DP.dp.toPx()),
        )
        return
    }

    val phase = runningWavePhase(frameNanos, row)
    val breath = breathEnvelope(phase)
    if (phase >= EXHALE_RIPPLE_START && phase < EXHALE_RIPPLE_END) {
        val progress = ((phase - EXHALE_RIPPLE_START) / EXHALE_RIPPLE_SPAN).coerceIn(0f, 1f)
        val rippleAlpha = EXHALE_RIPPLE_ALPHA_PEAK * sin(progress * BREATH_PI).coerceAtLeast(0f)
        if (rippleAlpha > 0f) {
            val ease = 1f - (1f - progress).pow(EXHALE_RIPPLE_CURVE_EXPONENT)
            val rippleRadius =
                (EXHALE_RIPPLE_RADIUS_START_DP + EXHALE_RIPPLE_RADIUS_SPAN_DP * ease).dp.toPx()
            val rippleStroke =
                (EXHALE_RIPPLE_STROKE_START_DP - EXHALE_RIPPLE_STROKE_TAPER_DP * ease).dp.toPx()
            drawCircle(
                color = colors.primary.copy(alpha = rippleAlpha),
                radius = rippleRadius,
                style = Stroke(width = rippleStroke),
            )
        }
    }

    val innerRadius = (BREATH_INNER_RADIUS_MIN_DP + BREATH_INNER_RADIUS_SPAN_DP * breath).dp.toPx()
    val innerAlpha = BREATH_INNER_ALPHA_MIN + BREATH_INNER_ALPHA_SPAN * breath
    drawCircle(
        color = colors.primary.copy(alpha = innerAlpha),
        radius = innerRadius,
        style = Stroke(width = BREATH_INNER_STROKE_DP.dp.toPx()),
    )
}

private fun breathEnvelope(u: Float): Float {
    val raw =
        if (u < BREATH_INHALE_END) {
            0.5f - 0.5f * cos((u / BREATH_INHALE_END).coerceIn(0f, 1f) * BREATH_PI)
        } else {
            0.5f +
                0.5f *
                    cos(((u - BREATH_INHALE_END) / BREATH_EXHALE_SPAN).coerceIn(0f, 1f) * BREATH_PI)
        }
    return raw.coerceIn(0f, 1f)
}

@Composable
internal fun ConversationRunningMark(frame: LongState) {
    val colors = MaterialTheme.colorScheme
    val paths = remember { ConversationRunningMarkPaths() }
    Canvas(Modifier.size(16.dp)) { drawConversationRunningMark(colors, frame.longValue, paths) }
}

internal fun DrawScope.drawConversationRunningMark(
    colors: ColorScheme,
    frameNanos: Long,
    paths: ConversationRunningMarkPaths = ConversationRunningMarkPaths(),
) {
    val reducedMotion = frameNanos == STATIC_RUNNING_FRAME
    val outerAngleDegrees: Float
    val axisBlend: Float
    if (reducedMotion) {
        outerAngleDegrees = 0f
        axisBlend = 0f
    } else {
        val phase =
            Math.floorMod(frameNanos, CONVERSATION_CYCLE_NANOS).toFloat() / CONVERSATION_CYCLE_NANOS
        val beatIndex = if (phase < 0.5f) 0 else 1
        val beatProgress = if (beatIndex == 0) phase * 2f else (phase - 0.5f) * 2f
        val eased = beatEase(beatProgress)
        outerAngleDegrees = (beatIndex + eased) * 90f
        axisBlend = if (beatIndex == 0) eased else 1f - eased
    }

    val radius = OUTER_RADIUS_DP.dp.toPx()
    val centerX = size.width / 2f
    val centerY = size.height / 2f

    paths.mark.rewind()
    paths.mark.fillType = PathFillType.EvenOdd
    paths.mark.addPath(paths.unitOuter)
    paths.matrix.reset()
    paths.matrix.translate(centerX, centerY)
    paths.matrix.rotateZ(outerAngleDegrees)
    paths.matrix.scale(radius, radius)
    paths.mark.transform(paths.matrix)

    val majorSemiAxis =
        radius * (INNER_MAJOR_RATIO + (INNER_MINOR_RATIO - INNER_MAJOR_RATIO) * axisBlend)
    val minorSemiAxis =
        radius * (INNER_MINOR_RATIO + (INNER_MAJOR_RATIO - INNER_MINOR_RATIO) * axisBlend)
    paths.inner.rewind()
    paths.inner.addOval(Rect(-minorSemiAxis, -majorSemiAxis, minorSemiAxis, majorSemiAxis))
    paths.matrix.reset()
    paths.matrix.translate(centerX, centerY)
    paths.matrix.rotateZ(INNER_TILT_DEGREES)
    paths.inner.transform(paths.matrix)

    paths.mark.addPath(paths.inner)
    drawPath(paths.mark, colors.primary)
}

private fun easeInOutCubic(u: Float): Float =
    if (u < 0.5f) {
        4f * u * u * u
    } else {
        val t = -2f * u + 2f
        1f - (t * t * t) / 2f
    }

private fun easeInOutQuint(u: Float): Float =
    if (u < 0.5f) {
        16f * u * u * u * u * u
    } else {
        val t = -2f * u + 2f
        1f - (t * t * t * t * t) / 2f
    }

private fun beatEase(u: Float): Float = 0.35f * easeInOutCubic(u) + 0.65f * easeInOutQuint(u)

private fun buildUnitOuterMarkPath(): Path =
    Path().apply {
        fun nx(x: Float) = (x - LOGO_CENTER_X) / LOGO_HALF_EXTENT
        fun ny(y: Float) = (y - LOGO_CENTER_Y) / LOGO_HALF_EXTENT

        moveTo(nx(603.905f), ny(167.457f))
        cubicTo(
            nx(589.107f),
            ny(72.5824f),
            nx(507.091f),
            ny(0f),
            nx(408.052f),
            ny(0f),
        )
        lineTo(nx(391.948f), ny(0f))
        cubicTo(
            nx(292.909f),
            ny(0f),
            nx(210.893f),
            ny(72.5824f),
            nx(196.095f),
            ny(167.457f),
        )
        cubicTo(
            nx(84.6763f),
            ny(187.186f),
            nx(0f),
            ny(284.43f),
            nx(0f),
            ny(401.5f),
        )
        cubicTo(
            nx(0f),
            ny(518.57f),
            nx(84.6763f),
            ny(615.814f),
            nx(196.095f),
            ny(635.543f),
        )
        cubicTo(
            nx(210.893f),
            ny(730.418f),
            nx(292.909f),
            ny(803f),
            nx(391.948f),
            ny(803f),
        )
        lineTo(nx(408.052f), ny(803f))
        cubicTo(
            nx(507.091f),
            ny(803f),
            nx(589.107f),
            ny(730.418f),
            nx(603.905f),
            ny(635.543f),
        )
        cubicTo(
            nx(715.324f),
            ny(615.814f),
            nx(800f),
            ny(518.57f),
            nx(800f),
            ny(401.5f),
        )
        cubicTo(
            nx(800f),
            ny(284.43f),
            nx(715.324f),
            ny(187.186f),
            nx(603.905f),
            ny(167.457f),
        )
        close()
    }
