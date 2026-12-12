package ai.okou.android.chat

import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.CubicBezierEasing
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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest

internal const val STATIC_RUNNING_FRAME = -1L
private const val WAVE_ROWS = 12
private const val ROW_DELAY_NANOS = 200_000_000L
private const val CYCLE_NANOS = WAVE_ROWS * ROW_DELAY_NANOS
private val rippleEasing = CubicBezierEasing(0f, 0f, 0.58f, 1f)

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
    val color = colors.secondary
    if (frameNanos == STATIC_RUNNING_FRAME) {
        val stroke = Stroke(1.dp.toPx())
        drawCircle(color, radius = 3.dp.toPx())
        drawCircle(
            color,
            radius = 6.dp.toPx() - stroke.width / 2f,
            alpha = 0.75f,
            style = stroke,
        )
        return
    }
    val phase = runningWavePhase(frameNanos, row)
    val peak = 0.52f
    val centerProgress = if (phase < peak) phase / peak else (1f - phase) / (1f - peak)
    // Smoothstep avoids the cubic Bézier solver's failures near the segment endpoints.
    val centerAmount = centerProgress * centerProgress * (3f - 2f * centerProgress)
    val centerRadius = lerp(2.dp, 4.dp, centerAmount)
    drawCircle(color, radius = centerRadius.toPx())
    val ringWidth = 2.dp
    val outerRadius =
        if (phase < peak) centerRadius + 1.dp + ringWidth
        else lerp(7.dp, 8.dp, rippleEasing.transform((phase - peak) / (1f - peak)))
    drawCircle(
        color,
        radius = (outerRadius - ringWidth / 2f).toPx(),
        alpha = 0.8f * centerAmount,
        style = Stroke(ringWidth.toPx()),
    )
}
