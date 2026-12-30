package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.contentFade
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.statusandfeedback.OkouBanner
import ai.okou.android.designsystem.components.statusandfeedback.OkouBannerAction
import ai.okou.android.designsystem.components.statusandfeedback.OkouBannerTone
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.composer.R
import ai.okou.android.rememberDestinationResumed
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

internal class VoiceControls(val input: VoiceInput, val request: (Boolean) -> Unit)

@Composable
internal fun rememberVoiceControls(
    controller: ComposerTextController,
    draftKey: String,
    voiceKey: String,
    enabled: Boolean,
    sendAvailable: Boolean,
    activeEditor: ComposerTextController = controller,
    send: () -> Boolean,
): VoiceControls? {
    val service = controller.model.voiceService ?: return null
    val voiceOnly = LocalComposerVoiceOnly.current
    val latestVoiceOnly by rememberUpdatedState(voiceOnly)
    if (voiceOnly && controller.target.suggestionId != null) return null
    val playback = LocalVoicePlayback.current
    val context = LocalContext.current
    val interactive = LocalDestinationInteractive.current && enabled
    val resumed = rememberDestinationResumed()
    val latestActiveEditor by rememberUpdatedState(activeEditor)
    val latestSend by rememberUpdatedState(send)
    val input =
        remember(controller.editor, controller.model, voiceKey, playback) {
            VoiceInput(
                controller,
                draftKey,
                service,
                playback,
                activeEditor = { latestActiveEditor },
                voiceOnly = { latestVoiceOnly },
            ) {
                latestSend()
            }
        }
    SideEffect { input.bind(controller, draftKey) }
    // A permission result belongs to the editor that requested it.
    var requestedHold by remember(input, activeEditor) { mutableStateOf<Boolean?>(null) }
    var startAfterGrant by remember(input, activeEditor) { mutableStateOf(false) }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val hold = requestedHold
            requestedHold = null
            if (hold != null && interactive) {
                if (!granted) input.error = R.string.voice_permission
                else if (hold) input.error = R.string.voice_hold_again else startAfterGrant = true
            }
        }
    if (startAfterGrant && interactive) {
        LaunchedWhenInteractive(input, activeEditor) {
            startAfterGrant = false
            input.start(holding = false, sendAvailable = sendAvailable)
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { input.interrupt() }
    DisposableEffect(input, interactive) {
        onDispose {
            input.interrupt()
            requestedHold = null
            startAfterGrant = false
        }
    }
    LiveDestinationBackHandler(input.capture != null) { input.interrupt() }
    return VoiceControls(input) { holding ->
        if (interactive && resumed && !input.busy && requestedHold == null) {
            val mic = Manifest.permission.RECORD_AUDIO
            if (context.checkSelfPermission(mic) == PackageManager.PERMISSION_GRANTED)
                input.start(holding, sendAvailable)
            else {
                requestedHold = holding
                permission.launch(mic)
            }
        }
    }
}

/** The recording that takes the toolbar's place. A hold draws its own page instead. */
internal fun VoiceInput.tray(): VoiceTray? {
    val capture = capture
    return when {
        capture != null ->
            if (capture.holding) null
            else
                VoiceTray.Recording(
                    capture.waveform,
                    canSend = capture.mode == VoiceMode.Message,
                    canTranscribe = canTranscribe,
                    seconds = capture.seconds,
                    limitSeconds = capture.limitSeconds,
                )
        converting -> conversion
        sending -> VoiceTray.Sending
        else -> null
    }
}

/** Fades a transcript in where it lands; typing, selection and the IME stay on the same editor. */
@Composable
internal fun Modifier.voiceEditorMotion(input: VoiceInput?): Modifier =
    if (input == null) this else contentFade(input.insertions, resetKey = input)

internal fun VoiceInput?.noticeFor(clips: List<DraftChatAttachment>): Int? =
    when {
        this != null && error != 0 -> error
        clips.voiceOverLimit -> R.string.voice_limit
        this != null && clips.any { it.key == savedAtLimit } -> R.string.voice_limit_saved
        else -> null
    }

@Composable
internal fun VoiceNotice(input: VoiceInput?, message: Int?, modifier: Modifier = Modifier) {
    ComposerSlot(message, modifier) { shown ->
        val context = LocalContext.current
        val interactive = LocalDestinationInteractive.current
        OkouBanner(
            message = stringResource(shown),
            icon = UiR.drawable.okou_ic_mic,
            modifier =
                Modifier.testTag("voice-input-status").semantics {
                    liveRegion = LiveRegionMode.Polite
                },
            tone =
                if (shown == R.string.voice_limit_saved) OkouBannerTone.Status
                else OkouBannerTone.Problem,
            onDismiss =
                if (shown == R.string.voice_limit && input?.error != shown) null
                else
                    { ->
                        input?.error = 0
                        input?.savedAtLimit = null
                    },
            actions =
                if (shown != R.string.voice_permission) null
                else
                    { ->
                        OkouBannerAction(
                            stringResource(UiR.string.updates_open_settings),
                            onClick = {
                                if (interactive) input?.error = 0
                                val intent =
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", context.packageName, null),
                                    )
                                try {
                                    context.startActivity(intent)
                                } catch (_: ActivityNotFoundException) {
                                    // No system settings activity available on this device.
                                } catch (_: SecurityException) {
                                    // System settings activity rejected launch.
                                }
                            },
                            enabled = interactive,
                        )
                    },
        )
    }
}

/**
 * iOS `ComposerVoiceDraft`: recordings waiting in the draft, each a short clip with its remove
 * control. They scroll sideways like the attachments, so a draft with many keeps its height.
 */
@Composable
internal fun VoiceDrafts(
    input: VoiceInput?,
    model: ChatComposerModel,
    clips: List<DraftChatAttachment>,
    enabled: Boolean,
    source: String?,
    modifier: Modifier = Modifier,
    horizontalContentPadding: Dp = 0.dp,
    onConvert: () -> Unit = {},
) {
    if (clips.isEmpty()) return
    val canEdit = enabled && input?.busy != true
    LazyRow(
        modifier.fillMaxWidth().testTag("voice-drafts"),
        contentPadding = PaddingValues(horizontal = horizontalContentPadding),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(clips, key = { it.key }) { clip ->
            VoiceDraft(
                clip,
                input,
                model,
                canEdit,
                playable = input?.capture == null && input?.converting != true,
                convert = {
                    onConvert()
                    input?.convert(clip)
                },
                remove = {
                    model.removeAttachment(clip.key, source)
                    input?.error = 0
                },
            )
        }
    }
}

@Composable
private fun VoiceDraft(
    clip: DraftChatAttachment,
    input: VoiceInput?,
    model: ChatComposerModel,
    canEdit: Boolean,
    playable: Boolean,
    convert: () -> Unit,
    remove: () -> Unit,
) {
    val file = if (clip.staged) model.attachmentFile(clip.key) else null
    val failure = clip.failure
    val failed = failure != null
    Row(
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VoiceDraftPlayer(
            fileId = clip.reference?.id,
            localFile = file,
            durationSeconds = clip.voiceDurationSeconds,
            enabled = if (failed) canEdit && clip.canRetryUpload else playable,
            onRetry = if (failed) ({ model.retryAttachment(clip.key) }) else null,
        )
        if (failure != null)
            Text(
                stringResource(failure.messageRes()),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelSmall,
            )
        else if (clip.reference == null) {
            val uploading = stringResource(R.string.voice_uploading)
            OkouCircularProgressIndicator(
                Modifier.padding(horizontal = OkouSpace.xs).size(OkouIconSize.inline).semantics {
                    contentDescription = uploading
                },
                color = LocalOkouColors.current.tokens.mutedForeground,
                strokeWidth = OkouSpace.two,
            )
        }
        if (input?.canTranscribe == true)
            VoiceButton(
                UiR.drawable.okou_ic_speech_to_text,
                R.string.voice_text,
                canEdit && (file != null || clip.reference != null),
                convert,
            )
        VoiceButton(UiR.drawable.okou_ic_circle_x, R.string.voice_delete, canEdit, remove)
    }
}

@Composable
private fun VoiceButton(icon: Int, label: Int, enabled: Boolean, onClick: () -> Unit) {
    val interactive = LocalDestinationInteractive.current
    IconButton(
        onClick = { if (interactive) onClick() },
        enabled = enabled,
        colors =
            IconButtonDefaults.iconButtonColors(
                contentColor = LocalOkouColors.current.tokens.mutedForeground,
            ),
        modifier = Modifier.size(OkouControl.minimumTarget),
    ) {
        Icon(painterResource(icon), stringResource(label), Modifier.size(OkouIconSize.toolbar))
    }
}
