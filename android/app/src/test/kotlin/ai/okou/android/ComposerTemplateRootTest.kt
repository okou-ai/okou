package ai.okou.android

import ai.okou.android.chat.ComposerTarget
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerTemplateRootTest : ChatComposerRootTestFixture() {
    private val sheet = hasTestTag("connector-sheet")
    private val custom =
        """{"type":"template","titleSnapshot":"周报","template":{
        "type":"custom","selection":{"userTemplateId":"${ComposerTemplateFixture.CustomId}"}}}"""

    private fun start(parts: String? = null): ComposerApiFixture {
        val app = compose.activity.application as ComposerRootApplication
        app.sendGate.countDown()
        ComposerTemplateFixture.install(app.fixture)
        if (parts != null) {
            app.fixture.drafts["/api/chat-threads/$CHAT_PERSONAL/draft"] =
                Json.parseToJsonElement(
                        """{"draftUserMessage":{"version":1,"parts":[$parts]},"draftAttachments":null}""",
                    )
                    .jsonObject
        }
        openPersonalChat()
        return app.fixture
    }

    private fun openTemplates() {
        tag("chat-options-button").performClick()
        waitExists(hasText("Templates") and isEnabled())
        text("Templates").performScrollTo().performClick()
    }

    private fun templates() {
        openTemplates()
        waitExists(hasText("周报") and isEnabled())
    }

    private fun send(fixture: ComposerApiFixture, expected: String) {
        assertTrue(fixture.inputs.isEmpty())
        sendButton().assertIsEnabled().performClick()
        awaitConversation { fixture.inputs.isNotEmpty() }
        assertEquals(
            Json.parseToJsonElement("""{"version":1,"parts":[$expected]}"""),
            fixture.inputs.values.single().getValue("userMessage"),
        )
    }

    @Test
    fun lateWorkspaceResultsShowAtTheTopAndRestoreTheScrolledRowAfterRecreation() {
        val fixture = start()
        val first = LatchGate()
        val reload = LatchGate()
        val workspace =
            (1..24).joinToString(prefix = "[", postfix = "]") { index ->
                ComposerTemplateFixture.Workspace.removeSurrounding("[", "]")
                    .replace("周报", "Report $index")
                    .replace(
                        ComposerTemplateFixture.CustomId,
                        "94275ba7-29a4-41c4-8248-${100000000000L + index}",
                    )
            }
        releaseLatches(first.release, reload.release) {
            fixture.chats.interceptCommandPath("/api/user-templates", "GET") {
                first.hold()
                jsonResponse(workspace)
            }
            waitExists(hasTestTag("message_input") and isEnabled())
            openTemplates()
            awaitMatch(hasText("Weekly Review") and isEnabled()).assertIsDisplayed()
            first.release.countDown()
            awaitMatch(hasText("Report 1") and isEnabled()).assertIsDisplayed()
            node(hasScrollToIndexAction() and hasAnyAncestor(sheet)).performScrollToIndex(12)
            val row = text("Report 13").assertIsDisplayed().displayedBounds()

            fixture.chats.interceptCommandPath("/api/user-templates", "GET") {
                reload.hold()
                jsonResponse(workspace)
            }
            recreate()
            awaitMatch(hasText("Watercolor") and isEnabled()).assertIsDisplayed()
            reload.release.countDown()
            val restored = awaitMatch(hasText("Report 13") and isEnabled())
            assertEquals(row, restored.assertIsDisplayed().displayedBounds())
            assertTrue(fixture.inputs.isEmpty())
        }
    }

    @Test
    fun dismissFromAnEmptyCapsuleKeepsTheEditorUnfocusedAndFolded() {
        val fixture = start()
        waitExists(hasTestTag("message_input") and isEnabled())
        input().assertIsNotFocused()
        val card = tag("chat_input_card")
        val folded = card.displayedBounds()
        templates()
        dismissSheet()
        waitGone(sheet)
        input().assertIsNotFocused()
        assertEquals(folded, card.displayedBounds())
        assertTrue(fixture.inputs.isEmpty())
    }

    @Test
    fun recreatedPickerRestoresSelectionOnCancelAndReplacesItOnInsert() {
        val fixture = start()
        waitExists(hasTestTag("message_input") and isEnabled())
        input().performClick().performTextInput("Use this!")
        val plain = input().textLayoutResult().layoutInput.style
        assertEquals(16.sp, plain.fontSize)
        assertEquals(24.sp, plain.lineHeight)
        input().performTextInputSelection(TextRange(4, 8))
        templates()
        val search = tag("composer-template-search")
        search.performClick().performTextInput("weekly")
        waitGone(hasText("周报"))
        waitExists(hasText("Weekly Review"))
        text("Weekly Review").performClick()
        text("PPTX").performScrollTo().performClick()
        recreate()
        waitExists(hasText("Insert template") and isEnabled())
        node(hasContentDescription("Back") and hasAnyAncestor(sheet)).performClick()
        search.assertTextContains("weekly")
        text("Weekly Review").assertIsDisplayed()
        text("周报").assertDoesNotExist()
        dismissSheet()
        waitGone(sheet)
        input().assertIsFocused().assertTextContains("Use this!")
        assertEquals(
            TextRange(4, 8),
            input().fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        assertTrue(fixture.inputs.isEmpty())

        templates()
        waitExists(hasText("Weekly Review"))
        text("Weekly Review").performClick()
        text("HTML").assertIsSelected()
        text("PPTX").performScrollTo().performClick()
        text("Warm Sand").performScrollTo().performClick()
        recreate()
        waitExists(hasText("Insert template") and isEnabled())
        text("PPTX").assertIsSelected()
        text("Warm Sand").assertIsSelected()
        text("Insert template").performClick()
        waitGone(sheet)
        input().assertIsFocused()
        assertEquals(
            "Use Weekly Review!",
            input().fetchSemanticsNode().config[SemanticsProperties.InputText].text,
        )
        val edited = input().textLayoutResult().layoutInput
        assertTrue(edited.text.text.contains("Template"))
        assertEquals(plain.fontSize, edited.style.fontSize)
        assertEquals(plain.lineHeight, edited.style.lineHeight)
        send(
            fixture,
            """
            {"type":"text","text":"Use "},
            {"type":"template","titleSnapshot":"Weekly Review","template":{
              "type":"presentation","selection":{"templateId":"deck:review","outputFormat":"pptx",
              "colorSystemId":"color-system:warm-sand","previewUrl":"https://example.org/deck"}}},
            {"type":"text","text":"!"}
        """,
        )
    }

    @Test
    fun workspaceTemplateAloneSendsOnlyTheBoundIdAndTitle() {
        val fixture = start()
        waitExists(hasTestTag("message_input") and isEnabled())
        templates()
        text("周报").performClick()
        waitGone(sheet)
        send(fixture, custom)
    }

    @Test
    fun pickerEditsTheFocusedGapAndQuoteNoteWithoutChangingOtherBlocks() {
        val fixture =
            start(
                """
            {"type":"feedback","quote":"A","note":[{"type":"text","text":"Note"}]},
            {"type":"text","text":"LR"},
            {"type":"feedback","quote":"B","note":[{"type":"text","text":"Keep"}]}
        """,
            )
        val target = ComposerTarget(threadId = CHAT_PERSONAL)
        fun draft() = checkNotNull(editor).uiState.value.draft(target)
        awaitConversation { draft()?.feedbackBlocks?.size == 2 }
        val original = checkNotNull(draft())
        val gap = tag("composer_gap_${original.textGaps[1].id}")
        val note = tag("composer_quote_note_${original.feedbackBlocks.first().id}")
        gap.performClick().performTextInputSelection(TextRange(1))
        templates()
        text("周报").performClick()
        waitGone(sheet)
        gap.assertIsFocused()
        note.performClick().performTextInputSelection(TextRange(0, 4))
        templates()
        text("周报").performClick()
        waitGone(sheet)
        note.assertIsFocused()
        send(
            fixture,
            """
            {"type":"feedback","quote":"A","note":[$custom]},
            {"type":"text","text":"L"},$custom,{"type":"text","text":"R"},
            {"type":"feedback","quote":"B","note":[{"type":"text","text":"Keep"}]}
        """,
        )
    }
}
