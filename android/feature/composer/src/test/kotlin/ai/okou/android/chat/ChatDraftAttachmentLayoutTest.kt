package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.chat.AttachmentFailure as Failure
import ai.okou.android.chat.EditableComposerDraft as Draft
import ai.okou.android.runWithManualClock
import ai.okou.android.state.JournalEditor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ChatDraftAttachmentLayoutTest : ComposeRuleFixture, DraftComposerFixture {
    override val draftContext
        get() = compose.activity

    private val scale = mutableFloatStateOf(1f)
    @get:Rule
    override val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(TestMotionDurationScale(scale)),
        )
    @get:Rule override val temporary = TemporaryFolder()
    private val restoration = StateRestorationTester(compose)
    private val interactive = mutableStateOf(true)
    private val opened = mutableListOf<ChatAttachmentReference>()

    private fun uuid() = UUID.randomUUID().toString()

    private fun restoredVoiceClip() = voiceReference(uuid()).restoredAttachment()

    private fun voiceClip(size: Long, failure: Failure? = null) =
        DraftChatAttachment(
            uuid(),
            "voice.wav",
            "audio/wav",
            size,
            staged = true,
            failure = failure,
            voice = true,
        )

    private fun withLocalFile(
        model: ChatComposerModel,
        key: String,
        bytes: ByteArray,
        block: (File) -> Unit,
    ) {
        val local = model.writeStagedBytes(key, bytes)
        try {
            block(local)
        } finally {
            val _ = local.delete()
        }
    }

    private fun withDraft(
        draft: Draft = Draft(),
        transcript: CompletableDeferred<String>? = null,
        test: (ChatComposerModel) -> Unit,
    ) =
        withDraftComposer(
            draft = draft,
            wrapService = { service ->
                if (transcript == null) service
                else
                    object : ChatComposerService by service {
                        override val voiceService: VoiceService =
                            object : VoiceService by checkNotNull(service.voiceService) {
                                override suspend fun readClip(file: File?, fileId: String?) =
                                    encodeVoiceWav(ShortArray(3200), 3200)

                                override suspend fun dictate(
                                    wav: ByteArray,
                                    text: String,
                                    start: Int,
                                    end: Int,
                                ) = transcript.await()
                            }
                    }
            },
            block = test,
        )

    private fun openField(
        model: ChatComposerModel,
        content: @Composable (ComposerTarget) -> Unit = { ChatComposerField(model, it) },
    ): ComposerTarget {
        val target = ComposerTarget()
        compose.runOnUiThread { model.open(target) }
        restoration.setContent { OkouTheme { content(target) } }
        return target
    }

    private fun withAttachment(
        attachment: DraftChatAttachment,
        fontScale: Float = 1f,
        check: (ChatComposerModel, FakeComposerAttachmentPreviews) -> Unit,
    ) {
        val previews = FakeComposerAttachmentPreviews(openUploaded = { opened += it })
        withDraft(Draft(attachments = listOf(attachment))) { model ->
            restoration.setContent {
                OkouTheme {
                    CompositionLocalProvider(
                        LocalDensity provides Density(LocalDensity.current.density, fontScale),
                        LocalDestinationInteractive provides interactive.value,
                    ) {
                        ChatDraftAttachments(
                            model = model,
                            attachments = listOf(attachment),
                            progress = emptyMap(),
                            reselect = {},
                            previews = previews,
                            openLocalPreview = { error("Unexpected local preview") },
                            restoreImage = null,
                            onImageFocusRestored = {},
                        )
                    }
                }
            }
            check(model, previews)
        }
    }

    // Flush layout after each frame so the paused host measures the transition as it draws.
    private fun advanceVoiceFrames() =
        repeat(5) {
            nextFrameAndSettle()
        }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun aMultilineTranscriptIsEditableWhileTheVoiceControlsCollapse() {
        val clip = restoredVoiceClip()
        val result = CompletableDeferred<String>()
        withDraft(Draft(dirty = true, attachments = listOf(clip)), result) { model ->
            val target =
                openField(model) {
                    CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                        ChatComposerField(model, it)
                    }
                }
            // A second tap can reach the toolbar before the transcription tray replaces it.
            clickBeforeNextFrame(awaitDescription("To text"), desc("Send"))
            text("Preparing text…").assertIsDisplayed()
            onIdle {
                assertFalse(model.uiState.value.firstInputPending)
                assertEquals(listOf(clip), model.uiState.value.attachments(target))
            }
            val editor = tag("message_input")
            fun height() = editor.fetchSemanticsNode().boundsInRoot.height
            val before = height()
            val lines = "First line\nSecond line\nThird line\nFourth line"
            compose.runWithManualClock {
                onIdle {
                    val _ = result.complete(lines)
                }
                advanceVoiceFrames()
                val growing = height()
                editor.assertIsEnabled()
                text(lines).assertIsDisplayed()
                node(hasContentDescription("Remove voice draft") and isEnabled())
                    .assertDoesNotExist()
                advance(300)
                desc("Remove voice draft").assertDoesNotExist()
                desc("Send").assertIsEnabled()
                val expanded = height()
                val diagnostic = "Editor height $before -> $growing -> $expanded"
                assertTrue(diagnostic, growing > before && growing < expanded)
                onIdle {
                    assertEquals(lines, model.uiState.value.entry(target).text)
                    assertTrue(model.uiState.value.attachments(target).isEmpty())
                }
            }
        }
    }

    @Test
    fun voiceDraftsResizeFromTheEditorAndRetireRemovedActionsImmediately() {
        val clip = restoredVoiceClip()
        val clips = mutableStateOf(listOf(clip))
        withDraft { model ->
            restoration.setContent {
                OkouTheme {
                    CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                        Box(Modifier.height(320.dp), contentAlignment = Alignment.BottomStart) {
                            Box(Modifier.testTag("clips")) {
                                ComposerSlot(clips.value.takeIf { it.isNotEmpty() }) {
                                    VoiceDrafts(null, model, it, enabled = true, source = null)
                                }
                            }
                        }
                    }
                }
            }
            fun bounds() = tag("clips").fetchSemanticsNode().boundsInRoot
            val delete = desc("Remove voice draft")
            val full = bounds()
            delete.assertIsDisplayed()
            compose.runWithManualClock {
                fun show(visible: Boolean) {
                    compose.runOnIdle { clips.value = if (visible) listOf(clip) else emptyList() }
                    advanceVoiceFrames()
                }
                fun assertIntermediate(label: String) {
                    val mid = bounds()
                    val diagnostic = "Expected intermediate height ($label) in (0, $full), got $mid"
                    assertTrue(diagnostic, mid.height > 0f && mid.height < full.height)
                    assertEquals(full.bottom, mid.bottom, 0f)
                }
                show(false)
                assertIntermediate("closing")
                node(hasContentDescription("Remove voice draft") and isEnabled())
                    .assertDoesNotExist()
                advance(300)
                delete.assertDoesNotExist()
                assertEquals(0f, bounds().height, 0f)
                show(true)
                assertIntermediate("opening")
                advance(300)
                assertEquals(full, bounds())
                delete.assertIsDisplayed()
                scale.floatValue = 0f
                show(false)
                delete.assertDoesNotExist()
                assertEquals(0f, bounds().height, 0f)
                show(true)
                assertEquals(full, bounds())
                delete.assertIsDisplayed()
            }
        }
    }

    @Test
    fun voiceOnlyKeepsPlaybackAndRemovalOnRestoredDrafts() {
        val clip = restoredVoiceClip()
        withDraft(Draft(dirty = true, attachments = listOf(clip))) { model ->
            val playback =
                VoicePlayback("test", resolve = checkNotNull(model.voiceService)::resolve)
            val voiceOnly = mutableStateOf(false)
            openField(model) { target ->
                CompositionLocalProvider(
                    LocalComposerVoiceOnly provides voiceOnly.value,
                    LocalVoicePlayback provides playback,
                ) {
                    ChatComposerField(model, target)
                }
            }
            awaitDescription("To text").assertIsDisplayed()
            onIdle { voiceOnly.value = true }
            desc("To text").assertDoesNotExist()
            desc("Play voice recording").assertIsDisplayed()
            desc("Remove voice draft").assertIsDisplayed()
        }
    }

    @Test
    fun voiceOnlyActionSavesOrSendsWithoutDisplayingText() {
        val canSend = mutableStateOf(false)
        var saved = false
        var sent = false
        compose.setOkouContent {
            ComposerVoiceTray(
                tray =
                    VoiceTray.Recording(
                        remember { VoiceWaveform() },
                        canSend = canSend.value,
                        canTranscribe = false,
                        live = false,
                    ),
                onDiscard = { error("Unexpected discard") },
                onSend = { sent = true },
                onText = { error("Unexpected transcription") },
                onSaveDraft = { saved = true },
            )
        }
        desc("Discard recording").assertIsDisplayed()
        desc("Transcribe recording").assertDoesNotExist()
        desc("Send recording").assertDoesNotExist()
        text("Save draft").assertDoesNotExist()
        desc("Save draft").assertIsDisplayed().performClick()
        onIdle {
            assertTrue(saved && !sent)
            canSend.value = true
        }
        desc("Transcribe recording").assertDoesNotExist()
        desc("Save draft").assertDoesNotExist()
        text("Send recording").assertDoesNotExist()
        desc("Send recording").assertIsDisplayed().performClick()
        onIdle { assertTrue(sent) }
    }

    @Test
    fun voiceDraftButtonsFollowTranscriptionEvenWhileInputIsBlocked() {
        val clip = restoredVoiceClip()
        val result = CompletableDeferred<String>()
        withDraft(Draft(attachments = listOf(clip)), result) { model ->
            val service = checkNotNull(model.voiceService)
            val playback = VoicePlayback("test", resolve = service::resolve)
            val controller =
                ComposerTextController(JournalEditor(TextFieldState()), model, ComposerTarget())
            val input = VoiceInput(controller, ServerDraftTarget().key, service, playback) { false }
            restoration.setContent {
                OkouTheme {
                    CompositionLocalProvider(
                        LocalVoicePlayback provides playback,
                        LocalDestinationInteractive provides interactive.value,
                    ) {
                        VoiceDrafts(input, model, listOf(clip), true, null) {}
                    }
                }
            }
            desc("To text").performClick()
            val play = desc("Play voice recording")
            val delete = desc("Remove voice draft")
            val disabledPlay = play.assertIsNotEnabled().captureToImage().asAndroidBitmap()
            val disabledDelete = delete.assertIsNotEnabled().captureToImage().asAndroidBitmap()
            compose.runOnIdle { interactive.value = false }
            assertTrue(disabledPlay.sameAs(play.captureToImage().asAndroidBitmap()))
            assertTrue(disabledDelete.sameAs(delete.captureToImage().asAndroidBitmap()))
            onIdle {
                val _ = result.complete("")
            }
            compose.runOnIdle { assertFalse(input.converting) }
            play.assertIsEnabled()
            delete.assertIsEnabled()
        }
    }

    @Test
    fun voiceRetryReplacesTheWaveformWithoutMovingTheControls() {
        val clip = voiceClip((VoiceHeaderBytes + VoiceBytesPerSecond).toLong())
        val current = mutableStateOf(clip)
        val narrow = mutableStateOf(false)
        withDraft { model ->
            val service = checkNotNull(model.voiceService)
            val playback = VoicePlayback("test", resolve = service::resolve)
            val controller =
                ComposerTextController(JournalEditor(TextFieldState()), model, ComposerTarget())
            val input = VoiceInput(controller, ServerDraftTarget().key, service, playback) { false }
            restoration.setContent {
                OkouTheme {
                    CompositionLocalProvider(
                        LocalDensity provides
                            Density(LocalDensity.current.density, if (narrow.value) 1.6f else 1f),
                        LocalVoicePlayback provides playback,
                    ) {
                        Box(Modifier.width(if (narrow.value) 320.dp else 360.dp).testTag("clips")) {
                            val clips = listOf(current.value)
                            VoiceDrafts(input, model, clips, enabled = true, source = null)
                        }
                    }
                }
            }
            fun bounds() = tag("voice-clip").displayedBounds()
            val uploading = bounds()
            assertEquals(136.dp, uploading.width)
            desc("Uploading recording…").assertIsDisplayed()
            current.value = clip.copy(failure = Failure.UploadFailed)
            desc("Retry voice recording").assertIsEnabled().assertHasClickAction()
            assertEquals(uploading, bounds())
            current.value = clip.copy(reference = voiceReference(clip.key))
            desc("Play voice recording").assertIsEnabled().assertHasClickAction()
            compose.onNodeWithTag("voice-clip-bars", useUnmergedTree = true).assertIsDisplayed()
            assertEquals(uploading, bounds())
            narrow.value = true
            val ready = bounds()
            current.value = clip.copy(failure = Failure.UploadFailed)
            desc("Retry voice recording").assertIsDisplayed().assertHasClickAction()
            assertEquals(ready, bounds())
        }
    }

    @Test
    fun returningToFailedUploadsRetiresOnlyEvictedSources() {
        val wave = encodeVoiceWav(ShortArray(3200), 3200)
        val failed = voiceClip(wave.size.toLong(), Failure.UploadFailed)
        val document =
            failed.copy(
                key = uuid(),
                filename = "notes.txt",
                contentType = "text/plain",
                voice = false,
            )
        val uploaded = restoredVoiceClip().copy(staged = true)
        withDraft(Draft(dirty = true, attachments = listOf(failed, uploaded, document))) { model ->
            withLocalFile(model, failed.key, wave) { local ->
                val playback =
                    VoicePlayback("test", resolve = checkNotNull(model.voiceService)::resolve)
                val _ =
                    openField(model) { target ->
                        CompositionLocalProvider(
                            LocalVoicePlayback provides playback,
                            LocalDestinationInteractive provides interactive.value,
                        ) {
                            ChatComposerField(model, target)
                        }
                    }
                waitExists(hasContentDescription(document.filename) and stateDesc("Upload failed"))
                // The missing document asks for its file; the recording can upload again.
                waitExists(hasText("Choose file again"))
                val retry = desc("Retry voice recording").assertIsEnabled()
                val play = desc("Play voice recording")
                val convert = compose.onAllNodesWithContentDescription("To text")
                play.assertIsEnabled()
                convert[0].assertIsEnabled()
                // The transition layer hides the actions in the merged tree while drawing them.
                fun firstIcon(label: String) =
                    compose
                        .onAllNodesWithContentDescription(label, useUnmergedTree = true)[0]
                        .captureToImage()
                        .asAndroidBitmap()
                val playable = firstIcon("Play voice recording")
                val convertible = firstIcon("To text")
                compose.runOnIdle { interactive.value = false }
                play.assertDoesNotExist()
                convert.assertCountEquals(0)
                assertTrue(playable.sameAs(firstIcon("Play voice recording")))
                assertTrue(convertible.sameAs(firstIcon("To text")))
                assertTrue(local.delete())
                compose.runOnIdle { interactive.value = true }
                waitExists(hasContentDescription("Retry voice recording") and isNotEnabled())
                retry.assertIsNotEnabled()
                convert[0].assertIsNotEnabled()
                play.assertIsEnabled()
                convert[1].assertIsEnabled()
                compose.onAllNodesWithContentDescription("Remove voice draft")[0].assertIsEnabled()
                desc("Send").assertIsEnabled()
            }
        }
    }

    @Test
    fun restoredVoiceDraftShowsTheLimitUntilRemovingAClipEnablesSend() {
        val clips = List(2) { restoredVoiceClip().copy(size = MaxVoiceBytes / 2 + 1) }
        withDraft(Draft(dirty = true, attachments = clips), CompletableDeferred()) { model ->
            val target = openField(model)
            val limit = "Voice messages can include up to 32 clips and 25 MB of audio."
            awaitLabel(limit).assertIsDisplayed()
            desc("Send").assertIsNotEnabled()
            compose.onAllNodesWithContentDescription("Remove voice draft")[0].performClick()
            text(limit).assertDoesNotExist()
            desc("Send").assertIsEnabled()
            onIdle {
                assertEquals(clips.last(), model.uiState.value.attachments(target).single())
            }
        }
    }

    @Test
    fun cancellingSkipNamesTheFailedRecordingAndRetainsTheDraft() {
        val first = restoredVoiceClip()
        val failed = first.copy(key = uuid(), reference = null, failure = Failure.SourceUnavailable)
        val draft = Draft(dirty = true, attachments = listOf(first, failed))
        withDraft(draft) { model ->
            val target = openField(model)
            waitExists(hasText("Upload failed"))
            desc("Send").assertEnabledAndClick()
            assertDisplayed("Voice message · Clip 2 of 2")
            text("Return to editing").performClick()
            text("Upload failed").scrollAndAssertDisplayed()
            onIdle {
                assertEquals(draft.attachments, model.uiState.value.attachments(target))
            }
        }
    }

    @Test
    fun crowdedNewChatKeepsDestinationAndMixedDraftActionsAboveTheKeyboard() {
        val file =
            ChatAttachmentReference(
                "12345678-1234-4234-8234-123456789abc",
                "notes.txt",
                "text/plain",
                4L,
                "/notes",
            )
        val draft =
            Draft(
                dirty = true,
                text = "Review the findings and follow-up questions.\n".repeat(12),
                attachments =
                    (listOf(file) + List(4) { voiceReference(uuid()) }).map {
                        it.restoredAttachment()
                    },
            )
        withDraft(draft) { model ->
            val target =
                openField(model) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(LocalDensity.current.density, 1.6f),
                    ) {
                        // The space left between the top bar and keyboard in a narrow window.
                        val modifier = Modifier.width(320.dp).height(204.dp).testTag("viewport")
                        Box(modifier, Alignment.BottomCenter) {
                            ChatComposerField(
                                model,
                                it,
                                destinationPicker = remember { FakeComposerDestinationPicker() },
                            )
                        }
                    }
                }
            val name = "Attachment count 5"
            val summary = awaitDescription(name).assertIsDisplayed()
            val top = tag("viewport").bounds().top
            val chip = tag("composer_destination").displayedBounds()
            assertTrue(chip.top >= top)
            assertTrue(chip.bottom <= summary.bounds().top)
            desc("Send").assertIsDisplayed()
            summary.performClick()
            waitExists(hasText("Done"))
            tag("voice-drafts").assertIsDisplayed().performScrollToIndex(3)
            compose
                .onAllNodesWithContentDescription("Remove voice draft")
                .onLast()
                .assertIsDisplayed()
            desc(file.filename).assertIsDisplayed()
            text("Done").performClick()
            waitDesc(name)
            onIdle {
                assertEquals(draft.text, model.uiState.value.entry(target).text)
                assertEquals(5, model.uiState.value.attachments(target).size)
            }
        }
    }

    @Test
    fun returningToTheDraftDoesNotReplayAnUploadedFileTap() {
        val reference = ChatAttachmentReference("file-1", "notes.txt", "text/plain")
        withAttachment(reference.restoredAttachment()) { _, _ ->
            val file = desc(reference.filename)
            file.performSemanticsAction(SemanticsActions.OnClick) { click ->
                assertTrue(click())
                interactive.value = false
            }
            onIdle {
                assertTrue(opened.isEmpty())
                interactive.value = true
            }
            compose.runOnIdle { assertTrue(opened.isEmpty()) }
            file.performClick()
            compose.runOnIdle { assertEquals(listOf(reference), opened) }
        }
    }

    @Test
    fun restoringAnOpenFileAfterEvictionDoesNotNavigateToTheUpload() {
        val reference = ChatAttachmentReference("file-1", "archive.bin", "application/octet-stream")
        val attachment = reference.restoredAttachment().copy(staged = true)
        withAttachment(attachment) { model, previews ->
            withLocalFile(model, attachment.key, byteArrayOf(0x7F, 0x45, 0x4C, 0x46)) { local ->
                val file = desc(reference.filename)
                file.performClick()
                waitExists(hasText("Local file ready"))
                assertEquals(
                    LocalFileState.Ready(local),
                    previews.unsupportedCalls.last().file,
                )
                assertTrue(local.delete())
                restoration.emulateSavedInstanceStateRestore()
                waitExists(hasText("Preview unavailable"))
                assertEquals(
                    LocalFileState.Unavailable,
                    previews.unsupportedCalls.last().file,
                )
                compose.runOnIdle { assertTrue(opened.isEmpty()) }
                node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                    .performSemanticsAction(SemanticsActions.Dismiss)
                file.performClick()
                waitIdle(5_000) { opened.isNotEmpty() }
                compose.runOnIdle { assertEquals(listOf(reference), opened) }
            }
        }
    }

    @Test
    fun oversizedImageKeepsTheFullSizeLimitAtLargeFontScale() {
        val oversized =
            DraftChatAttachment(
                "c2ce9b6b-aacd-47ac-b905-dcba972ddce2",
                "cover.png",
                "image/png",
                failure = Failure.TooLarge,
            )
        withAttachment(oversized, fontScale = 2f) { _, _ ->
            val filename = unmergedText("cover.png")
            val status = unmergedText("File exceeds 512 MiB")
            assertFalse(status.textLayoutResult().multiParagraph.didExceedMaxLines)
            assertTrue(filename.bounds().bottom <= status.bounds().top)
        }
    }
}
