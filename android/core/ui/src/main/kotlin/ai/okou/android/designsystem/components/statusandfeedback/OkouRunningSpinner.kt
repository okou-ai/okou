package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.LocalOkouAnimationClock
import ai.okou.android.animationCycleFraction
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberAnimationActive
import ai.okou.android.rememberReducedMotion
import ai.okou.android.runAnimationFrameMillisLoop
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** iOS's arc: 28 % of the circle while it turns, 70 % held still under reduced motion. */
private const val TurningArc = 0.28f
private const val StillArc = 0.7f
private const val TrackAlpha = 0.2f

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
    val active = rememberAnimationActive(reduced)
    val sharedClock = LocalOkouAnimationClock.current
    val frameMillis: LongState =
        if (sharedClock != null) {
            if (active) {
                DisposableEffect(sharedClock) {
                    sharedClock.acquire()
                    onDispose { sharedClock.release() }
                }
            }
            sharedClock.frameMillisState
        } else {
            val localFrameMillis = remember { mutableLongStateOf(0L) }
            if (active) {
                LaunchedEffect(Unit) {
                    runAnimationFrameMillisLoop { value -> localFrameMillis.longValue = value }
                }
            }
            localFrameMillis
        }
    val periodMillis = OkouMotion.runningSpinMillis.toLong()
    CircularProgressIndicator(
        progress = { if (reduced) StillArc else TurningArc },
        modifier =
            modifier
                .size(side)
                .clearAndSetSemantics {}
                .graphicsLayer {
                    rotationZ =
                        if (active) {
                            animationCycleFraction(frameMillis.longValue, periodMillis) * 360f
                        } else {
                            0f
                        }
                },
        color = color,
        strokeWidth = maxOf(OkouSpace.one + OkouSpace.hairline, side / 7),
        trackColor = color.copy(alpha = TrackAlpha),
        strokeCap = StrokeCap.Round,
        gapSize = 0.dp,
    )
}
