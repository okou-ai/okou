package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.rememberDestinationResumed
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

internal class VoiceControls(val input: VoiceInput, val request: (Boolean) -> Unit)

@Composable
internal fun rememberVoiceControls(
    controller: ComposerTextController,
    draftKey: String,
    enabled: Boolean,
    send: () -> Boolean,
): VoiceControls? {
    val service = controller.model.voiceService ?: return null
    val playback = LocalVoicePlayback.current
    val context = LocalContext.current
    val interactive = LocalDestinationInteractive.current && enabled
    val resumed = rememberDestinationResumed()
    val latestSend by rememberUpdatedState(send)
    val input =
        remember(controller, draftKey, playback) {
            VoiceInput(controller, draftKey, service, playback) { latestSend() }
        }
    var requestedHold by remember(input) { mutableStateOf<Boolean?>(null) }
    var startAfterGrant by remember(input) { mutableStateOf(false) }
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
        LaunchedWhenInteractive(input) {
            startAfterGrant = false
            input.start(false)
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
                input.start(holding)
            else {
                requestedHold = holding
                permission.launch(mic)
            }
        }
    }
}

@Composable
internal fun VoiceComposer(
    input: VoiceInput?,
    model: ChatComposerModel,
    clips: List<DraftChatAttachment>,
    enabled: Boolean,
) {
    val active = input?.capture
    val failure = input?.error ?: 0
    if (active != null && !active.holding) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            VoiceTimer(active.seconds)
            VoiceWaveform(active.levels, Modifier.weight(1f).height(32.dp))
            VoiceButton(R.drawable.ic_speech_to_text, R.string.voice_text) {
                active.finish(VoiceAction.Text)
            }
            VoiceButton(R.drawable.ic_stop, R.string.voice_stop) { active.finish() }
        }
    }
    if (failure != 0) {
        val context = LocalContext.current
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(failure),
                Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            if (failure == R.string.voice_permission) {
                TextButton(
                    onClick = {
                        input?.error = 0
                        val intent =
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null),
                            )
                        if (intent.resolveActivity(context.packageManager) != null)
                            context.startActivity(intent)
                    },
                ) {
                    Text(stringResource(R.string.updates_open_settings))
                }
            } else {
                VoiceButton(R.drawable.ic_close, R.string.voice_dismiss) { input?.error = 0 }
            }
        }
    }
    if (input?.converting == true) {
        Text(
            stringResource(R.string.voice_converting),
            Modifier.padding(horizontal = 12.dp, vertical = 4.dp).semantics {
                liveRegion = LiveRegionMode.Polite
            },
            style = MaterialTheme.typography.labelMedium,
        )
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    if (clips.isEmpty()) return
    val canEdit = enabled && input?.busy != true
    Column(
        Modifier.fillMaxWidth()
            .heightIn(max = 136.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (clip in clips) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val file = if (clip.staged) model.attachmentFile(clip.key) else null
                        val seconds =
                            clip.size?.let {
                                ((it - VoiceHeaderBytes + VoiceBytesPerSecond - 1) /
                                        VoiceBytesPerSecond)
                                    .toInt()
                            }
                        VoicePlayer(
                            listOfNotNull(clip.reference?.id),
                            file,
                            seconds,
                            Modifier.weight(1f),
                            enabled = active == null && input?.converting != true,
                        )
                        if (clip.failure == AttachmentFailure.UploadFailed) {
                            VoiceButton(R.drawable.ic_refresh, R.string.retry, canEdit) {
                                model.retryAttachment(clip.key)
                            }
                        }
                        if (input != null) {
                            VoiceButton(
                                R.drawable.ic_speech_to_text,
                                R.string.voice_text,
                                canEdit && (file != null || clip.reference != null),
                            ) {
                                input.convert(clip)
                            }
                        }
                        VoiceButton(R.drawable.ic_delete, R.string.voice_delete, canEdit) {
                            model.removeAttachment(clip.key)
                            input?.error = 0
                        }
                    }
                    if (clip.failure != null) {
                        Text(
                            stringResource(R.string.voice_upload_failed),
                            Modifier.padding(horizontal = 12.dp),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else if (clip.reference == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceButton(icon: Int, label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp)) {
        Icon(painterResource(icon), stringResource(label))
    }
}
