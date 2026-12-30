package ai.okou.android.chat

import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.statusandfeedback.OkouLiveWaveform
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.composer.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp

/** Everything the tray draws, so a catalog page can show it without a microphone. */
sealed interface VoiceTray {
    data class Recording(
        val waveform: VoiceWaveform,
        val canSend: Boolean,
        val canTranscribe: Boolean = true,
        val live: Boolean = true,
        val seconds: Int = 0,
        val limitSeconds: Int = MaxVoiceSeconds,
    ) : VoiceTray

    data class Converting(val index: Int = 0, val count: Int = 0) : VoiceTray

    data object Sending : VoiceTray
}

@Composable
internal fun RecordingWaveform(waveform: VoiceWaveform, modifier: Modifier, live: Boolean = true) {
    val samples = waveform.samples
    OkouLiveWaveform(
        samples.levels,
        samples.lastSampleNanos,
        VoiceLevelMillis,
        modifier,
        isLive = live,
    )
}

// Reserve the same layout for elapsed time and the final minute in every locale.
@Composable
private fun VoiceTray.Recording.needsTimerRow(width: Dp): Boolean {
    val buttons = if (canSend && canTranscribe) 3 else 2
    val room = width - (OkouControl.minimumTarget + OkouSpace.xs) * buttons
    val maxWidth = with(LocalDensity.current) { room.roundToPx().coerceAtLeast(0) }
    val style = voiceTimerStyle()
    val clock = voiceClipTime(limitSeconds)
    val countdown = stringResource(R.string.voice_time_left, "0:00")
    val measurer = rememberTextMeasurer()
    return remember(measurer, style, clock, countdown, maxWidth) {
        val bounds = Constraints(maxWidth = maxWidth)
        measurer.measure(clock, style, maxLines = 1, constraints = bounds).hasVisualOverflow ||
            measurer.measure(countdown, style, maxLines = 2, constraints = bounds).hasVisualOverflow
    }
}

@Composable
private fun VoiceTrayLayout(
    tray: VoiceTray,
    modifier: Modifier,
    controls: @Composable RowScope.(Boolean) -> Unit,
) {
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .heightIn(min = OkouControl.minimumTarget)
            .testTag("voice-input-tray"),
    ) {
        val above = tray is VoiceTray.Recording && tray.needsTimerRow(maxWidth)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (tray is VoiceTray.Recording && above) VoiceTimer(tray.seconds, tray.limitSeconds)
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
            ) {
                controls(above)
            }
        }
    }
}

/**
 * iOS `ComposerVoiceInputTray`: it takes the toolbar's place while a recording runs. Discard sits
 * where `+` was and the waveform fills the middle. If neither sending nor dictation is available,
 * the user can still keep the recording as a draft.
 */
@Composable
fun ComposerVoiceTray(
    tray: VoiceTray,
    onDiscard: () -> Unit,
    onSend: () -> Unit,
    onText: () -> Unit,
    onSaveDraft: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val okou = LocalOkouColors.current
    VoiceTrayLayout(tray, modifier) { timerAbove ->
        IconButton(
            onClick = onDiscard,
            // The recording is already on its way; there is nothing left to throw away.
            enabled = enabled && tray is VoiceTray.Recording,
            colors =
                IconButtonDefaults.iconButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
            modifier = Modifier.size(OkouControl.minimumTarget),
        ) {
            Icon(
                painterResource(UiR.drawable.okou_ic_close),
                stringResource(R.string.voice_discard),
                Modifier.size(OkouIconSize.toolbar),
            )
        }
        if (tray is VoiceTray.Recording) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                if (!timerAbove) VoiceTimer(tray.seconds, tray.limitSeconds)
                RecordingWaveform(
                    tray.waveform,
                    Modifier.weight(1f).height(OkouControl.waveformHeight),
                    live = tray.live,
                )
            }
            if (tray.canSend || !tray.canTranscribe) {
                WithButtonFocusOutline(
                    okou.onPrimaryAction,
                    rippleColor = okou.primaryActionRipple,
                ) {
                    FilledIconButton(
                        onClick = if (tray.canSend) onSend else onSaveDraft,
                        enabled = enabled,
                        shape = CircleShape,
                        colors =
                            IconButtonDefaults.filledIconButtonColors(
                                containerColor = okou.primaryAction,
                                contentColor = okou.onPrimaryAction,
                            ),
                    ) {
                        Icon(
                            painterResource(
                                if (tray.canSend) UiR.drawable.okou_ic_arrow_upward
                                else UiR.drawable.okou_ic_speech_to_text,
                            ),
                            stringResource(
                                if (tray.canSend) R.string.voice_send_recording
                                else R.string.voice_save_draft,
                            ),
                            Modifier.size(OkouIconSize.toolbar),
                        )
                    }
                }
            }
            if (tray.canTranscribe) {
                ComposerBorderedButton(
                    UiR.drawable.okou_ic_check,
                    stringResource(R.string.voice_transcribe),
                    onText,
                    Modifier.testTag("finish-voice-input"),
                    enabled = enabled,
                )
            }
        } else {
            OkouCircularProgressIndicator(
                Modifier.size(OkouIconSize.inline).clearAndSetSemantics {},
                color = okou.tokens.mutedForeground,
                strokeWidth = OkouSpace.two,
            )
            Text(
                when {
                    tray !is VoiceTray.Converting -> stringResource(R.string.voice_uploading)
                    tray.count <= 1 -> stringResource(R.string.voice_converting)
                    else ->
                        stringResource(R.string.voice_converting_segment, tray.index, tray.count)
                },
                Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                color = okou.tokens.mutedForeground,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
