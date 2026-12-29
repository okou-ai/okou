package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.designsystem.components.statusandfeedback.drawOkouRunningIndicator
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest

const val STATIC_RUNNING_FRAME = -1L
private const val WAVE_ROWS = 12
private const val ROW_DELAY_NANOS = 200_000_000L
private const val CYCLE_NANOS = WAVE_ROWS * ROW_DELAY_NANOS

private enum class RunningWaveMode {
    Playing,
    Paused,
    Static,
}

@Composable
fun rememberRunningWaveFrame(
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
                                while (true) {
                                    withInfiniteAnimationFrameNanos { frame.longValue = it }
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

fun runningWavePhase(frameNanos: Long, row: Int): Float {
    val rowDelay = row % WAVE_ROWS * ROW_DELAY_NANOS
    return Math.floorMod(frameNanos % CYCLE_NANOS - rowDelay, CYCLE_NANOS).toFloat() / CYCLE_NANOS
}

/**
 * A running chat's glyph in a list: iOS `OkouRunningIndicator` (the Web's breathing `running` dot
 * and its spreading ring), 14 dp in the row's 16 dp slot. [row] trails the shared 2.4 s cycle by
 * 1/12 per row, so running chats move as a wave; a static [frame] holds the dot still.
 */
@Composable
fun ChatRunningWave(frame: LongState, row: Int) {
    val color = LocalOkouColors.current.running
    Canvas(Modifier.size(16.dp)) { drawRunningWave(color, frame.longValue, row) }
}

internal fun DrawScope.drawRunningWave(color: Color, frameNanos: Long, row: Int) {
    val phase = if (frameNanos == STATIC_RUNNING_FRAME) null else runningWavePhase(frameNanos, row)
    drawOkouRunningIndicator(phase, color, OkouIconSize.runningIndicator)
}
