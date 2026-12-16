package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.state.JournalEditor
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class VoiceInputTest : ChatComposerModelTestFixture() {
    private val wave = encodeVoiceWav(ShortArray(3200), 3200)

    private class Speech(private val transcript: String?) : VoiceService {
        override suspend fun resolve(fileId: String): HttpUrl = error("Unexpected playback")

        override suspend fun readClip(file: File?, fileId: String?): ByteArray =
            error("Unexpected download")

        override suspend fun dictate(wav: ByteArray, text: String, start: Int, end: Int) =
            transcript
    }

    @Test
    fun dictationReplacesOnlyTheSelectionAndNeverUploadsOrSends() = check { service, _, create ->
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        val text = "before old after"
        model.edit(existing, text)
        val editor = JournalEditor(TextFieldState(text, TextRange(7, 10)))
        val voice =
            VoiceInput(
                ComposerTextController(editor, model, existing),
                existing.key,
                Speech("new"),
                null,
                record = { VoiceResult(wave, VoiceAction.Text) },
            ) {
                error("Transcript must not send")
            }
        voice.start(false)
        advanceUntilIdle()
        assertEquals("before new after", editor.text)
        assertEquals(TextRange(10), editor.selection)
        assertEquals(editor.text, model.uiState.value.entry(existing).text)
        assertTrue(model.uiState.value.attachments(existing).isEmpty())
        assertTrue(service.requests.isEmpty())
    }

    @Test
    fun directSendWaitsForPrivateClipAndDispatchesOnce() = check { service, _, create ->
        service.enableAttachments()
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        val sent = CompletableDeferred<Unit>()
        val voice =
            VoiceInput(
                ComposerTextController(JournalEditor(TextFieldState()), model, existing),
                existing.key,
                Speech(null),
                null,
                record = { VoiceResult(wave, VoiceAction.Send) },
            ) {
                model.send(existing)
                sent.complete(Unit)
            }
        voice.start(true)
        voice.start(true)
        sent.await()
        advanceUntilIdle()
        val request = service.requests.single()
        assertEquals(true, request.hasTextContent)
        val blocks =
            projectUserMessageBlocks(
                kotlinx.serialization.json.Json.encodeToJsonElement(
                    ai.okou.android.api.generated.SendRequestVariant1UserMessage.serializer(),
                    request.userMessage,
                ),
            )
        assertEquals(HistoryBlockKind.Voice, blocks.single().kind)
        assertTrue(isStrictUuid(blocks.single().voiceClipIds.single()))
    }

    @Test
    fun changingTheDestinationWhileRecordingDisarmsTheRelease() = check { service, _, create ->
        service.enableAttachments()
        val model = create(false, identity)
        val target = ComposerTarget()
        model.open(target)
        runCurrent()
        val recording = CompletableDeferred<VoiceResult>()
        val voice =
            VoiceInput(
                ComposerTextController(JournalEditor(TextFieldState()), model, target),
                model.uiState.value.draftKey(target),
                Speech(null),
                null,
                record = { recording.await() },
            ) {
                error("A changed destination requires a fresh send")
            }
        voice.start(true)
        runCurrent()
        val destination = DraftSendDestination(projectName = "New project")
        model.selectDestination(target, destination)
        recording.complete(VoiceResult(wave, VoiceAction.Send))
        val ready = model.uiState.first { it.attachments(target).singleOrNull()?.reference != null }
        advanceUntilIdle()
        assertEquals(destination, ready.entry(target).sendDestination)
        assertTrue(ready.canSend(target))
        assertFalse(voice.busy)
        assertTrue(service.firstInputs.isEmpty())
    }

    @Test
    fun silenceKeepsOriginalAudioAndTextWithoutDispatch() = check { service, _, create ->
        service.enableAttachments()
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        model.edit(existing, "Keep")
        val editor = JournalEditor(TextFieldState("Keep", TextRange(0, 4)))
        val voice =
            VoiceInput(
                ComposerTextController(editor, model, existing),
                existing.key,
                Speech(null),
                null,
                record = { VoiceResult(wave, VoiceAction.Text) },
            ) {
                error("Nothing should be sent")
            }
        voice.start(false)
        val ready =
            model.uiState.first { it.attachments(existing).singleOrNull()?.reference != null }
        val clip = ready.attachments(existing).single()
        assertEquals("Keep", editor.text)
        assertEquals(TextRange(0, 4), editor.selection)
        assertTrue(clip.voice)
        val file = model.attachmentFile(clip.key)
        assertTrue(file.readBytes().contentEquals(wave))
        assertEquals(List(48) { 0f }, voicePreview(file))
        assertTrue(service.requests.isEmpty())
    }

    @Test
    fun interruptionDisarmsSendAndDraftCanBeRestoredAndRemoved() = check { service, _, create ->
        service.enableAttachments()
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        val pending = CompletableDeferred<VoiceResult>()
        val voice =
            VoiceInput(
                ComposerTextController(JournalEditor(TextFieldState()), model, existing),
                existing.key,
                Speech(null),
                null,
                record = { pending.await() },
            ) {
                error("Interrupted recording must not send")
            }
        voice.start(true)
        runCurrent()
        voice.interrupt()
        pending.complete(VoiceResult(wave, VoiceAction.Send))
        val state =
            model.uiState.first { it.attachments(existing).singleOrNull()?.reference != null }
        assertTrue(state.canSend(existing))
        advanceUntilIdle()
        val remote = service.drafts.getValue(ServerDraftTarget(existing.threadId))
        val clip = checkNotNull(remote.editableContent()).attachments.single()
        assertTrue(clip.voice)
        assertTrue(service.requests.isEmpty())
        val restored = create(true, identity)
        restored.open(existing)
        advanceUntilIdle()
        val saved = restored.uiState.value.attachments(existing).single()
        assertEquals(clip, saved.reference)
        restored.removeAttachment(saved.key)
        advanceUntilIdle()
        assertFalse(restored.uiState.value.canSend(existing))
        assertFalse(
            checkNotNull(
                    service.drafts.getValue(ServerDraftTarget(existing.threadId)).editableContent(),
                )
                .hasContent,
        )
    }
}
