package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.feature.composer.R
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class VoiceMode {
    Message,
    Draft,
    Dictation,
}

// The pending first input and its accepted thread share the same mounted editor.
internal fun ComposerEntry.voiceKey(draftKey: String): String =
    if (draftKey == "new:" && pending != null) "thread:${pending.threadId}" else draftKey

/** A tray can outlive its capture during exit. Retain only the bounded waveform. */
class VoiceWaveform(levels: List<Float> = emptyList()) {
    internal data class Samples(val levels: List<Float>, val lastSampleNanos: Long)

    internal var samples by mutableStateOf(Samples(levels, System.nanoTime()))
        private set

    internal fun append(level: Float, sampleNanos: Long) {
        samples = Samples(samples.levels.takeLast(MaxVoiceLevels - 1) + level, sampleNanos)
    }
}

/** Enough bars for the tray of an expanded tablet window. */
private const val MaxVoiceLevels = 240

internal class VoiceCapture(
    val holding: Boolean,
    val mode: VoiceMode,
    val limitSeconds: Int,
    private val voiceOnly: () -> Boolean = { false },
) {
    val canTranscribe
        get() = !voiceOnly()

    val recorder = VoiceRecorder(limitSeconds, dictationOnly = mode == VoiceMode.Dictation)
    var seconds by mutableIntStateOf(0)
    val waveform = VoiceWaveform()

    var action by mutableStateOf(releaseAction(VoiceAction.Draft))
    var targets: VoiceTargets? = null
    var interrupted = false
        private set

    var discarded = false
        private set

    fun releaseAction(hit: VoiceAction): VoiceAction =
        when {
            mode == VoiceMode.Dictation ->
                if (canTranscribe) VoiceAction.Text else VoiceAction.Draft
            hit == VoiceAction.Text && !canTranscribe -> VoiceAction.Draft
            hit == VoiceAction.Send && mode == VoiceMode.Draft -> VoiceAction.Draft
            else -> hit
        }

    var upload: VoiceOpusUpload? = null

    suspend fun record(file: File): VoiceResult? =
        recorder.record(file, upload) { elapsed, level ->
            seconds = elapsed
            waveform.append(level, System.nanoTime())
        }

    fun finish(action: VoiceAction = VoiceAction.Draft) {
        recorder.finish(action)
    }

    fun interrupt() {
        interrupted = true
        finish()
    }

    /** The tray's ✕: the audio is dropped instead of kept as a draft. */
    fun discard() {
        discarded = true
        finish()
    }
}

private data class VoiceEditorSnapshot(
    val blockId: String?,
    val edit: ComposerTextEdit,
    val destination: DraftSendDestination?,
    val voiceKey: String,
)

/** What a recording joins. It is sent with the draft it was started from, or stays a draft. */
private data class VoiceDraftContent(
    val text: String,
    val mentions: List<ComposerInlineMention>,
    val feedback: List<ComposerFeedbackBlock>,
    val attachments: List<String>,
)

/** Scoped to one live editor. A pending slide-to-send intent is never persisted. */
internal class VoiceInput(
    private var editor: ComposerTextController,
    private var draftKey: String,
    private val service: VoiceService,
    private val playback: VoicePlayback?,
    private val record: suspend (VoiceCapture, File) -> VoiceResult? = VoiceCapture::record,
    private val activeEditor: () -> ComposerTextController = { editor },
    private val voiceOnly: () -> Boolean = { false },
    private val send: () -> Boolean,
) {
    private val model = editor.model
    private val target
        get() = editor.target

    val canTranscribe
        get() = !voiceOnly()

    private val dictationOnly = target.suggestionId != null
    private val voiceService =
        (service as? CanonicalVoiceService)?.withReadGate(model::isVoiceAuthorized) ?: service
    var capture by mutableStateOf<VoiceCapture?>(null)
        private set

    var conversion by mutableStateOf<VoiceTray.Converting?>(null)
        private set

    val converting
        get() = conversion != null

    var insertions by mutableIntStateOf(0)
        private set

    var sending by mutableStateOf(false)
        private set

    var error by mutableIntStateOf(0)
    var savedAtLimit by mutableStateOf<String?>(null)
    val busy
        get() = capture != null || converting || sending

    private var pending: Job? = null

    fun bind(controller: ComposerTextController, key: String) {
        editor = controller
        draftKey = key
    }

    fun interrupt() {
        capture?.interrupt()
        pending?.cancel()
    }

    private fun snapshot(
        target: ComposerTarget = this.target,
        currentEditor: ComposerTextController = activeEditor(),
    ): VoiceEditorSnapshot? {
        val edit = currentEditor.snapshot(target) ?: return null
        val state = model.uiState.value
        val entry = state.entry(target)
        val voiceKey = entry.voiceKey(state.draftKey(target))
        return VoiceEditorSnapshot(
            currentEditor.blockId,
            edit,
            if (voiceKey == "new:") entry.destinationFor(target) else null,
            voiceKey,
        )
    }

    fun start(holding: Boolean, sendAvailable: Boolean = true) {
        if (dictationOnly && !canTranscribe) return
        if (busy || !activeEditor().editingEnabled || playback?.isRecording == true) return
        val input = snapshot()
        val current = model.uiState.value
        if (current.draftKey(target) != draftKey) return
        val entry = current.entry(target)
        val content = current.draftContent()
        if ((dictationOnly || target.fork != null) && entry.pending != null) return
        val limit =
            if (dictationOnly) MaxVoiceSeconds
            else current.attachments(target).voiceCaptureSeconds()
        savedAtLimit = null
        if (limit == 0) {
            error = R.string.voice_limit
            return
        }
        error = 0
        // Neither a receipt nor a chat list refresh may arm Send during a hold.
        val mode =
            when {
                dictationOnly -> VoiceMode.Dictation
                sendAvailable && current.canStartSend(target, entry) -> VoiceMode.Message
                else -> VoiceMode.Draft
            }
        val session = VoiceCapture(holding, mode, limit, voiceOnly)
        capture = session
        model.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            model.draftInput(draftKey, target.key).use { draft ->
                val file = model.newVoiceFile()
                if (!dictationOnly && voiceService is CanonicalVoiceService) {
                    session.upload = VoiceOpusUpload(model.viewModelScope, voiceService::patchVoice)
                }
                var result: VoiceResult? = null
                try {
                    result = captureAudio(session, file)
                    if (session.discarded || !model.isVoiceAuthorized()) return@launch
                    if (result == null) {
                        if (!session.interrupted) error = R.string.voice_record_failed
                        return@launch
                    }
                    val action =
                        when {
                            session.interrupted ||
                                draft.editorTarget(model.uiState.value, target) == null ->
                                VoiceAction.Draft
                            result.action == VoiceAction.Text && !canTranscribe -> VoiceAction.Draft
                            result.action == VoiceAction.Send && mode != VoiceMode.Message ->
                                VoiceAction.Draft
                            else -> result.action
                        }
                    if (action == VoiceAction.Text) {
                        session.upload?.discard()
                        if (session.holding) editor.editor.keyboardRequested = true
                        dictate(input, draft, result, null)
                        return@launch
                    }
                    if (dictationOnly) {
                        if (result.end == VoiceEnd.Interrupted) error = R.string.voice_record_failed
                        return@launch
                    }
                    val key = save(draft, result, session.upload) ?: return@launch
                    if (session.interrupted) return@launch
                    when (result.end) {
                        VoiceEnd.Limit -> savedAtLimit = key
                        VoiceEnd.Interrupted -> error = R.string.voice_partial_saved
                        VoiceEnd.Released ->
                            if (action == VoiceAction.Send && input != null) {
                                sendAfterUpload(key, input, content)
                            }
                    }
                } finally {
                    // The draft owns a completed file. Clean up even when cancellation wins the
                    // dispatch back from the audio thread and no result reaches the composer.
                    if (result?.staged != true) {
                        session.upload?.discard()
                        withContext(NonCancellable + Dispatchers.IO) { file.delete() }
                    }
                }
            }
        }
    }

    private suspend fun captureAudio(session: VoiceCapture, file: File): VoiceResult? =
        try {
            if (!model.isVoiceAuthorized()) null
            else if (playback == null) record(session, file)
            else playback.withCapture { record(session, file) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } finally {
            session.upload?.stop()
            capture = null
        }

    private fun save(
        draft: DraftInput,
        recording: VoiceResult,
        upload: VoiceOpusUpload? = null,
    ): String? {
        if (dictationOnly) return null
        val key = model.addVoice(draft, recording, upload)
        if (key == null) error = R.string.voice_record_failed
        return key
    }

    private fun ComposerState.draftContent() =
        VoiceDraftContent(
            entry(target).text,
            mentions(target),
            draft(target)?.feedbackBlocks.orEmpty(),
            attachments(target).map { it.key },
        )

    private fun sendAfterUpload(
        key: String,
        input: VoiceEditorSnapshot,
        content: VoiceDraftContent,
    ) {
        // A single emission can contain both upload completion and a newer draft. Check
        // the same invariants while waiting and again before handing off to the composer.
        fun ComposerState.pendingClip(): DraftChatAttachment? {
            if (
                draftKey(target) != draftKey ||
                    (input.destination != null &&
                        entry(target).destinationFor(target) != input.destination) ||
                    draftContent() != content.copy(attachments = content.attachments + key)
            )
                return null
            val attachments = attachments(target)
            if (attachments.any { it.failure != null }) return null
            return attachments.last()
        }
        fun unchanged(): Boolean =
            snapshot()?.let { it.copy(edit = it.edit.copy(selection = input.edit.selection)) } ==
                input
        sending = true
        pending =
            model.viewModelScope.launch {
                try {
                    val state =
                        model.uiState.first { state ->
                            val clip = state.pendingClip()
                            clip == null || clip.reference != null
                        }
                    sending = false
                    if (
                        state.pendingClip()?.reference != null &&
                            unchanged() &&
                            state.canSend(target)
                    ) {
                        val _ = send()
                    }
                } finally {
                    sending = false
                }
            }
    }

    fun convert(clip: DraftChatAttachment) {
        if (!canTranscribe) return
        if (busy || !activeEditor().editingEnabled || playback?.isRecording == true) return
        val input = snapshot()
        model.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            model.draftInput(draftKey, target.key).use { draft ->
                dictate(input, draft, null, clip)
            }
        }
    }

    private val textChangedError
        get() = if (dictationOnly) R.string.dictation_changed else R.string.voice_changed

    private suspend fun dictate(
        input: VoiceEditorSnapshot?,
        draft: DraftInput,
        recording: VoiceResult?,
        clip: DraftChatAttachment?,
    ) {
        if (!model.isVoiceAuthorized()) return
        playback?.stopPlayback()
        error = 0
        savedAtLimit = null
        conversion = VoiceTray.Converting()
        pending = currentCoroutineContext().job
        var settled = false
        try {
            if (input == null) {
                error = textChangedError
                return
            }
            if (!canTranscribe) return
            val range = input.edit.selection
            val transcript =
                voiceService.dictate(
                    recording?.file
                        ?: clip?.takeIf { it.staged }?.let { model.attachmentFile(it.key) },
                    clip?.reference?.id,
                    input.edit.content.text,
                    range.min,
                    range.max,
                ) { index, count ->
                    conversion = VoiceTray.Converting(index, count)
                }
            if (!model.isVoiceAuthorized()) {
                settled = true
                return
            }
            if (!canTranscribe) return
            if (transcript.isNullOrBlank()) {
                error =
                    if (dictationOnly) R.string.dictation_no_speech else R.string.voice_no_speech
                return
            }
            val current = model.uiState.value
            val destination = draft.editorTarget(current, target)
            val currentEditor = activeEditor()
            if (
                !currentEditor.editingEnabled ||
                    destination == null ||
                    snapshot(destination, currentEditor) != input ||
                    (clip != null && current.attachments(destination).none { it.key == clip.key })
            ) {
                error = textChangedError
                return
            }
            currentEditor.applyEdit(input.edit.replaceSelection(transcript), destination)
            if (clip != null) model.removeAttachment(clip.key, destination.key)
            insertions++
            settled = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!model.isVoiceAuthorized()) {
                settled = true
                return
            }
            if (failure.isWorkspaceSessionFailure()) {
                if (recording != null) {
                    save(draft, recording)
                    settled = true
                }
                model.reportVoiceFailure(failure)
            } else {
                error =
                    if (
                        failure is VoiceQuotaExceeded ||
                            failure is ApiFailure.Http &&
                                (failure.status == 402 || failure.status == 429)
                    )
                        if (dictationOnly) R.string.dictation_quota else R.string.voice_quota
                    else if (dictationOnly) R.string.dictation_failed
                    else R.string.voice_dictation_failed
            }
        } finally {
            if (!settled && recording != null && model.isVoiceAuthorized()) {
                save(draft, recording)
            }
            pending = null
            conversion = null
        }
    }
}
