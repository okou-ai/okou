package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.designsystem.components.statusandfeedback.drawOkouRunningIndicator
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.okouBrandColorScheme
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.abs
import kotlinx.coroutines.flow.collectLatest

internal const val STATIC_RUNNING_FRAME = -1L
// Pace shared running indicators at ~30 fps across 60/90/120 Hz vsyncs (matching iOS
// `OkouThinkingMark`'s 1/30 s interval) without dropping to 20 fps on slight vsync jitter.
private const val RUNNING_FRAME_INTERVAL_NANOS = 30_000_000L
private const val WAVE_ROWS = 12
private const val ROW_DELAY_NANOS = 200_000_000L
private const val CYCLE_NANOS = WAVE_ROWS * ROW_DELAY_NANOS
private const val CONVERSATION_CYCLE_NANOS = 1_600_000_000L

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

private enum class RunningWaveMode {
    Playing,
    Paused,
    Static,
}

private fun shouldPublishRunningFrame(now: Long, lastPublished: Long): Boolean =
    lastPublished == STATIC_RUNNING_FRAME ||
        now - lastPublished >= RUNNING_FRAME_INTERVAL_NANOS ||
        now < lastPublished

@Composable
internal fun rememberRunningWaveFrame(
    listState: LazyListState,
    runningKeys: Set<String>,
): LongState {
    val frame = remember { mutableLongStateOf(STATIC_RUNNING_FRAME) }
    val keys = rememberUpdatedState(runningKeys)
    val reducedMotion = rememberUpdatedState(rememberReducedMotion())
    val interactive = rememberUpdatedState(LocalDestinationInteractive.current)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(listState, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                snapshotFlow {
                    val active = keys.value
                    when {
                        reducedMotion.value ||
                            active.isEmpty() ||
                            listState.layoutInfo.visibleItemsInfo.none { it.key in active } ->
                            RunningWaveMode.Static
                        !interactive.value -> RunningWaveMode.Paused
                        else -> RunningWaveMode.Playing
                    }
                }
                    .collectLatest { mode ->
                        when (mode) {
                            RunningWaveMode.Static -> frame.longValue = STATIC_RUNNING_FRAME
                            RunningWaveMode.Paused -> Unit
                            RunningWaveMode.Playing -> {
                                var lastPublished = STATIC_RUNNING_FRAME
                                while (true) {
                                    withInfiniteAnimationFrameNanos { now ->
                                        if (shouldPublishRunningFrame(now, lastPublished)) {
                                            lastPublished = now
                                            frame.longValue = now
                                        }
                                    }
                                }
                            }
                        }
                    }
            } finally {
                frame.longValue = STATIC_RUNNING_FRAME
            }
        }
    }
    return frame
}

internal fun runningWavePhase(frameNanos: Long, row: Int): Float {
    val rowDelay = row % WAVE_ROWS * ROW_DELAY_NANOS
    return Math.floorMod(frameNanos % CYCLE_NANOS - rowDelay, CYCLE_NANOS).toFloat() / CYCLE_NANOS
}

/**
 * A running chat's glyph in a list: iOS `OkouRunningIndicator` (the Web's breathing `running` dot
 * and its spreading ring), 14 dp in the row's 16 dp slot. [row] trails the shared 2.4 s cycle by
 * 1/12 per row, so running chats move as a wave; a static [frame] holds the dot still.
 */
@Composable
internal fun ChatRunningWave(frame: LongState, row: Int) {
    val color = LocalOkouColors.current.running
    Canvas(Modifier.size(16.dp)) { drawRunningWave(color, frame.longValue, row) }
}

internal fun DrawScope.drawRunningWave(colors: ColorScheme, frameNanos: Long, row: Int) =
    drawRunningWave(colors.primary, frameNanos, row)

internal fun DrawScope.drawRunningWave(color: Color, frameNanos: Long, row: Int) {
    val phase = if (frameNanos == STATIC_RUNNING_FRAME) null else runningWavePhase(frameNanos, row)
    drawOkouRunningIndicator(phase, color, OkouIconSize.runningIndicator)
}

@Composable
internal fun ConversationRunningMark(frame: LongState) {
    val colors = okouBrandColorScheme()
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
    val majorAxisScale: Float
    if (reducedMotion) {
        outerAngleDegrees = 0f
        majorAxisScale = 1f
    } else {
        val phase =
            Math.floorMod(frameNanos, CONVERSATION_CYCLE_NANOS).toFloat() / CONVERSATION_CYCLE_NANOS
        val beatIndex = if (phase < 0.5f) 0 else 1
        val beatProgress = if (beatIndex == 0) phase * 2f else (phase - 0.5f) * 2f
        val eased = beatEase(beatProgress)
        outerAngleDegrees = (beatIndex + eased) * 90f
        majorAxisScale = abs(2f * eased - 1f)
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
        radius * (INNER_MINOR_RATIO + (INNER_MAJOR_RATIO - INNER_MINOR_RATIO) * majorAxisScale)
    val minorSemiAxis = radius * INNER_MINOR_RATIO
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
