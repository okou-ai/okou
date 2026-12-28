package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatAttachmentReference as AttachmentRef
import ai.okou.android.chat.ComposerInlineMention as Mention
import ai.okou.android.chat.ComposerTextController as TextController
import ai.okou.android.feature.composer.R
import ai.okou.android.state.JournalEditor
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.compose.ui.text.TextRange
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class VoiceInputTestFixture : ChatComposerModelTestFixture() {
    protected val wave = encodeVoiceWav(ShortArray(3200), 3200)
    protected val sampleClip = voiceReference("12345678-1234-4234-8234-123456789abc")
    protected val notesFile =
        AttachmentRef(
            "22222222-2222-4222-8222-222222222222",
            "Notes.txt",
            "text/plain",
            4L,
            "/notes",
        )
    protected val home = ComposerTarget()
    protected val project = ComposerTarget(projectId = CHAT_PROJECT)
    protected val existingRemote = ServerDraftTarget(CHAT_PERSONAL)

    protected class Speech(
        private val transcript: suspend () -> String? = { null },
        private val clip: suspend () -> ByteArray = { error("Unexpected download") },
    ) : VoiceService {
        override suspend fun resolve(fileId: String): VoicePlaybackSource =
            error("Unexpected playback")

        override suspend fun readClip(file: File?, fileId: String?): ByteArray = clip()

        override suspend fun dictate(wav: ByteArray, text: String, start: Int, end: Int) =
            transcript()
    }

    protected fun waveRecord(
        action: VoiceAction = VoiceAction.Text,
    ): suspend (VoiceCapture) -> VoiceResult = { VoiceResult(wave, action) }

    protected fun TestScope.openAndRun(model: ChatComposerModel, target: ComposerTarget) = runStep {
        model.open(target)
    }

    protected fun TestScope.completeAndRun(gate: CompletableDeferred<Unit>) {
        runStep { gate.complete(Unit) }
    }

    protected fun TestScope.completeAndAck(
        gate: CompletableDeferred<Unit>,
        model: ChatComposerModel,
        id: String,
    ) {
        completeAndRun(gate)
        model.acknowledge(id)
    }

    protected fun TestScope.startVoice(
        voice: VoiceInput,
        holding: Boolean = false,
        idle: Boolean = false,
    ) {
        voice.start(holding)
        if (idle) advanceUntilIdle() else runCurrent()
    }

    protected fun voiceInput(
        model: ChatComposerModel,
        target: ComposerTarget = existing,
        editor: JournalEditor = JournalEditor(TextFieldState()),
        speech: VoiceService = Speech(),
        playback: ComposerVoicePlayback? = null,
        record: suspend (VoiceCapture) -> VoiceResult? = VoiceCapture::record,
        voiceOnly: () -> Boolean = { false },
        onSend: () -> Boolean = { error("Unexpected send") },
    ) =
        VoiceInput(
            TextController(editor, model, target),
            model.uiState.value.draftKey(target),
            speech,
            playback,
            record = record,
            voiceOnly = voiceOnly,
            send = onSend,
        )

    protected suspend fun ChatComposerModel.awaitUploaded(target: ComposerTarget = existing) =
        uiState.first {
            it.attachments(target).singleOrNull()?.reference != null
        }

    protected fun TestScope.startHeldFirstSend(
        service: Service,
        create: (Boolean, WorkspaceIdentity) -> ChatComposerModel,
        target: ComposerTarget,
        text: String = "First",
        beforeUpload: (DraftChatAttachment) -> Unit = {},
    ): Triple<ChatComposerModel, CompletableDeferred<Unit>, String> {
        service.enableAttachments(beforeUpload)
        val receipt = service.holdFirstInput()
        val model = openModel(create, target)
        editAndSend(model, target, text)
        return Triple(model, receipt, service.firstInputs.single().clientThreadId)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class VoiceInputTest : VoiceInputTestFixture() {
    @Test
    fun tapSamplesRefreshOnlyTheWaveformAndSurviveDiscardDuringExit() = check { _, _, create ->
        val model = openModel(create)
        val voiceOnly = mutableStateOf(false)
        val release = CompletableDeferred<Unit>()
        val voice =
            voiceInput(
                model,
                record = {
                    release.await()
                    VoiceResult(wave, VoiceAction.Draft)
                },
                voiceOnly = { voiceOnly.value },
            )
        startVoice(voice)
        val capture = checkNotNull(voice.capture)
        val shown = voice.tray() as VoiceTray.Recording
        val changed = mutableSetOf<String>()
        val observer = SnapshotStateObserver { it() }
        observer.start()
        try {
            observer.observeReads("tray", { changed.add(it) }) { voice.tray() }
            observer.observeReads("waveform", { changed.add(it) }) { shown.waveform.samples }
            Snapshot.withMutableSnapshot { capture.waveform.append(0.25f, 60_000_000L) }
            assertEquals(setOf("waveform"), changed)
            Snapshot.withMutableSnapshot { voiceOnly.value = true }
            assertTrue("tray" in changed)
            assertFalse((voice.tray() as VoiceTray.Recording).canTranscribe)
        } finally {
            observer.stop()
        }
        capture.waveform.append(0.75f, 120_000_000L)
        capture.discard()
        completeAndRun(release)
        assertNull(voice.tray())
        assertTrue(model.attachments().isEmpty())
        val last = shown.waveform.samples
        assertEquals(listOf(0.25f, 0.75f), last.levels)
        assertEquals(120_000_000L, last.lastSampleNanos)
    }

    @Test
    fun webVoiceDraftWithFilesBeforeTheBodySurvivesEditingAndFirstSend() =
        check { service, _, create ->
            val remote = ServerDraftTarget()
            service.drafts[remote] =
                parseJsonObject(
                    """
                        {
                          "draftUserMessage":{"version":1,"parts":[
                            {"type":"voice","clips":[{"fileId":"${sampleClip.id}"}]},
                            {"type":"file","fileId":"${notesFile.id}","filenameSnapshot":"Notes.txt","contentType":"text/plain"},
                            {"type":"text","text":"See "},
                            {"type":"chat_thread","threadId":"$CHAT_PERSONAL","titleSnapshot":"Chat"}
                          ]},
                          "draftAttachments":[
                            {"id":"${notesFile.id}","filename":"Notes.txt","contentType":"text/plain","size":4,"url":"/notes"}
                          ]
                        }
                        """,
                )

            val model = openIdle(create, home)
            val mentions = listOf(Mention(4, 9, ComposerMentionTarget.Chat(CHAT_PERSONAL, "Chat")))
            val attachments = listOf(notesFile, sampleClip)
            val state = model.uiState.value
            assertEquals("See @Chat", state.entry(home).text)
            assertEquals(mentions, state.mentions(home))
            assertEquals(attachments, state.attachments(home).map { it.reference })

            settleAfter { model.edit(home, ComposerInlineContent("See @Chat!", mentions)) }
            val saved = service.drafts.getValue(remote)
            assertEquals(plainDraftDocument("See @Chat!", attachments, mentions = mentions), saved)
            settleAfter { model.send(home) }
            val expected = wireMessage(checkNotNull(saved.messageParts()))
            assertEquals(expected, service.firstInputs.single().userMessage)
        }

    @Test
    fun suggestionPreservesRepeatedClipsAndAnOrdinaryFileWithTheSameId() =
        check { service, _, create ->
            val intro = voiceReference("22222222-2222-4222-8222-222222222222")
            val file = AttachmentRef(sampleClip.id, "audio.wav", "audio/wav", 512, "/audio")
            service.drafts[existingRemote] =
                plainDraftDocument("Old", listOf(file, sampleClip, sampleClip))
            val model = openIdle(create)
            val before = model.attachments().filter { it.voice }
            model.prependSuggestion(
                "card",
                "preset",
                CHAT_PERSONAL,
                plainDraftDocument("New", listOf(intro)),
                true,
            )
            advanceUntilIdle()

            val rows = model.attachments()
            val clips = rows.filter { it.voice }
            assertEquals(listOf(intro, sampleClip, sampleClip), clips.map { it.reference })
            assertEquals(before, clips.drop(1))
            assertEquals(4, rows.map { it.key }.toSet().size)
            val expectedValue =
                plainDraftDocument("New\n\nOld", listOf(file, intro, sampleClip, sampleClip))
            assertEquals(expectedValue, service.drafts[existingRemote])

            settleAfter { model.removeAttachment(clips[1].key) }
            val expected = plainDraftDocument("New\n\nOld", listOf(file, intro, sampleClip))
            assertEquals(expected, service.drafts[existingRemote])
            settleAfter { model.send(existing) }
            assertEquals(
                wireMessage(
                    composerMessageParts(
                        "New\n\nOld",
                        emptyList(),
                        listOf(file, intro, sampleClip),
                    ),
                ),
                service.requests.single().userMessage,
            )
        }

    @Test
    fun suggestionExceedingClipLimitLeavesTheEntireDraftUntouched() = check { service, _, create ->
        val original = plainDraftDocument("Old", List(MaxVoiceClips) { sampleClip })
        service.drafts[existingRemote] = original
        val model = openIdle(create)
        val error = runCatching {
            model.prependSuggestion(
                "card",
                "preset",
                CHAT_PERSONAL,
                plainDraftDocument("New", listOf(sampleClip)),
                true,
            )
        }
        advanceUntilIdle()
        assertTrue(error.exceptionOrNull() is ApiFailure.IncompatibleResponse)
        assertEquals(original, service.drafts[existingRemote])
        assertEquals("Old", model.entry().text)
        assertEquals(MaxVoiceClips, model.attachments().size)
    }

    @Test
    fun dictationReplacesOnlyTheSelectionAndNeverUploadsOrSends() = check { service, _, create ->
        val model = openModel(create)
        val text = "before old after"
        model.edit(existing, text)
        val editor = JournalEditor(TextFieldState(text, TextRange(7, 10)))
        val speech = Speech(transcript = { "new" })
        val voice = voiceInput(model, editor = editor, speech = speech, record = waveRecord())
        startVoice(voice, idle = true)
        assertEquals("before new after", editor.text)
        assertFalse(editor.keyboardRequested)
        assertEquals(TextRange(10), editor.selection)
        assertEquals(editor.text, model.entry().text)
        assertTrue(model.attachments().isEmpty())
        assertTrue(service.requests.isEmpty())
    }

    @Test
    fun heldToTextRestoresEditingOnReleaseBeforeTranscriptionFinishes() =
        check { service, _, create ->
            val model = openModel(create)
            val editor = JournalEditor(TextFieldState())
            val release = CompletableDeferred<VoiceResult>()
            val transcript = CompletableDeferred<String>()
            val voice =
                voiceInput(
                    model,
                    editor = editor,
                    speech = Speech(transcript::await),
                    record = { release.await() },
                )
            startVoice(voice, holding = true)
            assertNull(voice.tray())
            assertFalse(editor.keyboardRequested)
            runStep { release.complete(VoiceResult(wave, VoiceAction.Text)) }
            assertEquals(VoiceTray.Converting, voice.tray())
            assertAllTrue(voice.converting, editor.keyboardRequested)
            editor.keyboardRequested = false
            settleAfter { transcript.complete("Hello") }
            assertFalse(editor.keyboardRequested)
            assertEquals("Hello", editor.text)
            assertEquals(TextRange(5), editor.selection)
            assertTrue(model.attachments().isEmpty())
            assertTrue(service.requests.isEmpty())
        }

    @Test
    fun convertingAClipWaitsForTheEditorToMatchTheRefreshedDraft() = check { service, _, create ->
        val skill =
            ComposerMentionTarget.WorkspaceSkill(CHAT_PERSONAL, "plan", "plan/SKILL.md", "personal")
        val mentions = listOf(Mention(0, 5, skill))
        service.drafts[existingRemote] =
            plainDraftDocument("/plan", listOf(sampleClip), mentions = mentions)
        val model = openIdle(create)
        val recording = model.attachments().single()
        val editor = JournalEditor(TextFieldState("@re", TextRange(3)))
        var reads = 0
        val speech =
            Speech(transcript = { "!" }) {
                reads++
                wave
            }
        val voice = voiceInput(model, editor = editor, speech = speech)

        settleAfter { voice.convert(recording) }
        assertEquals(0, reads)
        assertEquals(R.string.voice_changed, voice.error)
        assertEquals(listOf(recording), model.attachments())
        assertEquals("/plan", model.entry().text)

        editor.adoptExternal("/plan", TextRange(5))
        settleAfter { voice.convert(recording) }
        assertEquals(1, reads)
        assertEquals("/plan!", editor.text)
        assertEquals(mentions, model.uiState.value.mentions(existing))
        assertTrue(model.attachments().isEmpty())
        assertTrue(service.requests.isEmpty())
    }

    @Test
    fun dictatingDuringARefreshKeepsTheRecordingAndTheNewReference() = check { service, _, create ->
        service.enableAttachments()
        val model = openModel(create)
        val report = ComposerMentionTarget.Artifact(CHAT_PERSONAL, "Report")
        val remote = ComposerInlineContent("Report", listOf(Mention(0, 6, report)))
        model.edit(existing, remote)
        val editor = JournalEditor(TextFieldState("@re", TextRange(3)))
        val voice = voiceInput(model, editor = editor, record = waveRecord())

        voice.start(false)
        val clip = model.awaitUploaded().attachments(existing).single()
        assertEquals(R.string.voice_changed, voice.error)
        assertTrue(clip.voice)
        assertTrue(model.attachmentFile(clip.key).readBytes().contentEquals(wave))
        assertEquals(remote, model.uiState.value.inlineContent(existing))
        assertTrue(service.requests.isEmpty())
    }

    @Test
    fun removingAnEmptyNoteBeforeConversionFinishesKeepsTheClip() = check { service, _, create ->
        service.drafts[existingRemote] =
            EditableComposerDraft(feedbackBlocks = listOf(ComposerFeedbackBlock("q", "Review")))
                .draftDocument(listOf(sampleClip))
        val model = openIdle(create)
        val state = model.uiState.value
        val blockId = checkNotNull(state.draft(existing)).feedbackBlocks.single().id
        val clip = model.attachments().single()
        val editor = JournalEditor(TextFieldState())
        val transcript = CompletableDeferred<String>()
        val voice =
            VoiceInput(
                TextController(editor, model, existing, blockId),
                state.draftKey(existing),
                Speech(transcript::await) { wave },
                playback = null,
            ) {
                error("Unexpected send")
            }

        runStep { voice.convert(clip) }
        assertTrue(voice.converting)
        // The old controller can still be mounted until the next Compose frame.
        model.removeFeedback(existing, blockId)
        settleAfter { transcript.complete("Hello") }
        assertEquals(R.string.voice_changed, voice.error)
        assertEquals(listOf(clip), model.attachments())
        assertEquals("", editor.text)
        assertFalse(model.uiState.value.hasFeedback(existing))
    }

    @Test
    fun editingDuringConversionKeepsTheClipAndRetryPreservesFilesAndMentions() =
        check { service, _, create ->
            val mention = Mention(4, 9, ComposerMentionTarget.Chat(CHAT_PERSONAL, "Chat"))
            val text = "Old @Chat"
            service.drafts[existingRemote] =
                plainDraftDocument(text, listOf(notesFile, sampleClip), mentions = listOf(mention))
            val model = openIdle(create)
            val original = model.attachments()
            val recording = original.single { it.voice }
            val editor = JournalEditor(TextFieldState(text, TextRange(0, 3)))
            val result = CompletableDeferred<String>()
            val voice = voiceInput(model, editor = editor, speech = Speech(result::await) { wave })
            runStep { voice.convert(recording) }
            assertTrue(voice.converting)
            editor.replace("$text!", TextRange(0, 3))
            model.edit(existing, ComposerInlineContent(editor.text, listOf(mention)))
            settleAfter { result.complete("Updated") }
            assertEquals("$text!", editor.text)
            assertEquals(original, model.attachments())
            settleAfter { voice.convert(recording) }
            assertEquals("Updated @Chat!", editor.text)
            assertEquals(TextRange(7), editor.selection)
            assertEquals(listOf(mention.shiftedBy(4)), model.uiState.value.mentions(existing))
            assertEquals(listOf(notesFile), model.attachments().map { it.reference })
            assertTrue(service.requests.isEmpty())
        }

    @Test
    fun directSendWaitsForPrivateClipAndDispatchesOnce() = check { service, _, create ->
        service.enableAttachments()
        val model = openModel(create)
        val sent = CompletableDeferred<Unit>()
        val editor = JournalEditor(TextFieldState())
        val voice =
            voiceInput(model, editor = editor, record = waveRecord(VoiceAction.Send)) {
                model.send(existing)
                sent.complete(Unit)
            }
        voice.start(true)
        voice.start(true)
        settleAfter { sent.await() }
        assertFalse(editor.keyboardRequested)
        val request = service.requests.single()
        assertEquals(true, request.hasTextContent)
        val part =
            Json.encodeToJsonElement(
                    SendRequestVariant1UserMessage.serializer(),
                    request.userMessage,
                )
                .jsonObject
                .getValue("parts")
                .jsonArray
                .single()
                .jsonObject
        val clipId = checkNotNull(part.voiceClipIds()).single()
        assertTrue(isStrictUuid(clipId))
        assertEquals(1, model.sentVoiceSeconds(clipId))
    }

    @Test
    fun retryingAFailedReleaseUploadsWithoutSending() = check { service, _, create ->
        service.enableAttachments { error("Initial voice upload failed") }
        val model = openModel(create)
        voiceInput(model, record = waveRecord(VoiceAction.Send)).start(true)
        val failed =
            model.uiState.first { it.attachments(existing).singleOrNull()?.failure != null }
        val clip = failed.attachments(existing).single()
        assertFalse(failed.canSend(existing))
        assertTrue(model.attachmentFile(clip.key).readBytes().contentEquals(wave))
        model.edit(existing, "Notes")
        val mixed = model.uiState.value
        assertTrue(mixed.canSend(existing))
        val skip = checkNotNull(mixed.attachmentSkip(existing))

        val retriedKey = CompletableDeferred<String>()
        val finishRetry = service.gate()
        service.setAttachmentService({ _, attachment ->
            retriedKey.complete(attachment.key)
            finishRetry.await()
            voiceReference(attachment.key)
        })
        model.retryAttachment(clip.key)
        assertEquals(clip.key, retriedKey.await())
        assertFalse("Cannot send Notes while the clip is uploading", model.canSend())
        completeAndRun(finishRetry)
        val ready = model.awaitUploaded()
        assertTrue(ready.canSend(existing))
        assertEquals(clip.key, ready.attachments(existing).single().key)
        settleAfter { model.send(existing, null, skip) }
        assertTrue(service.requests.isEmpty())
    }

    @Test
    fun confirmedSkipKeepsOnlySuccessfulClipsInOrderWithOtherContent() =
        check { service, _, create ->
            var reject = false
            service.enableAttachments { check(!reject) }
            val file = AttachmentRef(sampleClip.id, "notes.txt", "text/plain", 4, "/notes.txt")
            service.drafts[existingRemote] = plainDraftDocument("Notes", listOf(file))
            val model = openModel(create)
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
            runStep { model.send(existing) }
            assertTrue(service.requests.isEmpty())
            assertEquals(state.attachments(existing), model.attachments())
            settleAfter { model.send(existing, null, skip) }
            val clips = listOf(voiceReference(first), voiceReference(last))
            val expected =
                wireMessage(listOf(voicePart(clips), textDraftPart("Notes"), file.draftPart()))
            assertEquals(expected, service.requests.single().userMessage)
            assertTrue(model.attachments().isEmpty())
        }

    @Test
    fun changingTheDestinationWhileRecordingDisarmsTheRelease() = check { service, _, create ->
        service.enableAttachments()
        val model = openModel(create, home)
        val recording = CompletableDeferred<VoiceResult>()
        val voice = voiceInput(model, home, record = { recording.await() })
        startVoice(voice, holding = true)
        val destination = DraftSendDestination(projectName = "New project")
        model.selectDestination(home, destination)
        recording.complete(VoiceResult(wave, VoiceAction.Send))
        val ready = model.awaitUploaded(home)
        advanceUntilIdle()
        assertEquals(destination, ready.entry(home).sendDestination)
        assertTrue(ready.canSend(home))
        assertFalse(voice.busy)
        assertTrue(service.firstInputs.isEmpty())
    }

    @Test
    fun silenceKeepsOriginalAudioAndTextWithoutDispatch() = check { service, _, create ->
        service.enableAttachments()
        val model = openModel(create)
        model.edit(existing, "Keep")
        val editor = JournalEditor(TextFieldState("Keep", TextRange(0, 4)))
        voiceInput(model, editor = editor, record = waveRecord()).start(false)
        val clip = model.awaitUploaded().attachments(existing).single()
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
        val model = openModel(create)
        val pending = CompletableDeferred<VoiceResult>()
        val playback = FakeComposerVoicePlayback()
        val voice =
            voiceInput(
                model,
                speech = Speech(),
                playback = playback,
                record = { pending.await() },
            )
        startVoice(voice, holding = true)
        assertTrue(playback.isRecording)
        voice.interrupt()
        pending.complete(VoiceResult(wave, VoiceAction.Send))
        assertTrue(model.awaitUploaded().canSend(existing))
        assertFalse(playback.isRecording)
        advanceUntilIdle()
        val clip =
            checkNotNull(service.drafts.getValue(existingRemote).editableContent())
                .attachments
                .single()
        assertAllTrue(clip.voice, service.requests.isEmpty())
        val restored = openIdle(create, replace = true)
        val saved = restored.attachments().single()
        assertEquals(clip, saved.reference)
        settleAfter { restored.removeAttachment(saved.key) }
        assertFalse(restored.canSend())
        assertFalse(
            checkNotNull(service.drafts.getValue(existingRemote).editableContent()).hasContent,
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
                failures += it
            },
        ) { service, _, create ->
            service.enableAttachments()
            val cases =
                listOf(
                    httpError(401),
                    ApiFailure.Unauthenticated(),
                    ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")),
                )
            for ((index, failure) in cases.withIndex()) {
                val label = "failure=$failure"
                authorized = true
                val model = openModel(create, replace = index > 0)
                val beforeKeys = model.attachments().map { it.key }.toSet()
                assertEquals(label, index, beforeKeys.size)
                val speech = Speech(transcript = { throw failure })
                val voice = voiceInput(model, speech = speech, record = waveRecord())
                voice.start(holding = false)
                val state =
                    model.uiState.first { current ->
                        current.attachments(existing).any { it.key !in beforeKeys && it.staged }
                    }
                advanceUntilIdle()
                assertFalse(label, voice.converting)
                assertEquals(label, 0, voice.error)
                assertEquals(label, listOf(failure), failures.takeLast(1))
                val added = state.attachments(existing).single { it.key !in beforeKeys }
                assertTrue(label, added.voice)
                assertTrue(label, model.attachmentFile(added.key).readBytes().contentEquals(wave))
            }
            assertEquals(cases, failures)
        }
    }

    @Test
    fun dictationKeepsQuotaAndSignedDownloadFailuresLocalWithoutReportingSessionFailure() {
        val failures = mutableListOf<Exception>()
        check(onFailure = { failures += it }) { service, _, create ->
            service.drafts[existingRemote] = plainDraftDocument("", listOf(sampleClip))
            val model = openIdle(create)
            val recording = model.attachments().single { it.voice }

            for ((failure, expectedError) in
                listOf(
                    VoiceQuotaExceeded() to R.string.voice_quota,
                    httpError(402) to R.string.voice_quota,
                    httpError(429) to R.string.voice_quota,
                )) {
                val label = "failure=$failure"
                val voice = voiceInput(model, speech = Speech({ throw failure }) { wave })
                settleAfter { voice.convert(recording) }
                assertFalse(label, voice.converting)
                assertEquals(label, expectedError, voice.error)
                assertTrue(label, failures.isEmpty())
            }

            val speech = Speech(clip = { throw SignedTransferHttpException(401, null) })
            val voice = voiceInput(model, speech = speech)
            settleAfter { voice.convert(recording) }
            assertFalse(voice.converting)
            assertEquals(R.string.voice_dictation_failed, voice.error)
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    fun staleDictationAuthFailureAfterRetirementDoesNotReportSaveOrShowError() {
        var authorized = true
        val failures = mutableListOf<Exception>()
        check(authorized = { authorized }, onFailure = { failures += it }) { service, _, create ->
            service.enableAttachments()
            val model = openModel(create)
            val transcript = CompletableDeferred<String>()
            val voice = voiceInput(model, speech = Speech(transcript::await), record = waveRecord())
            startVoice(voice)
            assertTrue(voice.converting)

            authorized = false
            settleAfter { transcript.completeExceptionally(httpError(401)) }
            assertFalse(voice.converting)
            assertEquals(0, voice.error)
            assertTrue(failures.isEmpty())
            assertTrue(model.attachments().isEmpty())
        }
    }

    @Test
    fun retiredDictationCompletionLeavesEditorAndDraftUntouched() {
        var authorized = true
        val failures = mutableListOf<Exception>()
        check(authorized = { authorized }, onFailure = { failures += it }) { service, _, create ->
            service.enableAttachments()
            service.drafts[existingRemote] = plainDraftDocument("Original", listOf(sampleClip))
            val model = openIdle(create)
            val originalAttachments = model.attachments()
            val recording = originalAttachments.single { it.voice }

            val converted = CompletableDeferred<String?>()
            val editor = JournalEditor(TextFieldState("Original", TextRange(0, 8)))
            val convertVoice =
                voiceInput(model, editor = editor, speech = Speech(converted::await) { wave })
            runStep { convertVoice.convert(recording) }
            assertTrue(convertVoice.converting)

            authorized = false
            settleAfter { converted.complete("Updated") }
            assertFalse(convertVoice.converting)
            assertEquals(0, convertVoice.error)
            assertEquals(0, convertVoice.insertions)
            assertEquals("Original", editor.text)
            assertEquals(originalAttachments, model.attachments())
            assertTrue(failures.isEmpty())

            authorized = true
            val silence = CompletableDeferred<String?>()
            val freshVoice =
                voiceInput(
                    model,
                    editor = editor,
                    speech = Speech(silence::await),
                    record = waveRecord(),
                )
            startVoice(freshVoice)
            assertTrue(freshVoice.converting)

            authorized = false
            settleAfter { silence.complete(null) }
            assertFalse(freshVoice.converting)
            assertEquals(0, freshVoice.error)
            assertEquals(originalAttachments, model.attachments())
            assertTrue(failures.isEmpty())
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class VoiceComposerTargetTest : VoiceInputTestFixture() {
    @Test
    fun aProjectDeletedDuringVoiceUploadKeepsTheClipWithoutSendingOutside() =
        check { service, _, create ->
            val upload = service.gate()
            service.setAttachmentService({ _, clip ->
                upload.await()
                voiceReference(clip.key)
            })
            val model = openIdle(create, project)
            val editor = JournalEditor(TextFieldState())
            val voice = voiceInput(model, project, editor, record = waveRecord(VoiceAction.Send))
            startVoice(voice, holding = true)
            assertTrue(voice.sending)
            assertEquals(VoiceTray.Sending, voice.tray())

            // The workspace keeps this editor mounted while moving the shared draft back Home.
            assertTrue(model.recoverDeletedProjectDraft(project) { it == CHAT_PROJECT })
            openAndRun(model, home)
            voice.bind(TextController(editor, model, home), model.uiState.value.draftKey(home))
            completeAndRun(upload)
            val ready = model.awaitUploaded(home)
            advanceUntilIdle()
            assertFalse(voice.busy)
            assertTrue(ready.attachments(home).single().voice)
            assertTrue(ready.canSend(home))
            assertTrue(service.firstInputs.isEmpty())
            settleAfter { model.send(home) }
            assertEquals(1, service.firstInputs.size)
        }

    @Test
    fun enablingVoiceOnlyDuringCaptureKeepsAudioAndBlocksSavedClipConversion() =
        check { service, _, create ->
            service.enableAttachments()
            val model = openModel(create)
            var voiceOnly = false
            var requests = 0
            val voice =
                voiceInput(
                    model,
                    speech =
                        Speech(
                            transcript = {
                                requests++
                                "Text"
                            },
                            clip = {
                                requests++
                                wave
                            },
                        ),
                    record = {
                        voiceOnly = true
                        VoiceResult(wave, VoiceAction.Text)
                    },
                    voiceOnly = { voiceOnly },
                )
            startVoice(voice, holding = true, idle = true)
            val clip = model.awaitUploaded().attachments(existing).single()
            runStep { voice.convert(clip) }
            assertEquals(0, requests)
            assertEquals(listOf(clip), model.attachments())
            assertFalse(voice.busy)
        }

    @Test
    fun voiceOnlyDoesNotStartDirectionDictation() = check { _, _, create ->
        val target = ComposerTarget(threadId = CHAT_PERSONAL, suggestionId = "card")
        val model = openModel(create, target)
        var recorded = false
        val voice =
            voiceInput(
                model,
                target,
                record = {
                    recorded = true
                    null
                },
                voiceOnly = { true },
            )
        startVoice(voice, idle = true)
        assertFalse(recorded)
        assertFalse(voice.busy)
    }

    @Test
    fun directionDictatesIntoABlankEditorAndOnlyReplacesTheSelection() =
        check { service, _, create ->
            service.enableAttachments { error("Directions must never upload voice clips") }
            val target = ComposerTarget(threadId = CHAT_PERSONAL, suggestionId = "card")
            val model = openModel(create, target)
            val editor = JournalEditor(TextFieldState())
            var transcript = "Plan a walk"
            val voice =
                voiceInput(
                    model,
                    target,
                    editor,
                    speech = Speech(transcript = { transcript }),
                    record = { VoiceResult(wave, it.action) },
                )
            startVoice(voice, holding = true, idle = true)
            assertEquals("Plan a walk", editor.text)
            editor.select(TextRange(7, 11))
            transcript = "trip"
            startVoice(voice, idle = true)
            assertEquals("Plan a trip", model.entry(target).text)
            assertEquals(TextRange(11), editor.selection)
            assertTrue(model.attachments(target).isEmpty())
            assertTrue(model.entry().text.isEmpty())
            assertAllTrue(service.requests.isEmpty(), service.firstInputs.isEmpty())
        }

    @Test
    fun failedAndInterruptedDirectionDictationLeaveOnlyTheOriginalDraft() =
        check { service, _, create ->
            val uploads = mutableListOf<String>()
            service.enableAttachments { uploads += it.key }
            val target = ComposerTarget(suggestionId = "card")
            val model = openModel(create, target)
            model.edit(target, "Keep")
            val editor = JournalEditor(TextFieldState("Keep", TextRange(0, 4)))
            val release = service.gate()
            val voice =
                voiceInput(
                    model,
                    target,
                    editor,
                    record = {
                        if (it.holding) release.await()
                        VoiceResult(wave, VoiceAction.Text)
                    },
                )
            startVoice(voice, idle = true)
            assertEquals(R.string.dictation_no_speech, voice.error)
            startVoice(voice, holding = true)
            voice.interrupt()
            settleAfter { release.complete(Unit) }
            assertEquals(0, voice.error)
            assertEquals("Keep", model.entry(target).text)
            assertEquals(TextRange(0, 4), editor.selection)
            assertTrue(model.attachments(target).isEmpty())
            assertTrue(uploads.isEmpty())
        }

    @Test
    fun aReceiptDuringRecordingCannotSendTheNextDraft() = check { service, _, create ->
        service.enableAttachments()
        val receipt = service.holdWrite { AcceptedInput(checkNotNull(it.threadId)) }
        val model = openModel(create)
        editAndSend(model, existing, "First")
        val release = service.gate()
        val voice =
            voiceInput(
                model,
                record = {
                    release.await()
                    VoiceResult(wave, VoiceAction.Send)
                },
            )
        startVoice(voice, holding = true)
        assertTrue(voice.busy)
        assertEquals("First", service.requests.single().prompt)
        completeAndRun(receipt)
        assertTrue(model.entry().pending == null)
        release.complete(Unit)
        val ready = model.awaitUploaded()
        assertTrue(ready.canSend(existing))
        assertTrue(ready.attachments(existing).single().voice)
        assertEquals(1, service.requests.size)
        settleAfter { model.send(existing) }
        assertEquals(2, service.requests.size)
    }

    @Test
    fun aHoldStartedBeforeTheChatIsListedCanOnlyDraftOrTranscribe() = check { service, _, create ->
        service.enableAttachments()
        val model = openModel(create)
        val voice =
            voiceInput(
                model,
                record = { session ->
                    assertEquals(VoiceAction.Text, session.releaseAction(VoiceAction.Text))
                    VoiceResult(wave, session.releaseAction(VoiceAction.Send))
                },
            )
        voice.start(holding = true, sendAvailable = false)
        val ready = model.uiState.first { it.canSend(existing) }
        assertTrue(ready.attachments(existing).single().voice)
        assertTrue(service.requests.isEmpty())
    }

    @Test
    fun firstMessageConfirmationPreservesDictationAcrossRebindAndReceiptTimings() {
        for ((rebind, timing) in
            listOf(
                true to Receipt.DuringHold,
                false to Receipt.DuringHold,
                false to Receipt.BeforeHold,
                true to Receipt.AfterRelease,
            )) checkDictationHandoff(rebind, timing)
    }

    private enum class Receipt {
        BeforeHold,
        DuringHold,
        AfterRelease,
    }

    private fun checkDictationHandoff(rebind: Boolean, timing: Receipt) =
        check { service, _, create ->
            val label = "rebind=$rebind timing=$timing"
            service.enableAttachments { error("To text must not upload a voice draft") }
            val otherReceipt = service.holdWrite { AcceptedInput(checkNotNull(it.threadId)) }
            val receipt = service.holdFirstInput()
            val model = openModel(create, existing)
            editAndSend(model, existing, "Other chat")
            openAndRun(model, home)
            editAndSend(model, home, "First")
            val threadId = service.firstInputs.single().clientThreadId
            val thread = ComposerTarget(threadId = threadId)
            val editor = JournalEditor(TextFieldState())
            val release = service.gate()
            val transcript = service.gate()
            if (timing == Receipt.BeforeHold) completeAndRun(receipt)
            val pending = model.uiState.value
            val voice =
                voiceInput(
                    model,
                    home,
                    editor,
                    speech =
                        Speech(
                            transcript = {
                                transcript.await()
                                "Next"
                            },
                        ),
                    record = {
                        release.await()
                        VoiceResult(wave, VoiceAction.Text)
                    },
                )
            startVoice(voice, holding = true)
            assertFalse(label, editor.keyboardRequested)
            fun releaseToText() {
                completeAndRun(release)
                assertTrue(label, voice.converting)
                assertTrue(label, editor.keyboardRequested)
            }
            if (timing == Receipt.AfterRelease) releaseToText()
            if (timing != Receipt.BeforeHold) completeAndRun(receipt)
            if (rebind) {
                model.acknowledge(threadId)
                val accepted = model.uiState.value
                assertEquals(
                    label,
                    pending.entry(home).voiceKey(pending.draftKey(home)),
                    accepted.entry(thread).voiceKey(accepted.draftKey(thread)),
                )
                voice.bind(TextController(editor, model, thread), accepted.draftKey(thread))
            }
            if (timing != Receipt.AfterRelease) releaseToText()
            if (!rebind) model.acknowledge(threadId)
            assertTrue(label, editor.keyboardRequested)
            editor.keyboardRequested = false
            // A pending message in a different chat settles before the transcript arrives.
            completeAndRun(otherReceipt)
            assertEquals(label, existing.threadId, model.entry().receipt?.threadId)
            settleAfter { transcript.complete(Unit) }
            assertEquals(label, "Next", editor.text)
            assertFalse(label, editor.keyboardRequested)
            assertEquals(label, "Next", model.entry(thread).text)
            assertTrue(label, model.entry(home).text.isEmpty())
            assertTrue(label, model.attachments(thread).isEmpty())
            assertTrue(label, model.attachments(home).isEmpty())
            assertEquals(label, 1, service.firstInputs.size)
            assertEquals(label, "Other chat", service.requests.single().prompt)
        }

    @Test
    fun lateRecordingFollowsTheFirstMessageIntoTheConfirmedChat() = check { service, _, create ->
        val (model, receipt, threadId) = startHeldFirstSend(service, create, home)
        val thread = ComposerTarget(threadId = threadId)
        val release = service.gate()
        val voice = startDraftRecording(model, home, release)
        runCurrent()
        completeAndAck(receipt, model, threadId)
        voice.interrupt()
        openAndRun(model, existing)
        editAndSend(model, existing, "Other chat")
        assertEquals(existing.threadId, model.entry().receipt?.threadId)
        completeAndRun(release)
        assertTrue(model.attachments(thread).single().voice)
        val ready = model.awaitUploaded(thread)
        assertTrue(ready.attachments(home).isEmpty())
        assertTrue(ready.attachments(existing).isEmpty())
        assertEquals("Other chat", service.requests.single().prompt)
    }

    @Test
    fun interruptedRecordingSurvivesASecondNewChatBeforeTheRecorderFinishes() =
        check { service, _, create ->
            val (model, first, original) = startHeldFirstSend(service, create, home, "First chat")
            val release = service.gate()
            val voice = startDraftRecording(model, home, release)
            runCurrent()
            voice.interrupt()
            completeAndAck(first, model, original)

            editAndSend(model, home, "Second chat")
            assertEquals(2, service.firstInputs.size)
            val second = service.firstInputs.last().clientThreadId
            model.acknowledge(second)
            settleAfter { release.complete(Unit) }

            assertTrue(model.attachments(ComposerTarget(original)).single().voice)
            assertTrue(model.attachments(ComposerTarget(second)).isEmpty())
            assertTrue(model.attachments(home).isEmpty())
            assertEquals(2, service.firstInputs.size)
        }

    @Test
    fun recordingKeptInNewChatCannotBeClaimedByALaterFirstSendFromTheSameEntry() =
        check { service, _, create ->
            val (model, first, original) = startHeldFirstSend(service, create, project)
            openAndRun(model, home)
            val release = service.gate()
            startDraftRecording(model, home, release).interrupt()
            completeAndAck(first, model, original)

            val second = service.holdFirstInput()
            editAndSend(model, home, "Second")
            assertEquals(2, service.firstInputs.size)
            val next = service.firstInputs.last().clientThreadId
            completeAndRun(release)
            assertTrue(model.attachments(home).single().voice)
            completeAndAck(second, model, next)
            assertTrue(model.attachments(home).single().voice)
            val ready = model.awaitUploaded(home)
            assertTrue(ready.attachments(ComposerTarget(original)).isEmpty())
            assertTrue(ready.attachments(ComposerTarget(next)).isEmpty())
        }

    @Test
    fun interruptedRecordingCannotMoveHomeEditsIntoAnOlderProjectChat() {
        for (finishBeforeReceipt in listOf(true, false)) {
            val label = "finishBeforeReceipt=$finishBeforeReceipt"
            check { service, _, create ->
                val (model, receipt, id) =
                    startHeldFirstSend(service, create, project, "Start project chat")
                val release = service.gate()
                val voice = startDraftRecording(model, project, release)
                runCurrent()
                voice.interrupt()
                openAndRun(model, home)
                model.edit(home, "Home notes")
                if (finishBeforeReceipt) completeAndRun(release)
                completeAndAck(receipt, model, id)
                if (!finishBeforeReceipt) release.complete(Unit)
                advanceUntilIdle()

                assertEquals(label, "Home notes", model.entry(home).text)
                assertTrue(label, model.attachments(home).single().voice)
                assertTrue(label, model.entry(ComposerTarget(id)).text.isEmpty())
                assertTrue(label, model.attachments(ComposerTarget(id)).isEmpty())
                assertEquals(label, 1, service.firstInputs.size)
            }
        }
    }

    @Test
    fun recordingStaysWithLocalTextWhenTheConfirmedChatHasItsOwnDraft() =
        check { service, _, create ->
            val (model, receipt, id) = startHeldFirstSend(service, create, home)
            val thread = ComposerTarget(id)
            model.edit(home, "Local follow-up")
            val release = service.gate()
            val editor = JournalEditor(TextFieldState("Local follow-up"))
            val voice = startDraftRecording(model, home, release, editor)
            service.drafts[ServerDraftTarget(id)] = plainDraftDocument("Other device")
            openAndRun(model, thread)
            completeAndAck(receipt, model, id)
            voice.bind(TextController(editor, model, thread), thread.key)
            editor.replace("Other device", TextRange(0))
            settleAfter { release.complete(Unit) }

            assertEquals("Other device", model.entry(thread).text)
            assertTrue(model.attachments(thread).isEmpty())
            assertEquals("Local follow-up", model.entry(home).text)
            assertTrue(model.attachments(home).single().voice)
            assertEquals(1, service.firstInputs.size)
        }

    @Test
    fun recordingFromAnotherEntryKeepsTheWholeDraftInNewChatInEitherOrder() {
        for ((first, other) in listOf(home to project, project to home)) {
            for (finishFirst in listOf(false, true)) {
                val label = "$first->$other finishFirst=$finishFirst"
                check { service, _, create ->
                    val (model, receipt, id) = startHeldFirstSend(service, create, first)
                    val thread = ComposerTarget(id)
                    model.edit(first, "Notes")
                    openAndRun(model, other)
                    val release = service.gate()
                    val editor = JournalEditor(TextFieldState(model.entry(other).text))
                    val voice = startDraftRecording(model, other, release, editor)
                    runCurrent()
                    if (finishFirst) {
                        completeAndRun(release)
                        assertTrue(label, model.attachments(other).single().voice)
                    }
                    completeAndAck(receipt, model, id)
                    assertEquals(label, "Notes", model.entry(other).text)
                    if (!finishFirst) release.complete(Unit)
                    val ready = model.awaitUploaded(other)
                    assertTrue(label, ready.attachments(other).single().voice)
                    assertEquals(label, "Notes", ready.entry(other).text)
                    assertTrue(label, ready.entry(thread).text.isEmpty())
                    assertTrue(label, ready.attachments(thread).isEmpty())
                    assertFalse(label, voice.busy)
                    assertEquals(label, 1, service.firstInputs.size)
                }
            }
        }
    }

    @Test
    fun emptyRecordingFromAnotherEntryReleasesTheDraftBeforeConfirmation() =
        check { service, _, create ->
            val (model, receipt, id) = startHeldFirstSend(service, create, project)
            val thread = ComposerTarget(id)
            model.edit(project, "Keep in project")
            openAndRun(model, home)
            val editor = JournalEditor(TextFieldState(model.entry(home).text))
            val voice = voiceInput(model, home, editor, record = { null })
            startVoice(voice)
            assertEquals(R.string.voice_record_failed, voice.error)
            completeAndRun(receipt)
            assertEquals("Keep in project", model.entry(thread).text)
            assertTrue(model.entry(home).text.isEmpty())
            assertTrue(model.attachments(home).isEmpty())
        }

    @Test
    fun homeTranscriptionKeepsTheSharedTextWhileWaitingForTheTranscript() =
        check { service, _, create ->
            val (model, receipt, id) =
                startHeldFirstSend(service, create, project) { error("Unexpected upload") }
            val thread = ComposerTarget(id)
            model.edit(project, "Meeting")
            openAndRun(model, home)
            val transcript = service.gate()
            val voice =
                voiceInput(
                    model,
                    home,
                    JournalEditor(TextFieldState("Meeting", TextRange(7))),
                    speech =
                        Speech(
                            transcript = {
                                transcript.await()
                                " notes"
                            },
                        ),
                    record = waveRecord(),
                )
            startVoice(voice)
            assertTrue(voice.converting)
            completeAndRun(receipt)
            assertEquals("Meeting", model.entry(home).text)
            settleAfter { transcript.complete(Unit) }
            assertEquals("Meeting notes", model.entry(home).text)
            assertTrue(model.attachments(home).isEmpty())
            assertTrue(model.entry(thread).text.isEmpty())
            assertEquals(1, service.firstInputs.size)
        }

    @Test
    fun aRejectedFirstMessageKeepsTheRecordingWithTheRestoredDraft() = check { service, _, create ->
        service.enableAttachments()
        val model = openModel(create, home)
        editAndSend(model, home, "Previous chat")
        val previous = service.firstInputs.single().clientThreadId
        model.acknowledge(previous)
        val rejected = service.holdFirstInput { throw httpError(400, "BAD_REQUEST") }
        editAndSend(model, home, "Restore me")
        val release = service.gate()
        runStep { startDraftRecording(model, home, release) }
        completeAndRun(rejected)
        completeAndRun(release)
        assertTrue(model.attachments(home).single().voice)
        val ready = model.uiState.first { it.canSend(home) }
        assertEquals("Restore me", ready.entry(home).text)
        assertTrue(ready.attachments(ComposerTarget(threadId = previous)).isEmpty())
        assertEquals(2, service.firstInputs.size)
    }

    @Test
    fun rejectedFullDraftKeepsAllClipsUntilTrimmedRegardlessOfRecordingStopOrder() {
        for (finishFirst in listOf(false, true)) {
            val label = "finishFirst=$finishFirst"
            check { service, _, create ->
                service.enableAttachments()
                val remote = ServerDraftTarget()
                val original = List(MaxVoiceClips) { sampleClip }
                service.drafts[remote] = plainDraftDocument("First", original)
                val rejected = service.holdFirstInput { throw httpError(400, "BAD_REQUEST") }
                val model = openModel(create, home)
                runStep { model.send(home) }
                val release = service.gate()
                runStep { startDraftRecording(model, home, release) }
                suspend fun finishRecording() {
                    completeAndRun(release)
                    // Staging the WAV runs on Dispatchers.IO outside the test scheduler.
                    model.uiState.first { state ->
                        state.attachments(home).all { it.reference != null || it.failure != null }
                    }
                }
                if (finishFirst) finishRecording()
                val beforeRejection = service.drafts[remote]
                completeAndRun(rejected)
                if (!finishFirst) finishRecording()
                advanceUntilIdle()

                val restored = model.attachments(home)
                val recording = voiceReference(restored.last().key)
                assertEquals(label, original + recording, restored.map { it.reference })
                assertEquals(label, "First", model.entry(home).text)
                assertFalse(label, model.canSend(home))
                settleAfter { model.send(home) }
                assertEquals(label, 1, service.firstInputs.size)
                assertEquals(label, beforeRejection, service.drafts[remote])

                settleAfter { model.removeAttachment(restored.first().key) }
                val trimmed = original.drop(1) + recording
                assertEquals(label, plainDraftDocument("First", trimmed), service.drafts[remote])
                assertTrue(label, model.canSend(home))
                service.firstWrite = { AcceptedInput(it.clientThreadId) }
                settleAfter { model.send(home) }
                assertEquals(label, 2, service.firstInputs.size)
            }
        }
    }

    private fun startDraftRecording(
        model: ChatComposerModel,
        target: ComposerTarget,
        release: CompletableDeferred<Unit>,
        editor: JournalEditor = JournalEditor(TextFieldState()),
    ) =
        voiceInput(
                model,
                target,
                editor,
                record = {
                    release.await()
                    VoiceResult(wave, VoiceAction.Draft)
                },
            )
            .also { it.start(false) }
}
