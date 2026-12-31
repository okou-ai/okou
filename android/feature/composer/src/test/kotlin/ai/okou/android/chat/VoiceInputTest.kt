package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatAttachmentReference as AttachmentRef
import ai.okou.android.chat.ComposerTextController as TextController
import ai.okou.android.feature.composer.R
import ai.okou.android.state.JournalEditor
import androidx.compose.foundation.text.input.TextFieldState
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

    protected class PlaybackService : VoiceService {
        override suspend fun resolve(fileId: String): VoicePlaybackSource =
            error("Unexpected playback")
    }

    protected fun waveRecord(
        action: VoiceAction,
    ): suspend (VoiceCapture, File) -> VoiceResult = { _, file -> recorded(file, action) }

    protected fun recorded(
        file: File,
        action: VoiceAction,
        end: VoiceEnd = VoiceEnd.Released,
        audio: ByteArray = wave,
    ): VoiceResult {
        file.parentFile?.mkdirs()
        file.writeBytes(audio)
        return VoiceResult(file, audio.size.toLong(), action, end)
    }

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
        playback: VoicePlayback? = null,
        record: suspend (VoiceCapture, File) -> VoiceResult? = VoiceCapture::record,
        blockId: String? = null,
        onSend: () -> Boolean = { error("Unexpected send") },
    ) =
        VoiceInput(
            TextController(editor, model, target, blockId),
            model.uiState.value.draftKey(target),
            PlaybackService(),
            playback,
            record = record,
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
    fun timeoutStagesOneDraftAndTheNextRecordingUsesTheRemainingSpace() =
        check { service, _, create ->
            service.enableAttachments()
            val model = openModel(create)
            val release = service.gate()
            val limits = mutableListOf<Int>()
            val voice =
                voiceInput(
                    model,
                    record = { session, file ->
                        limits += session.limitSeconds
                        if (limits.size == 1) {
                            release.await()
                            recorded(file, VoiceAction.Draft, VoiceEnd.Limit)
                        } else {
                            session.discard()
                            null
                        }
                    },
                )
            startVoice(voice, holding = true)
            val held = checkNotNull(voice.capture)
            held.action = VoiceAction.Send
            completeAndRun(release)
            held.finish(VoiceAction.Send)
            val clip = model.awaitUploaded().attachments(existing).single()
            assertTrue(clip.staged)
            assertArrayEquals(wave, model.attachmentFile(clip.key).readBytes())
            assertEquals(R.string.voice_limit_saved, voice.noticeFor(listOf(clip)))
            assertNull(voice.noticeFor(emptyList()))
            startVoice(voice)
            assertEquals(listOf(819, 818), limits)
            assertNull(voice.noticeFor(listOf(clip)))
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
    fun tapSendWaitsForAnEarlierFileAfterTheRecordingUploads() =
        sendWithUploadingFile(holding = false, fileFirst = false)

    @Test
    fun holdSendWaitsForTheRecordingAfterAnEarlierFileUploads() =
        sendWithUploadingFile(holding = true, fileFirst = true)

    private fun sendWithUploadingFile(holding: Boolean, fileFirst: Boolean) =
        checkAfterFirstUpload(holding, fileFirst) { service, model, last ->
            completeAndRun(last)
            val expected = wireMessage(listOf(voicePart(listOf(sampleClip)), notesFile.draftPart()))
            assertEquals(expected, service.requests.single().userMessage)
            assertTrue(model.attachments().isEmpty())
        }

    @Test
    fun retryingAnEarlierFileDoesNotSendTheUploadedRecording() =
        checkAfterFirstUpload(holding = true, fileFirst = false) { service, model, file ->
            runStep { file.completeExceptionally(networkError()) }
            val failed = model.attachments().single { it.failure != null }
            assertFalse(failed.voice)
            service.enableAttachments()
            model.retryAttachment(failed.key)
            model.uiState.first { state ->
                state.attachments(existing).all { it.reference != null }
            }
            advanceUntilIdle()
            assertTrue(service.requests.isEmpty())
            assertEquals(2, model.attachments().size)
            assertTrue(model.canSend())
        }

    @Test
    fun clearingTheVisualizationWhileAFileUploadsKeepsTheRecordingAsADraft() =
        checkAfterFirstUpload(
            holding = false,
            fileFirst = false,
            prepare = {
                editVisualization(existing) { VisualizationSelection(VisualizationOutput.Report) }
            },
        ) { service, model, file ->
            assertNotNull(model.uiState.value.visualization(existing))
            runStep { model.editVisualization(existing) { VisualizationSelection() } }
            completeAndRun(file)
            assertTrue(service.requests.isEmpty())
            assertNull(model.uiState.value.visualization(existing))
            assertEquals(2, model.attachments().size)
            assertTrue(model.canSend())
        }

    @Test
    fun editingTextOutsideTheActiveQuoteWhileAFileUploadsCancelsVoiceSend() =
        checkAfterFirstUpload(
            holding = true,
            fileFirst = false,
            prepare = { assertTrue(addFeedback(existing, ComposerFeedbackSelection("Quote"))) },
        ) { service, model, file ->
            val gap = checkNotNull(model.uiState.value.draft(existing)).textGaps.first()
            runStep { model.edit(existing, ComposerInlineContent("Revised"), gap.id) }
            completeAndRun(file)
            assertTrue(service.requests.isEmpty())
            assertEquals("Revised", model.uiState.value.draft(existing)?.blockContent(gap.id)?.text)
            assertEquals(2, model.attachments().size)
            assertTrue(model.canSend())
        }

    private fun checkAfterFirstUpload(
        holding: Boolean,
        fileFirst: Boolean,
        prepare: ChatComposerModel.() -> Unit = {},
        finish: suspend TestScope.(Service, ChatComposerModel, CompletableDeferred<Unit>) -> Unit,
    ) = check { service, store, create ->
        val fileStarted = service.gate()
        val clipStarted = service.gate()
        val file = service.gate()
        val clip = service.gate()
        service.setAttachmentService({ _, attachment ->
            if (attachment.voice) {
                clipStarted.complete(Unit)
                clip.await()
                sampleClip
            } else {
                fileStarted.complete(Unit)
                file.await()
                notesFile
            }
        })
        val model = openModel(create).apply(prepare)
        val source = store.registerAttachment(notesFile.filename)
        model.addAttachments(existing.key, existing.key, listOf(source))
        fileStarted.await()
        val blockId = model.uiState.value.draft(existing)?.feedbackBlocks?.lastOrNull()?.id
        val voice =
            voiceInput(model, record = waveRecord(VoiceAction.Send), blockId = blockId) {
                model.send(existing)
                true
            }
        voice.start(holding)
        clipStarted.await()
        completeAndRun(if (fileFirst) file else clip)
        assertTrue(service.requests.isEmpty())
        val tray = voice.tray() as VoiceTray.Sending
        assertTrue(model.attachments().visibleVoiceClips(tray).isEmpty())

        finish(service, model, if (fileFirst) clip else file)
        assertFalse(voice.busy)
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
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class VoiceComposerTargetTest : VoiceInputTestFixture() {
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
                record = { _, file ->
                    release.await()
                    recorded(file, VoiceAction.Send)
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
    fun aHoldStartedBeforeTheChatIsListedCanOnlyDraft() = check { service, _, create ->
        service.enableAttachments()
        val model = openModel(create)
        val voice =
            voiceInput(
                model,
                record = { session, file ->
                    recorded(file, session.releaseAction(VoiceAction.Send))
                },
            )
        voice.start(holding = true, sendAvailable = false)
        val ready = model.uiState.first { it.canSend(existing) }
        assertTrue(ready.attachments(existing).single().voice)
        assertTrue(service.requests.isEmpty())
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
    fun emptyRecordingFromAnotherEntryReleasesTheDraftBeforeConfirmation() =
        check { service, _, create ->
            val (model, receipt, id) = startHeldFirstSend(service, create, project)
            val thread = ComposerTarget(id)
            model.edit(project, "Keep in project")
            openAndRun(model, home)
            val editor = JournalEditor(TextFieldState(model.entry(home).text))
            val voice = voiceInput(model, home, editor, record = { _, _ -> null })
            startVoice(voice)
            assertEquals(R.string.voice_record_failed, voice.error)
            completeAndRun(receipt)
            assertEquals("Keep in project", model.entry(thread).text)
            assertTrue(model.entry(home).text.isEmpty())
            assertTrue(model.attachments(home).isEmpty())
        }

    @Test
    fun aRejectedFirstRecordingLeavesOnlyTheFollowUpDraft() = check { service, _, create ->
        service.enableAttachments()
        val model = openModel(create, home)
        val rejected = service.holdFirstInput { throw httpError(400, "BAD_REQUEST") }
        val voice =
            voiceInput(model, home, record = waveRecord(VoiceAction.Send)) {
                model.send(home)
                true
            }
        startVoice(voice)
        model.uiState.first { it.entry(home).pending != null }
        assertNull(voice.tray())
        assertTrue(model.attachments(home).isEmpty())
        model.edit(home, "Next question")
        completeAndRun(rejected)
        assertNull(model.entry(home).pending)
        assertEquals("Next question", model.entry(home).text)
        assertTrue(model.attachments(home).isEmpty())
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
                record = { _, file ->
                    release.await()
                    recorded(file, VoiceAction.Draft)
                },
            )
            .also { it.start(false) }
}
