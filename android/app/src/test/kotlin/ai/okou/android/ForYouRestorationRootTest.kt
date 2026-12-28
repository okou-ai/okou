package ai.okou.android

import ai.okou.android.feature.composer.R as ComposerR
import ai.okou.android.feature.foryou.R as ForYouR
import ai.okou.android.foryou.cardIds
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

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h600dp")
    fun twoPaneProcessDeathRestoresLastOpenedNonFirstCard() {
        feed.creditReminderDays = 1
        openFeed()
        handleLater()
        val reminderTitle = label(ForYouR.string.for_you_credit_expiry_last_day)
        awaitText(reminderTitle)
        // Wait until the refreshed deck puts NEXT_SUGGESTION first and EXPIRING_CREDITS second so
        // only saved lastCardId can restore EXPIRING_CREDITS when ForYouModel starts fresh.
        compose.waitUntil(10_000) {
            compose.runOnIdle { forYouModel().state.value.cardIds } ==
                listOf(NEXT_SUGGESTION, EXPIRING_CREDITS, PAUSED_AUTOMATION)
        }

        val previousModel = onIdle { forYouModel() }
        onIdle { compose.activity.viewModelStore.clear() }
        recreate()
        awaitText(reminderTitle)
        onIdle { assertNotSame(previousModel, forYouModel()) }
        unmergedText(NEXT_SUGGESTION_TITLE).assertDoesNotExist()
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
