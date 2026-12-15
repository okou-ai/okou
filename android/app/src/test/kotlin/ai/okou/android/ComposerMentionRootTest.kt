package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesColorTheme
import androidx.activity.ComponentDialog
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerMentionRootTest : ChatComposerRootTestFixture() {
    private val popup = hasTestTag("composer-mention-popup")
    private val search = hasTestTag("composer-mention-search")
    private val research = hasContentDescription("Research, Project")
    private val personal = hasContentDescription("Personal chat, chat")

    @Test
    fun newChatFiltersAndSendsAnInlineProjectAsStructuredContent() {
        val app = compose.activity.application as ComposerRootApplication
        app.sendGate.countDown()
        val input = openComposer()
        input.performClick().performTextInput("Read @research later")
        input.performTextInputSelection(TextRange(10))
        compose.waitUntilExactlyOneExists(research, 8_000)
        compose.onNode(popup).assertIsDisplayed()
        compose.onNode(personal).assertDoesNotExist()
        compose.onNode(research).performClick()
        input.assertTextContains("Read @Research later")
        compose.onNode(popup).assertDoesNotExist()
        compose.onNodeWithContentDescription("Send").performClick()

        awaitConversation { app.fixture.inputs.size == 1 }
        val document = app.fixture.inputs.values.single().getValue("userMessage").jsonObject
        val parts = document.getValue("parts").jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("text", "project", "text"),
            parts.map { it.getValue("type").jsonPrimitive.content },
        )
        assertEquals(CHAT_PROJECT, parts[1].getValue("projectId").jsonPrimitive.content)
    }

    @Test
    fun keyboardSelectsCrossesAndDeletesAChatMentionEndingInEmoji() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            val title = "Personal chat🚀"
            val app = compose.activity.application as ComposerRootApplication
            app.fixture.additionalCreatedChatListEvent = { _, since ->
                if (since < 24)
                    chatEventWire(HISTORY_LAST_EVENT, 24, kind = "renamed", title = title)
                else null
            }
            compose.activityRule.scenario.recreate()
            val input = openComposer(title)
            input.performClick().performTextInput("@pers")
            compose.waitUntilExactlyOneExists(hasContentDescription("$title, chat"), 8_000)
            input.performKeyInput {
                pressKey(Key.DirectionDown)
                pressKey(Key.Enter)
            }
            input.assertIsFocused().assertTextContains("@$title ")
            fun pressAndCheckCaret(key: Key, offset: Int) {
                input.performKeyInput { pressKey(key) }
                assertEquals(
                    TextRange(offset),
                    input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
                )
            }
            pressAndCheckCaret(Key.DirectionLeft, "@$title".length)
            pressAndCheckCaret(Key.DirectionLeft, 0)
            pressAndCheckCaret(Key.DirectionRight, "@$title".length)
            input.performKeyInput { pressKey(Key.Backspace) }
            input.assertTextEquals(" ")
            compose.onNode(popup).assertDoesNotExist()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun emailSelectionsAndSlashKeepAtSignSuggestionsClosedAndOutsideTapDismisses() {
        val app = compose.activity.application as ComposerRootApplication
        ComposerWorkflowApiFixture(app.fixture)
        val input = openComposer("Personal chat")
        input.performClick().performTextInput("person@example.org")
        compose.onNode(popup).assertDoesNotExist()
        input.performTextReplacement("@personal")
        compose.waitUntilExactlyOneExists(personal, 8_000)
        input.performTextInputSelection(TextRange(1, 4))
        compose.onNode(popup).assertDoesNotExist()

        input.performTextReplacement("/rel")
        compose.waitUntilExactlyOneExists(hasText("/release-check"), 8_000)
        compose.onNode(popup).assertDoesNotExist()
        input.performTextReplacement("@pers")
        compose.waitUntilExactlyOneExists(personal, 8_000)
        compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
        compose.onNodeWithText("No messages yet").performTouchInput { click() }
        compose.onNode(popup).assertDoesNotExist()
        input.assertTextContains("@pers")
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun compactPickerPreservesQueryAndCaretOnBackAndSupportsSelection() {
        val input = openComposer()
        val draft = "Read @rese later"
        val caret = TextRange(10)
        input.performClick().performTextInput(draft)
        input.performTextInputSelection(caret)
        compose.waitUntilExactlyOneExists(search, 8_000)
        compose.onNode(popup).assertDoesNotExist()
        compose.onNode(search).assertIsDisplayed().assertTextContains("rese")
        compose.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog)
                .onBackPressedDispatcher
                .onBackPressed()
        }
        compose.onNode(search).assertDoesNotExist()
        input.assertIsFocused().assertTextContains(draft)
        assertEquals(
            caret,
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )

        input.performTextReplacement("@rese")
        val option = research and hasAnyAncestor(isDialog())
        compose.waitUntilExactlyOneExists(option, 8_000)
        compose.onNode(option).performClick()
        compose.onNode(search).assertDoesNotExist()
        input.assertTextContains("@Research ")
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h760dp-night")
    fun narrowDarkComposerKeepsAnAccessibleCandidateAtLargeTextSize() {
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            verifyVisibleMention(dark = true)
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    fun lightComposerRendersTheBoundMentionInline() {
        verifyVisibleMention(dark = false)
    }

    private fun verifyVisibleMention(dark: Boolean) {
        val input = openComposer()
        input.performClick().performTextInput("@rese")
        compose.waitUntilExactlyOneExists(research, 8_000)
        compose.onNode(research).assertIsDisplayed().assertHeightIsAtLeast(56.dp)
        compose.onNode(research).performClick()
        input.assertIsDisplayed().assertTextContains("@Research ")
        val layouts = mutableListOf<TextLayoutResult>()
        input.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val text = layouts.single().layoutInput.text
        val span = text.spanStyles.single { it.start == 0 && it.end == "@Research".length }
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark)
        assertEquals(colors.secondaryContainer, span.item.background)
        assertEquals(colors.onSecondaryContainer, span.item.color)
        assertEquals(FontWeight.Medium, span.item.fontWeight)
    }

    private fun openComposer(name: String = "New chat"): SemanticsNodeInteraction {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        compose.waitUntilExactlyOneExists(hasText(name), 8_000)
        compose.onNodeWithText(name).performClick()
        val input = hasTestTag("message_input") and isEnabled()
        compose.waitUntilExactlyOneExists(input, 8_000)
        return compose.onNode(input)
    }
}
