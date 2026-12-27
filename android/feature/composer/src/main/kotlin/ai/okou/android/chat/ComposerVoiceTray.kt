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
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow

enum class VoiceTrayPhase {
    Recording,
    Converting,
    Sending,
}

/** Everything the tray draws, so a catalog page can show it without a microphone. */
data class VoiceTray(
    val phase: VoiceTrayPhase,
    val levels: List<Float> = emptyList(),
    val lastSampleNanos: Long = 0L,
    /** The recording may go out as a voice message, rather than only become text. */
    val canSend: Boolean = false,
    val canTranscribe: Boolean = true,
    val live: Boolean = true,
)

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
    val recording = tray.phase == VoiceTrayPhase.Recording
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = OkouControl.minimumTarget)
            .testTag("voice-input-tray"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
    ) {
        IconButton(
            onClick = onDiscard,
            // The recording is already on its way; there is nothing left to throw away.
            enabled = enabled && recording,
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
        if (recording) {
            OkouLiveWaveform(
                tray.levels,
                tray.lastSampleNanos,
                VoiceLevelMillis,
                Modifier.weight(1f).height(OkouControl.waveformHeight),
                isLive = tray.live,
            )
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
                stringResource(
                    if (tray.phase == VoiceTrayPhase.Converting) R.string.voice_converting
                    else R.string.voice_uploading,
                ),
                Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                color = okou.tokens.mutedForeground,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
