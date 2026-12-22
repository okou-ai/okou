package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.WORKFLOW_SHARED
import ai.okou.android.connectors.ConnectedService
import ai.okou.android.connectors.ConnectorBrowse
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorRead
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.resolvePalette
import ai.okou.android.textLayoutResult
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h780dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkflowRecapCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun onlyTheAvailableWorkflowHeaderOpensDetailAndShareIsReadOnly() {
        val history = recapHistory(recapEvent(1))
        val entry = conversationTurns(history.messages, emptySet()).messages.single()
        val available = mutableStateOf(true)
        val share = mutableStateOf(false)
        var opened: ConversationLink? = null
        compose.setContent {
            OkouTheme {
                if (share.value) ConversationShareMessage(entry.message)
                else
                    ConversationMessageRow(
                        entry,
                        links =
                            ConversationLinkActions(
                                open = { link, _ -> opened = link },
                                restoreKey = null,
                                restored = {},
                                canOpenTrigger = { available.value },
                            ),
                    )
            }
        }
        val header = compose.onNodeWithText("Morning digest")
        header.assertHasClickAction().performTouchInput {
            val inset = 2.dp.toPx()
            click(Offset(inset, inset))
        }
        compose.onNodeWithText("Fetch changes").assertHasNoClickAction().performTouchInput {
            click()
        }
        compose.runOnIdle { assertNull(opened) }
        header.performTouchInput {
            val inset = 2.dp.toPx()
            click(Offset(inset, height - inset))
        }
        compose.runOnIdle { assertEquals(ConversationLink.Workflow(WORKFLOW_RELEASE), opened) }
        available.value = false
        header.assertHasNoClickAction()
        share.value = true
        header.assertHasNoClickAction()
        compose.onNodeWithText("Notify").assertIsDisplayed()
    }

    private fun reply(vararg events: HistoryEvent) =
        conversationTurns(recapHistory(*events).messages, emptySet()).messages.single()

    @Test
    fun summaryAndStepsUsePublicConnectorNamesFromTheCurrentWorkspace() {
        val row = reply(recapEvent(1))
        val share = mutableStateOf(false)
        val directory = MutableStateFlow(ConnectorUiState())
        val workspace = mutableStateOf(directory)
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalWorkflowRecapCatalog provides workspace.value) {
                    if (share.value) ConversationShareMessage(row.message)
                    else ConversationMessageRow(row)
                }
            }
        }
        fun assertLabels(github: String, gmail: String) {
            compose.onAllNodesWithText(github).assertCountEquals(2)
            compose.onAllNodesWithText(gmail).assertCountEquals(2)
            compose.onNodeWithText("Email").assertIsDisplayed()
        }
        assertLabels("GitHub", "Gmail")
        val github = ConnectorEntry("github", "GitHub Cloud", "", null, null, null)
        val gmail = ConnectorEntry("gmail", "Google Mail", "", null, null, null)
        directory.value =
            ConnectorUiState(
                browse = ConnectorRead(ConnectorBrowse(listOf(github), emptySet())),
                selectedPreview =
                    gmail.copy(name = "Private inbox", target = ConnectorTarget.Custom("private")),
            )
        assertLabels("GitHub Cloud", "Gmail")
        directory.value =
            directory.value.copy(
                connected =
                    ConnectorRead(mapOf(gmail.target to ConnectedService(gmail, emptyList()))),
            )
        assertLabels("GitHub Cloud", "Google Mail")
        share.value = true
        assertLabels("GitHub Cloud", "Google Mail")
        compose.onNodeWithText("Morning digest").assertHasNoClickAction()

        workspace.value = MutableStateFlow(ConnectorUiState())
        assertLabels("GitHub", "Gmail")
    }

    @Test
    fun touchReturnKeepsTheWorkflowHeaderUnfocused() {
        returningHeader().assertIsNotFocused()
    }

    @Test
    fun keyboardReturnFocusesTheWorkflowHeaderBeforeItsConfirmation() = compose.withKeyboardInput {
        returningHeader().assertIsFocused()
    }

    private fun returningHeader(): SemanticsNodeInteraction {
        val card = recapEvent(1)
        val row = reply(card, recapEvent(2, "Saved"))
        val pending = mutableStateOf<String?>(triggerFocusKey(card.id))
        compose.setContent {
            OkouTheme {
                ConversationMessageRow(
                    row,
                    links =
                        ConversationLinkActions(
                            open = { _, _ -> },
                            restoreKey = pending.value,
                            restored = { pending.value = null },
                        ),
                )
            }
        }
        val header = compose.onNodeWithText("Morning digest").assertIsDisplayed()
        assertNull(pending.value)
        return header
    }

    @Test
    fun appendingAConfirmationKeepsKeyboardFocusOnTheCard() = compose.withKeyboardInput {
        val card = recapEvent(1)
        val row = mutableStateOf(reply(card))
        val links = ConversationLinkActions(open = { _, _ -> }, restoreKey = null, restored = {})
        compose.setContent { OkouTheme { ConversationMessageRow(row.value, links = links) } }
        val header = compose.onNodeWithText("Morning digest")
        header.performSemanticsAction(SemanticsActions.RequestFocus)
        header.assertIsFocused()

        row.value = reply(card, recapEvent(2, "Saved"))
        compose.onNodeWithText("Saved").assertIsDisplayed()
        header.assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w420dp-h1220dp")
    fun replacingTheFirstSaveKeepsFocusOnTheOtherWorkflow() = compose.withKeyboardInput {
        val first = recapEvent(1)
        val content = checkNotNull(first.content)
        val second =
            recapEvent(
                2,
                content
                    .replace(WORKFLOW_RELEASE, WORKFLOW_SHARED)
                    .replace("Morning digest", "Second workflow"),
            )
        val updated = recapEvent(3, content.replace("Morning digest", "Revised digest"))
        val row = mutableStateOf(reply(first, second))
        val links = ConversationLinkActions(open = { _, _ -> }, restoreKey = null, restored = {})
        compose.setContent {
            OkouTheme {
                LazyColumn(reverseLayout = true) {
                    val entry = row.value
                    item(key = entry.key) { ConversationMessageRow(entry, links = links) }
                }
            }
        }
        val header = compose.onNodeWithText("Second workflow")
        header.performSemanticsAction(SemanticsActions.RequestFocus)
        header.assertIsFocused()

        row.value = reply(first, second, updated)
        compose.onNodeWithText("Morning digest").assertDoesNotExist()
        compose.onNodeWithText("Revised digest").assertIsDisplayed()
        header.assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun consecutiveRecapsUseTheCardGapUntilTheConfirmationText() {
        val first = recapEvent(1)
        val second =
            recapEvent(2, checkNotNull(first.content).replace(WORKFLOW_RELEASE, WORKFLOW_SHARED))
        val row = mutableStateOf(reply(first, second, recapEvent(3, "Saved")))
        compose.setContent {
            OkouTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ConversationMessageRow(
                        row.value,
                        artifactActions = ChatArtifactActions({ _, _ -> }, null, {}),
                    )
                }
            }
        }
        val firstCard = compose.onNodeWithTag("message_${first.id}").getUnclippedBoundsInRoot()
        fun secondCard() = compose.onNodeWithTag("message_${second.id}").getUnclippedBoundsInRoot()
        fun gapBefore(text: String) =
            compose.onNodeWithText(text).getUnclippedBoundsInRoot().top - secondCard().bottom

        assertEquals(8.dp, secondCard().top - firstCard.bottom)
        assertEquals(12.dp, gapBefore("Saved"))
        row.value = reply(first, second, recapEvent(4, "[Report](/artifacts/aaaaaaaaaa.pdf)"))
        assertEquals(8.dp, gapBefore("Report"))
    }

    @Test
    fun replyActionsUseTheGapForTheLastVisibleBlock() {
        val card = recapEvent(1)
        val row = mutableStateOf(reply(card))
        compose.setContent {
            OkouTheme {
                Column {
                    Box(Modifier.spaceAfterFinalFrame()) { ConversationMessageRow(row.value) }
                    ConversationReplyActions(ResolvedTurnActions(copyReply = row.value.results))
                }
            }
        }
        fun gap() =
            compose.onNodeWithTag("conversation_reply_actions").getUnclippedBoundsInRoot().top -
                compose
                    .onNodeWithTag("message_${row.value.message.id}")
                    .getUnclippedBoundsInRoot()
                    .bottom

        assertEquals(8.dp, gap())
        row.value = reply(card, recapEvent(2, "Saved"))
        compose.onNodeWithText("Saved").assertIsDisplayed()
        assertEquals(4.dp, gap())
    }

    @Test
    fun expandingWorkKeepsTheCardAboveItsConfirmationUnderOneReplyHeader() {
        val history =
            recapHistory(
                recapEvent(1, "Preparing"),
                recapEvent(2),
                recapEvent(3, "Saved as a private workflow"),
            )
        val rows = conversationTurns(history.messages, emptySet()).messages
        compose.setContent {
            OkouTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    for (row in rows) ConversationMessageRow(row)
                }
            }
        }
        compose.onAllNodesWithTag("conversation_reply_header").assertCountEquals(1)
        compose.onAllNodesWithText("Preparing").assertCountEquals(0)
        val title = compose.onNodeWithText("Morning digest")
        title.assertIsDisplayed()
        compose.onNodeWithTag("conversation_reply_summary").performClick()
        val work = compose.onNodeWithText("Preparing").assertIsDisplayed()
        val confirmation = compose.onNodeWithText("Saved as a private workflow").assertIsDisplayed()
        val card = title.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(work.fetchSemanticsNode().boundsInRoot.bottom <= card.top)
        assertTrue(card.bottom <= confirmation.fetchSemanticsNode().boundsInRoot.top)
    }

    @Test
    fun idlessRecapsWrapAtDoubleFontScaleInBothThemes() {
        val recap = checkNotNull(recapEvent(1).workflowRecap).copy(workflowId = null)
        val dark = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                OkouTheme(dark = dark.value) {
                    Column(
                        Modifier.width(320.dp).verticalScroll(rememberScrollState()).padding(24.dp),
                    ) {
                        WorkflowRecapCard(
                            recap,
                            "idless",
                            ConversationLinkActions({ _, _ -> error("No workflow") }, null, {}),
                        )
                    }
                }
            }
        }
        for (night in listOf(false, true)) {
            dark.value = night
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = night)
            compose.onNodeWithText("Morning digest").assertHasNoClickAction()
            val github = compose.onAllNodesWithText("GitHub")
            github.assertCountEquals(2)
            github[0].assertTextColor(colors.onSurface)
            github[1].assertTextColor(colors.onSurface)
            compose.onNodeWithText("1.").assertTextColor(colors.onSurfaceVariant)
            compose.onNodeWithText("Email").assertTextColor(colors.onSurface)
            compose.onAllNodesWithText("Gmail").assertCountEquals(2)
            for (label in
                listOf(
                    "Morning digest",
                    "daily-digest",
                    "1.",
                    "Fetch changes",
                    "Read the latest release notes",
                    "2.",
                    "Notify",
                    "Email",
                )) {
                val text = compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
                // Semantics can rebuild the paragraph at the available width. Check actual lines.
                val layout = text.textLayoutResult()
                assertFalse(label, layout.didOverflowHeight)
                for (line in 0 until layout.lineCount) {
                    assertFalse(label, layout.isLineEllipsized(line))
                    assertTrue(label, layout.getLineRight(line) <= layout.size.width + 1f)
                    assertTrue(label, layout.getLineLeft(line) >= -1f)
                }
                assertEquals(
                    label.length,
                    layout.getLineEnd(layout.lineCount - 1, visibleEnd = true),
                )
                val bounds = text.fetchSemanticsNode().boundsInRoot
                assertEquals(label, layout.size.width.toFloat(), bounds.width, 1f)
                assertEquals(label, layout.size.height.toFloat(), bounds.height, 1f)
            }
        }
    }
}
