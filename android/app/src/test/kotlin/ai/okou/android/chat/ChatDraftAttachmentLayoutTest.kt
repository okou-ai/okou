package ai.okou.android.chat

import ai.okou.android.ComposerApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.state.JournalEditor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ChatDraftAttachmentLayoutTest {
    private val scale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = scale.floatValue
        }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))
    @get:Rule val temporary = TemporaryFolder()

    private val restoration = StateRestorationTester(compose)
    private val interactive = mutableStateOf(true)
    private val opened = mutableListOf<ChatAttachmentReference>()

    private fun withDraft(
        draft: EditableComposerDraft,
        transcript: CompletableDeferred<String>? = null,
        test: (ChatComposerModel) -> Unit,
    ) {
        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val viewModels = ViewModelStore()
            try {
                // Seed the tested attachment into the journal so ChatComposerOwner.restoreJournal()
                // retains its cache file when pruning unreferenced attachment files.
                assertEquals(
                    ComposerCommit.Committed,
                    runBlocking {
                        journal
                            .persist(
                                fixture.identity,
                                ComposerJournal(
                                    format = CURRENT_COMPOSER_JOURNAL_FORMAT,
                                    drafts =
                                        mapOf(
                                            ServerDraftTarget().key to draft,
                                        ),
                                ),
                            )
                            .await()
                    },
                )
                val service =
                    if (transcript == null) fixture.service
                    else
                        object : ChatComposerService by fixture.service {
                            override val voiceService: VoiceService =
                                object : VoiceService by fixture.service.voiceService {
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
                val model =
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ChatComposerModel(
                                        service,
                                        journal,
                                        fixture.identity,
                                        { true },
                                        {},
                                        {},
                                    )
                                }
                            },
                        )[ChatComposerModel::class]
                test(model)
            } finally {
                viewModels.clear()
                runBlocking { journal.close() }
            }
        }
    }

    private fun withAttachment(
        attachment: DraftChatAttachment,
        fontScale: Float = 1f,
        check: (ChatComposerModel) -> Unit,
    ) {
        withDraft(EditableComposerDraft(attachments = listOf(attachment))) { model ->
            restoration.setContent {
                val density = Density(LocalDensity.current.density, fontScale)
                CompositionLocalProvider(
                    LocalDensity provides density,
                    LocalDestinationInteractive provides interactive.value,
                ) {
                    OkouTheme {
                        ChatDraftAttachments(
                            model,
                            listOf(attachment),
                            emptyMap(),
                            reselect = {},
                            openUploaded = { opened.add(it) },
                            remoteImages = null,
                            threadId = "",
                            openLocalPreview = { error("Unexpected full-screen preview") },
                            restoreImage = null,
                            onImageFocusRestored = {},
                        )
                    }
                }
            }
            check(model)
        }
    }

    // Flush layout after each frame so the paused host measures the transition as it draws.
    private fun advanceVoiceFrames() {
        repeat(5) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun aMultilineTranscriptIsEditableWhileTheVoiceControlsCollapse() {
        val clip = voiceReference(java.util.UUID.randomUUID().toString()).restoredAttachment()
        val result = CompletableDeferred<String>()
        val draft = EditableComposerDraft(dirty = true, attachments = listOf(clip))
        withDraft(draft, result) { model ->
            val target = ComposerTarget()
            compose.runOnUiThread { model.open(target) }
            restoration.setContent {
                OkouTheme {
                    CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                        ChatComposerField(model, target)
                    }
                }
            }
            compose.waitUntilExactlyOneExists(hasContentDescription("To text"), 5_000)
            compose.onNodeWithContentDescription("To text").performClick()
            compose.onNodeWithText("Transcribing…").assertIsDisplayed()
            val editor = compose.onNodeWithTag("message_input")
            fun height() = editor.fetchSemanticsNode().boundsInRoot.height
            val before = height()
            val lines = "First line\nSecond line\nThird line\nFourth line"
            compose.mainClock.autoAdvance = false
            try {
                compose.runOnIdle { result.complete(lines) }
                advanceVoiceFrames()
                val growing = height()
                editor.assertIsEnabled()
                compose.onNodeWithText(lines).assertIsDisplayed()
                compose
                    .onNode(hasContentDescription("Delete voice draft") and isEnabled())
                    .assertDoesNotExist()
                compose.mainClock.advanceTimeBy(300)
                compose.onNodeWithContentDescription("Delete voice draft").assertDoesNotExist()
                val expanded = height()
                assertTrue(
                    "Editor height $before -> $growing -> $expanded",
                    growing > before && growing < expanded,
                )
                compose.runOnIdle {
                    assertEquals(lines, model.uiState.value.entry(target).text)
                    assertTrue(model.uiState.value.attachments(target).isEmpty())
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test
    fun voicePanelResizesFromTheEditorAndRetiresRemovedActionsImmediately() {
        val clip = voiceReference(java.util.UUID.randomUUID().toString()).restoredAttachment()
        val clips = mutableStateOf(listOf(clip))
        withDraft(EditableComposerDraft()) { model ->
            restoration.setContent {
                OkouTheme {
                    CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                        Box(Modifier.height(320.dp), contentAlignment = Alignment.BottomStart) {
                            Box(Modifier.testTag("clips")) {
                                rememberVoicePanel(null, clips.value, false).VoiceComposerPanel(
                                    null,
                                    model,
                                    clips.value,
                                    true,
                                    null,
                                ) {}
                            }
                        }
                    }
                }
            }
            fun bounds() = compose.onNodeWithTag("clips").fetchSemanticsNode().boundsInRoot
            val delete = compose.onNodeWithContentDescription("Delete voice draft")
            val full = bounds()
            delete.assertIsDisplayed()
            compose.mainClock.autoAdvance = false
            try {
                fun show(visible: Boolean) {
                    compose.runOnIdle { clips.value = if (visible) listOf(clip) else emptyList() }
                    advanceVoiceFrames()
                }

                show(false)
                val closing = bounds()
                assertTrue(
                    "Expected an intermediate height between $full and empty, got $closing",
                    closing.height > 0f && closing.height < full.height,
                )
                compose
                    .onNode(hasContentDescription("Delete voice draft") and isEnabled())
                    .assertDoesNotExist()
                assertEquals(full.bottom, closing.bottom, 0f)
                compose.mainClock.advanceTimeBy(300)
                delete.assertDoesNotExist()
                assertEquals(0f, bounds().height, 0f)

                show(true)
                val opening = bounds()
                assertTrue(
                    "Expected an intermediate height between empty and $full, got $opening",
                    opening.height > 0f && opening.height < full.height,
                )
                assertEquals(full.bottom, opening.bottom, 0f)
                compose.mainClock.advanceTimeBy(300)
                assertEquals(full, bounds())
                delete.assertIsDisplayed()

                scale.floatValue = 0f
                show(false)
                delete.assertDoesNotExist()
                assertEquals(0f, bounds().height, 0f)
                show(true)
                assertEquals(full, bounds())
                delete.assertIsDisplayed()
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test
    fun voiceRetryReplacesTheWaveformWithoutMovingTheControls() {
        val clip =
            DraftChatAttachment(
                key = java.util.UUID.randomUUID().toString(),
                filename = "voice.wav",
                contentType = "audio/wav",
                size = (VoiceHeaderBytes + VoiceBytesPerSecond).toLong(),
                staged = true,
                voice = true,
            )
        val current = mutableStateOf(clip)
        val narrow = mutableStateOf(false)
        withDraft(EditableComposerDraft()) { model ->
            val service = checkNotNull(model.voiceService)
            val playback = VoicePlayback(service, "test")
            val input =
                VoiceInput(
                    ComposerTextController(
                        JournalEditor(TextFieldState()),
                        model,
                        ComposerTarget(),
                    ),
                    ServerDraftTarget().key,
                    service,
                    playback,
                ) {
                    false
                }
            restoration.setContent {
                CompositionLocalProvider(
                    LocalDensity provides
                        Density(LocalDensity.current.density, if (narrow.value) 1.6f else 1f),
                    LocalVoicePlayback provides playback,
                ) {
                    OkouTheme {
                        Box(Modifier.width(if (narrow.value) 320.dp else 360.dp).testTag("clips")) {
                            val clips = listOf(current.value)
                            rememberVoicePanel(input, clips, false).VoiceComposerPanel(
                                input,
                                model,
                                clips,
                                true,
                                null,
                            ) {}
                        }
                    }
                }
            }
            fun bounds() =
                listOf(
                        compose.onNodeWithTag("clips"),
                        compose.onNodeWithText("01 s", useUnmergedTree = true),
                        compose.onNodeWithContentDescription("Play voice message"),
                        compose.onNodeWithContentDescription("To text"),
                        compose.onNodeWithContentDescription("Delete voice draft"),
                    )
                    .map { it.assertIsDisplayed().getUnclippedBoundsInRoot() }
            val uploading = bounds()
            current.value = clip.copy(failure = AttachmentFailure.UploadFailed)
            compose
                .onNodeWithText("Upload failed · Try again")
                .assertIsEnabled()
                .assertHasClickAction()
            assertEquals(uploading, bounds())
            current.value = clip.copy(reference = voiceReference(clip.key))
            assertEquals(uploading, bounds())
            narrow.value = true
            val ready = bounds()
            current.value = clip.copy(failure = AttachmentFailure.UploadFailed)
            compose.onNodeWithText("Try again").assertIsDisplayed().assertHasClickAction()
            assertEquals(ready, bounds())
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun returningToFailedUploadsRetiresOnlyEvictedSources() {
        val wave = encodeVoiceWav(ShortArray(3200), 3200)
        val failed =
            DraftChatAttachment(
                key = java.util.UUID.randomUUID().toString(),
                filename = "voice.wav",
                contentType = "audio/wav",
                size = wave.size.toLong(),
                staged = true,
                failure = AttachmentFailure.UploadFailed,
                voice = true,
            )
        val document =
            failed.copy(
                key = java.util.UUID.randomUUID().toString(),
                filename = "notes.txt",
                contentType = "text/plain",
                voice = false,
            )
        val uploaded =
            voiceReference(java.util.UUID.randomUUID().toString())
                .restoredAttachment()
                .copy(staged = true)
        val draft =
            EditableComposerDraft(dirty = true, attachments = listOf(failed, uploaded, document))
        withDraft(draft) { model ->
            val local = model.attachmentFile(failed.key)
            local.parentFile!!.mkdirs()
            local.writeBytes(wave)
            try {
                val target = ComposerTarget()
                val playback =
                    VoicePlayback(checkNotNull(model.voiceService), model.workspaceStorageKey)
                compose.runOnUiThread { model.open(target) }
                restoration.setContent {
                    CompositionLocalProvider(
                        LocalVoicePlayback provides playback,
                        LocalDestinationInteractive provides interactive.value,
                    ) {
                        OkouTheme { ChatComposerField(model, target) }
                    }
                }
                compose.waitUntilExactlyOneExists(
                    hasContentDescription(document.filename) and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            "Choose file again",
                        ),
                    5_000,
                )
                compose.onNodeWithText("Upload failed · Try again").assertHasClickAction()
                val play = compose.onAllNodesWithContentDescription("Play voice message")
                val convert = compose.onAllNodesWithContentDescription("To text")
                play[0].assertIsEnabled()
                convert[0].assertIsEnabled()

                compose.runOnIdle { interactive.value = false }
                compose.waitForIdle()
                assertTrue(local.delete())
                compose.runOnIdle { interactive.value = true }
                compose.waitUntilExactlyOneExists(hasText("Upload failed"), 5_000)
                compose.onNodeWithText("Upload failed").assertHasNoClickAction()
                play[0].assertIsNotEnabled()
                convert[0].assertIsNotEnabled()
                play[1].assertIsEnabled()
                convert[1].assertIsEnabled()
                compose.onAllNodesWithContentDescription("Delete voice draft")[0].assertIsEnabled()
                compose.onNodeWithContentDescription("Send").assertIsEnabled()
            } finally {
                local.delete()
            }
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun restoredVoiceDraftShowsTheLimitUntilRemovingAClipEnablesSend() {
        val clips =
            List(2) {
                voiceReference(java.util.UUID.randomUUID().toString())
                    .restoredAttachment()
                    .copy(size = MaxVoiceBytes / 2 + 1)
            }
        val draft = EditableComposerDraft(dirty = true, attachments = clips)
        withDraft(draft, CompletableDeferred()) { model ->
            val target = ComposerTarget()
            compose.runOnUiThread { model.open(target) }
            restoration.setContent { OkouTheme { ChatComposerField(model, target) } }
            val limit = "Voice messages can include up to 32 clips and 25 MB of audio."
            compose.waitUntilExactlyOneExists(hasText(limit), 5_000)
            compose.onNodeWithText(limit).assertIsDisplayed()
            compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
            compose.onAllNodesWithContentDescription("Delete voice draft")[0].performClick()
            compose.onNodeWithText(limit).assertDoesNotExist()
            compose.onNodeWithContentDescription("Send").assertIsEnabled()
            compose.runOnIdle {
                assertEquals(clips.last(), model.uiState.value.attachments(target).single())
            }
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun cancellingSkipNamesTheFailedRecordingAndRetainsTheDraft() {
        val first = voiceReference(java.util.UUID.randomUUID().toString()).restoredAttachment()
        val failed =
            first.copy(
                key = java.util.UUID.randomUUID().toString(),
                reference = null,
                failure = AttachmentFailure.SourceUnavailable,
            )
        val draft = EditableComposerDraft(dirty = true, attachments = listOf(first, failed))
        withDraft(draft) { model ->
            val target = ComposerTarget()
            compose.runOnUiThread { model.open(target) }
            restoration.setContent { OkouTheme { ChatComposerField(model, target) } }
            compose.waitUntilExactlyOneExists(hasText("Upload failed"), 5_000)
            compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
            compose.onNodeWithText("Voice message · Clip 2 of 2").assertIsDisplayed()
            compose.onNodeWithText("Return to editing").performClick()
            compose.onNodeWithText("Upload failed").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(draft.attachments, model.uiState.value.attachments(target))
            }
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun crowdedNewChatKeepsDestinationAndMixedDraftActionsAboveTheKeyboard() {
        val file =
            ChatAttachmentReference(
                "12345678-1234-4234-8234-123456789abc",
                "notes.txt",
                "text/plain",
                4L,
                "/notes",
            )
        val clips = List(4) { voiceReference(java.util.UUID.randomUUID().toString()) }
        val draft =
            EditableComposerDraft(
                dirty = true,
                text = "Review the findings and follow-up questions.\n".repeat(12),
                attachments = (listOf(file) + clips).map { it.restoredAttachment() },
            )
        withDraft(draft) { model ->
            val target = ComposerTarget()
            compose.runOnUiThread { model.open(target) }
            restoration.setContent {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.6f),
                ) {
                    OkouTheme {
                        // The space left between the top bar and keyboard in a narrow window.
                        Box(
                            Modifier.width(320.dp).height(204.dp).testTag("viewport"),
                            contentAlignment = Alignment.BottomCenter,
                        ) {
                            ChatComposerField(model, target, sendProjects = emptyList())
                        }
                    }
                }
            }
            val name = "Attachment count 1, Voice message 4"
            compose.waitUntilExactlyOneExists(hasContentDescription(name), 5_000)
            val summary = compose.onNodeWithContentDescription(name).assertIsDisplayed()
            val top = compose.onNodeWithTag("viewport").getUnclippedBoundsInRoot().top
            val chip =
                compose
                    .onNodeWithTag("composer_destination")
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
            assertTrue(chip.top >= top)
            assertTrue(chip.bottom <= summary.getUnclippedBoundsInRoot().top)
            compose.onNodeWithContentDescription("Send").assertIsDisplayed()
            summary.performClick()
            compose.waitUntilExactlyOneExists(hasText("Done"), 5_000)
            compose.onAllNodesWithContentDescription("Delete voice draft").assertCountEquals(4)
            compose.onNodeWithContentDescription(file.filename).assertIsDisplayed()
            compose.onNodeWithText("Done").performClick()
            compose.waitUntilExactlyOneExists(hasContentDescription(name), 5_000)
            compose.runOnIdle {
                assertEquals(draft.text, model.uiState.value.entry(target).text)
                assertEquals(5, model.uiState.value.attachments(target).size)
            }
        }
    }

    @Test
    fun returningToTheDraftDoesNotReplayAnUploadedFileTap() {
        val reference = ChatAttachmentReference("file-1", "notes.txt", "text/plain")
        withAttachment(reference.restoredAttachment()) {
            val file = compose.onNodeWithContentDescription(reference.filename)
            file.performSemanticsAction(SemanticsActions.OnClick) { click ->
                assertTrue(click())
                interactive.value = false
            }
            compose.runOnIdle {
                assertTrue(opened.isEmpty())
                interactive.value = true
            }
            compose.runOnIdle { assertTrue(opened.isEmpty()) }

            file.performClick()
            compose.runOnIdle { assertEquals(listOf(reference), opened) }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun restoringAnOpenFileAfterEvictionDoesNotNavigateToTheUpload() {
        val reference = ChatAttachmentReference("file-1", "archive.bin", "application/octet-stream")
        val attachment = reference.restoredAttachment().copy(staged = true)
        withAttachment(attachment) { model ->
            val local = model.attachmentFile(attachment.key)
            local.parentFile!!.mkdirs()
            local.writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
            try {
                val file = compose.onNodeWithContentDescription(reference.filename)
                file.performClick()
                compose.waitUntilExactlyOneExists(hasText("Open with"), 5_000)
                compose.onNodeWithText("Save").assertIsDisplayed()
                assertTrue(local.delete())
                restoration.emulateSavedInstanceStateRestore()
                compose.waitUntilExactlyOneExists(hasText("Preview unavailable"), 5_000)
                compose.runOnIdle { assertTrue(opened.isEmpty()) }

                compose.onNodeWithText("Close").performClick()
                file.performClick()
                compose.waitUntil(5_000) { compose.runOnIdle { opened.isNotEmpty() } }
                compose.runOnIdle { assertEquals(listOf(reference), opened) }
            } finally {
                local.delete()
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
                failure = AttachmentFailure.TooLarge,
            )
        withAttachment(oversized, fontScale = 2f) {
            val filename = compose.onNodeWithText("cover.png", useUnmergedTree = true)
            val status = compose.onNodeWithText("File exceeds 512 MiB", useUnmergedTree = true)
            val layouts = mutableListOf<TextLayoutResult>()
            status.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            assertFalse(layouts.single().hasVisualOverflow)
            assertTrue(
                filename.getUnclippedBoundsInRoot().bottom <= status.getUnclippedBoundsInRoot().top,
            )
        }
    }
}
