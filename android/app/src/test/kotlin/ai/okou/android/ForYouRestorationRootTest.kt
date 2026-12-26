package ai.okou.android

import ai.okou.android.feature.composer.R as ComposerR
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouRestorationRootTest : ForYouRootFixture() {

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp-mdpi")
    fun narrowRecreationRestoresCardScrollPositionAndDirectionEditorState() {
        openFeed()
        val title = text(FIRST_SUGGESTION_TITLE)
        val rationale = partialText("Two interviews mentioned first-time setup.")
        val titleBefore = title.bounds().top
        rationale.performTouchInput { swipeUp() }
        val scrolledTop = title.bounds().top
        assertTrue(scrolledTop < titleBefore)

        back.performClick()
        awaitTagNode("for_you_entry").performClick()
        compose.waitUntil(10_000) { tag("for_you_card_title").fetchSemanticsNodeOrNull() != null }
        assertEquals(scrolledTop, title.bounds().top)

        recreate()
        compose.waitUntil(10_000) { tag("for_you_card_title").fetchSemanticsNodeOrNull() != null }
        assertEquals(scrolledTop, title.bounds().top)

        openDirectionEditor()
        val draft = "Narrow draft across recreate"
        val selection = TextRange(6)
        input.performTextInput(draft)
        input.performTextInputSelection(selection)

        recreate()
        awaitDestination("Personal chat")
        compose.waitForIdle()
        input.assertTextContains(draft)
        assertEquals(selection, input.selectionRange())

        closeDirection()
        awaitCardTitle(FIRST_SUGGESTION_TITLE)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun twoPaneRecreationRestoresLastOpenedCardAndDirectionEditorState() {
        openFeed()
        handleLater()
        awaitCardTitle(NEXT_SUGGESTION_TITLE)

        openDirectionEditor(destination = null)
        val draft = "Two-pane direction note"
        val selection = TextRange(8)
        input.performTextInput(draft)
        input.performTextInputSelection(selection)

        awaitTagNode("chat_$CHAT_PERSONAL").clickAndExpect {
            waitDesc(str(ComposerR.string.composer_message))
        }

        recreate()
        awaitTagNode("chat_$CHAT_PERSONAL").assertIsDisplayed()
        awaitTagNode("for_you_entry").performClick()
        awaitCardTitle(NEXT_SUGGESTION_TITLE)
        compose.waitUntil(10_000) { input.fetchSemanticsNodeOrNull() != null }
        compose.waitForIdle()
        input.assertTextContains(draft)
        assertEquals(selection, input.selectionRange())
        tag("chat_list").assertIsDisplayed()

        recreate()
        awaitCardTitle(NEXT_SUGGESTION_TITLE)
        compose.waitUntil(10_000) { input.fetchSemanticsNodeOrNull() != null }
        compose.waitForIdle()
        input.assertTextContains(draft)
        assertEquals(selection, input.selectionRange())
        tag("chat_list").assertIsDisplayed()
    }
}

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouKeyboardRestorationRootTest :
    ForYouRootFixture(ComposeUiTestConfig(inputMode = InputMode.Keyboard)) {

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun narrowRecreationRestoresKeyboardFocusReturnForDirectionAndSource() {
        openFeed()
        dockWrite.focus(assertSuccess = false)
        dockWrite.assertIsFocused().press(Key.Enter)
        awaitDestination("Personal chat")
        input.performTextInput("Keyboard draft")

        recreate()
        awaitDestination("Personal chat")
        input.assertTextContains("Keyboard draft")
        closeDirection()
        dockWrite.assertIsFocused()

        sourceChip.performScrollTo().focus(assertSuccess = false)
        sourceChip.assertIsFocused().press(Key.Enter)
        awaitConversation("Personal chat")

        recreate()
        awaitConversation("Personal chat")
        compose.pressSystemBack()
        awaitText(FIRST_SUGGESTION_TITLE)
        sourceChip.assertIsFocused()
    }
}
