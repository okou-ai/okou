package ai.okou.android

import ai.okou.android.feature.composer.R as ComposerR
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouRestorationRootTest : ForYouRootFixture() {

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h600dp")
    fun twoPaneRecreationRestoresDirectionEditorStateAcrossRouteSwitch() {
        openFeed()
        openDirectionEditor()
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
        awaitDestination("Personal chat")
        compose.waitForIdle()
        input.assertTextContains(draft)
        assertEquals(selection, input.selectionRange())
        tag("chat_list").assertIsDisplayed()
    }
}

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouKeyboardRestorationRootTest : ForYouRootFixture() {

    @Test
    @KeyboardInput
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
