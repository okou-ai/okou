package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberAnimationActive
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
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
    val foreground = tokens.foreground
    val idleColor = tokens.mutedForeground.copy(alpha = 0.35f)
    val moving = isLive && rememberAnimationActive()
    val now = remember { mutableLongStateOf(lastSampleNanos) }
    if (moving) {
        LaunchedEffect(Unit) { while (true) withInfiniteAnimationFrameNanos { now.longValue = it } }
    }
    val latestLevels = rememberUpdatedState(levels)
    val latestSampleNanos = rememberUpdatedState(lastSampleNanos)
    val latestIntervalMillis = rememberUpdatedState(intervalMillis)
    val latestMoving = rememberUpdatedState(moving)
    Spacer(
        modifier
            .clearAndSetSemantics {}
            .drawWithCache {
                if (size.width <= 0f || size.height <= 0f) return@drawWithCache onDrawBehind {}
                val bar = OkouControl.waveformBar.toPx()
                val step = bar + OkouControl.waveformGap.toPx()
                val fade = OkouSpace.xxl.toPx()
                val cornerRadius = CornerRadius(bar / 2f)
                // Bars do not overlap, so a clamped horizontal fade brush on leading bars matches a
                // DstIn mask pixel-for-pixel without an offscreen layer or background coupling.
                val activeFadeBrush =
                    Brush.horizontalGradient(
                        0f to foreground.copy(alpha = 0f),
                        1f to foreground,
                        endX = fade,
                    )
                val idleFadeBrush =
                    Brush.horizontalGradient(
                        0f to idleColor.copy(alpha = 0f),
                        1f to idleColor,
                        endX = fade,
                    )
                onDrawBehind {
                    val currentLevels = latestLevels.value
                    val progress =
                        if (latestMoving.value) {
                            val elapsed = (now.longValue - latestSampleNanos.value) / 1_000_000f
                            (elapsed / latestIntervalMillis.value).coerceIn(0f, 1f)
                        } else 1f
                    val shortest = bar
                    val tallest = size.height
                    val slots = (size.width / step).toInt() + 2
                    for (slot in 0 until slots) {
                        val x = size.width - bar - (slot + progress) * step
                        if (x < -bar) break
                        val index = currentLevels.size - 1 - slot
                        val hasLevel = index >= 0
                        var height = shortest
                        if (hasLevel) {
                            // A gentle curve lifts quiet speech without flattening loud speech.
                            val level = currentLevels[index].coerceIn(0f, 1f).pow(0.8f)
                            height = shortest + level * (tallest - shortest)
                            if (slot == 0) {
                                height = shortest + (height - shortest) * minOf(progress * 2f, 1f)
                            }
                        }
                        val topLeft = Offset(x, (size.height - height) / 2f)
                        val barSize = Size(bar, height)
                        if (x < fade) {
                            drawRoundRect(
                                if (hasLevel) activeFadeBrush else idleFadeBrush,
                                topLeft = topLeft,
                                size = barSize,
                                cornerRadius = cornerRadius,
                            )
                        } else {
                            drawRoundRect(
                                if (hasLevel) foreground else idleColor,
                                topLeft = topLeft,
                                size = barSize,
                                cornerRadius = cornerRadius,
                            )
                        }
                    }
                }
            },
    )
}
