package ai.okou.android

import ai.okou.android.api.generated.BuiltinTemplates
import ai.okou.android.api.generated.BuiltinTemplatesPresentationsItemSupportedFormatsItem as PresentationFormat
import ai.okou.android.chat.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerTemplateRootTest : ChatComposerRootTestFixture() {

    private val sheet = hasTestTag("connector-sheet")
    private val draftPath = "/api/chat-threads/$CHAT_PERSONAL/draft"
    private val custom =
        """{"type":"template","titleSnapshot":"周报","template":{
        "type":"custom","selection":{"userTemplateId":"${ComposerTemplateFixture.CustomId}"}}}"""

    private fun draftDocument(parts: String) =
        parseJsonObject(
            """{"draftUserMessage":{"version":1,"parts":[$parts]},"draftAttachments":null}""",
        )

    private fun start(parts: String? = null): ComposerApiFixture {
        val app = compose.activity.application as ComposerRootApplication
        app.sendGate.countDown()
        ComposerTemplateFixture.install(app.fixture)
        if (parts != null) app.fixture.drafts[draftPath] = draftDocument(parts)
        openPersonalChat()
        return app.fixture
    }

    private fun openTemplates() {
        tag("chat-options-button").performClick()
        waitExists(hasText("Templates") and isEnabled())
        text("Templates").scrollAndClick()
    }

    private fun templates() {
        openTemplates()
        waitExists(hasText("周报") and isEnabled())
    }

    private fun send(fixture: ComposerApiFixture, expected: String) {
        assertTrue(fixture.inputs.isEmpty())
        sendButton().assertEnabledAndClick()
        awaitConversation { fixture.inputs.isNotEmpty() }
        val expectedValue = Json.parseToJsonElement("""{"version":1,"parts":[$expected]}""")
        assertEquals(expectedValue, fixture.inputs.values.single().getValue("userMessage"))
    }

    private fun ComposerApiFixture.offerFormats(vararg formats: PresentationFormat) {
        val builtins = Json.decodeFromString<BuiltinTemplates>(ComposerTemplateFixture.Builtins)
        val deck = builtins.presentations.single().copy(supportedFormats = formats.toList())
        val catalog = Json.encodeToString(builtins.copy(presentations = listOf(deck)))
        chats.interceptCommandPath("/api/builtin-templates", "GET") { catalog.toJsonResponse() }
    }

    private fun selectPptx() {
        waitExists(hasTestTag("message_input") and isEnabled())
        openTemplates()
        awaitMatch(hasText("Weekly Review") and isEnabled()).performClick()
        awaitMatch(hasText("HTML") and isEnabled()).assertIsSelected()
        text("PPTX").assertEnabledAndClick()
        text("PPTX").assertIsSelected()
    }

    private fun insertAndSendDeck(fixture: ComposerApiFixture, format: String, theme: String) {
        text("Insert template").clickAndExpect { waitGone(sheet) }
        send(
            fixture,
            """{"type":"template","titleSnapshot":"Weekly Review","template":{
            "type":"presentation","selection":{"templateId":"deck:review",
            "previewUrl":"https://example.org/deck","outputFormat":"$format",
            "colorSystemId":"color-system:$theme"}}}""",
        )
    }

    @Test
    fun omittedFormatsStillAllowPptx() {
        val fixture = start()
        selectPptx()
        insertAndSendDeck(fixture, "pptx", "ink")
    }

    @Test
    fun restoredPptxRequestUsesHtmlWhenTheSameTemplateNowOnlySupportsHtml() {
        val fixture = start()
        fixture.offerFormats(PresentationFormat.HTML, PresentationFormat.PPTX)
        selectPptx()
        text("Warm Sand").scrollAndClick()

        fixture.offerFormats(PresentationFormat.HTML)
        recreate()

        awaitMatch(hasText("HTML") and isNotEnabled()).assertIsSelected()
        text("PPTX").assertIsNotEnabled().assertIsNotSelected()
        text("Warm Sand").assertIsSelected()
        insertAndSendDeck(fixture, "html", "warm-sand")
    }

    @Test
    fun imageCatalogRestoresTheSamePosterAfterRecreation() {
        val fixture = start()
        val builtins = Json.decodeFromString<BuiltinTemplates>(ComposerTemplateFixture.Builtins)
        val posters =
            (1..24).map {
                builtins.posters
                    .single()
                    .copy(title = "Poster $it", illustrationStyleId = "style:$it")
            }
        val catalog = Json.encodeToString(builtins.copy(posters = posters))
        fixture.chats.interceptCommandPath("/api/builtin-templates", "GET") {
            catalog.toJsonResponse()
        }
        waitExists(hasTestTag("message_input") and isEnabled())
        templates()
        awaitConversation { checkNotNull(editor).templatesComplete }
        node(hasScrollToIndexAction() and hasAnyAncestor(sheet)).performScrollToIndex(12)
        val row = text("Poster 9").displayedBounds()
        recreate()
        awaitConversation { checkNotNull(editor).templatesComplete }
        assertEquals(row, awaitMatch(hasText("Poster 9") and isEnabled()).displayedBounds())
    }

    @Test
    fun dismissFromAnEmptyCapsuleKeepsTheEditorUnfocusedAndFolded() {
        val fixture = start()
        waitExists(hasTestTag("message_input") and isEnabled())
        input().assertIsNotFocused()
        val card = tag("chat_input_card")
        val folded = card.displayedBounds()
        templates()
        dismissByDragHandle()
        waitGone(sheet)
        input().assertIsNotFocused()
        assertEquals(folded, card.displayedBounds())
        assertTrue(fixture.inputs.isEmpty())
    }

    @Test
    fun returningFromTemplatesAndReopeningStartsAtUsableAddActions() {
        val fixture = start()
        waitExists(hasTestTag("message_input") and isEnabled())
        templates()
        pressDialogBack()
        val templatesRow = hasText("Templates") and hasClickAction() and hasAnyAncestor(sheet)
        waitExists(templatesRow)
        dismissByDragHandle()
        waitGone(sheet)

        tag("chat-options-button").performTouchInput { click() }
        awaitMatch(templatesRow and isEnabled()).scrollAndAssertDisplayed()
        text("周报").assertDoesNotExist()
        text("Add to chat").assertIsDisplayed()
        pressDialogBack()
        waitGone(sheet)
        input().assertIsNotFocused()
        assertTrue(fixture.inputs.isEmpty())
    }

    @Test
    fun workspaceTemplateAloneSendsOnlyTheBoundIdAndTitle() {
        val fixture = start()
        waitExists(hasTestTag("message_input") and isEnabled())
        templates()
        text("周报").clickAndExpect { waitGone(sheet) }
        send(fixture, custom)
    }
}
