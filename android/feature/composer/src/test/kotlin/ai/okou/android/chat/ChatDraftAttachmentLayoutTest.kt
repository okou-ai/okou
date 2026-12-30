package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.AttachmentFailure as Failure
import ai.okou.android.chat.EditableComposerDraft as Draft
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalDensity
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
            waitExists(hasText("File unavailable"))
            desc("Send").assertEnabledAndClick()
            assertDisplayed("Voice message · Clip 2 of 2")
            text("Return to editing").performClick()
            text("File unavailable").scrollAndAssertDisplayed()
            onIdle {
                assertEquals(draft.attachments, model.uiState.value.attachments(target))
            }
        }
    }

    @Test
    fun failedVoiceUploadStillShowsUploadFailed() {
        val clip = restoredVoiceClip()
        val failed =
            clip.copy(
                key = uuid(),
                staged = true,
                reference = null,
                failure = Failure.UploadFailed,
            )
        withDraft(Draft(dirty = true, attachments = listOf(failed))) { model ->
            val file = model.attachmentFile(failed.key)
            checkNotNull(file.parentFile).mkdirs()
            file.writeBytes(byteArrayOf(1))
            openField(model)
            waitExists(hasText("Upload failed"))
            text("Upload failed").scrollAndAssertDisplayed()
            text("File unavailable").assertDoesNotExist()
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

    @Test
    fun unavailableAttachmentShowsFileUnavailableAndReselectAtLargeFontScale() {
        val unavailable =
            DraftChatAttachment(
                "d4f0f5c4-7f44-4d88-8b2f-27d70d4e2a61",
                "clip.mp4",
                "video/mp4",
                size = 0L,
                failure = Failure.SourceUnavailable,
            )
        withAttachment(unavailable, fontScale = 2f) { _, _ ->
            desc("clip.mp4").assert(hasStateDescription("File unavailable"))
            val filename = unmergedText("clip.mp4")
            val status = unmergedText("File unavailable")
            assertFalse(status.textLayoutResult().multiParagraph.didExceedMaxLines)
            assertTrue(filename.bounds().bottom <= status.bounds().top)
            text("Choose file again").assertIsDisplayed()
            unmergedText("Upload failed").assertDoesNotExist()
        }
    }

    @Test
    fun failedUploadAttachmentShowsUploadFailedAndRetry() {
        val failed =
            DraftChatAttachment(
                "8b6a4e4e-8d19-4c72-9d5f-67652c0fa0f1",
                "report.pdf",
                "application/pdf",
                size = 2048L,
                staged = true,
                failure = Failure.UploadFailed,
            )
        withAttachment(failed) { _, _ ->
            desc("report.pdf").assert(hasStateDescription("Upload failed"))
            unmergedText("Upload failed").assertIsDisplayed()
            text("Retry attachment").assertIsDisplayed()
            unmergedText("File unavailable").assertDoesNotExist()
        }
    }
}
