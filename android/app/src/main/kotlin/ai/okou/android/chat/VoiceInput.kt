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

internal class VoiceCapture(val holding: Boolean) {
    val recorder = VoiceRecorder()
    var seconds by mutableIntStateOf(0)
    var levels by mutableStateOf(emptyList<Float>())
    var action by mutableStateOf(VoiceAction.Draft)
    var targets: VoiceTargets? = null
    var interrupted = false

    suspend fun record(): VoiceResult? = recorder.record { elapsed, level ->
        seconds = elapsed
        levels = levels.takeLast(47) + level
    }

    fun finish(action: VoiceAction = VoiceAction.Draft) {
        recorder.finish(action)
    }
}

private data class VoiceEditorSnapshot(
    val text: String,
    val selection: TextRange,
    val mentions: List<ComposerInlineMention>,
    val destination: DraftSendDestination?,
)

/** Scoped to one live editor. A pending slide-to-send intent is never persisted. */
internal class VoiceInput(
    private val editor: ComposerTextController,
    private val draftKey: String,
    private val service: VoiceService,
    private val playback: VoicePlayback?,
    private val record: suspend (VoiceCapture) -> VoiceResult? = VoiceCapture::record,
    private val onHoldToText: () -> Unit = {},
    private val send: () -> Boolean,
) {
    private val model = editor.model
    private val target = editor.target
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

    fun interrupt() {
        capture?.let {
            it.interrupted = true
            it.finish()
        }
        pending?.cancel()
    }

    private fun snapshot(): VoiceEditorSnapshot {
        editor.synchronize()
        val state = model.uiState.value
        val mentions = state.mentions(target)
        return VoiceEditorSnapshot(
            editor.editor.text,
            snapMentionSelection(editor.editor.selection, null, mentions),
            mentions,
            state.entry(target).sendDestination,
        )
    }

    fun start(holding: Boolean) {
        if (busy || !editor.editingEnabled || playback?.recording == true) return
        val input = snapshot()
        val current = model.uiState.value
        if (current.draftKey(target) != draftKey || current.entry(target).pending != null) return
        if (!current.attachments(target).canAddVoice(MaxVoiceCaptureBytes.toLong())) {
            error = R.string.voice_limit
            return
        }
        error = 0
        val session = VoiceCapture(holding)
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
                if (session.interrupted || model.uiState.value.draftKey(target) != draftKey)
                    VoiceAction.Draft
                else result.action
            when (action) {
                VoiceAction.Draft -> save(result.wav)
                VoiceAction.Text -> {
                    if (session.holding) onHoldToText()
                    dictate(input, result.wav, null)
                }
                VoiceAction.Send -> {
                    val key = save(result.wav) ?: return@launch
                    sendAfterUpload(key, input)
                }
            }
        }
    }

    private fun save(wav: ByteArray): String? {
        val key = model.addVoice(draftKey, target.key, wav)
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
                        error = R.string.voice_no_speech
                        return@launch
                    }
                    val current = model.uiState.value
                    if (
                        !editor.editingEnabled ||
                            current.draftKey(target) != draftKey ||
                            current.entry(target).text != input.text ||
                            snapshot() != input ||
                            (clip != null &&
                                current.attachments(target).none { it.key == clip.key })
                    ) {
                        error = R.string.voice_changed
                        return@launch
                    }
                    val text = input.text.replaceRange(range.min, range.max, transcript)
                    val mentions =
                        input.mentions.afterTextEdit(range.min, range.max, transcript.length)
                    editor.editor.replace(text, TextRange(range.min + transcript.length))
                    model.edit(target, text, mentions)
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
                            save(recording)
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
                                R.string.voice_quota
                            else R.string.voice_dictation_failed
                    }
                } finally {
                    if (!settled && recording != null && model.isVoiceAuthorized()) {
                        save(recording)
                    }
                    converting = false
                }
            }
    }
}
