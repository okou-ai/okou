package ai.okou.android.chat

import ai.okou.android.ComposerApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.state.JournalEditor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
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

    private fun uuid() = UUID.randomUUID().toString()

    private fun restoredVoiceClip() = voiceReference(uuid()).restoredAttachment()

    private fun voiceClip(size: Long, failure: AttachmentFailure? = null) =
        DraftChatAttachment(
            uuid(),
            "voice.wav",
            "audio/wav",
            size,
            staged = true,
            failure = failure,
            voice = true,
        )

    private fun desc(label: String) = compose.onNodeWithContentDescription(label)

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun tag(name: String) = compose.onNodeWithTag(name)

    @OptIn(ExperimentalTestApi::class)
    private fun waitExists(matcher: SemanticsMatcher) {
        compose.waitUntilExactlyOneExists(matcher, 5_000)
    }

    private fun withManualClock(block: () -> Unit) {
        compose.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun withLocalFile(
        model: ChatComposerModel,
        key: String,
        bytes: ByteArray,
        block: (File) -> Unit,
    ) {
        val local = model.attachmentFile(key)
        val _ = checkNotNull(local.parentFile).mkdirs()
        local.writeBytes(bytes)
        try {
            block(local)
        } finally {
            val _ = local.delete()
        }
    }

    private fun withDraft(
        draft: EditableComposerDraft = EditableComposerDraft(),
        transcript: CompletableDeferred<String>? = null,
        test: (ChatComposerModel) -> Unit,
    ) {
        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val viewModels = ViewModelStore()
            try {
                // Seed the tested attachment into the journal so ChatComposerOwner.restoreJournal()
                // retains its cache file when pruning unreferenced attachment files.
                val saved =
                    ComposerJournal(
                        CURRENT_COMPOSER_JOURNAL_FORMAT,
                        drafts = mapOf(ServerDraftTarget().key to draft),
                    )
                assertEquals(
                    ComposerCommit.Committed,
                    runBlocking { journal.persist(fixture.identity, saved).await() },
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
                val model = ChatComposerModel(service, journal, fixture.identity, { true }, {}, {})
                viewModels.put("composer", model)
                test(model)
            } finally {
                viewModels.clear()
                runBlocking { journal.close() }
            }
        }
    }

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
        check: (ChatComposerModel) -> Unit,
    ) {
        withDraft(EditableComposerDraft(attachments = listOf(attachment))) { model ->
            restoration.setContent {
                OkouTheme {
                    CompositionLocalProvider(
                        LocalDensity provides Density(LocalDensity.current.density, fontScale),
                        LocalDestinationInteractive provides interactive.value,
                    ) {
                        ChatDraftAttachments(
                            model,
                            listOf(attachment),
                            emptyMap(),
                            reselect = {},
                            openUploaded = { opened += it },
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
        val clip = restoredVoiceClip()
        val result = CompletableDeferred<String>()
        withDraft(EditableComposerDraft(dirty = true, attachments = listOf(clip)), result) { model
            ->
            val target =
                openField(model) {
                    CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                        ChatComposerField(model, it)
                    }
                }
            waitExists(hasContentDescription("To text"))
            desc("To text").performClick()
            text("Transcribing…").assertIsDisplayed()
            val editor = tag("message_input")
            fun height() = editor.fetchSemanticsNode().boundsInRoot.height
            val before = height()
            val lines = "First line\nSecond line\nThird line\nFourth line"
            withManualClock {
                compose.runOnIdle {
                    val _ = result.complete(lines)
                }
                advanceVoiceFrames()
                val growing = height()
                editor.assertIsEnabled()
                text(lines).assertIsDisplayed()
                compose
                    .onNode(hasContentDescription("Delete voice draft") and isEnabled())
                    .assertDoesNotExist()
                compose.mainClock.advanceTimeBy(300)
                desc("Delete voice draft").assertDoesNotExist()
                val expanded = height()
                assertTrue(
                    "Editor height $before -> $growing -> $expanded",
                    growing > before && growing < expanded,
                )
                compose.runOnIdle {
                    assertEquals(lines, model.uiState.value.entry(target).text)
                    assertTrue(model.uiState.value.attachments(target).isEmpty())
                }
            }
        }
    }

    @Test
    fun voicePanelResizesFromTheEditorAndRetiresRemovedActionsImmediately() {
        val clip = restoredVoiceClip()
        val clips = mutableStateOf(listOf(clip))
        withDraft { model ->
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
            fun bounds() = tag("clips").fetchSemanticsNode().boundsInRoot
            val delete = desc("Delete voice draft")
            val full = bounds()
            delete.assertIsDisplayed()
            withManualClock {
                fun show(visible: Boolean) {
                    compose.runOnIdle { clips.value = if (visible) listOf(clip) else emptyList() }
                    advanceVoiceFrames()
                }
                fun assertIntermediate(label: String) {
                    val mid = bounds()
                    assertTrue(
                        "Expected intermediate height ($label) in (0, $full), got $mid",
                        mid.height > 0f && mid.height < full.height,
                    )
                    assertEquals(full.bottom, mid.bottom, 0f)
                }

                show(false)
                assertIntermediate("closing")
                compose
                    .onNode(hasContentDescription("Delete voice draft") and isEnabled())
                    .assertDoesNotExist()
                compose.mainClock.advanceTimeBy(300)
                delete.assertDoesNotExist()
                assertEquals(0f, bounds().height, 0f)

                show(true)
                assertIntermediate("opening")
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
            }
        }
    }

    @Test
    fun voiceRetryReplacesTheWaveformWithoutMovingTheControls() {
        val clip = voiceClip((VoiceHeaderBytes + VoiceBytesPerSecond).toLong())
        val current = mutableStateOf(clip)
        val narrow = mutableStateOf(false)
        withDraft { model ->
            val service = checkNotNull(model.voiceService)
            val playback = VoicePlayback(service, "test")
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
                        tag("clips"),
                        compose.onNodeWithText("01 s", useUnmergedTree = true),
                        desc("Play voice message"),
                        desc("To text"),
                        desc("Delete voice draft"),
                    )
                    .map { it.assertIsDisplayed().getUnclippedBoundsInRoot() }
            val uploading = bounds()
            current.value = clip.copy(failure = AttachmentFailure.UploadFailed)
            text("Upload failed · Try again").assertIsEnabled().assertHasClickAction()
            assertEquals(uploading, bounds())
            current.value = clip.copy(reference = voiceReference(clip.key))
            assertEquals(uploading, bounds())
            narrow.value = true
            val ready = bounds()
            current.value = clip.copy(failure = AttachmentFailure.UploadFailed)
            text("Try again").assertIsDisplayed().assertHasClickAction()
            assertEquals(ready, bounds())
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun returningToFailedUploadsRetiresOnlyEvictedSources() {
        val wave = encodeVoiceWav(ShortArray(3200), 3200)
        val failed = voiceClip(wave.size.toLong(), AttachmentFailure.UploadFailed)
        val document =
            failed.copy(
                key = uuid(),
                filename = "notes.txt",
                contentType = "text/plain",
                voice = false,
            )
        val uploaded = restoredVoiceClip().copy(staged = true)
        withDraft(
            EditableComposerDraft(dirty = true, attachments = listOf(failed, uploaded, document)),
        ) { model ->
            withLocalFile(model, failed.key, wave) { local ->
                val playback =
                    VoicePlayback(checkNotNull(model.voiceService), model.workspaceStorageKey)
                val _ =
                    openField(model) { target ->
                        CompositionLocalProvider(
                            LocalVoicePlayback provides playback,
                            LocalDestinationInteractive provides interactive.value,
                        ) {
                            ChatComposerField(model, target)
                        }
                    }
                waitExists(
                    hasContentDescription(document.filename) and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            "Choose file again",
                        ),
                )
                text("Upload failed · Try again").assertHasClickAction()
                val play = compose.onAllNodesWithContentDescription("Play voice message")
                val convert = compose.onAllNodesWithContentDescription("To text")
                play[0].assertIsEnabled()
                convert[0].assertIsEnabled()

                compose.runOnIdle { interactive.value = false }
                compose.waitForIdle()
                assertTrue(local.delete())
                compose.runOnIdle { interactive.value = true }
                waitExists(hasText("Upload failed"))
                text("Upload failed").assertHasNoClickAction()
                play[0].assertIsNotEnabled()
                convert[0].assertIsNotEnabled()
                play[1].assertIsEnabled()
                convert[1].assertIsEnabled()
                compose.onAllNodesWithContentDescription("Delete voice draft")[0].assertIsEnabled()
                desc("Send").assertIsEnabled()
            }
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun restoredVoiceDraftShowsTheLimitUntilRemovingAClipEnablesSend() {
        val clips = List(2) { restoredVoiceClip().copy(size = MaxVoiceBytes / 2 + 1) }
        withDraft(
            EditableComposerDraft(dirty = true, attachments = clips),
            CompletableDeferred(),
        ) { model ->
            val target = openField(model)
            val limit = "Voice messages can include up to 32 clips and 25 MB of audio."
            waitExists(hasText(limit))
            text(limit).assertIsDisplayed()
            desc("Send").assertIsNotEnabled()
            compose.onAllNodesWithContentDescription("Delete voice draft")[0].performClick()
            text(limit).assertDoesNotExist()
            desc("Send").assertIsEnabled()
            compose.runOnIdle {
                assertEquals(clips.last(), model.uiState.value.attachments(target).single())
            }
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun cancellingSkipNamesTheFailedRecordingAndRetainsTheDraft() {
        val first = restoredVoiceClip()
        val failed =
            first.copy(
                key = uuid(),
                reference = null,
                failure = AttachmentFailure.SourceUnavailable,
            )
        val draft = EditableComposerDraft(dirty = true, attachments = listOf(first, failed))
        withDraft(draft) { model ->
            val target = openField(model)
            waitExists(hasText("Upload failed"))
            desc("Send").assertIsEnabled().performClick()
            text("Voice message · Clip 2 of 2").assertIsDisplayed()
            text("Return to editing").performClick()
            text("Upload failed").assertIsDisplayed()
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
        val draft =
            EditableComposerDraft(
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
                        Box(
                            Modifier.width(320.dp).height(204.dp).testTag("viewport"),
                            Alignment.BottomCenter,
                        ) {
                            ChatComposerField(model, it, sendProjects = emptyList())
                        }
                    }
                }
            val name = "Attachment count 1, Voice message 4"
            waitExists(hasContentDescription(name))
            val summary = desc(name).assertIsDisplayed()
            val top = tag("viewport").getUnclippedBoundsInRoot().top
            val chip = tag("composer_destination").assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(chip.top >= top)
            assertTrue(chip.bottom <= summary.getUnclippedBoundsInRoot().top)
            desc("Send").assertIsDisplayed()
            summary.performClick()
            waitExists(hasText("Done"))
            compose.onAllNodesWithContentDescription("Delete voice draft").assertCountEquals(4)
            desc(file.filename).assertIsDisplayed()
            text("Done").performClick()
            waitExists(hasContentDescription(name))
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
            val file = desc(reference.filename)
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
            withLocalFile(model, attachment.key, byteArrayOf(0x7F, 0x45, 0x4C, 0x46)) { local ->
                val file = desc(reference.filename)
                file.performClick()
                waitExists(hasText("Open with"))
                text("Save").assertIsDisplayed()
                assertTrue(local.delete())
                restoration.emulateSavedInstanceStateRestore()
                waitExists(hasText("Preview unavailable"))
                compose.runOnIdle { assertTrue(opened.isEmpty()) }

                text("Close").performClick()
                file.performClick()
                compose.waitUntil(5_000) { compose.runOnIdle { opened.isNotEmpty() } }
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
