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
    val reducedMotion = frameNanos == STATIC_RUNNING_FRAME
    val amount =
        if (reducedMotion) 0.5f
        else {
            val phase = runningWavePhase(frameNanos, row)
            val peak = 0.52f
            val progress = if (phase < peak) phase / peak else (1f - phase) / (1f - peak)
            progress * progress * (3f - 2f * progress)
        }
    drawCircle(color, radius = lerp(2.5.dp, 3.dp, amount).toPx())
    val ringWidth = 1.5.dp
    val outerRadius = lerp(6.5.dp, 7.5.dp, amount)
    drawCircle(
        color,
        radius = (outerRadius - ringWidth / 2f).toPx(),
        alpha = if (reducedMotion) 1f else 0.8f + 0.2f * amount,
        style = Stroke(ringWidth.toPx()),
    )
}
