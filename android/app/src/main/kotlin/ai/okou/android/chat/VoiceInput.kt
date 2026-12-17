package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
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
    var action by mutableStateOf(releaseAction(VoiceAction.Draft))
    var targets: VoiceTargets? = null
    var interrupted = false
        private set

    fun releaseAction(hit: VoiceAction): VoiceAction =
        when (mode) {
            VoiceMode.Message -> hit
            VoiceMode.Draft -> if (hit == VoiceAction.Send) VoiceAction.Draft else hit
            VoiceMode.Dictation -> VoiceAction.Text
        }

    suspend fun record(): VoiceResult? = recorder.record { elapsed, level ->
        seconds = elapsed
        levels = levels.takeLast(47) + level
    }

    fun finish(action: VoiceAction = VoiceAction.Draft) {
        recorder.finish(action)
    }

    fun interrupt() {
        interrupted = true
        finish()
    }
}

private data class VoiceEditorSnapshot(
    val text: String,
    val selection: TextRange,
    val mentions: List<ComposerInlineMention>,
    val destination: DraftSendDestination?,
    val voiceKey: String,
)

/** Scoped to one live editor. A pending slide-to-send intent is never persisted. */
internal class VoiceInput(
    private var editor: ComposerTextController,
    private var draftKey: String,
    private val service: VoiceService,
    private val playback: VoicePlayback?,
    private val record: suspend (VoiceCapture) -> VoiceResult? = VoiceCapture::record,
    private val onHoldToText: () -> Unit = {},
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

    // The first send can be confirmed and acknowledged before Compose rebinds the editor.
    // Resolve its thread from the receipt even after createdThreadId has been cleared.
    private fun ComposerState.recordingTarget(input: VoiceEditorSnapshot): ComposerTarget? {
        if (input.voiceKey != target.key) {
            val receipt = journal?.entries?.get(input.voiceKey)?.receipt
            if (receipt != null) return ComposerTarget(threadId = receipt.threadId)
        }
        return target.takeIf { draftKey(it) == draftKey }
    }

    private fun snapshot(target: ComposerTarget = this.target): VoiceEditorSnapshot {
        editor.synchronize()
        val state = model.uiState.value
        val mentions = state.mentions(target)
        val entry = state.entry(target)
        val voiceKey = entry.voiceKey(state.draftKey(target))
        return VoiceEditorSnapshot(
            editor.editor.text,
            snapMentionSelection(editor.editor.selection, null, mentions),
            mentions,
            entry.sendDestination.takeIf { voiceKey == "new:" },
            voiceKey,
        )
    }

    fun start(holding: Boolean, sendAvailable: Boolean = true) {
        if (busy || !editor.editingEnabled || playback?.recording == true) return
        val input = snapshot()
        val current = model.uiState.value
        if (current.draftKey(target) != draftKey) return
        val entry = current.entry(target)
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
        model.viewModelScope.launch {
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
            if (result == null) {
                if (!session.interrupted) error = R.string.voice_record_failed
                return@launch
            }
            val action =
                when {
                    session.interrupted || model.uiState.value.recordingTarget(input) == null ->
                        VoiceAction.Draft
                    result.action == VoiceAction.Send && mode != VoiceMode.Message ->
                        VoiceAction.Draft
                    else -> result.action
                }
            when (action) {
                VoiceAction.Draft -> save(input, result.wav)
                VoiceAction.Text -> {
                    if (session.holding) onHoldToText()
                    dictate(input, result.wav, null)
                }
                VoiceAction.Send -> {
                    val key = save(input, result.wav) ?: return@launch
                    sendAfterUpload(key, input)
                }
            }
        }
    }

    private fun save(input: VoiceEditorSnapshot, wav: ByteArray): String? {
        if (dictationOnly) return null
        val state = model.uiState.value
        val destination = state.recordingTarget(input)
        val key =
            model.addVoice(
                destination?.let(state::draftKey) ?: draftKey,
                destination?.key ?: target.key,
                wav,
            )
        if (key == null) error = R.string.voice_record_failed
        return key
    }

    private fun sendAfterUpload(key: String, input: VoiceEditorSnapshot) {
        // A single emission can contain both upload completion and a newer draft. Check
        // the same invariants while waiting and again before handing off to the composer.
        fun ComposerState.pendingClip(): DraftChatAttachment? {
            val entry = entry(target)
            if (
                draftKey(target) != draftKey ||
                    entry.sendDestination != input.destination ||
                    entry.text.isNotEmpty() ||
                    mentions(target).isNotEmpty()
            )
                return null
            return attachments(target).singleOrNull()?.takeIf {
                it.key == key && it.failure == null
            }
        }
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
                            input.text.isEmpty() &&
                            input.mentions.isEmpty() &&
                            snapshot() == input &&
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
        if (!busy && editor.editingEnabled && playback?.recording != true)
            dictate(snapshot(), null, clip)
    }

    private fun dictate(
        input: VoiceEditorSnapshot,
        recording: ByteArray?,
        clip: DraftChatAttachment?,
    ) {
        if (!model.isVoiceAuthorized()) return
        playback?.active = null
        error = 0
        converting = true
        pending =
            model.viewModelScope.launch {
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
                        return@launch
                    }
                    val range = input.selection
                    val transcript = voiceService.dictate(wav, input.text, range.min, range.max)
                    if (!model.isVoiceAuthorized()) {
                        settled = true
                        return@launch
                    }
                    if (transcript.isNullOrBlank()) {
                        error =
                            if (dictationOnly) R.string.dictation_no_speech
                            else R.string.voice_no_speech
                        return@launch
                    }
                    val current = model.uiState.value
                    val destination = current.recordingTarget(input)
                    if (
                        !editor.editingEnabled ||
                            destination == null ||
                            current.entry(destination).text != input.text ||
                            snapshot(destination) != input ||
                            (clip != null &&
                                current.attachments(destination).none { it.key == clip.key })
                    ) {
                        error =
                            if (dictationOnly) R.string.dictation_changed
                            else R.string.voice_changed
                        return@launch
                    }
                    val text = input.text.replaceRange(range.min, range.max, transcript)
                    val mentions =
                        input.mentions.afterTextEdit(range.min, range.max, transcript.length)
                    editor.editor.replace(text, TextRange(range.min + transcript.length))
                    model.edit(destination, text, mentions)
                    editor.recordProgrammaticEdit(text)
                    if (clip != null) model.removeAttachment(clip.key)
                    insertions++
                    settled = true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (!model.isVoiceAuthorized()) {
                        settled = true
                        return@launch
                    }
                    if (failure.isWorkspaceSessionFailure()) {
                        if (recording != null) {
                            save(input, recording)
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
                                if (dictationOnly) R.string.dictation_quota
                                else R.string.voice_quota
                            else if (dictationOnly) R.string.dictation_failed
                            else R.string.voice_dictation_failed
                    }
                } finally {
                    if (!settled && recording != null && model.isVoiceAuthorized()) {
                        save(input, recording)
                    }
                    converting = false
                }
            }
    }
}
