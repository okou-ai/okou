package ai.okou.android

import ai.okou.android.api.generated.BuiltinTemplates
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ComposerInlineContent
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.messageParts
import androidx.compose.ui.semantics.SemanticsActions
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
    private val target = ComposerTarget(threadId = CHAT_PERSONAL)
    private val draftPath = "/api/chat-threads/$CHAT_PERSONAL/draft"
    private val insertFailed = "Couldn’t insert here. Choose a new position in the draft."
    private val custom =
        """{"type":"template","titleSnapshot":"周报","template":{
        "type":"custom","selection":{"userTemplateId":"${ComposerTemplateFixture.CustomId}"}}}"""

    private fun draftDocument(parts: String) =
        Json.parseToJsonElement(
                """{"draftUserMessage":{"version":1,"parts":[$parts]},"draftAttachments":null}""",
            )
            .jsonObject

    private fun start(parts: String? = null): ComposerApiFixture {
        val app = compose.activity.application as ComposerRootApplication
        app.sendGate.countDown()
        ComposerTemplateFixture.install(app.fixture)
        if (parts != null) app.fixture.drafts[draftPath] = draftDocument(parts)
        openPersonalChat()
        return app.fixture
    }

    private fun awaitPart(part: String) {
        val expected = listOf(Json.parseToJsonElement(part))
        awaitConversation {
            checkNotNull(editor).uiState.value.draft(target)?.messageParts() == expected
        }
    }

    private fun replaceDraft(fixture: ComposerApiFixture, part: String) {
        fixture.drafts[draftPath] = draftDocument(part)
        val app = compose.activity.application as ComposerRootApplication
        (app.realtimeService as TestRealtimeService).invalidate(
            ChatChanges(draftTargets = setOf(CHAT_PERSONAL)),
        )
        awaitPart(part)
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

    private fun openDecks(fixture: ComposerApiFixture): String {
        val builtins = Json.decodeFromString<BuiltinTemplates>(ComposerTemplateFixture.Builtins)
        val decks =
            (1..24).map {
                builtins.presentations.single().copy(templateId = "deck:$it", title = "Deck $it")
            }
        val catalog = Json.encodeToString(builtins.copy(presentations = decks))
        fixture.chats.interceptCommandPath("/api/builtin-templates", "GET") {
            jsonResponse(catalog)
        }
        waitExists(hasTestTag("message_input") and isEnabled())
        templates()
        awaitMatch(hasText("Deck 1") and isEnabled()).assertIsDisplayed()
        return catalog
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
    fun backFromRecreatedSettingsRestoresTheFirstVisibleDeckAfterReload() {
        val fixture = start()
        val catalog = openDecks(fixture)
        node(hasScrollToIndexAction() and hasAnyAncestor(sheet)).performScrollToIndex(12)
        val first = text("Deck 12").assertIsDisplayed().displayedBounds()
        text("Deck 13").performClick()
        text("PPTX").performScrollTo().performClick()
        val reload = LatchGate()
        releaseLatches(reload.release) {
            fixture.chats.interceptCommandPath("/api/builtin-templates", "GET") {
                reload.hold()
                jsonResponse(catalog)
            }
            recreate()
            awaitMatch(hasText("Insert template")).assertIsNotEnabled()
            node(hasContentDescription("Back") and hasAnyAncestor(sheet)).performClick()
            awaitMatch(hasText("周报") and isEnabled()).assertIsDisplayed()
            reload.release.countDown()
            val restored = awaitMatch(hasText("Deck 12") and isEnabled())
            assertEquals(first, restored.assertIsDisplayed().displayedBounds())
            text("Deck 13").assertIsDisplayed()
            assertTrue(fixture.inputs.isEmpty())
        }
    }

    @Test
    fun aRestoredFirstDeckStaysInPlaceWhenWorkspaceRowsArriveAboveIt() {
        val fixture = start()
        openDecks(fixture)
        node(hasScrollToIndexAction() and hasAnyAncestor(sheet)).performScrollToIndex(1)
        val first = text("Deck 1").assertIsDisplayed().displayedBounds()
        val reload = LatchGate()
        releaseLatches(reload.release) {
            fixture.chats.interceptCommandPath("/api/user-templates", "GET") {
                reload.hold()
                jsonResponse(ComposerTemplateFixture.Workspace)
            }
            recreate()
            awaitMatch(hasText("Deck 1") and isEnabled()).assertIsDisplayed()
            awaitConversation { reload.started.count == 0L }
            reload.release.countDown()
            awaitConversation { checkNotNull(editor).templates?.state?.complete == true }
            assertEquals(first, text("Deck 1").assertIsDisplayed().displayedBounds())
            text("周报").assertIsNotDisplayed()
        }
    }

    @Test
    fun accessibilityScrollDuringReloadTakesPrecedenceOverTheSavedPosition() {
        val fixture = start()
        openDecks(fixture)
        val list = hasScrollToIndexAction() and hasAnyAncestor(sheet)
        node(list).performScrollToIndex(8)
        val saved = text("Deck 8").displayedBounds()
        val reload = LatchGate()
        releaseLatches(reload.release) {
            fixture.chats.interceptCommandPath("/api/user-templates", "GET") {
                reload.hold()
                jsonResponse(ComposerTemplateFixture.Workspace)
            }
            recreate()
            val restored = awaitMatch(hasText("Deck 8") and isEnabled())
            awaitConversation { reload.started.count == 0L }
            assertEquals(saved, restored.displayedBounds())
            val next = text("Deck 9")
            val before = next.displayedBounds()
            val distance = next.fetchSemanticsNode().boundsInRoot.height / 2f
            node(list).performSemanticsAction(SemanticsActions.ScrollBy) {
                assertTrue(it(0f, distance))
            }
            val moved = next.displayedBounds()
            assertTrue(moved.top < before.top)
            reload.release.countDown()
            awaitConversation { checkNotNull(editor).templates?.state?.complete == true }
            assertEquals(moved, next.displayedBounds())
            assertTrue(fixture.inputs.isEmpty())
        }
    }

    @Test
    fun searchWaitsForTheImageSwitchWhileOrdinaryTemplatesAreSelectable() {
        val fixture = start()
        val categories = LatchGate()
        releaseLatches(categories.release) {
            fixture.chats.interceptCommandPath("/api/feature-switches/enabled", "GET") {
                categories.hold()
                jsonResponse("""{"enabled":[]}""")
            }
            waitExists(hasTestTag("message_input") and isEnabled())
            templates()
            awaitMatch(hasText("Weekly Review") and isEnabled()).performClick()
            text("Insert template").assertIsEnabled()
            node(hasContentDescription("Back") and hasAnyAncestor(sheet)).performClick()
            tag("composer-template-search").performClick().performTextInput("Poster")
            waitGone(hasText("Weekly Review"))
            awaitConversation { categories.started.count == 0L }
            node(hasText("Poster") and hasAnyAncestor(hasScrollToIndexAction()))
                .assertDoesNotExist()
            text("No matching templates").assertDoesNotExist()
            categories.release.countDown()
            awaitMatch(hasText("No matching templates")).assertIsDisplayed()
            assertTrue(fixture.inputs.isEmpty())
        }
    }

    @Test
    fun imageSwitchArrivingLastRestoresTheSamePosterAfterRecreation() {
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
            jsonResponse(catalog)
        }
        val path = "/api/feature-switches/enabled"
        val enabled = """{"enabled":["composerImageCategories"]}"""
        fixture.chats.interceptCommandPath(path, "GET") { jsonResponse(enabled) }
        waitExists(hasTestTag("message_input") and isEnabled())
        templates()
        awaitConversation { checkNotNull(editor).templates?.state?.complete == true }
        node(hasScrollToIndexAction() and hasAnyAncestor(sheet)).performScrollToIndex(12)
        val row = text("Poster 9").displayedBounds()
        val reload = LatchGate()
        releaseLatches(reload.release) {
            fixture.chats.interceptCommandPath(path, "GET") {
                reload.hold()
                jsonResponse(enabled)
            }
            recreate()
            awaitConversation { reload.started.count == 0L }
            awaitConversation { checkNotNull(editor).templates?.state?.workspace?.loading == false }
            awaitMatch(hasText("Watercolor") and isEnabled()).assertIsDisplayed()
            text("Poster 9").assertDoesNotExist()
            reload.release.countDown()
            val restored = awaitMatch(hasText("Poster 9") and isEnabled())
            assertEquals(row, restored.displayedBounds())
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
        dismissByDragHandle()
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
        dismissByDragHandle()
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
    fun sameTitleRemoteReplacementKeepsThePickerAndSettingsUntilDismissal() {
        val fixture = start(custom)
        awaitPart(custom)
        input().performClick().performTextInputSelection(TextRange(0, 2))
        openTemplates()
        val search = tag("composer-template-search")
        waitTag("composer-template-search")
        search.performClick().performTextInput("weekly")
        awaitMatch(hasText("Weekly Review") and isEnabled()).performClick()
        text("PPTX").performScrollTo().performClick()
        text("Warm Sand").performScrollTo().performClick()
        val replacement =
            custom.replace(ComposerTemplateFixture.CustomId, "94275ba7-29a4-41c4-8248-b623171b1302")
        replaceDraft(fixture, replacement)
        text("Insert template").performClick()
        awaitMatch(hasText(insertFailed)).assertIsDisplayed()
        text("PPTX").assertIsSelected()
        text("Warm Sand").assertIsSelected()
        node(hasContentDescription("Back") and hasAnyAncestor(sheet)).performClick()
        search.assertTextContains("weekly")
        dismissByDragHandle()
        waitGone(sheet)
        input().assertIsFocused()
        send(fixture, replacement)
    }

    @Test
    fun aDirectPickDoesNotCloseOrOverwriteAChangedBody() {
        val fixture = start("""{"type":"text","text":"Original"}""")
        awaitMatch(hasTestTag("message_input") and hasText("Original")).performClick()
        templates()
        val updated = """{"type":"text","text":"Edited elsewhere"}"""
        replaceDraft(fixture, updated)
        text("周报").performClick()
        awaitMatch(hasText(insertFailed)).assertIsDisplayed()
        tag("composer-template-search").assertIsDisplayed()
        dismissByDragHandle()
        waitGone(sheet)
        input().assertIsFocused().assertTextContains("Edited elsewhere")
        send(fixture, updated)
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
        compose.runOnIdle {
            checkNotNull(editor)
                .edit(target, ComposerInlineContent("Updated"), original.feedbackBlocks.first().id)
        }
        text("周报").performClick()
        awaitMatch(hasText(insertFailed)).assertIsDisplayed()
        dismissByDragHandle()
        waitGone(sheet)
        note.assertIsFocused().assertTextContains("Updated")
        note.performTextInputSelection(TextRange(0, 7))
        templates()
        compose.runOnIdle {
            checkNotNull(editor)
                .edit(target, ComposerInlineContent("Other"), original.feedbackBlocks.last().id)
        }
        text("周报").performClick()
        waitGone(sheet)
        note.assertIsFocused()
        send(
            fixture,
            """
            {"type":"feedback","quote":"A","note":[$custom]},
            {"type":"text","text":"L"},$custom,{"type":"text","text":"R"},
            {"type":"feedback","quote":"B","note":[{"type":"text","text":"Other"}]}
        """,
        )
    }
}
