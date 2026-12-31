package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.connectors.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w320dp-h780dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkflowRecapCardTest : ActivityComposeFixture() {
    private fun setThemedContent(
        dark: () -> Boolean = { false },
        fontScale: Float? = null,
        content: @Composable () -> Unit,
    ) = compose.setContent {
        if (fontScale == null) OkouTheme(dark = dark(), content = content)
        else {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                OkouTheme(dark = dark(), content = content)
            }
        }
    }

    private fun reply(vararg events: HistoryEvent) =
        conversationTurns(projectEvents(*events).messages, emptySet()).messages.single()

    @Test
    fun resolvingLongConnectorNamesKeepsTheFollowingConfirmationInPlace() {
        val row = reply(recapEvent(1), recapEvent(2, "Saved"))
        var names by mutableStateOf(emptyMap<String, String>())
        val catalog = WorkflowRecapConnectorNames { names }
        setThemedContent(fontScale = 1.3f) {
            CompositionLocalProvider(LocalWorkflowRecapConnectorNames provides catalog) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ConversationMessageRow(row)
                }
            }
        }
        val confirmation = text("Saved")
        val before = confirmation.getUnclippedBoundsInRoot().top
        val longName = "GitHub for a very long organization name"
        compose.runOnIdle {
            names = mapOf("github" to longName, "gmail" to "Google Workspace Mail")
        }
        compose.onAllNodesWithText(longName).assertCountEquals(2)
        assertEquals(before, confirmation.getUnclippedBoundsInRoot().top)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h780dp-448dpi")
    fun resolvingWorkflowAccessPreservesTheTitleWidth() {
        val row = reply(recapEvent(1))
        var available by mutableStateOf(false)
        val links = testLinkActions(canOpenTrigger = { available })
        setThemedContent { ConversationMessageRow(row, links = links) }
        val title = compose.onNodeWithText("Morning digest", useUnmergedTree = true)
        val chevron = compose.onNodeWithTag("resource-card-trailing-icon", useUnmergedTree = true)
        chevron.assertDoesNotExist()
        val before = title.textLayoutResult().layoutInput.constraints.maxWidth
        compose.runOnIdle { available = true }
        chevron.assertExists()
        assertEquals(before, title.textLayoutResult().layoutInput.constraints.maxWidth)
    }

    @Test
    fun touchReturnKeepsTheWorkflowHeaderUnfocused() {
        returningHeader().assertIsNotFocused()
    }

    @Test
    @KeyboardInput
    fun keyboardReturnFocusesTheWorkflowHeaderBeforeItsConfirmation() {
        returningHeader().assertIsFocused()
    }

    private fun returningHeader(): SemanticsNodeInteraction {
        val card = recapEvent(1)
        val row = reply(card, recapEvent(2, "Saved"))
        val pending = mutableStateOf<String?>(triggerFocusKey(card.id))
        setThemedContent {
            val conversationLinkActions =
                ConversationLinkActions(
                    open = { _, _ -> },
                    restoreKey = pending.value,
                    restored = { pending.value = null },
                )
            ConversationMessageRow(row, links = conversationLinkActions)
        }
        val header = text("Morning digest").assertIsDisplayed()
        assertNull(pending.value)
        return header
    }

    @Test
    @KeyboardInput
    fun appendingAConfirmationKeepsKeyboardFocusOnTheCard() {
        val card = recapEvent(1)
        val row = mutableStateOf(reply(card))
        val links = testLinkActions()
        setThemedContent { ConversationMessageRow(row.value, links = links) }
        val header = text("Morning digest")
        header.focus(assertSuccess = false)
        header.assertIsFocused()
        row.value = reply(card, recapEvent(2, "Saved"))
        assertDisplayed("Saved")
        header.assertIsFocused()
    }

    @Test
    fun expandingWorkKeepsTheCardAboveItsConfirmationUnderOneReplyHeader() {
        val preparing = recapEvent(1, "Preparing")
        val history =
            projectEvents(preparing, recapEvent(2), recapEvent(3, "Saved as a private workflow"))
        val rows = conversationTurns(history.messages, emptySet()).messages
        setThemedContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (row in rows) ConversationMessageRow(row)
            }
        }
        compose.onAllNodesWithTag("conversation_reply_header").assertCountEquals(1)
        compose.onAllNodesWithText("Preparing").assertCountEquals(0)
        val title = text("Morning digest")
        title.assertIsDisplayed()
        tag("conversation_reply_summary").performClick()
        val work = text("Preparing").assertIsDisplayed()
        val confirmation = text("Saved as a private workflow").assertIsDisplayed()
        val card = title.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(work.fetchSemanticsNode().boundsInRoot.bottom <= card.top)
        assertTrue(card.bottom <= confirmation.fetchSemanticsNode().boundsInRoot.top)
    }
}
