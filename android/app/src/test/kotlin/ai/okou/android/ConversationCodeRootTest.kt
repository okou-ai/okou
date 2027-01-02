package ai.okou.android

import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import android.content.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadow.api.Shadow

@Config(qualifiers = "en-rUS-w1180dp-h840dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationCodeRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @Config(shadows = [ConversationClipboardShadow::class])
    fun codeCopyRejectionIsVisibleFromTheCardAndTheFullPage() {
        val source = codeLines()
        startCodeChat(settledCodeReply("```kt\n$source```"))
        awaitText("Showing 12 / 16 lines")
        rejectClipboardWrites()
        val copy = desc("Copy code")
        copy.clickAndExpect { awaitText("Couldn’t copy code.") }
        openFullCode()
        assertMissing("Couldn’t copy code.")
        copy.clickAndExpect { awaitText("Couldn’t copy code.") }
    }

    @Test
    @KeyboardInput
    fun closingTheMermaidViewerRestoresItsReplyFocus() {
        startCodeChat(
            settledCodeReply("```mermaid\n${conversationMermaidExamples.getValue("state")}\n```"),
        )
        val diagram = hasTestTag("conversation_mermaid_preview")
        awaitMatch(diagram).performClick()
        val viewer =
            hasTestTag("artifact_image_transform") and hasContentDescription("Mermaid diagram")
        awaitMatch(viewer, 8_000).assertIsDisplayed()
        clickBackAndExpect { waitExists(diagram and isFocused(), 8_000) }
        node(viewer).assertDoesNotExist()
    }

    @Test
    fun unsupportedMermaidKeepsItsCodePreviewAndCopiesTheCompleteSource() {
        val source =
            "journey\n section Launch\n" +
                (1..12).joinToString("\n", postfix = "\n") { "  Task $it: 5: Team" }
        startCodeChat(settledCodeReply("```mermaid\n$source```"))
        awaitText("Couldn’t render this diagram")
        awaitText("Showing 12 / 14 lines")
        tag("conversation_mermaid_preview").assertDoesNotExist()
        openFullCode()
        desc("Copy code").clickAndExpect { assertCodeClipboard(source) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    @KeyboardInput
    fun dragKeepsTheCurrentPageUntilSettledAndKeyboardCanLeaveARevokedItem() {
        val fixture = openSentImageConversation()
        desc(fixture.first).clickAndExpect { awaitSentImage(fixture.first) }
        fixture.denied = fixture.second
        val pager = tag("image_viewer_pager")
        pager.performTouchInput {
            down(center)
            moveBy(Offset(-width * .35f, 0f))
        }
        awaitSentImage(fixture.first)
        assertTrue(fixture.second !in fixture.originalReads)
        pager.performTouchInput {
            moveBy(Offset(-width * .40f, 0f))
            up()
        }
        awaitText("Image unavailable")
        waitExists(hasImageAction("Previous item") and hasImageAction("Next item"), 8_000)
        assertMissing(tag("artifact_image_transform"), desc("Image actions"))
        assertTrue(fixture.second !in fixture.originalReads)
        pager.press(Key.DirectionLeft)
        awaitSentImage(fixture.first)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    @KeyboardInput
    fun shareThatLosesAccessToAZoomedImageLeavesTheGroupNavigable() {
        val fixture = openSentImageConversation()
        val releaseOriginal = CountDownLatch(1)
        fixture.beforeOriginal = { if (it == fixture.first) releaseOriginal.await() }
        releaseLatches(releaseOriginal) {
            // A decoded original can replace the thumbnail and reset zoom during setup.
            desc(fixture.first).performClick()
            val image =
                hasTestTag("artifact_image_transform") and hasContentDescription(fixture.first)
            val zoom =
                awaitMatch(image and hasImageAction("Zoom in"), 5_000)
                    .fetchSemanticsNode()
                    .config[SemanticsActions.CustomActions]
                    .single { it.label == "Zoom in" }
            onIdle { assertTrue(zoom.action()) }
            waitExists(image and hasImageAction("Fit image"), 5_000)
            waitDesc("Share image")
            fixture.denied = fixture.first
            desc("Share image").clickAndExpect { awaitText("Couldn’t share this file.") }
            awaitText("Image unavailable")
            assertMissing(tag("artifact_image_transform"), desc("Image actions"))
            assertNull(shadowOf(compose.activity).nextStartedActivity)
        }
        tag("image_viewer_pager").press(Key.DirectionRight)
        awaitSentImage(fixture.second)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun deniedDownloadKeepsAnAuthorizedChatImageVisible() {
        val fixture = openSentImageConversation()
        val releaseOriginal = CountDownLatch(1)
        fixture.beforeOriginal = { if (it == fixture.first) releaseOriginal.await() }
        releaseLatches(releaseOriginal) {
            desc(fixture.first).performClick()
            awaitSentImage(fixture.first)
            waitDesc("Share image")
            fixture.downloadDenied = fixture.first
            desc("Share image").performClick()
            awaitText("Couldn’t share this file.")
            waitGone(hasContentDescription("Image actions"))
        }
        waitIdle { selectedAttachment()?.content is ArtifactContent.OriginalImage }
        onIdle { assertNull(selectedAttachment()?.access?.save) }
        awaitSentImage(fixture.first)
        awaitDescription("Image actions").performClick()
        assertMissing(desc("Share image"), text("Save image"), text("Open with"))
        text("Image details").clickAndExpect { awaitText("Original resolution") }
        assertDisplayed("PNG")
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp", application = ChatPendingImageApplication::class)
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun opensThePendingLocalImageAndKeepsItsPageWhenHistoryConfirmsTheSend() {
        val finishOriginal = CountDownLatch(1)
        withPendingAttachmentApp<ChatPendingImageApplication>(finishOriginal) { pendingApp ->
            val gallery = pendingApp.gallery
            gallery.beforeOriginal = { check(finishOriginal.await(10, TimeUnit.SECONDS)) }
            app.responseGate.countDown()
            clickAfter("Personal chat")
            awaitText(gallery.draftText)
            desc(str(UiR.string.composer_send)).assertEnabledAndClick()
            waitMainIdle(10_000) { pendingApp.pending.count == 0L }
            // Neighbouring pictures of one message are one stack, which opens at its first.
            val tapped = hasTestTag("chat-attachment-stack")
            awaitMatch(tapped).assert(hasContentDescription("2 images")).performClick()
            val opened =
                hasTestTag("artifact_image_transform") and hasContentDescription(gallery.first)
            awaitMatch(opened).performTouchInput { swipeLeft() }
            val image =
                hasTestTag("artifact_image_transform") and hasContentDescription(gallery.second)
            awaitMatch(image).assertIsDisplayed()
            pendingApp.accept.countDown()
            waitIdle {
                ready.composer.uiState.value
                    .entry(ComposerTarget(CHAT_PERSONAL))
                    .receipt
                    ?.disposition == TextDisposition.Accepted
            }
            node(image).assertIsDisplayed()
            back()
            waitIdle {
                ready.history.uiState.value.transcript?.messages?.any { message ->
                    message.blocks.any { it.attachment?.filename == gallery.second }
                } == true
            }
            awaitMatch(tapped).assertIsDisplayed()
        }
    }

    private fun selectedAttachment() =
        ready.chatArtifacts.run {
            val visit = checkNotNull(previewVisit)
            observePreview(visit.entries[visit.selectedIndex].source).value
        }

    private fun openSentImageConversation(): ChatImageGalleryFixture {
        val fixture = ChatImageGalleryFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        clickAfter("Personal chat")
        awaitText(fixture.prompt)
        return fixture
    }

    private fun awaitSentImage(filename: String) =
        waitExists(hasTestTag("artifact_image_transform") and hasContentDescription(filename))

    private fun hasImageAction(label: String) =
        SemanticsMatcher("has image action '$label'") { node ->
            node.config.getOrNull(SemanticsActions.CustomActions)?.any { it.label == label } == true
        }

    private fun rejectClipboardWrites(): Unit = onIdle {
        Shadow.extract<ConversationClipboardShadow>(compose.activity.clipboardManager()).rejection =
            SecurityException("Clipboard blocked by fixture")
    }
}

class ChatPendingImageApplication : PendingChatAttachmentApplication("pending-gallery-") {
    internal lateinit var gallery: ChatImageGalleryFixture
    private lateinit var stagedKeys: List<String>

    override fun seedPendingAttachments() {
        // The pending draft needs encoded image bytes before the activity starts.
        gallery = ChatImageGalleryFixture(fixture, samplePngBytes())
        gallery.install(includeHistory = false)
        stagedKeys = runBlocking {
            gallery.seedDraft(store, identity, "thread:$CHAT_PERSONAL", uploaded = true)
        }
    }

    override fun buildAcceptedHistory(event: String, message: JsonElement): List<String> {
        val run = "51475000-0000-4000-8000-000000000006"
        return listOf(
            promptPayloadWire(event, 40, """{"userMessage":$message}""", run = run),
            completedEventWire("51475000-0000-4000-8000-000000000007", 41, run = run),
        )
    }

    override fun deleteStagedFiles() {
        stagedKeys.forEach { store.attachmentDirectory(identity).resolve(it).delete() }
    }
}
