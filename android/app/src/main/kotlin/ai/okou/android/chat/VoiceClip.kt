package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingControlDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** iOS `VoiceClipControl.Style`: a sent message's clip, and the shorter one in the composer. */
internal enum class VoiceClipStyle(
    val width: Dp,
    val height: Dp,
    val inset: Dp,
    val disc: Dp,
    val timeWidth: Dp,
    val bars: Int,
    val barScale: Float,
) {
    Full(245.dp, 48.dp, 12.dp, 32.dp, 48.dp, 22, 1f),
    Compact(136.dp, 44.dp, 8.dp, 26.dp, 33.dp, 7, 0.67f),
}

internal enum class VoiceClipState {
    Ready,
    Loading,
    Playing,
    Paused,
    Failed,
}

/** iOS draws the same bars for every clip: a sign for speech, not a picture of the recording. */
private val VoiceBars =
    listOf(5, 9, 16, 12, 6, 18, 24, 14, 7, 13, 20, 10, 5, 11, 18, 23, 14, 6, 12, 17, 8, 4)

/**
 * iOS `VoiceClipControl`: one pill that plays a recording, with a filled play disc, a waveform that
 * colours as it plays and the time as `0:05`. The whole pill is the target. [seconds] is the time
 * to show (elapsed while playing or paused, otherwise the length) and null shows `–:––`.
 */
@Composable
internal fun VoiceClip(
    style: VoiceClipStyle,
    state: VoiceClipState,
    seconds: Int?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    description: String? = null,
    progress: () -> Float = { 0f },
) {
    val okou = LocalOkouColors.current
    val tokens = okou.tokens
    val shape = if (style == VoiceClipStyle.Full) CircleShape else RoundedCornerShape(12.dp)
    val interactions = remember { MutableInteractionSource() }
    val label =
        stringResource(
            when (state) {
                VoiceClipState.Ready,
                VoiceClipState.Paused -> R.string.voice_play
                VoiceClipState.Playing -> R.string.voice_pause
                VoiceClipState.Loading -> R.string.voice_loading
                VoiceClipState.Failed -> R.string.voice_retry
            },
        )
    val time = seconds?.let(::voiceClipTime) ?: "–:––"
    WithButtonFocusOutline(MaterialTheme.colorScheme.onSurface) {
        Box(
            modifier
                .widthIn(max = style.width)
                .fillMaxWidth()
                .heightIn(min = OkouControl.minimumTarget)
                .clickable(
                    interactionSource = interactions,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .testTag("voice-clip")
                .semantics {
                    contentDescription = label
                    stateDescription = listOfNotNull(time, description).joinToString(", ")
                },
            contentAlignment = Alignment.Center,
        ) {
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = style.height)
                    .clip(shape)
                    // The composer's clip is a control alone on the page; the message's is content.
                    .background(
                        if (style == VoiceClipStyle.Full) tokens.muted else okou.floatingControl,
                    )
                    .border(
                        if (style == VoiceClipStyle.Full)
                            BorderStroke(OkouSpace.hairline, tokens.border)
                        else OkouFloatingControlDefaults.edge,
                        shape,
                    )
                    .indication(interactions, ripple(focusRingShape = shape))
                    .padding(horizontal = style.inset)
                    .clearAndSetSemantics {},
                horizontalArrangement = Arrangement.spacedBy(style.inset),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(style.disc).background(tokens.foreground, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(
                            when (state) {
                                VoiceClipState.Ready,
                                VoiceClipState.Paused -> MediaR.drawable.okou_ic_play_arrow
                                VoiceClipState.Playing -> MediaR.drawable.okou_ic_pause
                                VoiceClipState.Loading -> UiR.drawable.okou_ic_hourglass
                                VoiceClipState.Failed -> UiR.drawable.okou_ic_circle_alert
                            },
                        ),
                        null,
                        Modifier.size(style.disc / 2),
                        tint = tokens.background,
                    )
                }
                Canvas(Modifier.weight(1f).height(VoiceBars.max().dp).testTag("voice-clip-bars")) {
                    val pitch = size.width / style.bars
                    val bar = minOf(OkouControl.waveformBar.toPx(), pitch / 2)
                    val played = progress().coerceIn(0f, 1f) * style.bars
                    for (index in 0 until style.bars) {
                        val height = VoiceBars[index].dp.toPx() * style.barScale
                        val start = pitch * index
                        val x =
                            if (layoutDirection == LayoutDirection.Rtl) size.width - start - bar
                            else start
                        drawRoundRect(
                            if (index < played) okou.voiceProgress else tokens.mutedForeground,
                            topLeft = Offset(x, (size.height - height) / 2f),
                            size = Size(bar, height),
                            cornerRadius = CornerRadius(bar / 2f),
                        )
                    }
                }
                Text(
                    time,
                    Modifier.widthIn(min = style.timeWidth),
                    color = tokens.mutedForeground,
                    style =
                        MaterialTheme.typography.bodySmall.copy(
                            fontSize = 14.sp,
                            fontFeatureSettings = "tnum",
                        ),
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

internal fun voiceClipTime(seconds: Int): String =
    "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
