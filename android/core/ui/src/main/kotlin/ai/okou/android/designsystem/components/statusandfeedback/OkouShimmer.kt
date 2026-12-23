package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalWindowInfo
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** iOS `OkouMotion.shimmerBand`: the band's width as a share of the group's. */
private const val ShimmerBand = 0.4f
/** iOS `OkouMotion.shimmerStrength`: how much the band lifts the grey. */
private const val ShimmerStrength = 0.6f
/** iOS `OkouMotion.shimmerSlant`, in degrees (clockwise). */
private const val ShimmerSlant = 12f
/** The band starts beyond the leading edge and leaves 1.5 bands past the trailing one: a rest. */
private const val ShimmerTravelBands = 2.5f
/** The Web's `okou-skeleton-pulse`: one breath, and how far it dims. */
private const val SkeletonPulseMillis = 2000L
private const val SkeletonDim = 0.7f

/**
 * iOS `okouShimmer()`: a skeleton group's one motion. A soft band of the page's [ground] at 60 %,
 * slanted 12°, crosses every block left to right every 1.6 s with a short rest, lifting the grey a
 * little without washing it out. The band is at least 96 dp wide and 40 % of the window, which
 * stands in for iOS's group. Every block reads the same frame clock and draws the band in window
 * coordinates, so separate blocks shimmer as one. With reduced motion nothing travels: the blocks
 * breathe 1 → 0.7 → 1 over two seconds.
 */
@Composable
fun Modifier.okouShimmer(ground: Color = MaterialTheme.colorScheme.background): Modifier {
    val reduced = rememberReducedMotion()
    val phase = remember { mutableFloatStateOf(0f) }
    val origin = remember { mutableFloatStateOf(0f) }
    val originY = remember { mutableFloatStateOf(0f) }
    val windowWidth = LocalWindowInfo.current.containerSize.width.toFloat()
    LaunchedEffect(reduced) {
        val period = if (reduced) SkeletonPulseMillis else OkouMotion.shimmerMillis.toLong()
        while (true) {
            withInfiniteAnimationFrameMillis { now ->
                phase.floatValue = (now % period) / period.toFloat()
            }
        }
    }
    if (reduced) {
        return graphicsLayer {
            // 1 → 0.7 → 1, eased like iOS's easeInOut by a cosine.
            val dip = 0.5f - 0.5f * cos(2f * PI.toFloat() * phase.floatValue)
            alpha = 1f - (1f - SkeletonDim) * dip
        }
    }
    val radians = ShimmerSlant * PI.toFloat() / 180f
    val across = Offset(cos(radians), sin(radians))
    return onGloballyPositioned {
        val position = it.positionInRoot()
        origin.floatValue = position.x
        originY.floatValue = position.y
    }
        .drawWithContent {
            drawContent()
            val band = maxOf(windowWidth * ShimmerBand, (OkouSpace.xxxl * 3).toPx())
            val travel = windowWidth + band * ShimmerTravelBands
            // The band's centre line, in this block's coordinates; it leans 12° clockwise.
            val center =
                Offset(
                    -band / 2f + travel * phase.floatValue - origin.floatValue,
                    -originY.floatValue,
                )
            val half = across * (band / 2f)
            drawRect(
                Brush.linearGradient(
                    0f to Color.Transparent,
                    0.5f to ground.copy(alpha = ShimmerStrength),
                    1f to Color.Transparent,
                    start = center - half,
                    end = center + half,
                ),
            )
        }
}
