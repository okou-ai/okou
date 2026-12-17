package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.state.JournalEditor
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal abstract class VoiceInputTestFixture : ChatComposerModelTestFixture() {
    protected val wave = encodeVoiceWav(ShortArray(3200), 3200)

    protected class Speech(private val transcript: suspend () -> String? = { null }) :
        VoiceService {
        override suspend fun resolve(fileId: String): HttpUrl = error("Unexpected playback")

        override suspend fun readClip(file: File?, fileId: String?): ByteArray =
            error("Unexpected download")

        override suspend fun dictate(wav: ByteArray, text: String, start: Int, end: Int) =
            transcript()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class VoiceInputTest : VoiceInputTestFixture() {
    @Test
    fun webVoiceDraftWithFilesBeforeTheBodySurvivesEditingAndFirstSend() =
        check { service, _, create ->
            val target = ComposerTarget()
            val remote = ServerDraftTarget()
            val clip = voiceReference("12345678-1234-4234-8234-123456789abc")
            val file =
                ChatAttachmentReference(
                    "22222222-2222-4222-8222-222222222222",
                    "Notes.txt",
                    "text/plain",
                    4L,
                    "/notes",
                )
            service.drafts[remote] =
                Json.parseToJsonElement(
                        """
                        {
                          "draftUserMessage":{"version":1,"parts":[
                            {"type":"voice","clips":[{"fileId":"${clip.id}"}]},
                            {"type":"file","fileId":"${file.id}","filenameSnapshot":"Notes.txt","contentType":"text/plain"},
                            {"type":"text","text":"See "},
                            {"type":"chat_thread","threadId":"$CHAT_PERSONAL","titleSnapshot":"Chat"}
                          ]},
                          "draftAttachments":[
                            {"id":"${file.id}","filename":"Notes.txt","contentType":"text/plain","size":4,"url":"/notes"}
                          ]
                        }
                        """,
                    )
                    .jsonObject
            val model = create(false, identity)
            model.open(target)
            advanceUntilIdle()
            val mentions =
                listOf(
                    ComposerInlineMention(4, 9, ComposerMentionTarget.Chat(CHAT_PERSONAL, "Chat")),
                )
            val attachments = listOf(file, clip)
            val state = model.uiState.value
            assertEquals("See @Chat", state.entry(target).text)
            assertEquals(mentions, state.mentions(target))
            assertEquals(attachments, state.attachments(target).map { it.reference })

            model.edit(target, "See @Chat!", mentions)
            advanceUntilIdle()
            val saved = service.drafts.getValue(remote)
            assertEquals(plainDraftDocument("See @Chat!", attachments, mentions = mentions), saved)
            model.send(target)
            advanceUntilIdle()
            assertEquals(
                wireMessage(checkNotNull(saved.messageParts())),
                service.firstInputs.single().userMessage,
            )
        }

    @Test
    fun suggestionPreservesRepeatedClipsAndAnOrdinaryFileWithTheSameId() =
        check { service, _, create ->
            val remote = ServerDraftTarget(CHAT_PERSONAL)
            val clip = voiceReference("12345678-1234-4234-8234-123456789abc")
            val intro = voiceReference("22222222-2222-4222-8222-222222222222")
            val file = ChatAttachmentReference(clip.id, "audio.wav", "audio/wav", 512, "/audio")
            service.drafts[remote] = plainDraftDocument("Old", listOf(file, clip, clip))
            val model = create(false, identity)
            model.open(existing)
            advanceUntilIdle()
            val before = model.uiState.value.attachments(existing).filter { it.voice }
            val suggestion = plainDraftDocument("New", listOf(intro))
            model.prependSuggestion("card", "preset", CHAT_PERSONAL, suggestion, syncDraft = true)
            advanceUntilIdle()

            val rows = model.uiState.value.attachments(existing)
            val clips = rows.filter { it.voice }
            assertEquals(listOf(intro, clip, clip), clips.map { it.reference })
            assertEquals(before, clips.drop(1))
            assertEquals(4, rows.map { it.key }.toSet().size)
            assertEquals(
                plainDraftDocument("New\n\nOld", listOf(file, intro, clip, clip)),
                service.drafts[remote],
            )

            model.removeAttachment(clips[1].key)
            advanceUntilIdle()
            assertEquals(
                plainDraftDocument("New\n\nOld", listOf(file, intro, clip)),
                service.drafts[remote],
            )
            model.send(existing)
            advanceUntilIdle()
            assertEquals(
                wireMessage(
                    composerMessageParts("New\n\nOld", emptyList(), listOf(file, intro, clip)),
                ),
                service.requests.single().userMessage,
            )
        }

    @Test
    fun suggestionExceedingClipLimitLeavesTheEntireDraftUntouched() = check { service, _, create ->
        val remote = ServerDraftTarget(CHAT_PERSONAL)
        val clip = voiceReference("12345678-1234-4234-8234-123456789abc")
        val original = plainDraftDocument("Old", List(MaxVoiceClips) { clip })
        service.drafts[remote] = original
        val model = create(false, identity)
        model.open(existing)
        advanceUntilIdle()
        val suggestion = plainDraftDocument("New", listOf(clip))
        val error = runCatching {
            model.prependSuggestion("card", "preset", CHAT_PERSONAL, suggestion, syncDraft = true)
        }
        advanceUntilIdle()
        assertTrue(error.exceptionOrNull() is ApiFailure.IncompatibleResponse)
        assertEquals(original, service.drafts[remote])
        assertEquals("Old", model.uiState.value.entry(existing).text)
        assertEquals(MaxVoiceClips, model.uiState.value.attachments(existing).size)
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
                Speech { "new" },
                null,
                record = { VoiceResult(wave, VoiceAction.Text) },
            ) {
                error("Transcript must not send")
            }
        voice.start(holding = false)
        advanceUntilIdle()
        assertEquals("before new after", editor.text)
        assertFalse(editor.keyboardRequested)
        assertEquals(TextRange(10), editor.selection)
        assertEquals(editor.text, model.uiState.value.entry(existing).text)
        assertTrue(model.uiState.value.attachments(existing).isEmpty())
        assertTrue(service.requests.isEmpty())
    }

    @Test
    fun heldToTextRestoresEditingOnReleaseBeforeTranscriptionFinishes() =
        check { service, _, create ->
            val model = create(false, identity)
            model.open(existing)
            runCurrent()
            val editor = JournalEditor(TextFieldState())
            val release = CompletableDeferred<VoiceResult>()
            val transcript = CompletableDeferred<String>()
            val voice =
                VoiceInput(
                    ComposerTextController(editor, model, existing),
                    existing.key,
                    Speech(transcript::await),
                    null,
                    record = { release.await() },
                ) {
                    error("Transcript must not send")
                }
            voice.start(holding = true)
            runCurrent()
            assertFalse(editor.keyboardRequested)
            release.complete(VoiceResult(wave, VoiceAction.Text))
            runCurrent()
            assertTrue(voice.converting)
            assertTrue(editor.keyboardRequested)
            editor.keyboardRequested = false
            transcript.complete("Hello")
            advanceUntilIdle()
            assertFalse(editor.keyboardRequested)
            assertEquals("Hello", editor.text)
            assertEquals(TextRange(5), editor.selection)
            assertTrue(model.uiState.value.attachments(existing).isEmpty())
            assertTrue(service.requests.isEmpty())
        }

    @Test
    fun editingDuringConversionKeepsTheClipAndRetryPreservesFilesAndMentions() =
        check { service, _, create ->
            val remote = ServerDraftTarget(CHAT_PERSONAL)
            val clip = voiceReference("12345678-1234-4234-8234-123456789abc")
            val file =
                ChatAttachmentReference(
                    "22222222-2222-4222-8222-222222222222",
                    "Notes.txt",
                    "text/plain",
                    4L,
                    "/notes",
                )
            val mention =
                ComposerInlineMention(4, 9, ComposerMentionTarget.Chat(CHAT_PERSONAL, "Chat"))
            val text = "Old @Chat"
            service.drafts[remote] =
                plainDraftDocument(text, listOf(file, clip), mentions = listOf(mention))
            val model = create(false, identity)
            model.open(existing)
            advanceUntilIdle()
            val original = model.uiState.value.attachments(existing)
            val recording = original.single { it.voice }
            val editor = JournalEditor(TextFieldState(text, TextRange(0, 3)))
            val result = CompletableDeferred<String>()
            val speech =
                object : VoiceService by Speech(result::await) {
                    override suspend fun readClip(file: File?, fileId: String?) = wave
                }
            val voice =
                VoiceInput(
                    ComposerTextController(editor, model, existing),
                    existing.key,
                    speech,
                    null,
                ) {
                    error("Conversion must not send")
                }
            voice.convert(recording)
            runCurrent()
            assertTrue(voice.converting)
            editor.replace("$text!", TextRange(0, 3))
            model.edit(existing, editor.text, listOf(mention))
            result.complete("Updated")
            advanceUntilIdle()
            assertEquals("$text!", editor.text)
            assertEquals(original, model.uiState.value.attachments(existing))
            voice.convert(recording)
            advanceUntilIdle()
            assertEquals("Updated @Chat!", editor.text)
            assertEquals(TextRange(7), editor.selection)
            assertEquals(listOf(mention.shiftedBy(4)), model.uiState.value.mentions(existing))
            assertEquals(
                listOf(file),
                model.uiState.value.attachments(existing).map { it.reference },
            )
            assertTrue(service.requests.isEmpty())
        }

    @Test
    fun directSendWaitsForPrivateClipAndDispatchesOnce() = check { service, _, create ->
        service.enableAttachments()
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        val sent = CompletableDeferred<Unit>()
        val editor = JournalEditor(TextFieldState())
        val voice =
            VoiceInput(
                ComposerTextController(editor, model, existing),
                existing.key,
                Speech(),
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
        assertFalse(editor.keyboardRequested)
        val request = service.requests.single()
        assertEquals(true, request.hasTextContent)
        val blocks =
            projectUserMessageBlocks(
                Json.encodeToJsonElement(
                    ai.okou.android.api.generated.SendRequestVariant1UserMessage.serializer(),
                    request.userMessage,
                ),
            )
        assertEquals(HistoryBlockKind.Voice, blocks.single().kind)
        assertTrue(isStrictUuid(blocks.single().voiceClipIds.single()))
    }

    @Test
    fun retryingAFailedReleaseUploadsWithoutSending() = check { service, _, create ->
        var reject = true
        service.enableAttachments { check(!reject) }
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        val voice =
            VoiceInput(
                ComposerTextController(JournalEditor(TextFieldState()), model, existing),
                existing.key,
                Speech(),
                null,
                record = { VoiceResult(wave, VoiceAction.Send) },
            ) {
                error("A failed release must not dispatch")
            }
        voice.start(true)
        val failed =
            model.uiState.first { it.attachments(existing).singleOrNull()?.failure != null }
        val clip = failed.attachments(existing).single()
        assertFalse(failed.canSend(existing))
        assertTrue(model.attachmentFile(clip.key).readBytes().contentEquals(wave))
        model.edit(existing, "Notes")
        val mixed = model.uiState.value
        assertTrue(mixed.canSend(existing))
        val skip = checkNotNull(mixed.attachmentSkip(existing))
        reject = false
        model.retryAttachment(clip.key)
        assertFalse(model.uiState.value.canSend(existing))
        val ready =
            model.uiState.first { it.attachments(existing).singleOrNull()?.reference != null }
        assertTrue(ready.canSend(existing))
        assertEquals(clip.key, ready.attachments(existing).single().key)
        model.send(existing, null, skip)
        advanceUntilIdle()
        assertTrue(service.requests.isEmpty())
    }

    @Test
    fun confirmedSkipKeepsOnlySuccessfulClipsInOrderWithOtherContent() =
        check { service, _, create ->
            var reject = false
            service.enableAttachments { check(!reject) }
            val file =
                ChatAttachmentReference(
                    "12345678-1234-4234-8234-123456789abc",
                    "notes.txt",
                    "text/plain",
                    4,
                    "/notes.txt",
                )
            service.drafts[ServerDraftTarget(existing.threadId)] =
                plainDraftDocument("Notes", listOf(file))
            val model = create(false, identity)
            model.open(existing)
            runCurrent()
            suspend fun addClip(fail: Boolean): String {
                reject = fail
                val key = checkNotNull(model.addVoice(DraftInput(existing.key), wave))
                model.uiState.first { state ->
                    state.attachments(existing).any {
                        it.key == key && (it.reference != null || it.failure != null)
                    }
                }
                return key
            }
            val first = addClip(false)
            val failed = addClip(true)
            val last = addClip(false)
            val state = model.uiState.value
            assertTrue(state.canSend(existing))
            val skip = checkNotNull(state.attachmentSkip(existing))
            assertEquals(listOf(failed), skip.attachments.map { it.key })
            model.send(existing)
            runCurrent()
            assertTrue(service.requests.isEmpty())
            assertEquals(state.attachments(existing), model.uiState.value.attachments(existing))
            model.send(existing, null, skip)
            advanceUntilIdle()
            val message = service.requests.single().userMessage
            val clips = listOf(voiceReference(first), voiceReference(last))
            assertEquals(
                wireMessage(listOf(voicePart(clips), textDraftPart("Notes"), file.draftPart())),
                message,
            )
            assertTrue(model.uiState.value.attachments(existing).isEmpty())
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
                Speech(),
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
                Speech(),
                null,
                record = { VoiceResult(wave, VoiceAction.Text) },
            ) {
                error("Nothing should be sent")
            }
        voice.start(false)
        val ready =
            model.uiState.first { it.attachments(existing).singleOrNull()?.reference != null }
        val clip = ready.attachments(existing).single()
        assertFalse(editor.keyboardRequested)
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
        val playback = VoicePlayback(Speech(), model.workspaceStorageKey)
        val voice =
            VoiceInput(
                ComposerTextController(JournalEditor(TextFieldState()), model, existing),
                existing.key,
                playback.service,
                playback,
                record = { pending.await() },
            ) {
                error("Interrupted recording must not send")
            }
        voice.start(true)
        runCurrent()
        assertTrue(playback.recording)
        voice.interrupt()
        pending.complete(VoiceResult(wave, VoiceAction.Send))
        val state =
            model.uiState.first { it.attachments(existing).singleOrNull()?.reference != null }
        assertTrue(state.canSend(existing))
        assertFalse(playback.recording)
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

    @Test
    fun dictationSessionFailuresReportToModelPreserveFreshClipAndSkipLocalError() {
        var authorized = true
        val failures = mutableListOf<Exception>()
        check(
            authorized = { authorized },
            onFailure = {
                authorized = false
                failures.add(it)
            },
        ) { service, _, create ->
            service.enableAttachments()
            val cases =
                listOf(
                    ApiFailure.Http(401, null, null, null),
                    ApiFailure.Unauthenticated(),
                    ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")),
                )
            for ((index, failure) in cases.withIndex()) {
                authorized = true
                val model = create(index > 0, identity)
                model.open(existing)
                runCurrent()
                val beforeKeys = model.uiState.value.attachments(existing).map { it.key }.toSet()
                assertEquals(index, beforeKeys.size)
                val voice =
                    VoiceInput(
                        ComposerTextController(JournalEditor(TextFieldState()), model, existing),
                        existing.key,
                        Speech { throw failure },
                        null,
                        record = { VoiceResult(wave, VoiceAction.Text) },
                    ) {
                        error("Failed dictation must not send")
                    }
                voice.start(holding = false)
                val state =
                    model.uiState.first { current ->
                        current.attachments(existing).any { it.key !in beforeKeys && it.staged }
                    }
                advanceUntilIdle()
                assertFalse(voice.converting)
                assertEquals(0, voice.error)
                assertEquals(listOf(failure), failures.takeLast(1))
                val added = state.attachments(existing).single { it.key !in beforeKeys }
                assertTrue(added.voice)
                assertTrue(model.attachmentFile(added.key).readBytes().contentEquals(wave))
            }
            assertEquals(cases, failures)
        }
    }

    @Test
    fun dictationKeepsQuotaAndSignedDownloadFailuresLocalWithoutReportingSessionFailure() {
        val failures = mutableListOf<Exception>()
        check(onFailure = failures::add) { service, _, create ->
            val clip = voiceReference("12345678-1234-4234-8234-123456789abc")
            service.drafts[ServerDraftTarget(CHAT_PERSONAL)] = plainDraftDocument("", listOf(clip))
            val model = create(false, identity)
            model.open(existing)
            advanceUntilIdle()
            val recording = model.uiState.value.attachments(existing).single { it.voice }

            val dictateCases =
                listOf(
                    VoiceQuotaExceeded() to R.string.voice_quota,
                    ApiFailure.Http(402, null, null, null) to R.string.voice_quota,
                    ApiFailure.Http(429, null, null, null) to R.string.voice_quota,
                )
            for ((failure, expectedError) in dictateCases) {
                val speech =
                    object : VoiceService by Speech({ throw failure }) {
                        override suspend fun readClip(file: File?, fileId: String?) = wave
                    }
                val voice =
                    VoiceInput(
                        ComposerTextController(JournalEditor(TextFieldState()), model, existing),
                        existing.key,
                        speech,
                        null,
                    ) {
                        error("Conversion must not send")
                    }
                voice.convert(recording)
                advanceUntilIdle()
                assertFalse(voice.converting)
                assertEquals(expectedError, voice.error)
                assertTrue(failures.isEmpty())
            }

            val downloadFailureSpeech =
                object : VoiceService by Speech() {
                    override suspend fun readClip(file: File?, fileId: String?): ByteArray =
                        throw SignedTransferHttpException(401, null)
                }
            val voice =
                VoiceInput(
                    ComposerTextController(JournalEditor(TextFieldState()), model, existing),
                    existing.key,
                    downloadFailureSpeech,
                    null,
                ) {
                    error("Conversion must not send")
                }
            voice.convert(recording)
            advanceUntilIdle()
            assertFalse(voice.converting)
            assertEquals(R.string.voice_dictation_failed, voice.error)
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    fun staleDictationAuthFailureAfterRetirementDoesNotReportSaveOrShowError() {
        var authorized = true
        val failures = mutableListOf<Exception>()
        check(authorized = { authorized }, onFailure = failures::add) { service, _, create ->
            service.enableAttachments()
            val model = create(false, identity)
            model.open(existing)
            runCurrent()
            val transcript = CompletableDeferred<String>()
            val voice =
                VoiceInput(
                    ComposerTextController(JournalEditor(TextFieldState()), model, existing),
                    existing.key,
                    Speech(transcript::await),
                    null,
                    record = { VoiceResult(wave, VoiceAction.Text) },
                ) {
                    error("Retired dictation must not send")
                }
            voice.start(holding = false)
            runCurrent()
            assertTrue(voice.converting)

            authorized = false
            transcript.completeExceptionally(ApiFailure.Http(401, null, null, null))
            advanceUntilIdle()
            assertFalse(voice.converting)
            assertEquals(0, voice.error)
            assertTrue(failures.isEmpty())
            assertTrue(model.uiState.value.attachments(existing).isEmpty())
        }
    }

    @Test
    fun retiredDictationCompletionLeavesEditorAndDraftUntouched() {
        var authorized = true
        val failures = mutableListOf<Exception>()
        check(authorized = { authorized }, onFailure = failures::add) { service, _, create ->
            service.enableAttachments()
            val clip = voiceReference("12345678-1234-4234-8234-123456789abc")
            service.drafts[ServerDraftTarget(CHAT_PERSONAL)] =
                plainDraftDocument("Original", listOf(clip))
            val model = create(false, identity)
            model.open(existing)
            advanceUntilIdle()
            val originalAttachments = model.uiState.value.attachments(existing)
            val recording = originalAttachments.single { it.voice }

            val converted = CompletableDeferred<String?>()
            val editor = JournalEditor(TextFieldState("Original", TextRange(0, 8)))
            val convertSpeech =
                object : VoiceService by Speech(converted::await) {
                    override suspend fun readClip(file: File?, fileId: String?) = wave
                }
            val convertVoice =
                VoiceInput(
                    ComposerTextController(editor, model, existing),
                    existing.key,
                    convertSpeech,
                    null,
                ) {
                    error("Retired conversion must not send")
                }
            convertVoice.convert(recording)
            runCurrent()
            assertTrue(convertVoice.converting)

            authorized = false
            converted.complete("Updated")
            advanceUntilIdle()
            assertFalse(convertVoice.converting)
            assertEquals(0, convertVoice.error)
            assertEquals(0, convertVoice.insertions)
            assertEquals("Original", editor.text)
            assertEquals(originalAttachments, model.uiState.value.attachments(existing))
            assertTrue(failures.isEmpty())

            authorized = true
            val silence = CompletableDeferred<String?>()
            val freshVoice =
                VoiceInput(
                    ComposerTextController(editor, model, existing),
                    existing.key,
                    Speech(silence::await),
                    null,
                    record = { VoiceResult(wave, VoiceAction.Text) },
                ) {
                    error("Retired dictation must not send")
                }
            freshVoice.start(holding = false)
            runCurrent()
            assertTrue(freshVoice.converting)

            authorized = false
            silence.complete(null)
            advanceUntilIdle()
            assertFalse(freshVoice.converting)
            assertEquals(0, freshVoice.error)
            assertEquals(originalAttachments, model.uiState.value.attachments(existing))
            assertTrue(failures.isEmpty())
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class VoiceComposerTargetTest : VoiceInputTestFixture() {
    @Test
    fun directionDictatesIntoABlankEditorAndOnlyReplacesTheSelection() =
        check { service, _, create ->
            service.enableAttachments { error("Directions must never upload voice clips") }
            val model = create(false, identity)
            val target = ComposerTarget(threadId = CHAT_PERSONAL, suggestionId = "card")
            model.open(target)
            runCurrent()
            val editor = JournalEditor(TextFieldState())
            var transcript = "Plan a walk"
            val voice =
                VoiceInput(
                    ComposerTextController(editor, model, target),
                    target.key,
                    Speech { transcript },
                    null,
                    record = { VoiceResult(wave, it.action) },
                ) {
                    error("Directions require explicit submission")
                }
            voice.start(true)
            advanceUntilIdle()
            assertEquals("Plan a walk", editor.text)
            editor.select(TextRange(7, 11))
            transcript = "trip"
            voice.start(false)
            advanceUntilIdle()
            assertEquals("Plan a trip", model.uiState.value.entry(target).text)
            assertEquals(TextRange(11), editor.selection)
            assertTrue(model.uiState.value.attachments(target).isEmpty())
            assertTrue(model.uiState.value.entry(existing).text.isEmpty())
            assertTrue(service.requests.isEmpty())
            assertTrue(service.firstInputs.isEmpty())
        }

    @Test
    fun failedAndInterruptedDirectionDictationLeaveOnlyTheOriginalDraft() =
        check { service, _, create ->
            val uploads = mutableListOf<String>()
            service.enableAttachments { uploads += it.key }
            val model = create(false, identity)
            val target = ComposerTarget(suggestionId = "card")
            model.open(target)
            runCurrent()
            model.edit(target, "Keep")
            val editor = JournalEditor(TextFieldState("Keep", TextRange(0, 4)))
            val release = service.gate()
            val voice =
                VoiceInput(
                    ComposerTextController(editor, model, target),
                    target.key,
                    Speech(),
                    null,
                    record = {
                        if (it.holding) release.await()
                        VoiceResult(wave, VoiceAction.Text)
                    },
                ) {
                    error("Unexpected send")
                }
            voice.start(false)
            advanceUntilIdle()
            assertEquals(R.string.dictation_no_speech, voice.error)
            voice.start(true)
            runCurrent()
            voice.interrupt()
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(0, voice.error)
            assertEquals("Keep", model.uiState.value.entry(target).text)
            assertEquals(TextRange(0, 4), editor.selection)
            assertTrue(model.uiState.value.attachments(target).isEmpty())
            assertTrue(uploads.isEmpty())
        }

    @Test
    fun aReceiptDuringRecordingCannotSendTheNextDraft() = check { service, _, create ->
        service.enableAttachments()
        val receipt = service.gate()
        service.write = {
            receipt.await()
            AcceptedInput(checkNotNull(it.threadId))
        }
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        model.edit(existing, "First")
        model.send(existing)
        runCurrent()
        val release = service.gate()
        val voice =
            VoiceInput(
                ComposerTextController(JournalEditor(TextFieldState()), model, existing),
                existing.key,
                Speech(),
                null,
                record = {
                    release.await()
                    VoiceResult(wave, VoiceAction.Send)
                },
            ) {
                error("A hold started while pending must not dispatch")
            }
        voice.start(true)
        runCurrent()
        assertTrue(voice.busy)
        assertEquals("First", service.requests.single().prompt)
        receipt.complete(Unit)
        runCurrent()
        assertTrue(model.uiState.value.entry(existing).pending == null)
        release.complete(Unit)
        val ready =
            model.uiState.first { it.attachments(existing).singleOrNull()?.reference != null }
        assertTrue(ready.canSend(existing))
        assertTrue(ready.attachments(existing).single().voice)
        assertEquals(1, service.requests.size)
        model.send(existing)
        advanceUntilIdle()
        assertEquals(2, service.requests.size)
    }

    @Test
    fun aHoldStartedBeforeTheChatIsListedCanOnlyDraftOrTranscribe() = check { service, _, create ->
        service.enableAttachments()
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        val voice =
            VoiceInput(
                ComposerTextController(JournalEditor(TextFieldState()), model, existing),
                existing.key,
                Speech(),
                null,
                record = { session ->
                    assertEquals(VoiceAction.Text, session.releaseAction(VoiceAction.Text))
                    VoiceResult(wave, session.releaseAction(VoiceAction.Send))
                },
            ) {
                error("A hold started before list confirmation must not send")
            }
        voice.start(holding = true, sendAvailable = false)
        val ready = model.uiState.first { it.canSend(existing) }
        assertTrue(ready.attachments(existing).single().voice)
        assertTrue(service.requests.isEmpty())
    }

    @Test
    fun firstMessageConfirmationKeepsDictationInTheSameEditor() =
        checkDictationHandoff(rebind = true)

    @Test
    fun firstMessageConfirmationPreservesToTextBeforeTheNextFrame() =
        checkDictationHandoff(rebind = false)

    @Test
    fun dictationStartedAfterConfirmationSurvivesAcknowledgementBeforeRebind() =
        checkDictationHandoff(rebind = false, timing = Receipt.BeforeHold)

    @Test
    fun releasingToTextKeepsTheKeyboardRequestThroughFirstMessageConfirmation() =
        checkDictationHandoff(rebind = true, timing = Receipt.AfterRelease)

    private enum class Receipt {
        BeforeHold,
        DuringHold,
        AfterRelease,
    }

    private fun checkDictationHandoff(rebind: Boolean, timing: Receipt = Receipt.DuringHold) =
        check { service, _, create ->
            service.enableAttachments { error("To text must not upload a voice draft") }
            val otherReceipt = service.gate()
            service.write = {
                otherReceipt.await()
                AcceptedInput(checkNotNull(it.threadId))
            }
            val receipt = service.holdFirstInput()
            val model = create(false, identity)
            val target = ComposerTarget()
            model.open(existing)
            runCurrent()
            model.edit(existing, "Other chat")
            model.send(existing)
            model.open(target)
            runCurrent()
            model.edit(target, "First")
            model.send(target)
            runCurrent()
            val threadId = service.firstInputs.single().clientThreadId
            val thread = ComposerTarget(threadId = threadId)
            val editor = JournalEditor(TextFieldState())
            val release = service.gate()
            val transcript = service.gate()
            if (timing == Receipt.BeforeHold) {
                receipt.complete(Unit)
                runCurrent()
            }
            val pending = model.uiState.value
            val voice =
                VoiceInput(
                    ComposerTextController(editor, model, target),
                    pending.draftKey(target),
                    Speech {
                        transcript.await()
                        "Next"
                    },
                    null,
                    record = {
                        release.await()
                        VoiceResult(wave, VoiceAction.Text)
                    },
                ) {
                    error("No automatic send during handoff")
                }
            voice.start(true)
            runCurrent()
            assertFalse(editor.keyboardRequested)
            fun releaseToText() {
                release.complete(Unit)
                runCurrent()
                assertTrue(voice.converting)
                assertTrue(editor.keyboardRequested)
            }
            if (timing == Receipt.AfterRelease) releaseToText()
            if (timing != Receipt.BeforeHold) {
                receipt.complete(Unit)
                runCurrent()
            }
            if (rebind) {
                model.acknowledge(threadId)
                val accepted = model.uiState.value
                assertEquals(
                    pending.entry(target).voiceKey(pending.draftKey(target)),
                    accepted.entry(thread).voiceKey(accepted.draftKey(thread)),
                )
                voice.bind(ComposerTextController(editor, model, thread), accepted.draftKey(thread))
            }
            if (timing != Receipt.AfterRelease) releaseToText()
            if (!rebind) model.acknowledge(threadId)
            assertTrue(editor.keyboardRequested)
            editor.keyboardRequested = false
            // A pending message in a different chat settles before the transcript arrives.
            otherReceipt.complete(Unit)
            runCurrent()
            assertEquals(existing.threadId, model.uiState.value.entry(existing).receipt?.threadId)
            transcript.complete(Unit)
            advanceUntilIdle()
            assertEquals("Next", editor.text)
            assertFalse(editor.keyboardRequested)
            assertEquals("Next", model.uiState.value.entry(thread).text)
            assertTrue(model.uiState.value.entry(target).text.isEmpty())
            assertTrue(model.uiState.value.attachments(thread).isEmpty())
            assertTrue(model.uiState.value.attachments(target).isEmpty())
            assertEquals(1, service.firstInputs.size)
            assertEquals("Other chat", service.requests.single().prompt)
        }

    @Test
    fun lateRecordingFollowsTheFirstMessageIntoTheConfirmedChat() = check { service, _, create ->
        service.enableAttachments()
        val receipt = service.holdFirstInput()
        val model = create(false, identity)
        val target = ComposerTarget()
        model.open(target)
        runCurrent()
        model.edit(target, "First")
        model.send(target)
        runCurrent()
        val threadId = service.firstInputs.single().clientThreadId
        val thread = ComposerTarget(threadId = threadId)
        val release = service.gate()
        val voice = startDraftRecording(model, target, release)
        runCurrent()
        receipt.complete(Unit)
        runCurrent()
        model.acknowledge(threadId)
        voice.interrupt()
        model.open(existing)
        runCurrent()
        model.edit(existing, "Other chat")
        model.send(existing)
        runCurrent()
        assertEquals(existing.threadId, model.uiState.value.entry(existing).receipt?.threadId)
        release.complete(Unit)
        runCurrent()
        assertTrue(model.uiState.value.attachments(thread).single().voice)
        val ready = model.uiState.first { it.attachments(thread).single().reference != null }
        assertTrue(ready.attachments(target).isEmpty())
        assertTrue(ready.attachments(existing).isEmpty())
        assertEquals("Other chat", service.requests.single().prompt)
    }

    @Test
    fun interruptedRecordingSurvivesASecondNewChatBeforeTheRecorderFinishes() =
        check { service, _, create ->
            service.enableAttachments()
            val first = service.gate()
            service.firstWrite = {
                first.await()
                AcceptedInput(it.clientThreadId)
            }
            val model = create(false, identity)
            val target = ComposerTarget()
            model.open(target)
            runCurrent()
            model.edit(target, "First chat")
            model.send(target)
            runCurrent()
            val original = service.firstInputs.single().clientThreadId
            val release = service.gate()
            val voice = startDraftRecording(model, target, release)
            runCurrent()
            voice.interrupt()
            first.complete(Unit)
            runCurrent()
            model.acknowledge(original)

            model.edit(target, "Second chat")
            model.send(target)
            runCurrent()
            assertEquals(2, service.firstInputs.size)
            val second = service.firstInputs.last().clientThreadId
            model.acknowledge(second)
            release.complete(Unit)
            advanceUntilIdle()

            val state = model.uiState.value
            assertTrue(state.attachments(ComposerTarget(original)).single().voice)
            assertTrue(state.attachments(ComposerTarget(second)).isEmpty())
            assertTrue(state.attachments(target).isEmpty())
            assertEquals(2, service.firstInputs.size)
        }

    @Test
    fun recordingKeptInNewChatCannotBeClaimedByALaterFirstSendFromTheSameEntry() =
        check { service, _, create ->
            service.enableAttachments()
            val first = service.holdFirstInput()
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            val home = ComposerTarget()
            val model = openModel(create, project)
            editAndSend(model, project, "First")
            val original = service.firstInputs.single().clientThreadId
            model.open(home)
            runCurrent()
            val release = service.gate()
            val voice = startDraftRecording(model, home, release)
            voice.interrupt()
            first.complete(Unit)
            runCurrent()
            model.acknowledge(original)

            val second = service.holdFirstInput()
            editAndSend(model, home, "Second")
            assertEquals(2, service.firstInputs.size)
            val next = service.firstInputs.last().clientThreadId
            release.complete(Unit)
            runCurrent()
            assertTrue(model.attachments(home).single().voice)
            second.complete(Unit)
            runCurrent()
            model.acknowledge(next)
            assertTrue(model.attachments(home).single().voice)
            val ready =
                model.uiState.first { it.attachments(home).singleOrNull()?.reference != null }
            assertTrue(ready.attachments(ComposerTarget(original)).isEmpty())
            assertTrue(ready.attachments(ComposerTarget(next)).isEmpty())
        }

    @Test
    fun interruptedRecordingCannotMoveHomeEditsIntoAnOlderProjectChat() {
        for (finishBeforeReceipt in listOf(true, false)) {
            check { service, _, create ->
                service.enableAttachments()
                val receipt = service.holdFirstInput()
                val model = create(false, identity)
                val project = ComposerTarget(projectId = CHAT_PROJECT)
                val home = ComposerTarget()
                model.open(project)
                runCurrent()
                model.edit(project, "Start project chat")
                model.send(project)
                runCurrent()
                val id = service.firstInputs.single().clientThreadId
                val release = service.gate()
                val voice = startDraftRecording(model, project, release)
                runCurrent()
                voice.interrupt()
                model.open(home)
                runCurrent()
                model.edit(home, "Home notes")
                if (finishBeforeReceipt) {
                    release.complete(Unit)
                    runCurrent()
                }
                receipt.complete(Unit)
                runCurrent()
                model.acknowledge(id)
                if (!finishBeforeReceipt) release.complete(Unit)
                advanceUntilIdle()

                val state = model.uiState.value
                assertEquals("Home notes", state.entry(home).text)
                assertTrue(state.attachments(home).single().voice)
                assertTrue(state.entry(ComposerTarget(id)).text.isEmpty())
                assertTrue(state.attachments(ComposerTarget(id)).isEmpty())
                assertEquals(1, service.firstInputs.size)
            }
        }
    }

    @Test
    fun recordingStaysWithLocalTextWhenTheConfirmedChatHasItsOwnDraft() =
        check { service, _, create ->
            service.enableAttachments()
            val receipt = service.holdFirstInput()
            val model = create(false, identity)
            val target = ComposerTarget()
            model.open(target)
            runCurrent()
            model.edit(target, "First")
            model.send(target)
            runCurrent()
            val id = service.firstInputs.single().clientThreadId
            val thread = ComposerTarget(id)
            model.edit(target, "Local follow-up")
            val release = service.gate()
            val editor = JournalEditor(TextFieldState("Local follow-up"))
            val voice = startDraftRecording(model, target, release, editor)
            service.drafts[ServerDraftTarget(id)] = plainDraftDocument("Other device")
            model.open(thread)
            runCurrent()
            receipt.complete(Unit)
            runCurrent()
            model.acknowledge(id)
            voice.bind(ComposerTextController(editor, model, thread), thread.key)
            editor.replace("Other device", TextRange(0))
            release.complete(Unit)
            advanceUntilIdle()

            val state = model.uiState.value
            assertEquals("Other device", state.entry(thread).text)
            assertTrue(state.attachments(thread).isEmpty())
            assertEquals("Local follow-up", state.entry(target).text)
            assertTrue(state.attachments(target).single().voice)
            assertEquals(1, service.firstInputs.size)
        }

    @Test
    fun recordingFromAnotherEntryKeepsTheWholeDraftInNewChatInEitherOrder() {
        val home = ComposerTarget()
        val project = ComposerTarget(projectId = CHAT_PROJECT)
        for ((first, other) in listOf(home to project, project to home)) {
            for (finishFirst in listOf(false, true)) {
                check { service, _, create ->
                    service.enableAttachments()
                    val receipt = service.holdFirstInput()
                    val model = openModel(create, first)
                    editAndSend(model, first, "First")
                    val id = service.firstInputs.single().clientThreadId
                    val thread = ComposerTarget(id)
                    model.edit(first, "Notes")
                    model.open(other)
                    runCurrent()
                    val release = service.gate()
                    val editor = JournalEditor(TextFieldState(model.entry(other).text))
                    val voice = startDraftRecording(model, other, release, editor)
                    runCurrent()
                    if (finishFirst) {
                        release.complete(Unit)
                        runCurrent()
                        assertTrue(model.attachments(other).single().voice)
                    }
                    receipt.complete(Unit)
                    runCurrent()
                    model.acknowledge(id)
                    assertEquals("Notes", model.entry(other).text)
                    if (!finishFirst) release.complete(Unit)
                    val ready =
                        model.uiState.first {
                            it.attachments(other).singleOrNull()?.reference != null
                        }
                    assertTrue(ready.attachments(other).single().voice)
                    assertEquals("Notes", ready.entry(other).text)
                    assertTrue(ready.entry(thread).text.isEmpty())
                    assertTrue(ready.attachments(thread).isEmpty())
                    assertFalse(voice.busy)
                    assertEquals(1, service.firstInputs.size)
                }
            }
        }
    }

    @Test
    fun emptyRecordingFromAnotherEntryReleasesTheDraftBeforeConfirmation() =
        check { service, _, create ->
            service.enableAttachments()
            val receipt = service.holdFirstInput()
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            val home = ComposerTarget()
            val model = openModel(create, project)
            editAndSend(model, project, "First")
            val thread = ComposerTarget(service.firstInputs.single().clientThreadId)
            model.edit(project, "Keep in project")
            model.open(home)
            runCurrent()
            val editor = JournalEditor(TextFieldState(model.entry(home).text))
            val voice =
                VoiceInput(
                    ComposerTextController(editor, model, home),
                    model.uiState.value.draftKey(home),
                    Speech(),
                    null,
                    record = { null },
                ) {
                    error("Unexpected send")
                }
            voice.start(false)
            runCurrent()
            assertEquals(R.string.voice_record_failed, voice.error)
            receipt.complete(Unit)
            runCurrent()
            assertEquals("Keep in project", model.entry(thread).text)
            assertTrue(model.entry(home).text.isEmpty())
            assertTrue(model.attachments(home).isEmpty())
        }

    @Test
    fun homeTranscriptionKeepsTheSharedTextWhileWaitingForTheTranscript() =
        check { service, _, create ->
            service.enableAttachments { error("Unexpected upload") }
            val receipt = service.holdFirstInput()
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            val home = ComposerTarget()
            val model = openModel(create, project)
            editAndSend(model, project, "First")
            val thread = ComposerTarget(service.firstInputs.single().clientThreadId)
            model.edit(project, "Meeting")
            model.open(home)
            runCurrent()
            val editor = JournalEditor(TextFieldState("Meeting", TextRange(7)))
            val transcript = service.gate()
            val voice =
                VoiceInput(
                    ComposerTextController(editor, model, home),
                    model.uiState.value.draftKey(home),
                    Speech {
                        transcript.await()
                        " notes"
                    },
                    null,
                    record = { VoiceResult(wave, VoiceAction.Text) },
                ) {
                    error("Unexpected send")
                }
            voice.start(false)
            runCurrent()
            assertTrue(voice.converting)
            receipt.complete(Unit)
            runCurrent()
            assertEquals("Meeting", model.entry(home).text)
            transcript.complete(Unit)
            advanceUntilIdle()
            assertEquals("Meeting notes", model.entry(home).text)
            assertTrue(model.attachments(home).isEmpty())
            assertTrue(model.entry(thread).text.isEmpty())
            assertEquals(1, service.firstInputs.size)
        }

    @Test
    fun aRejectedFirstMessageKeepsTheRecordingWithTheRestoredDraft() = check { service, _, create ->
        service.enableAttachments()
        val model = create(false, identity)
        val target = ComposerTarget()
        model.open(target)
        runCurrent()
        model.edit(target, "Previous chat")
        model.send(target)
        runCurrent()
        val previous = service.firstInputs.single().clientThreadId
        model.acknowledge(previous)
        val rejected = service.gate()
        service.firstWrite = {
            rejected.await()
            throw ApiFailure.Http(400, "BAD_REQUEST", null, null)
        }
        model.edit(target, "Restore me")
        model.send(target)
        runCurrent()
        val release = service.gate()
        startDraftRecording(model, target, release)
        runCurrent()
        rejected.complete(Unit)
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertTrue(model.uiState.value.attachments(target).single().voice)
        val ready = model.uiState.first { it.canSend(target) }
        assertEquals("Restore me", ready.entry(target).text)
        assertTrue(ready.attachments(ComposerTarget(threadId = previous)).isEmpty())
        assertEquals(2, service.firstInputs.size)
    }

    @Test
    fun rejectionBeforeRecordingStopsKeepsAllClipsUntilTheUserTrimsTheDraft() =
        checkFullDraftRejection(finishFirst = false)

    @Test
    fun rejectionAfterRecordingStopsKeepsAllClipsUntilTheUserTrimsTheDraft() =
        checkFullDraftRejection(finishFirst = true)

    private fun checkFullDraftRejection(finishFirst: Boolean) = check { service, _, create ->
        service.enableAttachments()
        val remote = ServerDraftTarget()
        val original =
            List(MaxVoiceClips) { voiceReference("12345678-1234-4234-8234-123456789abc") }
        service.drafts[remote] = plainDraftDocument("First", original)
        val rejected = service.gate()
        service.firstWrite = {
            rejected.await()
            throw ApiFailure.Http(400, "BAD_REQUEST", null, null)
        }
        val target = ComposerTarget()
        val model = openModel(create, target)
        model.send(target)
        runCurrent()
        val release = service.gate()
        startDraftRecording(model, target, release)
        runCurrent()
        suspend fun finishRecording() {
            release.complete(Unit)
            runCurrent()
            // Staging the WAV runs on Dispatchers.IO outside the test scheduler.
            model.uiState.first { state ->
                state.attachments(target).all { it.reference != null || it.failure != null }
            }
        }
        if (finishFirst) finishRecording()
        val beforeRejection = service.drafts[remote]
        rejected.complete(Unit)
        runCurrent()
        if (!finishFirst) finishRecording()
        advanceUntilIdle()

        val restored = model.uiState.value.attachments(target)
        val recording = voiceReference(restored.last().key)
        assertEquals(original + recording, restored.map { it.reference })
        assertEquals("First", model.uiState.value.entry(target).text)
        assertFalse(model.uiState.value.canSend(target))
        model.send(target)
        advanceUntilIdle()
        assertEquals(1, service.firstInputs.size)
        assertEquals(beforeRejection, service.drafts[remote])

        model.removeAttachment(restored.first().key)
        advanceUntilIdle()
        val trimmed = original.drop(1) + recording
        assertEquals(plainDraftDocument("First", trimmed), service.drafts[remote])
        assertTrue(model.uiState.value.canSend(target))
        service.firstWrite = { AcceptedInput(it.clientThreadId) }
        model.send(target)
        advanceUntilIdle()
        assertEquals(2, service.firstInputs.size)
    }

    private fun startDraftRecording(
        model: ChatComposerModel,
        target: ComposerTarget,
        release: CompletableDeferred<Unit>,
        editor: JournalEditor = JournalEditor(TextFieldState()),
    ): VoiceInput {
        val voice =
            VoiceInput(
                ComposerTextController(editor, model, target),
                model.uiState.value.draftKey(target),
                Speech(),
                null,
                record = {
                    release.await()
                    VoiceResult(wave, VoiceAction.Draft)
                },
            ) {
                error("Unexpected send")
            }
        voice.start(false)
        return voice
    }
}
