package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.rememberAnimationActive
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private const val MarkRatio = 800f / 803f
private const val SweepMillis = 2_400

/** The wedge starts over 12 o'clock; a sweep gradient starts at 3 o'clock. */
private const val SweepStart = -166.5f

/** Web's wedge: 153° wide with smoothstep edges, clear across its middle 27°. */
private val Wedge: Array<Pair<Float, Color>> =
    listOf(
            0f to 0f,
            10.5f to 0.074f,
            21f to 0.259f,
            31.5f to 0.5f,
            42f to 0.741f,
            52.5f to 0.926f,
            63f to 1f,
            90f to 1f,
            100.5f to 0.926f,
            111f to 0.741f,
            121.5f to 0.5f,
            132f to 0.259f,
            142.5f to 0.074f,
            153f to 0f,
            360f to 0f,
        )
        .map { (degrees, alpha) -> degrees / 360f to Color.Black.copy(alpha = alpha) }
        .toTypedArray()

/**
 * Web's boot mark (`app-bootstrap-skeleton__mark`): the Okou mark in product gray, its brand
 * texture shown only under a soft wedge that turns every 2.4 s. The launch screen draws the same
 * one (`avd_okou_splash`), so the app takes over without a change. With motion reduced the textured
 * mark stands still.
 */
@Composable
fun OkouLoadingMark(modifier: Modifier = Modifier, width: Dp = 56.dp) {
    val okou = LocalOkouColors.current
    val ground = if (okou.dark) okou.tokens.gray300 else okou.tokens.gray200
    val ink = if (okou.dark) okou.tokens.gray500 else okou.tokens.gray400
    val mark = painterResource(R.drawable.okou_logomark)
    val texture = painterResource(R.drawable.okou_loading_texture)
    val turn =
        if (!rememberAnimationActive()) null
        else
            rememberInfiniteTransition(label = "loading mark")
                .animateFloat(
                    0f,
                    360f,
                    infiniteRepeatable(tween(SweepMillis, easing = LinearEasing)),
                    label = "sweep",
                )
    Box(
        modifier.width(width).aspectRatio(MarkRatio).drawWithCache {
            onDrawBehind {
                with(mark) { draw(size, colorFilter = ColorFilter.tint(ground)) }
            }
        },
    ) {
        Box(
            Modifier.matchParentSize()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithCache {
                    val wedge = Brush.sweepGradient(*Wedge)
                    val tint = ColorFilter.tint(ink)
                    // Wide enough to cover the mark at every angle.
                    val reach = Offset(-size.width / 4, -size.height / 4)
                    val cover = Size(size.width * 1.5f, size.height * 1.5f)
                    onDrawBehind {
                        with(texture) { draw(size, colorFilter = tint) }
                        if (turn != null) {
                            rotate(SweepStart + turn.value) {
                                drawRect(wedge, reach, cover, blendMode = BlendMode.DstIn)
                            }
                        }
                    }
                },
        )
    }
}
