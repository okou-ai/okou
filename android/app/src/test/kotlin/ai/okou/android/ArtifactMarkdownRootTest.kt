package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import android.content.ClipboardManager
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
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
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.TimeSource
import okhttp3.mockwebserver.MockResponse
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
        openDocument()
        val image = hasContentDescription("Launch measurement") and hasClickAction()
        compose.waitUntilExactlyOneExists(image, 10_000)
        compose.onNode(image).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 10_000)

        val back = PredictiveBackGesture(compose)
        back.assertSlides(compose.onNodeWithContentDescription("Back to artifact preview"))
        compose.onNode(image, useUnmergedTree = true).assertExists()
        compose.onNode(image).assertDoesNotExist()
        back.commit()
        compose.waitUntilExactlyOneExists(image and isFocused(), 10_000)
        compose.onNode(image).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun expandedImageDialogCollapsesBeforeBackReturnsToTheDocument() {
        openDocument()
        val image = hasContentDescription("Launch measurement") and hasClickAction()
        compose.waitUntilExactlyOneExists(image, 10_000)
        compose.onNode(image).performClick()
        val viewer = compose.onNodeWithTag("artifact_image_transform")
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 10_000)
        val viewport = compose.onNodeWithTag("artifact_preview_surface")
        val paneWidth = viewport.getUnclippedBoundsInRoot().width
        val expand = compose.onNodeWithContentDescription("Expand image viewer")
        expand.performClick()
        compose.onNodeWithContentDescription("Collapse image viewer").assertIsDisplayed()
        assertTrue(viewport.getUnclippedBoundsInRoot().width > paneWidth)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        expand.assertIsDisplayed()
        viewer.assertIsDisplayed()
        assertEquals(paneWidth, viewport.getUnclippedBoundsInRoot().width)
        val back = PredictiveBackGesture(compose)
        back.assertSlides(compose.onNodeWithContentDescription("Back to artifact preview"))
        back.commit()
        compose.waitUntilExactlyOneExists(image and isFocused(), 10_000)
    }

    @Test
    fun documentImagesPageInReadingOrderAndReturnToTheOpeningOccurrence() {
        openDocument()
        val badge = hasContentDescription("Release badge") and hasClickAction()
        compose.waitUntilExactlyOneExists(badge, 10_000)
        compose.onNode(badge).performClick()
        assertEquals(
            "https://example.com/report",
            shadowOf(compose.activity).nextStartedActivity.dataString,
        )
        val first = hasContentDescription("Launch measurement") and hasClickAction()
        compose.waitUntilExactlyOneExists(first, 10_000)
        compose.onNode(first).performClick()
        val transform = hasTestTag("artifact_image_transform")
        val original = transform and hasContentDescription("Launch measurement")
        compose.waitUntilExactlyOneExists(original, 10_000)
        val scope = compose.onNodeWithTag("artifact_preview_scope_title")
        scope.assertTextEquals("Document media")
        val actions =
            compose.onNode(original).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnIdle { assertTrue(actions.single { it.label == "Next image" }.action()) }
        compose.waitUntilExactlyOneExists(
            transform and hasContentDescription("Comparison image"),
            10_000,
        )
        scope.assertTextEquals("Document media")
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        compose.waitUntilExactlyOneExists(first and isFocused(), 10_000)
        scope.assertTextEquals("Artifacts")
        compose.onNode(first).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        compose.onNodeWithTag("artifact_catalog").assertIsDisplayed()
    }

    @Test
    fun losingDocumentAccessClosesItsImageVisitAndEvictsItsThumbnails() {
        val images = InlineImageFixture(app.fixture)
        openDocument(images)
        val first = hasContentDescription("Launch measurement") and hasClickAction()
        compose.waitUntilExactlyOneExists(first, 10_000)
        compose.onNode(first).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 10_000)

        val respond = app.fixture.commandResponse
        val documentDenied = AtomicBoolean(true)
        app.fixture.commandResponse = { request ->
            if (
                documentDenied.get() &&
                    request.requestUrl?.encodedPath == "/api/artifact-references/artifacts2.md"
            )
                MockResponse().setResponseCode(403)
            else respond(request)
        }
        resumeArtifactRoute()

        awaitText("You don’t have access to this artifact")
        compose.onNodeWithTag("artifact_image_transform").assertDoesNotExist()
        compose.onNodeWithContentDescription("Launch measurement").assertDoesNotExist()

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

        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        images.readyReferenceDenied = false
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            RuntimeEnvironment.setQualifiers("+xhdpi")
            compose.activityRule.scenario.recreate()
            compose.onNodeWithText(fixture.summary.title).performClick()
            val image = hasContentDescription("Launch measurement")
            compose.waitUntilExactlyOneExists(image and hasClickAction(), 10_000)
            compose.onNode(image and hasClickAction()).performClick()
            compose.waitUntilExactlyOneExists(
                image and hasTestTag("artifact_image_transform"),
                10_000,
            )
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun sourceChatDetourPreservesExpandedPreviewAndChatListSelectionExitsHub() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val previousEvents = app.fixture.events
        app.fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                jsonResponse(
                    """{"events":[${chatEventWire(title = fixture.sourceTitle)},${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23, thread = CHAT_IN_PROJECT, title = "Second chat")}],"hasMore":false}""",
                )
            } else {
                previousEvents(request)
            }
        }
        awaitSourceChat(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitSource()

        compose.onNodeWithContentDescription("Expand preview").performClick()
        compose.onNodeWithContentDescription("Collapse preview").assertIsDisplayed()

        compose.onNodeWithTag("artifact_source_conversation").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        compose.onNodeWithTag("chat_search").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()

        compose.waitUntilExactlyOneExists(hasContentDescription("Collapse preview"), 10_000)
        compose.onNodeWithContentDescription("Collapse preview").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to artifacts").performClick()

        compose.onNodeWithText(fixture.checklist.title).performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Expand preview"), 10_000)
        compose.onNodeWithContentDescription("Collapse preview").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to artifacts").performClick()

        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitSource()
        compose.onNodeWithTag("artifact_source_conversation").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        compose.onNodeWithText("Second chat").performClick()
        compose.onNodeWithTag("chat_search").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to artifact preview").assertDoesNotExist()
    }

    @Test
    fun secondArtifactLinkReplacesSingleOverlayAndReturnsToOpeningDocument() =
        withHardwareKeyboard {
            val secondUrl = app.fixture.server.url("/artifact-bytes/second")
            openDocument(markdown = "[Checklist](/artifacts/checklist1.md)")
            val respond = app.fixture.commandResponse
            app.fixture.commandResponse = { request ->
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
            awaitText("Checklist")
            compose.onNodeWithText("Checklist").performFirstLinkClick()
            awaitText("Second doc")
            compose.onNodeWithText("Second doc").performFirstLinkClick()
            awaitText("Second linked file body")
            // Back returns directly to the opening document rather than stepping through a deep
            // stack.
            compose.onNodeWithContentDescription("Back to artifact preview").performClick()
            assertLinkFocused("Checklist")
        }

    @Test
    fun unavailableSourceConversationReturnsToDocumentWithFeedback() {
        val fixture = openDocument(markdown = "# Release summary\n\nReady to publish.")
        awaitSource()
        app.fixture.historyThreadIds = emptySet()
        compose.onNodeWithTag("artifact_source_conversation").performClick()
        awaitText(app.getString(R.string.conversation_link_unavailable))
        awaitText("Ready to publish.")
        compose.onNodeWithTag("conversation").assertDoesNotExist()
        compose.onNodeWithTag("artifact_source_conversation").assertExists()
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        awaitText(fixture.summary.title)
    }

    @Test
    fun fullCodeFromDocumentSurvivesRecreationAndClosesOnAccessLoss() {
        val source = (1..16).joinToString("\n", postfix = "\n") { "val item$it = $it" }
        openDocument(markdown = "~~~kotlin\n$source~~~")
        awaitText("View full code")
        compose.onNodeWithText("View full code").performScrollTo().performClick()
        awaitText("Full code")
        compose.onNodeWithTag("conversation_full_code").assertIsDisplayed()

        compose.activityRule.scenario.recreate()
        awaitText("Full code")
        compose.onNodeWithTag("conversation_full_code").assertIsDisplayed()

        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifact-references/artifacts2.md")
                MockResponse().setResponseCode(403)
            else respond(request)
        }
        resumeArtifactRoute()
        awaitText("You don’t have access to this artifact")
        compose.onNodeWithTag("conversation_full_code").assertDoesNotExist()
    }

    @Test
    fun oversizedAncestorReplacementRetiresNestedDocument() {
        openDocument(markdown = "[Checklist](/artifacts/checklist1.md)")
        val respond = app.fixture.commandResponse
        val oversized = AtomicBoolean()
        app.fixture.commandResponse = { request ->
            if (oversized.get() && request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                MockResponse().setBody("a".repeat(256 * 1024 + 1))
            } else respond(request)
        }
        awaitText("Checklist")
        compose.onNodeWithText("Checklist").performFirstLinkClick()
        awaitText("Check the release notes")

        oversized.set(true)
        resumeArtifactRoute()
        awaitText(app.getString(MediaR.string.artifact_preview_unsupported))
        compose.onNodeWithText("Check the release notes").assertDoesNotExist()
    }

    @Test
    @Config(application = ChatListDraftApplication::class)
    fun draftAttachmentChatLinksReportUnavailableWithoutLeavingPendingReturn() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val draftUrl = app.fixture.server.url("/draft-bytes")
        val draftDocument =
            plainDraftDocument(
                    "",
                    listOf(
                        ChatAttachmentReference(
                            id = "draft-file-1",
                            filename = "draft.md",
                            contentType = "text/markdown",
                            size = 128,
                            url = draftUrl.toString(),
                        ),
                    ),
                )
                .toString()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-drafts/composer" ->
                    if (request.method == "GET") jsonResponse(draftDocument)
                    else MockResponse().setResponseCode(204)
                "/api/web/file-url" ->
                    jsonResponse(
                        """{"url":"$draftUrl","downloadUrl":"$draftUrl","previewImageUrl":null,"expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                    )
                "/draft-bytes" ->
                    MockResponse()
                        .setBody(
                            "[Open chat](/chats/$CHAT_PERSONAL)\n\n" +
                                "[Checklist](/artifacts/checklist1.md)",
                        )
                "/artifact-bytes/checklist" ->
                    MockResponse().setBody("[Overlay chat](/chats/$CHAT_PERSONAL)")
                else -> respond(request)
            }
        }
        awaitSourceChat(fixture.sourceTitle)
        compose.onNodeWithText("New chat").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("draft.md"), 10_000)
        compose.onNodeWithContentDescription("draft.md").performClick()
        awaitText("Open chat", partial = true)

        compose.onNodeWithText("Open chat", substring = true).performFirstLinkClick()
        awaitText(app.getString(R.string.conversation_link_unavailable))
        compose.onNodeWithTag("conversation").assertDoesNotExist()
        assertNull(ready.chatArtifacts.previewStore.documentReturn)

        compose.onNodeWithText("Checklist", substring = true).performFirstLinkClick()
        awaitText("Overlay chat", partial = true)
        compose
            .onNodeWithText(app.getString(R.string.conversation_link_unavailable))
            .assertDoesNotExist()
        compose.onNodeWithText("Overlay chat", substring = true).performFirstLinkClick()
        awaitText(app.getString(R.string.conversation_link_unavailable))
        compose.onNodeWithTag("conversation").assertDoesNotExist()
        assertNull(ready.chatArtifacts.previewStore.documentReturn)

        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        awaitText("Open chat", partial = true)
    }

    @Test
    fun hubDocumentChatDetourSurvivesActivityRecreation() = withHardwareKeyboard {
        openDocument(markdown = "[Original chat](/chats/$CHAT_PERSONAL#event-output)")
        awaitText("Original chat", partial = true)
        compose.onNodeWithText("Original chat", substring = true).performFirstLinkClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        awaitText("Native history", partial = true)

        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        awaitText("Native history", partial = true)
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        assertLinkFocused("Original chat")
    }

    @Test
    fun inlineDocumentChatDetourSurvivesActivityRecreation() = withHardwareKeyboard {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        fixture.installInlineHistory()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/summary")
                MockResponse().setBody("[Self chat](/chats/$CHAT_PERSONAL)")
            else respond(request)
        }
        awaitSourceChat(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitText("Self chat", partial = true)
        compose.onNodeWithText("Self chat", substring = true).performFirstLinkClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)

        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        assertLinkFocused("Self chat")
    }

    private fun awaitUnavailableImage() {
        compose.waitUntilExactlyOneExists(
            hasContentDescription("Launch measurement") and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Image unavailable",
                ),
            10_000,
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactMarkdownReaderRootTest : ArtifactMarkdownRootFixture() {
    @Test
    fun replacingOpeningDocumentRetiresLinkedOverlay() {
        openDocument(markdown = "[Checklist](/artifacts/checklist1.md)")
        val respond = app.fixture.commandResponse
        val replaced = AtomicBoolean()
        app.fixture.commandResponse = { request ->
            if (replaced.get() && request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                MockResponse().setBody("Updated summary body")
            } else respond(request)
        }
        awaitText("Checklist")
        compose.onNodeWithText("Checklist").performFirstLinkClick()
        awaitText("Check the release notes")

        replaced.set(true)
        resumeArtifactRoute()
        awaitText("Updated summary body")
        compose.onNodeWithText("Check the release notes").assertDoesNotExist()
    }

    @Test
    fun revokingOpeningDocumentRetiresLinkedOverlay() {
        openDocument(markdown = "[Checklist](/artifacts/checklist1.md)")
        val respond = app.fixture.commandResponse
        val revoked = AtomicBoolean()
        app.fixture.commandResponse = { request ->
            if (
                revoked.get() &&
                    request.requestUrl?.encodedPath == "/api/artifact-references/artifacts2.md"
            ) {
                MockResponse().setResponseCode(403)
            } else respond(request)
        }
        awaitText("Checklist")
        compose.onNodeWithText("Checklist").performFirstLinkClick()
        awaitText("Check the release notes")

        revoked.set(true)
        resumeArtifactRoute()
        awaitText("You don’t have access to this artifact")
        compose.onNodeWithText("Check the release notes").assertDoesNotExist()
    }

    @Test
    fun returningFromBeyondTheNeighborRestoresTheDiagramAndLastLine() {
        val fixture =
            openDocument(
                markdown =
                    "Introduction\n\n".repeat(18) +
                        "~~~mermaid\nflowchart TD\nA[Draft] --> B[Review]\nB --> C[Publish]\n~~~\n\n" +
                        "Document end",
            )
        awaitText("Show source")
        compose.onNodeWithText("Show source").performScrollTo().performClick()
        awaitText("Hide source")
        val end = compose.onNodeWithText("Document end")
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
        val original = end.assertIsDisplayed().getUnclippedBoundsInRoot()
        val pager = compose.onNodeWithTag("image_viewer_pager")
        end.performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(hasContentDescription(fixture.site.title), 10_000)
        pager.performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(hasContentDescription(fixture.slides.title), 10_000)
        pager.performTouchInput { swipeRight() }
        compose.waitUntilExactlyOneExists(hasContentDescription(fixture.site.title), 10_000)
        pager.performTouchInput { swipeRight() }
        compose.waitUntilExactlyOneExists(hasContentDescription(fixture.summary.title), 10_000)
        awaitText("Hide source")
        assertEquals(original, end.getUnclippedBoundsInRoot())
        assertEquals(bottom, range().value(), 0f)
    }

    @Test
    fun returnFromLinkedFileKeepsTheOpenerBelowLocalizedTimesInPlace() = withHardwareKeyboard {
        val localTimes =
            hasText("Timeline starts", substring = true) and hasText("2026", substring = true)
        val event = "<time datetime=\"2026-02-02T18:30:00Z\">then</time>"
        openDocument(
            markdown =
                "Introduction\n\n".repeat(18) +
                    "Timeline starts at $event and continues at $event. Last update at $event.\n\n" +
                    "[Checklist](/artifacts/checklist1.md)",
        )
        compose.waitUntilExactlyOneExists(localTimes, 10_000)
        val link = compose.onNodeWithText("Checklist")
        link.performScrollTo().assertIsDisplayed()
        val original = link.getUnclippedBoundsInRoot()
        link.performFirstLinkClick()
        awaitText("Check the release notes")
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        compose.waitUntilExactlyOneExists(localTimes, 10_000)
        assertEquals(original, link.getUnclippedBoundsInRoot())
    }

    @Test
    fun pagingBackKeepsTheLastLineBelowTableCodeAndExpandedDiagramInPlace() {
        val code = (1..16).joinToString("\n") { "val item$it = $it" }
        openDocument(
            markdown =
                "| Owner |\n|---|\n| Sam |\n\n" +
                    "~~~kotlin\n$code\n~~~\n\n" +
                    "~~~mermaid\nflowchart TD\nA[Draft] --> B[Review]\nB --> C[Publish]\n~~~\n\n" +
                    "Document end",
        )
        awaitText("Show source")
        compose.onNodeWithText("Show source").performScrollTo().performClick()
        awaitText("Hide source")
        val end = compose.onNodeWithText("Document end")
        end.performScrollTo().assertIsDisplayed()
        val original = end.getUnclippedBoundsInRoot()
        end.performTouchInput { swipeRight() }
        awaitText("Check the release notes")
        compose.onNodeWithText("Check the release notes").performTouchInput { swipeLeft() }
        awaitText("Hide source")
        assertEquals(original, end.getUnclippedBoundsInRoot())
    }

    @Test
    fun documentRendersSelectableBlocksWithMaterialHeadingsAndTableCopy() {
        openDocument(
            markdown =
                "# Review\n\n## Detail\n\n### Notes\n\n" +
                    "3. First\n\n    7. Nested\n\n4. Second\n\n" +
                    "> **Ready** for <em>review</em>\n\n---\n\n" +
                    "| Task | Owner |\n| --- | --- |\n| Proofread | Sam |\n\n" +
                    "A paragraph.\n\nAnother paragraph.\n\n<script>literal</script>",
        )
        awaitText("Proofread")
        for ((name, type) in
            listOf(
                "Review" to OkouTypography.titleLarge,
                "Detail" to OkouTypography.titleMedium,
                "Notes" to OkouTypography.titleMedium,
            )) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(name).performSemanticsAction(
                SemanticsActions.GetTextLayoutResult,
            ) {
                assertTrue(it(layouts))
            }
            val style = layouts.single().layoutInput.style
            assertEquals(type.fontSize, style.fontSize)
            assertEquals(type.letterSpacing, style.letterSpacing)
            assertEquals(FontWeight.Bold, style.fontWeight)
        }
        for (label in
            listOf(
                "3.",
                "First",
                "7.",
                "Nested",
                "4.",
                "Second",
                "Ready for review",
                "A paragraph.",
                "Another paragraph.",
            )) {
            compose.onNodeWithText(label).assertExists()
        }
        compose.onNodeWithTag("conversation_markdown_quote").assertExists()
        compose.onNodeWithTag("conversation_markdown_divider").assertExists()
        compose.onNodeWithText("<script>literal</script>", substring = true).assertExists()
        compose.onNodeWithText("| Task |", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Copy table").performScrollTo().performClick()
        assertClipboard("Task\tOwner\nProofread\tSam")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h850dp")
    fun fullCodeUsesTheDetailPaneAndRestoresSelectionScrollAndFocus() = withHardwareKeyboard {
        val source = (1..16).joinToString("\n", postfix = "\n") { "val item$it = $it" }
        openDocument(markdown = "Notes\n\n".repeat(14) + "~~~kotlin\n$source~~~")
        awaitText("Showing 12 / 16 lines")
        compose.onNodeWithContentDescription("Copy code").performScrollTo().performClick()
        assertClipboard(source)
        val open = compose.onNodeWithText("View full code")
        open.performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus) {
            assertTrue(it())
        }
        val origin = open.getUnclippedBoundsInRoot()
        open.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        awaitText("Full code")
        val viewer = compose.onNodeWithTag("conversation_full_code")
        val pane = viewer.getUnclippedBoundsInRoot()
        val selection = TextRange(0, 6)
        val full = compose.onNodeWithTag("conversation_code_source")
        full.performSemanticsAction(SemanticsActions.SetSelection) {
            assertTrue(it(selection.start, selection.end, false))
        }
        compose.onNodeWithContentDescription("Expand code viewer").performClick()
        assertTrue(viewer.getUnclippedBoundsInRoot().width > pane.width)
        compose.onNodeWithContentDescription("Collapse code viewer").performClick()
        assertEquals(pane, viewer.getUnclippedBoundsInRoot())
        assertEquals(
            selection,
            full.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(hasText("View full code") and isFocused(), 10_000)
        assertEquals(origin, open.getUnclippedBoundsInRoot())
    }

    @Test
    fun mermaidTogglesSourceAndReturnsFromTheZoomViewer() {
        openDocument(markdown = "~~~mermaid\nflowchart LR\nA[Draft] --> B[Review]\n~~~")
        val diagram = hasTestTag("conversation_mermaid_preview")
        compose.waitUntilExactlyOneExists(diagram, 10_000)
        compose.onNodeWithText("Show source").performClick()
        compose.onNodeWithText("flowchart LR", substring = true).assertExists()
        compose.onNodeWithText("Hide source").performClick()
        compose.onNodeWithText("flowchart LR", substring = true).assertDoesNotExist()
        compose.onNode(diagram).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 10_000)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(diagram and isFocused(), 10_000)
    }

    @Test
    fun predictiveBackFromAMermaidDiagramRestoresDiagramFocus() {
        openDocument(markdown = "~~~mermaid\nflowchart LR\nA[Draft] --> B[Review]\n~~~")
        val diagram = hasTestTag("conversation_mermaid_preview")
        compose.waitUntilExactlyOneExists(diagram, 10_000)
        compose.onNode(diagram).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 10_000)

        val back = PredictiveBackGesture(compose)
        back.assertSlides(compose.onNodeWithContentDescription("Back"))
        compose.onNode(diagram, useUnmergedTree = true).assertExists()
        compose.onNode(diagram).assertDoesNotExist()
        back.commit()
        compose.waitUntilExactlyOneExists(diagram and isFocused(), 10_000)
        compose.onNode(diagram).assertIsDisplayed()
    }

    @Test
    fun inlineLinksUseCustomTabsOrShowFailureAndNeverPromoteActions() {
        val url = "https://example.org/releases?version=2"
        openDocument(markdown = "[Read notes]($url)\n\n[Open browser](/browsers/$CHAT_PERSONAL)")
        awaitText("Read notes")
        compose.onNodeWithText(url, substring = true).assertDoesNotExist()
        val link = compose.onNodeWithText("Read notes")
        link.performFirstLinkClick()
        val intent = shadowOf(compose.activity).nextStartedActivity
        assertEquals(url, intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        val android = shadowOf(app)
        android.checkActivities(true)
        try {
            compose.onNodeWithText("Open browser").performFirstLinkClick()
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
        awaitText("Checklist")
        compose.onNodeWithText("Checklist").performFirstLinkClick()
        awaitText("Check the release notes")
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        assertLinkFocused("Checklist")
        compose.onNodeWithText("Original chat", substring = true).performFirstLinkClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        awaitText("Native history", partial = true)
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        assertLinkFocused("Original chat")
        compose.onNodeWithText("Hidden chat", substring = true).performFirstLinkClick()
        awaitText(app.getString(R.string.conversation_link_unavailable))
    }

    @Test
    fun multipleLinksRestoreTheActivatedLinkInTableAndParagraph() = withHardwareKeyboard {
        fun openLink(label: String, index: Int) =
            compose
                .onAllNodes(
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker) and
                        hasAnyAncestor(hasText(label, substring = true)),
                    useUnmergedTree = true,
                )[index]
                .apply {
                    performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                    assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                }

        openDocument(
            markdown =
                "| Files |\n| --- |\n" +
                    "| [Notes](https://example.org) and [Checklist](/artifacts/checklist1.md) |\n\n" +
                    "Notes\n\n".repeat(24) +
                    "[Chat](/chats/$CHAT_PERSONAL) or [same chat](/chats/$CHAT_PERSONAL)",
        )
        awaitText("Checklist", partial = true)
        val checklist = openLink("Checklist", 1)
        awaitText("Check the release notes")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        awaitText("Checklist", partial = true)
        checklist.assertIsFocused()

        val paragraph = compose.onNodeWithText("same chat", substring = true)
        paragraph.performScrollTo()
        val original = paragraph.getUnclippedBoundsInRoot()
        val chat = openLink("same chat", 1)
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        awaitText("same chat", partial = true)
        chat.assertIsFocused()
        assertEquals(original, paragraph.getUnclippedBoundsInRoot())
    }

    @Test
    fun overlayDocumentStaysTerminalWithoutNestedViewersOrChatNavigation() = withHardwareKeyboard {
        val longOverlayCode =
            (1..16).joinToString("\n", postfix = "\n") { "val overlayLine$it = $it" }
        openDocument(markdown = "[Checklist](/artifacts/checklist1.md)")
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/checklist") {
                MockResponse()
                    .setBody(
                        "~~~kotlin\n$longOverlayCode~~~\n\n" +
                            "~~~mermaid\nflowchart LR\nA --> B\n~~~\n\n" +
                            "[Overlay chat](/chats/$CHAT_PERSONAL)",
                    )
            } else respond(request)
        }
        awaitText("Checklist")
        compose.onNodeWithText("Checklist").performFirstLinkClick()
        awaitText("val overlayLine16 = 16", partial = true)
        compose.onNodeWithTag("artifact_source_conversation").assertDoesNotExist()
        compose.onNodeWithText("View full code").assertDoesNotExist()

        compose.waitUntilExactlyOneExists(hasTestTag("conversation_mermaid_preview"), 10_000)
        compose.onNodeWithTag("conversation_mermaid_preview").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("artifact_image_transform").assertDoesNotExist()
        compose.onNodeWithText("Show source").performScrollTo().performClick()
        compose.onNodeWithText("Hide source").assertExists()

        compose
            .onNodeWithText("Overlay chat", substring = true)
            .performScrollTo()
            .performFirstLinkClick()
        awaitText(app.getString(R.string.conversation_link_unavailable))
        compose.onNodeWithTag("conversation").assertDoesNotExist()
        assertNull(artifactModel.previewStore.documentReturn)

        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        assertLinkFocused("Checklist")
    }

    @Test
    fun returningFromChatPreservesExpandedSourceAndScrollAtDocumentEnd() = withHardwareKeyboard {
        openDocument(
            markdown =
                "Introduction\n\n".repeat(12) +
                    "~~~mermaid\nflowchart TD\nA[Draft] --> B[Review]\nB --> C[Publish]\n~~~\n\n" +
                    "[Discussion](/chats/$CHAT_PERSONAL)",
        )
        awaitText("Show source")
        compose.onNodeWithText("Show source").performScrollTo().performClick()
        compose.onNodeWithText("Hide source").assertExists()
        val link = compose.onNodeWithText("Discussion", substring = true)
        link.performScrollTo().assertIsDisplayed()
        val original = link.getUnclippedBoundsInRoot()
        link.performFirstLinkClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        awaitText("Discussion", partial = true)
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_mermaid_preview"), 10_000)
        assertEquals(original, link.getUnclippedBoundsInRoot())
        compose.onNodeWithText("Hide source").assertExists()
        compose.onNodeWithText("flowchart TD", substring = true).assertExists()
    }

    @Test
    fun messageCardOpensRichDocumentAndAccessLossRetiresItsDiagram() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        fixture.installInlineHistory()
        val respond = app.fixture.commandResponse
        val denied = AtomicBoolean()
        app.fixture.commandResponse = { request ->
            when {
                denied.get() &&
                    request.requestUrl?.encodedPath == "/api/artifact-references/artifacts2.md" ->
                    MockResponse().setResponseCode(403)
                request.requestUrl?.encodedPath == "/artifact-bytes/summary" ->
                    MockResponse().setBody("~~~mermaid\nflowchart LR\nA --> B\n~~~")
                else -> respond(request)
            }
        }
        awaitSourceChat(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_mermaid_preview"), 10_000)
        compose.onNodeWithTag("conversation_mermaid_preview").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 10_000)
        denied.set(true)
        resumeArtifactRoute()
        awaitText("You don’t have access to this artifact")
        compose.onNodeWithTag("artifact_image_transform").assertDoesNotExist()
        compose.onNodeWithTag("conversation_mermaid_preview").assertDoesNotExist()
    }

    @Test
    fun overflowingBlocksContainMidDragsAndHandOffEdgesToThePager() {
        openDocument(
            markdown =
                "Swipe here\n\n" +
                    "| Name | Owner | Status | Region | Date | Notes |\n|---|---|---|---|---|---|\n" +
                    "| Proposal | Product | Reviewing | North | Friday | Needs review |\n\n" +
                    "~~~kotlin\nval title = \"${"Long title ".repeat(20)}\"\n~~~",
        )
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
            assertTrue(range().maxValue() > 0f)

            // Inward drag scrolls the block and stays on the document.
            scroll.performTouchInput { swipeLeft() }
            compose.waitForIdle()
            compose.onNodeWithText("Swipe here").assertIsDisplayed()
            assertTrue(range().value() > 0f)

            // Dragging/flinging across the far edge in one gesture stays on the document.
            val nearEndDelta = (range().maxValue() - 20f) - range().value()
            scroll.performSemanticsAction(SemanticsActions.ScrollBy) {
                assertTrue(it(nearEndDelta, 0f))
            }
            compose.waitForIdle()
            scroll.performTouchInput { swipeLeft(durationMillis = 120) }
            compose.waitForIdle()
            compose.onNodeWithText("Swipe here").assertIsDisplayed()
            assertEquals(range().maxValue(), range().value(), 1f)

            // Dragging/flinging across the start edge in one gesture stays on the document.
            val nearStartDelta = 20f - range().value()
            scroll.performSemanticsAction(SemanticsActions.ScrollBy) {
                assertTrue(it(nearStartDelta, 0f))
            }
            compose.waitForIdle()
            scroll.performTouchInput { swipeRight(durationMillis = 120) }
            compose.waitForIdle()
            compose.onNodeWithText("Swipe here").assertIsDisplayed()
            assertEquals(0f, range().value(), 1f)

            // A fresh swipe started at the left edge hands off to the previous artifact page.
            scroll.performTouchInput { swipeRight() }
            awaitText("Check the release notes")

            // Return to the Markdown document for the next block check.
            compose.onNodeWithTag("image_viewer_pager").performTouchInput { swipeLeft() }
            awaitText("Swipe here")
        }
        compose.onNodeWithText("Swipe here").performTouchInput { swipeRight() }
        awaitText("Check the release notes")
    }

    @Test
    fun missingEventReturnsToTheDocumentWithFeedback() = withHardwareKeyboard {
        openDocument(markdown = "[Missing event](/chats/$CHAT_PERSONAL#event-missing)")
        awaitText("Missing event", partial = true)
        compose.onNodeWithText("Missing event", substring = true).performFirstLinkClick()
        awaitText(app.getString(R.string.conversation_link_unavailable))
        assertLinkFocused("Missing event")
        compose.onNodeWithTag("conversation").assertDoesNotExist()
    }

    @Test
    fun missingRunReturnsToTheMessageCardDocumentWithFeedback() = withHardwareKeyboard {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        fixture.installInlineHistory()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/summary")
                MockResponse().setBody("[Missing run](/chats/$CHAT_PERSONAL#run-missing)")
            else respond(request)
        }
        awaitSourceChat(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitText("Missing run", partial = true)
        compose.onNodeWithText("Missing run", substring = true).performFirstLinkClick()
        awaitText(app.getString(R.string.conversation_link_unavailable))
        assertLinkFocused("Missing run")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        compose
            .onNodeWithText(app.getString(R.string.conversation_link_unavailable))
            .assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun missingRunFromCatalogReturnsToSameChatDocumentWithFeedback() = withHardwareKeyboard {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/summary")
                MockResponse().setBody("[Missing run](/chats/$CHAT_PERSONAL#run-missing)")
            else respond(request)
        }
        awaitSourceChat(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitText("Missing run", partial = true)
        compose.onNodeWithText("Missing run", substring = true).performFirstLinkClick()
        awaitText(app.getString(R.string.conversation_link_unavailable))
        compose
            .onNodeWithText(app.getString(R.string.chat_search_message_unavailable))
            .assertDoesNotExist()
        assertLinkFocused("Missing run")
        compose.onNodeWithTag("conversation").assertDoesNotExist()
    }

    @Test
    fun inlineDocumentReturnSurvivesOpeningAnotherArtifactInLinkedChat() = withHardwareKeyboard {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        fixture.installInlineHistory()
        app.fixture.historyReply += "\n\n[${fixture.checklist.title}](/artifacts/checklist1.md)"
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/summary")
                MockResponse().setBody("[Self chat](/chats/$CHAT_PERSONAL)")
            else respond(request)
        }
        awaitSourceChat(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitText("Self chat", partial = true)
        compose.onNodeWithText("Self chat", substring = true).performFirstLinkClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        awaitText(fixture.checklist.title)
        compose.onNodeWithText(fixture.checklist.title).performClick()
        awaitText("Check the release notes")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        assertLinkFocused("Self chat")
    }

    private fun assertClipboard(expected: String) {
        val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected
            }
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
    ): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        if (markdown == null) images.install(earlier = false)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                MockResponse()
                    .setBody(
                        markdown
                            ?: """# Review

                        |![Launch measurement](/artifacts/${images.readyReference})
                        |
                        |[![Release badge](/artifacts/${images.readyReference})](https://example.com/report)
                        |
                        |![Comparison image](/artifacts/${images.earlierReference})
                        |
                        |![Relative diagram](assets/diagram.png)
                    """
                                .trimMargin(),
                    )
            } else respond(request)
        }
        awaitSourceChat(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        return fixture
    }

    protected fun awaitSourceChat(title: String) {
        val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
        val api = app.fixture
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
                if (request.requestUrl?.queryParameter("sinceSeqId") == null)
                    mark("events prepared")
            }
        }

        app.responseGate.countDown()
        try {
            // Let the paused main looper publish the row before synchronizing the semantics tree.
            waitUntilMainIdle("Markdown source chat title", 10_000) {
                val list = session.uiState.value.ready?.chats?.uiState?.value
                if (list == null || list.threads.none { it.title == title })
                    return@waitUntilMainIdle false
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
}
