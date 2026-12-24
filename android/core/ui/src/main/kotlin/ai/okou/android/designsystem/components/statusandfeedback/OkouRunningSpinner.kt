package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberEffectiveLifecycleState
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest

/** iOS's arc: 28 % of the circle while it turns, 70 % held still under reduced motion. */
private const val TurningArc = 0.28f
private const val StillArc = 0.7f
private const val TrackAlpha = 0.2f

/**
 * Shared demand-driven spinner clock provided by `OkouTheme`. A single frame loop runs only while
 * at least one active spinner is attached in a [Lifecycle.State.STARTED] destination and the host
 * lifecycle is at least [Lifecycle.State.STARTED].
 */
internal class OkouRunningSpinnerClock {
    private var activeCount = 0
    private val activeFlow = MutableStateFlow(false)

    internal val turnState: MutableFloatState = mutableFloatStateOf(0f)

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
        check(activeCount > 0) {
            "OkouRunningSpinnerClock.release() called with no active subscribers"
        }
        activeCount--
        if (activeCount == 0) {
            activeFlow.value = false
            turnState.floatValue = 0f
        }
    }
}

internal val LocalOkouRunningSpinnerClock =
    staticCompositionLocalOf<OkouRunningSpinnerClock?> { null }

@Composable
internal fun OkouRunningSpinnerClockDriver(clock: OkouRunningSpinnerClock) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(clock, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            clock.active.collectLatest { isActive ->
                if (isActive) {
                    runSpinnerFrameLoop { turn -> clock.turnState.floatValue = turn }
                }
            }
        }
    }
}

private suspend fun runSpinnerFrameLoop(onTurn: (Float) -> Unit) {
    val period = OkouMotion.runningSpinMillis
    while (true) {
        withInfiniteAnimationFrameMillis { now -> onTurn((now % period) / period.toFloat()) }
    }
}

/**
 * iOS `OkouRunningSpinner`: a chat at work, a `running` (sky-600) arc over 28 % of a circle on a 20
 * % track of the same blue, one turn a second. It is Material's determinate circular indicator
 * turned on the shared frame clock, so every spinner turns in phase, as iOS's shared clock does.
 * Its shape, not its shade, sets it apart from the unread dot. With reduced motion it holds still
 * as a 70 % arc from the top. The stroke is a seventh of the side (at least 1.5 dp), and the side
 * scales with the font from 14 dp. Decorative: the row names the state.
 */
@Composable
fun OkouRunningSpinner(modifier: Modifier = Modifier, size: Dp = OkouIconSize.runningIndicator) {
    val color = LocalOkouColors.current.running
    val reduced = rememberReducedMotion()
    val side = scaledWithBody(size)
    val active = !reduced && rememberEffectiveLifecycleState().isAtLeast(Lifecycle.State.STARTED)
    val sharedClock = LocalOkouRunningSpinnerClock.current
    val turn: FloatState =
        if (sharedClock != null) {
            if (active) {
                DisposableEffect(sharedClock) {
                    sharedClock.acquire()
                    onDispose { sharedClock.release() }
                }
            }
            sharedClock.turnState
        } else {
            val localTurn = remember { mutableFloatStateOf(0f) }
            if (active) {
                LaunchedEffect(Unit) {
                    runSpinnerFrameLoop { value -> localTurn.floatValue = value }
                }
            }
            localTurn
        }
    CircularProgressIndicator(
        progress = { if (reduced) StillArc else TurningArc },
        modifier =
            modifier
                .size(side)
                .clearAndSetSemantics {}
                .graphicsLayer { rotationZ = if (!active) 0f else turn.floatValue * 360f },
        color = color,
        strokeWidth = maxOf(OkouSpace.one + OkouSpace.hairline, side / 7),
        trackColor = color.copy(alpha = TrackAlpha),
        strokeCap = StrokeCap.Round,
        gapSize = 0.dp,
    )
}
