package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal enum class VoiceMode {
    Message,
    Draft,
    Dictation,
}

// The pending first input and its accepted thread share the same mounted editor.
internal fun ComposerEntry.voiceKey(draftKey: String): String =
    if (draftKey == "new:" && pending != null) "thread:${pending.threadId}" else draftKey

internal class VoiceCapture(val holding: Boolean, val mode: VoiceMode = VoiceMode.Message) {
    val recorder = VoiceRecorder(dictationOnly = mode == VoiceMode.Dictation)
    var seconds by mutableIntStateOf(0)
    var levels by mutableStateOf(emptyList<Float>())
        private set

    /** When the newest of [levels] arrived, on the frame clock. */
    var lastSampleNanos by mutableLongStateOf(System.nanoTime())
        private set

    var action by mutableStateOf(releaseAction(VoiceAction.Draft))
    var targets: VoiceTargets? = null
    var interrupted = false
        private set

    var discarded = false
        private set

    fun releaseAction(hit: VoiceAction): VoiceAction =
        when (mode) {
            VoiceMode.Message -> hit
            VoiceMode.Draft -> if (hit == VoiceAction.Send) VoiceAction.Draft else hit
            VoiceMode.Dictation -> VoiceAction.Text
        }

    suspend fun record(): VoiceResult? = recorder.record { elapsed, level ->
        seconds = elapsed
        levels = levels.takeLast(MaxVoiceLevels - 1) + level
        lastSampleNanos = System.nanoTime()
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

/** Enough bars for the tray of an expanded tablet window. */
private const val MaxVoiceLevels = 240

private data class VoiceEditorSnapshot(
    val blockId: String?,
    val text: String,
    val selection: TextRange,
    val mentions: List<ComposerInlineMention>,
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
    private val record: suspend (VoiceCapture) -> VoiceResult? = VoiceCapture::record,
    private val activeEditor: () -> ComposerTextController = { editor },
    private val send: () -> Boolean,
) {
    private val model = editor.model
    private val target
        get() = editor.target

    private val dictationOnly = target.suggestionId != null
    private val voiceService =
        (service as? CanonicalVoiceService)?.withReadGate(model::isVoiceAuthorized) ?: service
    var capture by mutableStateOf<VoiceCapture?>(null)
        private set

    var converting by mutableStateOf(false)
        private set

    var insertions by mutableIntStateOf(0)
        private set

    var sending by mutableStateOf(false)
        private set

    var error by mutableIntStateOf(0)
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

    private fun snapshot(target: ComposerTarget = this.target): VoiceEditorSnapshot {
        val currentEditor = activeEditor()
        currentEditor.synchronize()
        val state = model.uiState.value
        val mentions = currentEditor.committedMentions(state, target)
        val entry = state.entry(target)
        val voiceKey = entry.voiceKey(state.draftKey(target))
        return VoiceEditorSnapshot(
            currentEditor.blockId,
            currentEditor.editor.text,
            snapMentionSelection(currentEditor.editor.selection, null, mentions),
            mentions,
            entry.sendDestination.takeIf { voiceKey == "new:" },
            voiceKey,
        )
    }

    fun start(holding: Boolean, sendAvailable: Boolean = true) {
        if (busy || !activeEditor().editingEnabled || playback?.recording == true) return
        val input = snapshot()
        val current = model.uiState.value
        if (current.draftKey(target) != draftKey) return
        val entry = current.entry(target)
        val content = current.draftContent()
        if ((dictationOnly || target.fork != null) && entry.pending != null) return
        if (
            !dictationOnly &&
                !current.attachments(target).canAddVoice(MaxVoiceCaptureBytes.toLong())
        ) {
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
        val session = VoiceCapture(holding, mode)
        capture = session
        model.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            model.draftInput(draftKey, target.key).use { draft ->
                playback?.active = session
                val result =
                    try {
                        record(session)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    } finally {
                        if (playback != null && playback.active === session) playback.active = null
                        capture = null
                    }
                if (session.discarded) return@launch
                if (result == null) {
                    if (!session.interrupted) error = R.string.voice_record_failed
                    return@launch
                }
                val action =
                    when {
                        session.interrupted ||
                            draft.editorTarget(model.uiState.value, target) == null ->
                            VoiceAction.Draft
                        result.action == VoiceAction.Send && mode != VoiceMode.Message ->
                            VoiceAction.Draft
                        else -> result.action
                    }
                when (action) {
                    VoiceAction.Draft -> save(draft, result.wav)
                    VoiceAction.Text -> {
                        if (session.holding) editor.editor.keyboardRequested = true
                        dictate(input, draft, result.wav, null)
                    }
                    VoiceAction.Send -> {
                        val key = save(draft, result.wav) ?: return@launch
                        sendAfterUpload(key, input, content)
                    }
                }
            }
        }
    }

    private fun save(draft: DraftInput, wav: ByteArray): String? {
        if (dictationOnly) return null
        val key = model.addVoice(draft, wav)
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
                    entry(target).sendDestination != input.destination ||
                    draftContent() != content.copy(attachments = content.attachments + key)
            )
                return null
            val attachments = attachments(target)
            if (attachments.any { it.failure != null }) return null
            return attachments.last()
        }
        fun unchanged(): Boolean = snapshot().copy(selection = input.selection) == input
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
        if (busy || !activeEditor().editingEnabled || playback?.recording == true) return
        val input = snapshot()
        model.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            model.draftInput(draftKey, target.key).use { draft ->
                dictate(input, draft, null, clip)
            }
        }
    }

    private suspend fun dictate(
        input: VoiceEditorSnapshot,
        draft: DraftInput,
        recording: ByteArray?,
        clip: DraftChatAttachment?,
    ) {
        if (!model.isVoiceAuthorized()) return
        playback?.active = null
        error = 0
        converting = true
        pending = currentCoroutineContext().job
        var settled = false
        try {
            val wav =
                recording
                    ?: voiceService.readClip(
                        clip?.takeIf { it.staged }?.let { model.attachmentFile(it.key) },
                        clip?.reference?.id,
                    )
            if (!model.isVoiceAuthorized()) {
                settled = true
                return
            }
            val range = input.selection
            val transcript = voiceService.dictate(wav, input.text, range.min, range.max)
            if (!model.isVoiceAuthorized()) {
                settled = true
                return
            }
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
                    currentEditor.blockId != input.blockId ||
                    currentEditor.committedText(current, destination) != input.text ||
                    snapshot(destination) != input ||
                    (clip != null && current.attachments(destination).none { it.key == clip.key })
            ) {
                error = if (dictationOnly) R.string.dictation_changed else R.string.voice_changed
                return
            }
            val text = input.text.replaceRange(range.min, range.max, transcript)
            val mentions = input.mentions.afterTextEdit(range.min, range.max, transcript.length)
            currentEditor.editor.replace(text, TextRange(range.min + transcript.length))
            currentEditor.commitEdit(text, mentions, destination)
            currentEditor.recordProgrammaticEdit(text)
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
            converting = false
        }
    }
}
