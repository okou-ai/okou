package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlin.math.pow

/**
 * iOS `OkouLiveWaveform`: a live dictation waveform, as ChatGPT and Voice Memos draw one. A 3 dp
 * bar per level sample, 2 dp apart, the newest entering at the trailing edge while the strip glides
 * toward the leading edge and fades out over its first 24 dp. Slots before the first sample are
 * dots on the baseline in 35 % `muted-foreground`, so the strip has its full length from the first
 * frame. The newest bar grows into its height over the first half of its interval, and the strip
 * moves every frame rather than once per sample. Static with reduced motion or when not [isLive].
 *
 * [levels] run from 0 to 1, oldest first; [lastSampleNanos] is when the newest arrived, on the
 * `System.nanoTime` clock the frame clock uses; the strip moves one bar per [intervalMillis].
 */
@Composable
fun OkouLiveWaveform(
    levels: List<Float>,
    lastSampleNanos: Long,
    intervalMillis: Long,
    modifier: Modifier = Modifier,
    isLive: Boolean = true,
) {
    val tokens = LocalOkouColors.current.tokens
    val moving = isLive && !rememberReducedMotion()
    val now = remember { mutableLongStateOf(lastSampleNanos) }
    if (moving) {
        LaunchedEffect(Unit) { while (true) withInfiniteAnimationFrameNanos { now.longValue = it } }
    }
    Canvas(
        modifier
            .clearAndSetSemantics {}
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
    ) {
        val bar = OkouControl.waveformBar.toPx()
        val step = bar + OkouControl.waveformGap.toPx()
        val progress =
            if (moving) {
                val elapsed = (now.longValue - lastSampleNanos) / 1_000_000f
                (elapsed / intervalMillis).coerceIn(0f, 1f)
            } else 1f
        val shortest = bar
        val tallest = size.height
        val slots = (size.width / step).toInt() + 2
        for (slot in 0 until slots) {
            val x = size.width - bar - (slot + progress) * step
            if (x < -bar) break
            val index = levels.size - 1 - slot
            var height = shortest
            var color = tokens.mutedForeground.copy(alpha = 0.35f)
            if (index >= 0) {
                // A gentle curve lifts quiet speech without flattening loud speech.
                val level = levels[index].coerceIn(0f, 1f).pow(0.8f)
                height = shortest + level * (tallest - shortest)
                if (slot == 0) height = shortest + (height - shortest) * minOf(progress * 2f, 1f)
                color = tokens.foreground
            }
            drawRoundRect(
                color,
                topLeft = Offset(x, (size.height - height) / 2f),
                size = Size(bar, height),
                cornerRadius = CornerRadius(bar / 2f),
            )
        }
        // The leading 24 dp fade out.
        val fade = OkouSpace.xxl.toPx()
        drawRect(
            Brush.horizontalGradient(0f to Color.Transparent, 1f to Color.Black, endX = fade),
            size = Size(fade, size.height),
            blendMode = BlendMode.DstIn,
        )
    }
}
