package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import android.content.ClipboardManager
import android.os.Looper
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.width
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.TimeSource
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactMarkdownRootTest : ArtifactMarkdownRootFixture() {
    @Test
    fun predictiveBackFromADocumentImageReturnsToTheOpeningOccurrence() {
        assertPredictiveBack("Back to artifact preview", openDocumentImage())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun expandedImageDialogCollapsesBeforeBackReturnsToTheDocument() {
        val image = openDocumentImage()
        val viewer = tag("artifact_image_transform")
        val viewport = tag("artifact_preview_surface")
        val paneWidth = viewport.bounds().width
        val expand = desc("Expand image viewer")
        expand.performClick()
        desc("Collapse image viewer").assertIsDisplayed()
        assertTrue(viewport.bounds().width > paneWidth)
        pressBack()
        expand.assertIsDisplayed()
        viewer.assertIsDisplayed()
        assertEquals(paneWidth, viewport.bounds().width)
        PredictiveBackGesture(compose).apply {
            assertSlides(desc("Back to artifact preview"))
            commit()
        }
        waitExists(image and isFocused())
    }

    @Test
    fun documentImagesPageInReadingOrderAndReturnToTheOpeningOccurrence() {
        openDocument()
        val badge = hasContentDescription("Release badge") and hasClickAction()
        waitExists(badge)
        compose.onNode(badge).performClick()
        assertEquals(
            "https://example.com/report",
            shadowOf(compose.activity).nextStartedActivity.dataString,
        )
        val first = hasContentDescription("Launch measurement") and hasClickAction()
        waitExists(first)
        compose.onNode(first).performClick()
        val transform = hasTestTag("artifact_image_transform")
        val original = transform and hasContentDescription("Launch measurement")
        waitExists(original)
        val scope = tag("artifact_preview_scope_title").assertTextEquals("Document media")
        val actions =
            compose.onNode(original).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnIdle { assertTrue(actions.single { it.label == "Next image" }.action()) }
        waitExists(transform and hasContentDescription("Comparison image"))
        scope.assertTextEquals("Document media")
        clickBack()
        waitExists(first and isFocused())
        scope.assertTextEquals("Artifacts")
        compose.onNode(first).assertIsDisplayed()
        clickBack("Back to artifacts")
        tag("artifact_catalog").assertIsDisplayed()
    }

    @Test
    fun losingDocumentAccessClosesItsImageVisitAndEvictsItsThumbnails() {
        val images = InlineImageFixture(app.fixture)
        val first = openDocumentImage(images)
        val documentDenied = AtomicBoolean(true)
        denySummaryRef(documentDenied)
        resumeArtifactRoute()
        awaitText("You don’t have access to this artifact")
        tag("artifact_image_transform").assertDoesNotExist()
        desc("Launch measurement").assertDoesNotExist()
        images.readyReferenceDenied = true
        documentDenied.set(false)
        resumeArtifactRoute()
        awaitUnavailableImage()
        compose.onNode(first).assertDoesNotExist()
    }

    @Test
    fun reopeningAResizedDocumentOpensItsPreviouslyUnavailableImage() {
        val images = InlineImageFixture(app.fixture).apply { readyReferenceDenied = true }
        val fixture = openDocument(images)
        awaitUnavailableImage()
        clickBack("Back to artifacts")
        images.readyReferenceDenied = false
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            RuntimeEnvironment.setQualifiers("+xhdpi")
            compose.activityRule.scenario.recreate()
            text(fixture.summary.title).performClick()
            val image = hasContentDescription("Launch measurement")
            val clickable = image and hasClickAction()
            waitExists(clickable)
            compose.onNode(clickable).performClick()
            waitExists(image and hasTestTag("artifact_image_transform"))
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun sourceChatDetourPreservesExpandedPreviewAndChatListSelectionExitsHub() {
        val fixture = ArtifactApiFixture(app.fixture).apply { install() }
        val previousEvents = app.fixture.events
        app.fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") != null) previousEvents(request)
            else {
                val id = "77777777-7777-4777-8777-777777777777"
                val second = chatEventWire(id, 23, CHAT_IN_PROJECT, title = "Second chat")
                jsonResponse(
                    """{"events":[${chatEventWire(title = fixture.sourceTitle)},$second],"hasMore":false}""",
                )
            }
        }
        awaitSourceChat(fixture.sourceTitle)
        openArtifactsHub()
        clickAfter(fixture.summary.title)
        awaitSource()
        desc("Expand preview").performClick()
        desc("Collapse preview").assertIsDisplayed()
        tag("artifact_source_conversation").performClick()
        waitTag("conversation")
        tag("chat_search").assertDoesNotExist()
        clickBack()
        waitExists(hasContentDescription("Collapse preview"))
        desc("Collapse preview").assertIsDisplayed()
        clickBack("Back to artifacts")
        text(fixture.checklist.title).performClick()
        waitExists(hasContentDescription("Expand preview"))
        desc("Collapse preview").assertDoesNotExist()
        clickBack("Back to artifacts")
        text(fixture.summary.title).performClick()
        awaitSource()
        tag("artifact_source_conversation").performClick()
        waitTag("conversation")
        text("Second chat").performClick()
        tag("chat_search").assertDoesNotExist()
        desc("Back to artifact preview").assertDoesNotExist()
    }

    @Test
    fun secondArtifactLinkReplacesSingleOverlayAndReturnsToOpeningDocument() =
        withHardwareKeyboard {
            val secondUrl = app.fixture.server.url("/artifact-bytes/second")
            openDocument(markdown = "[Checklist](/artifacts/checklist1.md)")
            interceptCommands { request, respond ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/checklist" ->
                        MockResponse().setBody("[Second doc](/artifacts/seconddoc1.md)")
                    "/api/artifact-references/seconddoc1.md" ->
                        jsonResponse(
                            """{"artifactId":"10000000-1000-4000-8000-000000000098","url":"$secondUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$secondUrl","downloadAllowed":true,"filename":"seconddoc1.md","contentType":"text/markdown","target":{"kind":"file","id":"10000000-1000-4000-8000-000000000098"}}""",
                        )
                    "/artifact-bytes/second" -> MockResponse().setBody("Second linked file body")
                    else -> respond(request)
                }
            }
            openLink("Checklist")
            openLink("Second doc")
            awaitText("Second linked file body")
            // Back returns directly to the opening document rather than stepping through a deep
            // stack.
            clickBack()
            assertLinkFocused("Checklist")
        }

    @Test
    fun unavailableSourceConversationReturnsToDocumentWithFeedback() {
        val fixture = openDocument(markdown = "# Release summary\n\nReady to publish.")
        awaitSource()
        app.fixture.historyThreadIds = emptySet()
        tag("artifact_source_conversation").performClick()
        assertConversationUnavailable()
        awaitText("Ready to publish.")
        tag("artifact_source_conversation").assertExists()
        clickBack("Back to artifacts")
        awaitText(fixture.summary.title)
    }

    @Test
    fun fullCodeFromDocumentSurvivesRecreationAndClosesOnAccessLoss() {
        val source = (1..16).joinToString("\n", postfix = "\n") { "val item$it = $it" }
        openDocument(markdown = "~~~kotlin\n$source~~~")
        awaitText("View full code")
        text("View full code").performScrollTo().performClick()
        awaitText("Full code")
        tag("conversation_full_code").assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        awaitText("Full code")
        tag("conversation_full_code").assertIsDisplayed()
        denySummaryRef()
        resumeArtifactRoute()
        awaitText("You don’t have access to this artifact")
        tag("conversation_full_code").assertDoesNotExist()
    }

    @Test
    fun unpreviewableAncestorReplacementRetiresNestedDocument() =
        verifyLinkedOverlayRetires(
            "/artifact-bytes/summary",
            { MockResponse().setBody(Buffer().write(byteArrayOf(0, 1, 2, 3))) },
            app.getString(MediaR.string.artifact_preview_unsupported),
        )

    @Test
    @Config(application = ChatListDraftApplication::class)
    fun draftAttachmentChatLinksReportUnavailableWithoutLeavingPendingReturn() {
        val fixture = ArtifactApiFixture(app.fixture).apply { install() }
        val draftUrl = app.fixture.server.url("/draft-bytes")
        val ref =
            ChatAttachmentReference("draft-file-1", "draft.md", "text/markdown", 128, "$draftUrl")
        val draftDocument = plainDraftDocument("", listOf(ref)).toString()
        val draftBody =
            "[Open chat](/chats/$CHAT_PERSONAL)\n\n[Checklist](/artifacts/checklist1.md)"
        interceptCommands { request, respond ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-drafts/composer" ->
                    if (request.method == "GET") jsonResponse(draftDocument)
                    else MockResponse().setResponseCode(204)
                "/api/web/file-url" ->
                    jsonResponse(
                        """{"url":"$draftUrl","downloadUrl":"$draftUrl","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                    )
                "/draft-bytes" -> MockResponse().setBody(draftBody)
                "/artifact-bytes/checklist" ->
                    MockResponse().setBody("[Overlay chat](/chats/$CHAT_PERSONAL)")
                else -> respond(request)
            }
        }
        awaitSourceChat(fixture.sourceTitle)
        text("New chat").performClick()
        waitExists(hasContentDescription("draft.md"))
        desc("draft.md").performClick()
        fun assertUnavailableWithoutReturn() {
            assertConversationUnavailable()
            assertNull(ready.chatArtifacts.previewStore.documentReturn)
        }
        openLink("Open chat", partial = true)
        assertUnavailableWithoutReturn()
        text("Checklist", substring = true).performFirstLinkClick()
        awaitText("Overlay chat", partial = true)
        text(app.getString(R.string.conversation_link_unavailable)).assertDoesNotExist()
        text("Overlay chat", substring = true).performFirstLinkClick()
        assertUnavailableWithoutReturn()
        clickBack()
        awaitText("Open chat", partial = true)
    }

    @Test
    fun hubDocumentChatDetourSurvivesActivityRecreation() =
        verifyChatDetour("Original chat", "Native history") {
            openDocument(markdown = "[Original chat](/chats/$CHAT_PERSONAL#event-output)")
        }

    @Test
    fun inlineDocumentChatDetourSurvivesActivityRecreation() =
        verifyChatDetour("Self chat") {
            openSummaryDocument(markdown = "[Self chat](/chats/$CHAT_PERSONAL)", inline = true)
        }

    private fun verifyChatDetour(linkLabel: String, body: String? = null, open: () -> Unit) =
        withHardwareKeyboard {
            open()
            openLink(linkLabel, partial = true)
            waitTag("conversation")
            if (body != null) awaitText(body, partial = true)
            compose.activityRule.scenario.recreate()
            waitTag("conversation")
            if (body != null) awaitText(body, partial = true)
            clickBack()
            assertLinkFocused(linkLabel)
        }

    private fun openDocumentImage(
        images: InlineImageFixture = InlineImageFixture(app.fixture),
    ): SemanticsMatcher {
        openDocument(images)
        val image = hasContentDescription("Launch measurement") and hasClickAction()
        waitExists(image)
        compose.onNode(image).performClick()
        waitTag("artifact_image_transform")
        return image
    }

    private fun awaitUnavailableImage() =
        waitExists(
            hasContentDescription("Launch measurement") and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Image unavailable",
                ),
        )
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactMarkdownReaderRootTest : ArtifactMarkdownRootFixture() {
    @Test
    fun replacingOpeningDocumentRetiresLinkedOverlay() =
        verifyLinkedOverlayRetires(
            "/artifact-bytes/summary",
            { MockResponse().setBody("Updated summary body") },
            "Updated summary body",
        )

    @Test
    fun revokingOpeningDocumentRetiresLinkedOverlay() =
        verifyLinkedOverlayRetires(
            "/api/artifact-references/artifacts2.md",
            { MockResponse().setResponseCode(403) },
            "You don’t have access to this artifact",
        )

    @Test
    fun returningFromBeyondTheNeighborRestoresTheDiagramAndLastLine() {
        val fixture =
            openDocument(markdown = "Introduction\n\n".repeat(18) + "$MERMAID_TD\n\nDocument end")
        expandMermaidSource()
        val end = text("Document end")
        // Revealing the last line still leaves the bottom padding outside the viewport.
        val document =
            compose.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                    hasAnyDescendant(hasText("Document end")),
            )
        fun range() =
            document.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val bottom = range().maxValue()
        assertTrue(bottom > 0f)
        document.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, bottom)) }
        compose.waitForIdle()
        assertEquals(bottom, range().value(), 0f)
        val original = end.assertIsDisplayed().bounds()
        val pager = tag("image_viewer_pager")
        end.performTouchInput { swipeLeft() }
        waitExists(hasContentDescription(fixture.site.title))
        for ((left, title) in
            listOf(
                true to fixture.slides.title,
                false to fixture.site.title,
                false to fixture.summary.title,
            )) {
            pager.performTouchInput { if (left) swipeLeft() else swipeRight() }
            waitExists(hasContentDescription(title))
        }
        awaitText("Hide source")
        assertEquals(original, end.bounds())
        assertEquals(bottom, range().value(), 0f)
    }

    @Test
    fun returnFromLinkedFileKeepsTheOpenerBelowLocalizedTimesInPlace() = withHardwareKeyboard {
        val localTimes =
            hasText("Timeline starts", substring = true) and hasText("2026", substring = true)
        val event = "<time datetime=\"2026-02-02T18:30:00Z\">then</time>"
        val intro = "Introduction\n\n".repeat(18)
        openDocument(
            markdown =
                "${intro}Timeline starts at $event and continues at $event. Last update at $event.\n\n[Checklist](/artifacts/checklist1.md)",
        )
        waitExists(localTimes)
        val link = text("Checklist").performScrollTo().assertIsDisplayed()
        val original = link.bounds()
        link.performFirstLinkClick()
        awaitText("Check the release notes")
        clickBack()
        waitExists(localTimes)
        assertEquals(original, link.bounds())
    }

    @Test
    fun pagingBackKeepsTheLastLineBelowTableCodeAndExpandedDiagramInPlace() {
        val code = (1..16).joinToString("\n") { "val item$it = $it" }
        val md = "| Owner |\n|---|\n| Sam |\n\n~~~kotlin\n$code\n~~~\n\n$MERMAID_TD\n\nDocument end"
        openDocument(markdown = md)
        expandMermaidSource()
        val end = text("Document end").performScrollTo().assertIsDisplayed()
        val original = end.bounds()
        end.performTouchInput { swipeRight() }
        awaitText("Check the release notes")
        text("Check the release notes").performTouchInput { swipeLeft() }
        awaitText("Hide source")
        assertEquals(original, end.bounds())
    }

    @Test
    fun documentRendersSelectableBlocksWithMaterialHeadingsAndTableCopy() {
        val md =
            "# Review\n\n## Detail\n\n### Notes\n\n3. First\n\n    7. Nested\n\n4. Second\n\n" +
                "> **Ready** for <em>review</em>\n\n---\n\n| Task | Owner |\n| --- | --- |\n| Proofread | Sam |\n\n" +
                "A paragraph.\n\nAnother paragraph.\n\n<script>literal</script>"
        openDocument(markdown = md)
        awaitText("Proofread")
        val headings =
            listOf(
                "Review" to OkouTypography.titleLarge,
                "Detail" to OkouTypography.titleMedium,
                "Notes" to OkouTypography.titleMedium,
            )
        headings.forEach { (name, type) ->
            val layouts = mutableListOf<TextLayoutResult>()
            text(name).performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            val style = layouts.single().layoutInput.style
            assertEquals(type.fontSize, style.fontSize)
            assertEquals(type.letterSpacing, style.letterSpacing)
            assertEquals(FontWeight.Bold, style.fontWeight)
        }
        listOf("3.", "First", "7.", "Nested", "4.", "Second").forEach { text(it).assertExists() }
        listOf("Ready for review", "A paragraph.", "Another paragraph.").forEach {
            text(it).assertExists()
        }
        tag("conversation_markdown_quote").assertExists()
        tag("conversation_markdown_divider").assertExists()
        text("<script>literal</script>", substring = true).assertExists()
        text("| Task |", substring = true).assertDoesNotExist()
        desc("Copy table").performScrollTo().performClick()
        assertClipboard("Task\tOwner\nProofread\tSam")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h850dp")
    fun fullCodeUsesTheDetailPaneAndRestoresSelectionScrollAndFocus() = withHardwareKeyboard {
        val source = (1..16).joinToString("\n", postfix = "\n") { "val item$it = $it" }
        openDocument(markdown = "Notes\n\n".repeat(14) + "~~~kotlin\n$source~~~")
        awaitText("Showing 12 / 16 lines")
        desc("Copy code").performScrollTo().performClick()
        assertClipboard(source)
        val open = text("View full code").performScrollTo().focus()
        val origin = open.bounds()
        open.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        awaitText("Full code")
        val viewer = tag("conversation_full_code")
        val pane = viewer.bounds()
        val selection = TextRange(0, 6)
        val full = tag("conversation_code_source")
        full.performSemanticsAction(SemanticsActions.SetSelection) {
            assertTrue(it(selection.start, selection.end, false))
        }
        desc("Expand code viewer").performClick()
        assertTrue(viewer.bounds().width > pane.width)
        desc("Collapse code viewer").performClick()
        assertEquals(pane, viewer.bounds())
        assertEquals(
            selection,
            full.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        pressBack()
        waitExists(hasText("View full code") and isFocused())
        assertEquals(origin, open.bounds())
    }

    @Test
    fun mermaidTogglesSourceAndReturnsFromTheZoomViewer() {
        openDocument(markdown = MERMAID_LR)
        val diagram = hasTestTag("conversation_mermaid_preview")
        waitExists(diagram)
        text("Show source").performClick()
        text("flowchart LR", substring = true).assertExists()
        text("Hide source").performClick()
        text("flowchart LR", substring = true).assertDoesNotExist()
        compose.onNode(diagram).performClick()
        waitTag("artifact_image_transform")
        clickBack("Back")
        waitExists(diagram and isFocused())
    }

    @Test
    fun predictiveBackFromAMermaidDiagramRestoresDiagramFocus() {
        openDocument(markdown = MERMAID_LR)
        val diagram = hasTestTag("conversation_mermaid_preview")
        waitExists(diagram)
        compose.onNode(diagram).performClick()
        waitTag("artifact_image_transform")
        assertPredictiveBack("Back", diagram)
    }

    @Test
    fun inlineLinksUseCustomTabsOrShowFailureAndNeverPromoteActions() {
        val url = "https://example.org/releases?version=2"
        openDocument(markdown = "[Read notes]($url)\n\n[Open browser](/browsers/$CHAT_PERSONAL)")
        awaitText("Read notes")
        text(url, substring = true).assertDoesNotExist()
        val link = text("Read notes")
        link.performFirstLinkClick()
        val intent = shadowOf(compose.activity).nextStartedActivity
        assertEquals(url, intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        val android = shadowOf(app)
        android.checkActivities(true)
        try {
            text("Open browser").performFirstLinkClick()
            awaitText(app.getString(UiR.string.browser_unavailable))
            link.assertIsDisplayed()
        } finally {
            android.checkActivities(false)
        }
    }

    @Test
    fun artifactAndChatLinksReturnToTheirDocument() = withHardwareKeyboard {
        openDocument(
            markdown =
                "[Checklist](/artifacts/checklist1.md)\n\n" +
                    "[Original chat](/chats/$CHAT_PERSONAL#event-output)\n\n" +
                    "[Hidden chat](/chats/$CHAT_IN_PROJECT)",
        )
        openLink("Checklist")
        awaitText("Check the release notes")
        clickBack()
        assertLinkFocused("Checklist")
        text("Original chat", substring = true).performFirstLinkClick()
        waitTag("conversation")
        awaitText("Native history", partial = true)
        clickBack()
        assertLinkFocused("Original chat")
        text("Hidden chat", substring = true).performFirstLinkClick()
        awaitText(app.getString(R.string.conversation_link_unavailable))
    }

    @Test
    fun multipleLinksRestoreTheActivatedLinkInTableAndParagraph() = withHardwareKeyboard {
        fun activateLink(label: String, index: Int) =
            compose
                .onAllNodes(
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker) and
                        hasAnyAncestor(hasText(label, substring = true)),
                    useUnmergedTree = true,
                )[index]
                .apply {
                    focus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                }
        val notes = "Notes\n\n".repeat(24)
        openDocument(
            markdown =
                "| Files |\n| --- |\n| [Notes](https://example.org) and [Checklist](/artifacts/checklist1.md) |\n\n" +
                    "${notes}[Chat](/chats/$CHAT_PERSONAL) or [same chat](/chats/$CHAT_PERSONAL)",
        )
        awaitText("Checklist", partial = true)
        val checklist = activateLink("Checklist", 1)
        awaitText("Check the release notes")
        pressBack()
        awaitText("Checklist", partial = true)
        checklist.assertIsFocused()
        val paragraph = text("same chat", substring = true).performScrollTo()
        val original = paragraph.bounds()
        val chat = activateLink("same chat", 1)
        waitTag("conversation")
        clickBack()
        awaitText("same chat", partial = true)
        chat.assertIsFocused()
        assertEquals(original, paragraph.bounds())
    }

    @Test
    fun overlayDocumentStaysTerminalWithoutNestedViewersOrChatNavigation() = withHardwareKeyboard {
        val code = (1..16).joinToString("\n", postfix = "\n") { "val overlayLine$it = $it" }
        val overlayMd =
            "~~~kotlin\n$code~~~\n\n~~~mermaid\nflowchart LR\nA --> B\n~~~\n\n[Overlay chat](/chats/$CHAT_PERSONAL)"
        openDocument(markdown = "[Checklist](/artifacts/checklist1.md)")
        interceptPath("/artifact-bytes/checklist") { _, _ -> MockResponse().setBody(overlayMd) }
        openLink("Checklist")
        awaitText("val overlayLine16 = 16", partial = true)
        tag("artifact_source_conversation").assertDoesNotExist()
        text("View full code").assertDoesNotExist()
        waitTag("conversation_mermaid_preview")
        tag("conversation_mermaid_preview").performScrollTo().performClick()
        compose.waitForIdle()
        tag("artifact_image_transform").assertDoesNotExist()
        text("Show source").performScrollTo().performClick()
        text("Hide source").assertExists()
        text("Overlay chat", substring = true).performScrollTo().performFirstLinkClick()
        assertConversationUnavailable()
        assertNull(artifactModel.previewStore.documentReturn)
        clickBack()
        assertLinkFocused("Checklist")
    }

    @Test
    fun returningFromChatPreservesExpandedSourceAndScrollAtDocumentEnd() = withHardwareKeyboard {
        val intro = "Introduction\n\n".repeat(12)
        openDocument(markdown = "$intro$MERMAID_TD\n\n[Discussion](/chats/$CHAT_PERSONAL)")
        expandMermaidSource()
        val link = text("Discussion", substring = true).performScrollTo().assertIsDisplayed()
        val original = link.bounds()
        link.performFirstLinkClick()
        waitTag("conversation")
        clickBack()
        awaitText("Discussion", partial = true)
        waitTag("conversation_mermaid_preview")
        assertEquals(original, link.bounds())
        text("Hide source").assertExists()
        text("flowchart TD", substring = true).assertExists()
    }

    @Test
    fun messageCardOpensRichDocumentAndAccessLossRetiresItsDiagram() {
        val denied = AtomicBoolean()
        openSummaryDocument(markdown = "~~~mermaid\nflowchart LR\nA --> B\n~~~", inline = true)
        denySummaryRef(denied)
        waitTag("conversation_mermaid_preview")
        tag("conversation_mermaid_preview").performClick()
        waitTag("artifact_image_transform")
        denied.set(true)
        resumeArtifactRoute()
        awaitText("You don’t have access to this artifact")
        tag("artifact_image_transform").assertDoesNotExist()
        tag("conversation_mermaid_preview").assertDoesNotExist()
    }

    @Test
    fun overflowingBlocksContainMidDragsAndHandOffEdgesToThePager() {
        val md =
            "Swipe here\n\n| Name | Owner | Status | Region | Date | Notes |\n|---|---|---|---|---|---|\n" +
                "| Proposal | Product | Reviewing | North | Friday | Needs review |\n\n" +
                "~~~kotlin\nval title = \"${"Long title ".repeat(20)}\"\n~~~"
        openDocument(markdown = md)
        awaitText("Proposal")
        val axis = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
        val table =
            axis and
                hasAnyDescendant(hasText("Proposal")) and
                hasAnyAncestor(hasTestTag("image_viewer_pager"))
        val code = axis and hasAnyAncestor(hasTestTag("conversation_code_card"))
        for (matcher in listOf(table, code)) {
            val scroll = compose.onNode(matcher)
            fun range() =
                scroll.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
            fun assertEdgeSwipeStays(
                near: Float,
                end: Float,
                swipe: TouchInjectionScope.() -> Unit,
            ) {
                scroll.performSemanticsAction(SemanticsActions.ScrollBy) {
                    assertTrue(it(near - range().value(), 0f))
                }
                compose.waitForIdle()
                scroll.performTouchInput(swipe)
                compose.waitForIdle()
                text("Swipe here").assertIsDisplayed()
                assertEquals(end, range().value(), 1f)
            }
            assertTrue(range().maxValue() > 0f)
            // Inward drag scrolls the block and stays on the document.
            scroll.performTouchInput { swipeLeft() }
            compose.waitForIdle()
            text("Swipe here").assertIsDisplayed()
            assertTrue(range().value() > 0f)
            // Dragging/flinging across the far edge and start edge stays on the document.
            assertEdgeSwipeStays(range().maxValue() - 20f, range().maxValue()) {
                swipeLeft(durationMillis = 120)
            }
            assertEdgeSwipeStays(20f, 0f) { swipeRight(durationMillis = 120) }
            // A fresh swipe started at the left edge hands off to the previous artifact page.
            scroll.performTouchInput { swipeRight() }
            awaitText("Check the release notes")
            // Return to the Markdown document for the next block check.
            tag("image_viewer_pager").performTouchInput { swipeLeft() }
            awaitText("Swipe here")
        }
        text("Swipe here").performTouchInput { swipeRight() }
        awaitText("Check the release notes")
    }

    @Test
    fun missingEventReturnsToTheDocumentWithFeedback() = withHardwareKeyboard {
        openDocument(markdown = "[Missing event](/chats/$CHAT_PERSONAL#event-missing)")
        openLink("Missing event", partial = true)
        assertConversationUnavailable()
        assertLinkFocused("Missing event")
    }

    @Test
    fun missingRunReturnsToTheMessageCardDocumentWithFeedback() = withHardwareKeyboard {
        openSummaryDocument(
            markdown = "[Missing run](/chats/$CHAT_PERSONAL#run-missing)",
            inline = true,
        )
        openLink("Missing run", partial = true)
        awaitText(app.getString(R.string.conversation_link_unavailable))
        assertLinkFocused("Missing run")
        clickBack("Back")
        waitTag("conversation")
        text(app.getString(R.string.conversation_link_unavailable)).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun missingRunFromCatalogReturnsToSameChatDocumentWithFeedback() = withHardwareKeyboard {
        val fixture = ArtifactApiFixture(app.fixture).apply { install() }
        interceptPath("/artifact-bytes/summary") { _, _ ->
            MockResponse().setBody("[Missing run](/chats/$CHAT_PERSONAL#run-missing)")
        }
        awaitSourceChat(fixture.sourceTitle)
        text(fixture.sourceTitle).performClick()
        waitTag("conversation")
        openArtifactsHub()
        clickAfter(fixture.summary.title)
        openLink("Missing run", partial = true)
        assertConversationUnavailable()
        text(app.getString(R.string.chat_search_message_unavailable)).assertDoesNotExist()
        assertLinkFocused("Missing run")
    }

    @Test
    fun inlineDocumentReturnSurvivesOpeningAnotherArtifactInLinkedChat() = withHardwareKeyboard {
        val fixture =
            openSummaryDocument(
                markdown = "[Self chat](/chats/$CHAT_PERSONAL)",
                inline = true,
                extraReply = { "\n\n[${it.checklist.title}](/artifacts/checklist1.md)" },
            )
        openLink("Self chat", partial = true)
        waitTag("conversation")
        clickAfter(fixture.checklist.title)
        awaitText("Check the release notes")
        clickBack("Back")
        waitTag("conversation")
        clickBack()
        assertLinkFocused("Self chat")
    }

    private fun expandMermaidSource() {
        awaitText("Show source")
        text("Show source").performScrollTo().performClick()
        awaitText("Hide source")
    }

    private fun assertClipboard(expected: String) {
        val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
        compose.waitUntil(5_000) {
            compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
        }
    }
}

internal abstract class ArtifactMarkdownRootFixture : ArtifactCatalogRootTestFixture() {
    protected fun withHardwareKeyboard(run: () -> Unit) {
        val input = InstrumentationRegistry.getInstrumentation()
        input.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            run()
        } finally {
            input.resetInTouchMode()
        }
    }

    protected fun assertLinkFocused(text: String) {
        awaitText(text, partial = true)
        val link =
            SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker) and
                hasAnyAncestor(hasText(text, substring = true))
        compose.onNode(link, useUnmergedTree = true).assertIsFocused()
    }

    protected fun openDocument(
        images: InlineImageFixture = InlineImageFixture(app.fixture),
        markdown: String? = null,
    ): ArtifactApiFixture = openSummaryDocument(images, markdown)

    protected fun awaitSourceChat(title: String) = awaitMarkdownSourceChat(title)
}

private const val MERMAID_TD =
    "~~~mermaid\nflowchart TD\nA[Draft] --> B[Review]\nB --> C[Publish]\n~~~"
private const val MERMAID_LR = "~~~mermaid\nflowchart LR\nA[Draft] --> B[Review]\n~~~"

private val ArtifactMarkdownRootFixture.listApp
    get() = compose.activity.application as ChatListApplication

private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

private fun SemanticsNodeInteraction.focus() =
    performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }

private fun ArtifactMarkdownRootFixture.pressBack() = compose.runOnIdle {
    compose.activity.onBackPressedDispatcher.onBackPressed()
}

private fun ArtifactMarkdownRootFixture.tag(tag: String) = compose.onNodeWithTag(tag)

private fun ArtifactMarkdownRootFixture.text(label: String, substring: Boolean = false) =
    compose.onNodeWithText(label, substring = substring)

private fun ArtifactMarkdownRootFixture.desc(label: String) =
    compose.onNodeWithContentDescription(label)

private fun ArtifactMarkdownRootFixture.waitExists(matcher: SemanticsMatcher) =
    compose.waitUntilExactlyOneExists(matcher, 10_000)

private fun ArtifactMarkdownRootFixture.waitTag(tag: String) = waitExists(hasTestTag(tag))

private fun ArtifactMarkdownRootFixture.waitText(label: String, partial: Boolean = false) =
    compose.waitUntil(10_000) {
        compose.onAllNodesWithText(label, substring = partial).fetchSemanticsNodes().isNotEmpty()
    }

private fun ArtifactMarkdownRootFixture.clickAfter(label: String) {
    waitText(label)
    text(label).performClick()
}

private fun ArtifactMarkdownRootFixture.clickBack(to: String = "Back to artifact preview") =
    desc(to).performClick()

private fun ArtifactMarkdownRootFixture.openLink(label: String, partial: Boolean = false) {
    waitText(label, partial = partial)
    text(label, substring = partial).performFirstLinkClick()
}

private fun ArtifactMarkdownRootFixture.assertConversationUnavailable() {
    waitText(listApp.getString(R.string.conversation_link_unavailable))
    tag("conversation").assertDoesNotExist()
}

private fun ArtifactMarkdownRootFixture.interceptCommands(
    handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
) {
    val previous = listApp.fixture.commandResponse
    listApp.fixture.commandResponse = { request -> handler(request, previous) }
}

private fun ArtifactMarkdownRootFixture.interceptPath(
    path: String,
    handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
) = interceptCommands { req, respond ->
    if (req.requestUrl?.encodedPath == path) handler(req, respond) else respond(req)
}

private fun ArtifactMarkdownRootFixture.denySummaryRef(whenFlag: AtomicBoolean? = null) =
    interceptPath("/api/artifact-references/artifacts2.md") { req, respond ->
        if (whenFlag?.get() != false) MockResponse().setResponseCode(403) else respond(req)
    }

private fun ArtifactMarkdownRootFixture.assertPredictiveBack(
    backDescription: String,
    target: SemanticsMatcher,
) {
    PredictiveBackGesture(compose).apply {
        assertSlides(desc(backDescription))
        compose.onNode(target, useUnmergedTree = true).assertExists()
        compose.onNode(target).assertDoesNotExist()
        commit()
    }
    waitExists(target and isFocused())
    compose.onNode(target).assertIsDisplayed()
}

private fun ArtifactMarkdownRootFixture.verifyLinkedOverlayRetires(
    path: String,
    response: () -> MockResponse,
    expectedText: String,
) {
    openSummaryDocument(markdown = "[Checklist](/artifacts/checklist1.md)")
    val trigger = AtomicBoolean()
    interceptPath(path) { req, respond -> if (trigger.get()) response() else respond(req) }
    openLink("Checklist")
    waitText("Check the release notes")
    trigger.set(true)
    compose.activityRule.scenario.apply {
        moveToState(Lifecycle.State.CREATED)
        moveToState(Lifecycle.State.RESUMED)
    }
    waitText(expectedText)
    text("Check the release notes").assertDoesNotExist()
}

private fun ArtifactMarkdownRootFixture.openSummaryDocument(
    images: InlineImageFixture = InlineImageFixture(listApp.fixture),
    markdown: String? = null,
    inline: Boolean = false,
    extraReply: ((ArtifactApiFixture) -> String)? = null,
): ArtifactApiFixture {
    val fixture =
        ArtifactApiFixture(listApp.fixture).apply {
            install()
            if (inline) installInlineHistory()
        }
    if (extraReply != null) listApp.fixture.historyReply += extraReply(fixture)
    if (!inline && markdown == null) images.install(earlier = false)
    val body =
        markdown
            ?: ("# Review\n\n![Launch measurement](/artifacts/${images.readyReference})\n\n" +
                "[![Release badge](/artifacts/${images.readyReference})](https://example.com/report)\n\n" +
                "![Comparison image](/artifacts/${images.earlierReference})\n\n![Relative diagram](assets/diagram.png)")
    interceptPath("/artifact-bytes/summary") { _, _ -> MockResponse().setBody(body) }
    awaitMarkdownSourceChat(fixture.sourceTitle)
    if (inline) text(fixture.sourceTitle).performClick()
    else {
        tag("workspace_search_entry").performClick()
        tag("search_type_Artifacts").performScrollTo().performClick()
    }
    clickAfter(fixture.summary.title)
    return fixture
}

private fun ArtifactMarkdownRootFixture.awaitMarkdownSourceChat(title: String) {
    val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
    val api = listApp.fixture
    val milestones = ConcurrentHashMap<String, Long>()
    val start = TimeSource.Monotonic.markNow()
    fun mark(stage: String) {
        milestones.putIfAbsent(stage, start.elapsedNow().inWholeMilliseconds)
    }
    val snapshot = api.snapshot
    api.snapshot = { snapshot().also { mark("snapshot prepared") } }
    val events = api.events
    api.events = { request ->
        events(request).also {
            if (request.requestUrl?.queryParameter("sinceSeqId") == null) mark("events prepared")
        }
    }
    listApp.responseGate.countDown()
    try {
        // Let the paused main looper publish the row before synchronizing the semantics tree.
        compose.waitUntil("Markdown source chat title", 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val list = session.uiState.value.ready?.chats?.uiState?.value
            if (list == null || list.threads.none { it.title == title }) return@waitUntil false
            mark("source row published")
            compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()
        }
    } catch (error: ComposeTimeoutException) {
        val list = session.uiState.value.ready?.chats?.uiState?.value
        throw AssertionError(
            "Markdown source chat title missing in Compose. " +
                "Completed stages (ms after gate): $milestones, " +
                "list=${list?.listPhase}, failure=${list?.listReadFailure}",
            error,
        )
    }
}
