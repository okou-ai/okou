package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LiveTransitionLayer
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouLinearProgressIndicator
import ai.okou.android.OkouMotion
import ai.okou.android.R
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.contentFade
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.okouAnimateContentSize
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberReducedMotion
import ai.okou.android.retainLivePageContent
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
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
    activeEditor: () -> ComposerTextController = { controller },
    send: () -> Boolean,
): VoiceControls? {
    val service = controller.model.voiceService ?: return null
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
                activeEditor = { latestActiveEditor() },
            ) {
                latestSend()
            }
        }
    SideEffect { input.bind(controller, draftKey) }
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

// Changes to upload progress or playback must not replace a live player.
internal data class VoicePanel(
    val recording: VoiceCapture?,
    val failure: Int,
    val converting: Boolean,
    val clipKeys: List<String>,
    val summary: Boolean,
    val overLimit: Boolean,
) {
    val empty
        get() = recording == null && failure == 0 && !overLimit && !converting && clipKeys.isEmpty()
}

@Composable
internal fun rememberVoicePanel(
    input: VoiceInput?,
    clips: List<DraftChatAttachment>,
    summary: Boolean,
    overLimit: Boolean = false,
): Transition<VoicePanel> {
    val panel =
        VoicePanel(
            input?.capture?.takeUnless { it.holding },
            input?.error ?: 0,
            input?.converting == true,
            clips.map { it.key },
            summary,
            overLimit,
        )
    return key(input, LocalWindowInfo.current.containerSize, rememberReducedMotion()) {
        updateTransition(panel, label = "Voice composer")
    }
}

// Let a multiline transcript grow from the same bottom edge as the outgoing voice rows.
// Keep typing, selection and the IME on the original editor.
@Composable
internal fun Modifier.voiceEditorMotion(
    input: VoiceInput?,
    panel: Transition<VoicePanel>?,
): Modifier {
    if (input == null || panel == null || rememberReducedMotion()) return this
    val size =
        okouAnimateContentSize(
            alignment = Alignment.BottomStart,
            enabled = panel.currentState.converting || panel.targetState.converting,
        )
    return size.contentFade(input.insertions, resetKey = input)
}

@Composable
internal fun Transition<VoicePanel>.VoiceComposerPanel(
    input: VoiceInput?,
    model: ChatComposerModel,
    clips: List<DraftChatAttachment>,
    enabled: Boolean,
    summary: List<DraftChatAttachment>?,
    source: String? = null,
    openSummary: () -> Unit,
) {
    @Composable
    fun Content(state: VoicePanel, active: Boolean) {
        val rows = retainLivePageContent(active, clips)
        val overview = retainLivePageContent(active, summary)
        Column(Modifier.fillMaxWidth()) {
            VoiceComposerStatus(input, state)
            if (overview != null) ChatDraftAttachmentSummary(overview, rows.size, openSummary)
            else VoiceDrafts(input, model, rows, enabled, source) {}
        }
    }
    if (rememberReducedMotion()) {
        Content(targetState, active = true)
        return
    }
    AnimatedContent(
        transitionSpec = {
            val enter = fadeIn(tween(OkouMotion.Short3, easing = OkouMotion.Enter))
            val exit = fadeOut(tween(OkouMotion.Short3, easing = OkouMotion.Exit))
            (enter togetherWith exit).using(SizeTransform { _, _ -> OkouMotion.ContentSize })
        },
        contentAlignment = Alignment.BottomStart,
    ) { displayed ->
        val active = displayed == this@VoiceComposerPanel.targetState
        if (displayed.empty) {
            Box(Modifier.fillMaxWidth())
        } else
            LiveTransitionLayer(
                active,
                if (active) Lifecycle.State.RESUMED else Lifecycle.State.CREATED,
                Modifier,
            ) {
                Content(displayed, active)
            }
    }
}

@Composable
private fun VoiceComposerStatus(input: VoiceInput?, state: VoicePanel) {
    val active = state.recording
    val failure = state.failure
    if (active != null) {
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
            if (active.mode == VoiceMode.Dictation)
                VoiceButton(UiR.drawable.okou_ic_close, UiR.string.settings_cancel) {
                    active.interrupt()
                }
            else VoiceButton(R.drawable.ic_stop, R.string.voice_stop) { active.finish() }
        }
    }
    if (failure != 0 || state.overLimit) {
        val context = LocalContext.current
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(if (failure != 0) failure else R.string.voice_limit),
                Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            if (failure == R.string.voice_permission) {
                OkouActionButton(
                    label = stringResource(R.string.updates_open_settings),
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
                    enabled = LocalDestinationInteractive.current,
                    treatment = OkouActionTreatment.Text,
                )
            } else if (failure != 0) {
                VoiceButton(UiR.drawable.okou_ic_close, R.string.voice_dismiss) { input?.error = 0 }
            }
        }
    }
    if (state.converting) {
        Text(
            stringResource(R.string.voice_converting),
            Modifier.padding(horizontal = 12.dp, vertical = 4.dp).semantics {
                liveRegion = LiveRegionMode.Polite
            },
            style = MaterialTheme.typography.labelMedium,
        )
        OkouLinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp))
    }
}

@Composable
internal fun VoiceDrafts(
    input: VoiceInput?,
    model: ChatComposerModel,
    clips: List<DraftChatAttachment>,
    enabled: Boolean,
    source: String?,
    onConvert: () -> Unit,
) {
    if (clips.isEmpty()) return
    val canEdit = enabled && input?.busy != true && LocalDestinationInteractive.current
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (clip in clips) key(clip.key) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Box {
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
                            enabled = input?.capture == null && input?.converting != true,
                            status =
                                if (clip.failure == null) null
                                else
                                    { duration ->
                                        VoiceUploadFailure(clip, duration, canEdit) {
                                            model.retryAttachment(clip.key)
                                        }
                                    },
                        )
                        if (input != null) {
                            VoiceButton(
                                R.drawable.ic_speech_to_text,
                                R.string.voice_text,
                                canEdit && (file != null || clip.reference != null),
                            ) {
                                onConvert()
                                input.convert(clip)
                            }
                        }
                        VoiceButton(R.drawable.ic_delete, R.string.voice_delete, canEdit) {
                            model.removeAttachment(clip.key, source)
                            input?.error = 0
                        }
                    }
                    VoiceUploadProgress(
                        clip.failure == null && clip.reference == null,
                        Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }
    }
}

@Composable
private fun VoiceUploadProgress(uploading: Boolean, modifier: Modifier) {
    val bounds = Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(2.dp)
    if (rememberReducedMotion()) {
        if (uploading) OkouLinearProgressIndicator(modifier.then(bounds), reducedMotion = true)
        return
    }
    AnimatedVisibility(
        visible = uploading,
        modifier = modifier,
        enter = fadeIn(tween(OkouMotion.Short3, easing = OkouMotion.Enter)),
        exit = fadeOut(tween(OkouMotion.Short3, easing = OkouMotion.Exit)),
    ) {
        OkouLinearProgressIndicator(bounds, reducedMotion = false)
    }
}

@Composable
private fun VoiceUploadFailure(
    clip: DraftChatAttachment,
    duration: String,
    enabled: Boolean,
    onRetry: () -> Unit,
) {
    val failed = stringResource(R.string.chat_attachment_failed)
    val retry = stringResource(UiR.string.retry)
    val status = if (clip.canRetryUpload) attachmentRetryStatus(failed, retry) else failed
    val action =
        if (clip.canRetryUpload)
            Modifier.clickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClickLabel = retry,
                    onClick = onRetry,
                )
                .semantics { stateDescription = failed }
        else Modifier
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(48.dp).then(action),
        contentAlignment = Alignment.CenterStart,
    ) {
        val style = MaterialTheme.typography.bodySmall
        val timeStyle = MaterialTheme.typography.labelLarge
        val measurer = rememberTextMeasurer()
        fun statusWidth(text: String) = measurer.measure(text, style, softWrap = false).size.width
        val label =
            if (clip.canRetryUpload && statusWidth(status) > constraints.maxWidth) retry else status
        val timeWidth = measurer.measure(duration, timeStyle, softWrap = false).size.width
        val gap = with(LocalDensity.current) { 6.dp.roundToPx() }
        val showTime = statusWidth(label) + timeWidth + gap <= constraints.maxWidth
        Text(
            label,
            style = style,
            color = MaterialTheme.colorScheme.error,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (showTime) Text(duration, Modifier.align(Alignment.CenterEnd), style = timeStyle)
    }
}

@Composable
private fun VoiceButton(icon: Int, label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    WithButtonFocusOutline(MaterialTheme.colorScheme.onSurface) {
        IconButton(
            onClick = onClick,
            enabled = enabled && LocalDestinationInteractive.current,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(painterResource(icon), stringResource(label))
        }
    }
}
