package ai.okou.android

import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.RunOutputSignal
import ai.okou.android.chat.TextDisposition
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouMotion
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowClipboardManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h840dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationCodeRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @Config(shadows = [ConversationClipboardShadow::class])
    fun codeCopyRejectionIsVisibleFromTheCardAndTheFullPage() {
        val source = itemLines()
        startChat(settled("```kt\n$source```"))
        awaitText("Showing 12 / 16 lines")
        rejectClipboardWrites()

        val copy = desc("Copy code")
        copy.performClick()
        awaitText("Couldn’t copy code.")
        text("View full code").performClick()
        awaitText("Full code")
        text("Couldn’t copy code.").assertDoesNotExist()

        copy.performClick()
        awaitText("Couldn’t copy code.")
    }

    @Test
    @Config(sdk = [32])
    fun fullCodeCopyUsesTheSharedFiveSecondTimeout() {
        prepareTestApplicationPermissions(app)
        val source = itemLines()
        startChat(settled("```kt\n$source```"))
        awaitText("Showing 12 / 16 lines")
        text("View full code").performClick()
        awaitText("Full code")

        desc("Copy code").performClick()
        awaitText("Code copied")
        val notice = text("Code copied")
        advance(4_700)
        notice.assertIsDisplayed()
        advance(650)
        notice.assertDoesNotExist()
        assertClipboard(source)
    }

    @Test
    fun longReplyKeepsItsCopyHeaderAndRestoresTheFullCodeTrigger() = compose.withKeyboardInput {
        val original =
            "\tval title = \"Release checklist\" // " +
                "Release plan and environment review ".repeat(7) +
                "\r\n" +
                (2..16).joinToString("\r\n", postfix = "\r\n") { "val checkpoint$it = $it" }
        startChat(settled("```kotlin\r\n$original```"))
        awaitText("Showing 12 / 16 lines")
        val read = text("View full code")
        val copy = desc("Copy code")
        val card = tag("conversation_code_card")
        val copyBounds = copy.bounds()
        val hit = copy.fetchSemanticsNode().touchBoundsInRoot
        assertEquals(48.dp, with(compose.density) { hit.width.toDp() })
        assertEquals(48.dp, with(compose.density) { hit.height.toDp() })
        // iOS `OkouCodeCopyButton`: a 48dp slot flush with the header's end edge.
        assertTrue(copyBounds.right <= card.bounds().right)

        val preview = tag("conversation_code_source")
        compose.waitUntil(5_000) {
            val text = preview.textLayoutResult().layoutInput.text
            text.spanStyles.any { text.text.substring(it.start, it.end) == "val" }
        }
        val layout = preview.textLayoutResult()
        assertEquals(12, layout.lineCount)
        val width = with(compose.density) { layout.size.width.toDp() }
        assertTrue(
            "Code width $width should extend beyond the card",
            width > card.bounds().width,
        )
        copy.performClick()
        assertClipboard(original)
        text("Code copied").assertDoesNotExist()

        read.focus().assertIsFocused().press(Key.Enter)
        awaitText("Full code")
        tag("chat_list").assertIsDisplayed()
        val viewer = tag("conversation_full_code")
        val pane = viewer.bounds()
        text("Full code").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val backTouch = desc("Back").fetchSemanticsNode().touchBoundsInRoot
        assertEquals(pane.left + 12.dp, with(compose.density) { backTouch.left.toDp() })
        val toolbarPixels = tag("conversation_code_toolbar").captureToImage().toPixelMap()
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        // The detail top bar is the page's colour with no divider, as the iOS inline bar.
        assertEquals(
            colors.surface.toArgb(),
            toolbarPixels[toolbarPixels.width / 2, toolbarPixels.height - 1].toArgb(),
        )
        val source = tag("conversation_code_source")
        val selection = TextRange(30, 42)
        source.setSelection(selection)
        val scroller = horizontalCodeScroll("conversation_full_code")
        val offset = scrollCodeHorizontally(scroller)
        assertEquals(selection, source.selectionRange())

        desc("Expand code viewer").performClick()
        tag("chat_list").assertDoesNotExist()
        assertTrue(viewer.bounds().width > pane.width)
        assertEquals(offset, scroller.horizontalOffset(), 1f)
        assertEquals(selection, source.selectionRange())
        desc("Collapse code viewer").performClick()
        assertEquals(pane, viewer.bounds())
        assertEquals(offset, scroller.horizontalOffset(), 1f)
        assertEquals(selection, source.selectionRange())
        desc("Copy code").performClick()
        assertClipboard(original)
        text("Code copied").assertDoesNotExist()

        back()
        try {
            waitExists(hasText("View full code") and isFocused())
        } catch (error: ComposeTimeoutException) {
            throw AssertionError(compose.onRoot(useUnmergedTree = true).printToString(), error)
        }
        assertEquals(copyBounds, copy.bounds())
    }

    @Test
    fun narrowingAReaderWithSearchOpenKeepsTheSourceAndReturnsToTheChat() = withQualifiers {
        val sample =
            (1..18).joinToString("\n", postfix = "\n") {
                "release checkpoint $it " + "details ".repeat(23)
            }
        startChat(settled("```text\n$sample```"))
        awaitText("Showing 12 / 18 lines")
        tag("workspace_search_entry").performClick()
        val query = tag("chat_search_query")
        query.performTextReplacement("release")
        val preview = horizontalCodeScroll("conversation_code_card")
        val previewOffset = scrollCodeHorizontally(preview)
        text("View full code").performClick()
        awaitText("Full code")
        query.assertIsDisplayed()
        val fullSource = horizontalCodeScroll("conversation_full_code")
        val offset = scrollCodeHorizontally(fullSource)

        RuntimeEnvironment.setQualifiers("en-rUS-w412dp-h780dp")
        recreate()
        awaitText("Full code")
        query.assertDoesNotExist()
        assertEquals(offset, fullSource.horizontalOffset(), 1f)

        back()
        awaitText("Showing 12 / 18 lines")
        query.assertDoesNotExist()
        compose.waitUntil(10_000) { preview.horizontalOffset() == previewOffset }
        back()
        query.assertTextContains("release")
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun openSourceReceivesMoreChunksAndFollowsOnlyThePreviousUnselectedEnd() {
        startChat(listOf(input()))
        val realtime = awaitCodeRealtime()
        val subscription = realtime.target.value
        val at = Instant.now().toString()
        fun emit(index: Long, chunk: String, replyId: String = ReplyId) =
            realtime.emitCode(at, index, chunk, replyId)
        val lines =
            "val item1 = 1 // " + "original checkpoint ".repeat(10) + "\n" + itemLines(2..12)
        emit(0, "```kt\n$lines")
        awaitText("val item12 = 12", partial = true)
        text("View full code").assertDoesNotExist()
        emit(1, "val item13 = 13\n")
        awaitText("Showing 12 / 13 lines")
        val preview = horizontalCodeScroll("conversation_code_card")
        val previewOffset = scrollCodeHorizontally(preview)
        text("View full code").performClick()
        awaitText("Full code")
        assertEquals(subscription, realtime.target.value)

        emit(2, itemLines(14..79))
        awaitText("val item79 = 79", partial = true)
        val scrolling =
            compose.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                    hasAnyAncestor(hasTestTag("conversation_full_code")),
            )
        fun axis() =
            scrolling.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        compose.waitUntil(10_000) { axis().maxValue() > 0f && axis().value() == axis().maxValue() }
        val document = tag("conversation_code_source")
        val length = document.fetchSemanticsNode().config[SemanticsProperties.EditableText].length
        val selection = TextRange(length - 7, length - 1)
        document.setSelection(selection)
        val selectedOffset = axis().value()
        emit(3, "val item80 = 80\n")
        awaitText("val item80 = 80", partial = true)
        assertEquals(selection, document.selectionRange())
        assertEquals(selectedOffset, axis().value(), 1f)
        document.setSelection(TextRange(selection.start, selection.start))
        scrolling.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, -400f)) }
        compose.waitUntil(10_000) { axis().value() < axis().maxValue() }
        compose.waitForIdle()
        val offset = axis().value()
        emit(4, "val item81 = 81")
        awaitText("val item81 = 81", partial = true)
        compose.waitForIdle()
        assertEquals(offset, axis().value(), 1f)
        emit(0, "The next reply is ready.", "51385000-0000-4000-8000-000000000004")
        desc("Back").performClick()
        awaitText("The next reply is ready.")
        awaitText("Showing 12 / 81 lines")
        compose.waitUntil(10_000) { preview.horizontalOffset() == previewOffset }
    }

    @Test
    fun indentedCodeOpensTheWholeBlockAndReturnsToTheCard() = compose.withKeyboardInput {
        val source = (1..13).joinToString("\n") { "entry $it" }
        startChat(settled(source.prependIndent("    ")))
        awaitText("Showing 12 / 13 lines")
        // Without a language the header holds the copy button alone.
        text("Code").assertDoesNotExist()
        desc("Copy code").performClick()
        assertClipboard(source)
        text("View full code").focus().assertIsFocused().press(Key.Enter)
        awaitText("Full code")
        awaitText("entry 13", partial = true)
        desc("Back").performClick()
        waitExists(hasText("View full code") and isFocused(), 8_000)
    }

    @Test
    fun closingTheMermaidViewerRestoresItsReplyFocus() = compose.withKeyboardInput {
        startChat(settled("```mermaid\n${conversationMermaidExamples.getValue("state")}\n```"))
        val diagram = hasTestTag("conversation_mermaid_preview")
        waitExists(diagram)
        node(diagram).performClick()

        val viewer =
            hasTestTag("artifact_image_transform") and hasContentDescription("Mermaid diagram")
        waitExists(viewer, 8_000)
        node(viewer).assertIsDisplayed()
        desc("Back").performClick()

        waitExists(diagram and isFocused(), 8_000)
        node(viewer).assertDoesNotExist()
    }

    @Test
    fun unsupportedMermaidKeepsItsCodePreviewAndCopiesTheCompleteSource() {
        val source =
            "journey\n section Launch\n" +
                (1..12).joinToString("\n", postfix = "\n") {
                    "  Task $it: 5: Team"
                }
        startChat(settled("```mermaid\n$source```"))
        awaitText("Couldn’t render this diagram")
        awaitText("Showing 12 / 14 lines")
        tag("conversation_mermaid_preview").assertDoesNotExist()
        text("View full code").performClick()
        awaitText("Full code")
        desc("Copy code").performClick()
        assertClipboard(source)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun aCachedDiagramKeepsTheSourceAlreadyScrolledByTheReader() {
        startChat(listOf(input()))
        val realtime = awaitCodeRealtime()
        val at = Instant.now().toString()
        val source =
            "flowchart LR\n    A[Start] --> B[Done]\n    %% ${"release check ".repeat(20)}\n"
        val fence = "```mermaid\n$source"
        realtime.emitCode(at, 0, "$fence```\n\n$fence")
        val diagram = hasTestTag("conversation_mermaid_preview")
        compose.waitUntilExactlyOneExists(diagram, 10_000)
        val preview = horizontalCodeScroll("conversation_code_card")
        val offset = scrollCodeHorizontally(preview)
        tag("conversation_code_source").assertIsNotFocused()

        realtime.emitCode(at, 1, "```")
        compose.waitUntilNodeCount(diagram, 2, 10_000)
        val hide =
            compose
                .onNode(
                    hasText("Diagram source") and
                        SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse),
                )
                .assertExists()
        // The finished chart takes the source into its own frame at the same place.
        val framed = horizontalCodeScroll("conversation_diagram")
        assertEquals(offset, framed.horizontalOffset(), 1f)

        hide.performClick()
        tag("conversation_code_source").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun startsAtTheTappedImageAndReturnsToItsMessageAfterPaging() {
        val fixture = openSentImageConversation()
        desc(fixture.second).performClick()
        awaitSentImage(fixture.second)
        val scope = tag("artifact_preview_title")
        scope.assertTextEquals(fixture.second)
        waitUntilMainIdle(10_000) { fixture.originalReads.contains(fixture.second) }
        assertEquals(listOf(fixture.second), fixture.originalReads.toList())

        recreate()
        awaitSentImage(fixture.second)
        tag("artifact_image_transform").press(Key.DirectionLeft)
        awaitSentImage(fixture.first)
        scope.assertTextEquals(fixture.first)
        try {
            waitIdle {
                val preview = selectedAttachment()
                preview?.item?.title == fixture.first &&
                    preview.access != null &&
                    preview.problem == null &&
                    (preview.content is ArtifactContent.OriginalImage ||
                        preview.content is ArtifactContent.Image)
            }
        } catch (failure: ComposeTimeoutException) {
            val previewSummary =
                try {
                    val preview = compose.runOnIdle { selectedAttachment() }
                    "${preview?.problem} ${preview?.content?.javaClass?.simpleName}"
                } catch (error: Throwable) {
                    "diagnosticError=${error.javaClass.simpleName}: ${error.message}"
                }
            throw AssertionError(
                "Requests: ${fixture.resolves}; originals: ${fixture.originalReads}; " +
                    "preview: $previewSummary",
                failure,
            )
        }

        back()
        awaitText(fixture.prompt)
        desc(fixture.second).assertIsDisplayed()
        text("Notes.txt").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun dragKeepsTheCurrentPageUntilSettledAndKeyboardCanLeaveARevokedItem() {
        val fixture = openSentImageConversation()
        desc(fixture.first).performClick()
        awaitSentImage(fixture.first)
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
    fun plusZoomsTheFocusedImageFromFit() {
        val fixture = openSentImageConversation()
        // Keep the thumbnail in place throughout the keyboard interaction.
        val releaseOriginal = CountDownLatch(1)
        fixture.beforeOriginal = { releaseOriginal.await() }
        releaseLatches(releaseOriginal) {
            desc(fixture.first).performClick()
            val image =
                hasTestTag("artifact_image_transform") and hasContentDescription(fixture.first)
            val fitImage = hasImageAction("Fit image")
            val readyImage = image and isFocused() and hasImageAction("Zoom in") and !fitImage
            waitExists(readyImage, 5_000)

            node(readyImage).press(Key.Plus)

            waitExists(image and fitImage, 5_000)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun shareThatLosesAccessToAZoomedImageLeavesTheGroupNavigable() {
        val fixture = openSentImageConversation()
        val releaseOriginal = CountDownLatch(1)
        fixture.beforeOriginal = { filename ->
            if (filename == fixture.first) releaseOriginal.await()
        }
        releaseLatches(releaseOriginal) {
            // A decoded original can replace the thumbnail and reset zoom during setup.
            desc(fixture.first).performClick()
            val image =
                hasTestTag("artifact_image_transform") and hasContentDescription(fixture.first)
            val canZoom = image and hasImageAction("Zoom in")
            waitExists(canZoom, 5_000)
            val zoom =
                node(canZoom).fetchSemanticsNode().config[SemanticsActions.CustomActions].single {
                    it.label == "Zoom in"
                }
            compose.runOnIdle { assertTrue(zoom.action()) }
            waitExists(image and hasImageAction("Fit image"), 5_000)
            waitDesc("Share image")

            fixture.denied = fixture.first
            desc("Share image").performClick()
            awaitText("Couldn’t share this file.")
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
        fixture.beforeOriginal = { filename ->
            if (filename == fixture.first) releaseOriginal.await()
        }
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
        compose.runOnIdle { assertNull(selectedAttachment()?.access?.save) }
        awaitSentImage(fixture.first)
        waitDesc("Image actions")
        desc("Image actions").performClick()
        desc("Share image").assertDoesNotExist()
        assertMissing("Save image", "Open with")
        text("Image details").performClick()
        awaitText("Original resolution")
        text("PNG").assertIsDisplayed()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp", application = ChatPendingImageApplication::class)
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun startingShareCancelsPendingDraftImagePreview() =
        withPendingAttachmentApp<ChatPendingImageApplication> { pendingApp ->
            val gallery = pendingApp.gallery
            val thumbnail =
                hasContentDescription(gallery.first) and
                    hasAnyAncestor(hasTestTag("chat-draft-attachments"))
            app.responseGate.countDown()
            clickAfter("Personal chat")
            waitExists(thumbnail)
            waitIdle { ready.chats.canShareConversation(CHAT_PERSONAL) }

            // Select Share before the pending thumbnail tap can start its file lookup.
            node(thumbnail).performSemanticsAction(SemanticsActions.OnClick) { click ->
                assertTrue(click())
                assertTrue(ready.chats.shareConversation(CHAT_PERSONAL))
            }
            awaitText("0 selected")
            compose.runOnIdle { assertNull(ready.composer.draftPreviewVisit) }

            back()
            waitExists(thumbnail)
            tag("artifact_image_transform").assertDoesNotExist()
            node(thumbnail).performClick()
            awaitSentImage(gallery.first)
            tag("artifact_preview_title").assertTextEquals(gallery.first)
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
            desc(str(UiR.string.composer_send)).assertIsEnabled().performClick()
            waitUntilMainIdle(10_000) { pendingApp.pending.count == 0L }
            // Neighbouring pictures of one message are one stack, which opens at its first.
            val tapped = hasTestTag("chat-attachment-stack")
            waitExists(tapped)
            node(tapped).performClick()
            val opened =
                hasTestTag("artifact_image_transform") and hasContentDescription(gallery.first)
            waitExists(opened)
            node(opened).performTouchInput { swipeLeft() }
            val image =
                hasTestTag("artifact_image_transform") and hasContentDescription(gallery.second)
            waitExists(image)
            node(image).assertIsDisplayed()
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
                ready.chats.history.uiState.value.transcript?.messages?.any { message ->
                    message.blocks.any { it.attachment?.filename == gallery.second }
                } == true
            }
            waitExists(tapped)
            node(tapped).assertIsDisplayed()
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

    private fun itemLines(range: IntRange = 1..16) =
        range.joinToString(separator = "\n", postfix = "\n") { "val item$it = $it" }

    private fun SemanticsNodeInteraction.setSelection(range: TextRange) {
        performSemanticsAction(SemanticsActions.SetSelection) {
            assertTrue(it(range.start, range.end, false))
        }
    }

    private fun awaitCodeRealtime(): TestRealtimeService {
        val realtime = app.realtimeService as TestRealtimeService
        awaitText("Show the release code.")
        try {
            compose.waitUntil(10_000) { realtime.target.value?.runId == HISTORY_RUN }
        } catch (error: ComposeTimeoutException) {
            val diagnosis = compose.runOnIdle {
                val history = ready.chats.history
                val snapshot = history.uiState.value
                "history=${snapshot.phase}, liveRuns=${snapshot.transcript?.liveRunIds}, " +
                    "visiting=${history.readSessionFor(CHAT_PERSONAL) != null}, " +
                    "target=${history.output.target.value}, connectionCount=${realtime.opened.get()}"
            }
            throw AssertionError(diagnosis, error)
        }
        return realtime
    }

    private fun TestRealtimeService.emitCode(
        at: String,
        index: Long,
        chunk: String,
        replyId: String = ReplyId,
    ) {
        output(
            RunOutputSignal.Delta(
                SessionOutputDelta(
                    CHAT_PERSONAL,
                    HISTORY_RUN,
                    replyId,
                    "reply-code",
                    at,
                    index,
                    chunk,
                ),
            ),
        )
        shadowOf(Looper.getMainLooper())
            .idleFor(OkouMotion.streamFlushMillis.toLong(), TimeUnit.MILLISECONDS)
    }

    private fun horizontalCodeScroll(containerTag: String) =
        compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and
                hasAnyAncestor(hasTestTag(containerTag)),
        )

    private fun scrollCodeHorizontally(scroller: SemanticsNodeInteraction): Float {
        scroller.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(180f, 0f)) }
        compose.waitUntil(10_000) { scroller.horizontalOffset() > 0f }
        compose.waitForIdle()
        return scroller.horizontalOffset()
    }

    private fun SemanticsNodeInteraction.horizontalOffset() =
        fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value()

    private fun input() =
        historyEventWire(
            "51385000-0000-4000-8000-000000000001",
            1,
            type = "input.prompt",
            payload =
                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Show the release code."}]}}""",
            createdAt = Instant.now().toString(),
        )

    private fun settled(markdown: String) =
        listOf(
            input(),
            historyEventWire(ReplyId, 2, payload = """{"content":${JsonPrimitive(markdown)}}"""),
            historyEventWire(
                "51385000-0000-4000-8000-000000000003",
                3,
                type = "run.completed",
                payload = "null",
            ),
        )

    private fun startChat(events: List<String>) {
        app.fixture.setHistoryEvents(CHAT_PERSONAL, events)
        app.responseGate.countDown()
        clickAfter("Personal chat")
    }

    private fun assertClipboard(expected: String) {
        val actual = compose.runOnIdle {
            compose.activity.clipboardManager().primaryClip?.getItemAt(0)?.text?.toString()
        }
        assertEquals(expected, actual)
    }

    private fun rejectClipboardWrites() {
        compose.runOnIdle {
            val clipboard = compose.activity.clipboardManager()
            Shadow.extract<ConversationClipboardShadow>(clipboard).rejection =
                SecurityException("Clipboard blocked by fixture")
        }
    }

    private companion object {
        const val ReplyId = "51385000-0000-4000-8000-000000000002"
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
            historyEventWire(
                event,
                40,
                type = "input.prompt",
                payload = """{"userMessage":$message}""",
                run = run,
            ),
            historyEventWire(
                id = "51475000-0000-4000-8000-000000000007",
                seq = 41,
                type = "run.completed",
                payload = "null",
                run = run,
            ),
        )
    }

    override fun deleteStagedFiles() {
        stagedKeys.forEach { store.attachmentDirectory(identity).resolve(it).delete() }
    }
}

@Implements(ClipboardManager::class)
class ConversationClipboardShadow : ShadowClipboardManager() {
    var rejection: RuntimeException? = null

    @Implementation
    public override fun setPrimaryClip(clip: ClipData) {
        rejection?.let { throw it }
        super.setPrimaryClip(clip)
    }
}
