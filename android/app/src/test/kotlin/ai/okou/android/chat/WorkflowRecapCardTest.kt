package ai.okou.android.chat

import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.WORKFLOW_SHARED
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.connectors.ConnectedService
import ai.okou.android.connectors.ConnectorBrowse
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorRead
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.desc
import ai.okou.android.resolvePalette
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.DefaultModelRecord
import ai.okou.android.settings.DefaultModelState
import ai.okou.android.tag
import ai.okou.android.text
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
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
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
internal class WorkflowRecapCardTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    private fun setThemedContent(
        dark: () -> Boolean = { false },
        fontScale: Float? = null,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            if (fontScale == null) OkouTheme(dark = dark(), content = content)
            else {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, fontScale),
                ) {
                    OkouTheme(dark = dark(), content = content)
                }
            }
        }
    }

    @Test
    fun onlyTheAvailableWorkflowHeaderOpensDetailAndShareIsReadOnly() {
        val history = recapHistory(recapEvent(1))
        val entry = conversationTurns(history.messages, emptySet()).messages.single()
        val available = mutableStateOf(true)
        val share = mutableStateOf(false)
        var opened: ConversationLink? = null
        setThemedContent {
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
        val header = text("Morning digest")
        header.assertHasClickAction().performTouchInput {
            val inset = 2.dp.toPx()
            click(Offset(inset, inset))
        }
        text("Fetch changes").assertHasNoClickAction().performTouchInput { click() }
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
        text("Notify").assertIsDisplayed()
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
            text("Email").assertIsDisplayed()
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
        text("Morning digest").assertHasNoClickAction()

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
        setThemedContent {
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
        val header = text("Morning digest").assertIsDisplayed()
        assertNull(pending.value)
        return header
    }

    @Test
    fun appendingAConfirmationKeepsKeyboardFocusOnTheCard() = compose.withKeyboardInput {
        val card = recapEvent(1)
        val row = mutableStateOf(reply(card))
        val links = ConversationLinkActions(open = { _, _ -> }, restoreKey = null, restored = {})
        setThemedContent { ConversationMessageRow(row.value, links = links) }
        val header = text("Morning digest")
        header.performSemanticsAction(SemanticsActions.RequestFocus)
        header.assertIsFocused()

        row.value = reply(card, recapEvent(2, "Saved"))
        text("Saved").assertIsDisplayed()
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
        setThemedContent {
            LazyColumn(reverseLayout = true) {
                val entry = row.value
                item(key = entry.key) { ConversationMessageRow(entry, links = links) }
            }
        }
        val header = text("Second workflow")
        header.performSemanticsAction(SemanticsActions.RequestFocus)
        header.assertIsFocused()

        row.value = reply(first, second, updated)
        text("Morning digest").assertDoesNotExist()
        text("Revised digest").assertIsDisplayed()
        header.assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun consecutiveRecapsUseTheCardGapUntilTheConfirmationText() {
        val first = recapEvent(1)
        val second =
            recapEvent(2, checkNotNull(first.content).replace(WORKFLOW_RELEASE, WORKFLOW_SHARED))
        val row = mutableStateOf(reply(first, second, recapEvent(3, "Saved")))
        setThemedContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ConversationMessageRow(
                    row.value,
                    artifactActions = ChatArtifactActions({ _, _ -> }, null, {}),
                )
            }
        }
        val firstCard = tag("message_${first.id}").getUnclippedBoundsInRoot()
        fun secondCard() = tag("message_${second.id}").getUnclippedBoundsInRoot()
        fun gapBefore(label: String) =
            text(label).getUnclippedBoundsInRoot().top - secondCard().bottom

        assertEquals(8.dp, secondCard().top - firstCard.bottom)
        assertEquals(12.dp, gapBefore("Saved"))
        row.value = reply(first, second, recapEvent(4, "[Report](/artifacts/aaaaaaaaaa.pdf)"))
        assertEquals(8.dp, gapBefore("Report"))
    }

    @Test
    fun replyActionsUseTheGapForTheLastVisibleBlock() {
        val card = recapEvent(1)
        val row = mutableStateOf(reply(card))
        setThemedContent {
            Column {
                Box(Modifier.spaceAfterFinalFrame()) { ConversationMessageRow(row.value) }
                ConversationReplyActions(ResolvedTurnActions(copyReply = row.value.results))
            }
        }
        fun gap() =
            tag("conversation_reply_actions").getUnclippedBoundsInRoot().top -
                tag("message_${row.value.message.id}").getUnclippedBoundsInRoot().bottom

        assertEquals(8.dp, gap())
        row.value = reply(card, recapEvent(2, "Saved"))
        text("Saved").assertIsDisplayed()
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

    @Test
    fun idlessRecapsWrapAtDoubleFontScale() {
        val recap = checkNotNull(recapEvent(1).workflowRecap).copy(workflowId = null)
        val dark = mutableStateOf(false)
        setThemedContent(dark = { dark.value }, fontScale = 2f) {
            Column(Modifier.width(320.dp).verticalScroll(rememberScrollState()).padding(24.dp)) {
                WorkflowRecapCard(
                    recap,
                    "idless",
                    ConversationLinkActions({ _, _ -> error("No workflow") }, null, {}),
                )
            }
        }
        for (night in listOf(false, true)) {
            dark.value = night
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = night)
            text("Morning digest").assertHasNoClickAction()
            val github = compose.onAllNodesWithText("GitHub")
            github.assertCountEquals(2)
            github[0].assertTextColor(colors.onSurface)
            github[1].assertTextColor(colors.onSurface)
            text("1.").assertTextColor(colors.onSurfaceVariant)
            text("Email").assertTextColor(colors.onSurface)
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
                val node = text(label).performScrollTo().assertIsDisplayed()
                // Semantics can rebuild the paragraph at the available width. Check actual lines.
                val layout = node.textLayoutResult()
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
                val bounds = node.fetchSemanticsNode().boundsInRoot
                assertEquals(label, layout.size.width.toFloat(), bounds.width, 1f)
                assertEquals(label, layout.size.height.toFloat(), bounds.height, 1f)
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h800dp")
    fun theSelectorExtendsAroundTheAlignedTextAndOpensFromThePadding() {
        var project by mutableStateOf("Okou Android")
        var model by mutableStateOf("GPT 6.2 Sol")
        var opened = false
        setThemedContent { Header(model, project, open = { opened = true }) }

        checkSubtitleText(project)
        checkSubtitleText(model)
        val button = tag("chat-model-selector")
        val bounds = button.getUnclippedBoundsInRoot()
        val title = subtitleText("Chat").getUnclippedBoundsInRoot()
        val context = subtitleText(project).getUnclippedBoundsInRoot()
        val selection = subtitleText(model).getUnclippedBoundsInRoot()
        assertEquals(64.dp, title.left)
        assertEquals(4.dp, title.left - bounds.left)
        assertEquals(title.left, selection.left)
        assertEquals(16.dp + 10.dp, context.left - selection.right)
        assertEquals(4.dp, bounds.right - context.right)
        assertTrue(title.top - bounds.top >= 4.dp && bounds.bottom - context.bottom >= 4.dp)
        assertTrue(bounds.height >= 48.dp)
        button.performTouchInput { click(Offset(2.dp.toPx(), centerY)) }
        compose.runOnIdle {
            assertTrue(opened)
            project = "AI"
            model = "Claude Sonnet Extended"
        }
        checkSubtitleText(project)
        checkSubtitleText(model)
        val modelBounds = subtitleText(model).getUnclippedBoundsInRoot()
        compose.runOnIdle { project = "A longer project name than the available toolbar width" }
        checkSubtitleText(project, truncated = true)
        checkSubtitleText(model)
        assertEquals(modelBounds, subtitleText(model).getUnclippedBoundsInRoot())
        assertEquals(296.dp, subtitleText(project).getUnclippedBoundsInRoot().right)
        compose.runOnIdle { model = "Okou" }
        checkSubtitleText(project, truncated = true)
        checkSubtitleText(model)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    fun enlargedTextShortensTheProjectFirstAndKeepsTheActionsSeparate() {
        val project = "Okou Android"
        val model = "GPT 6.2 Sol"
        var queueVisible by mutableStateOf(false)
        setThemedContent(fontScale = 2f) { Header(model, project, queue = queueVisible) }

        assertEquals(60.dp, subtitleText("Chat").getUnclippedBoundsInRoot().left)
        assertEquals(60.dp, subtitleText(model).getUnclippedBoundsInRoot().left)
        checkSubtitleText(project, truncated = true)
        checkSubtitleText(model)
        compose.runOnIdle { queueVisible = true }
        checkSubtitleText(project, truncated = true)
        checkSubtitleText(model, truncated = true)
        val selector = tag("chat-model-selector")
        selector.assertContentDescriptionEquals("Model, $model")
        val bounds = selector.fetchSemanticsNode().touchBoundsInRoot
        val back = desc("Back").fetchSemanticsNode().touchBoundsInRoot
        val queue = tag("open_conversation_queue").fetchSemanticsNode().touchBoundsInRoot
        val more = tag("more").fetchSemanticsNode().touchBoundsInRoot
        assertTrue(
            back.right <= bounds.left && bounds.right <= queue.left && queue.right <= more.left,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h800dp")
    fun theTextStartIsStableAcrossProjectOnlyUnavailableAndModelOnlyStates() {
        var model by mutableStateOf<String?>(null)
        var project by mutableStateOf<String?>("Okou Android")
        setThemedContent { Header(model, project, enabled = project == null) }
        val start = subtitleText("Chat").getUnclippedBoundsInRoot().left
        assertEquals(64.dp, start)
        val button = tag("chat-model-selector")
        button.assertDoesNotExist()
        checkSubtitleText("Okou Android")
        compose.runOnIdle { model = "GPT 6.2 Sol" }
        button.assertIsNotEnabled()
        assertEquals(start, subtitleText("Chat").getUnclippedBoundsInRoot().left)
        assertEquals(start, subtitleText("GPT 6.2 Sol").getUnclippedBoundsInRoot().left)
        checkSubtitleText("GPT 6.2 Sol")
        compose.runOnIdle { project = null }
        assertEquals(start, subtitleText("GPT 6.2 Sol").getUnclippedBoundsInRoot().left)
        subtitleText("Okou Android").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h800dp")
    fun withoutBackTheActionKeepsThePaneTextInset() {
        var model by mutableStateOf<String?>(null)
        setThemedContent { Header(model, "Okou Android", back = false) }
        assertEquals(32.dp, subtitleText("Chat").getUnclippedBoundsInRoot().left)
        compose.runOnIdle { model = "GPT 6.2 Sol" }
        assertEquals(32.dp, subtitleText("Chat").getUnclippedBoundsInRoot().left)
        assertEquals(32.dp, subtitleText("GPT 6.2 Sol").getUnclippedBoundsInRoot().left)
    }

    private fun subtitleText(value: String) = text(value, useUnmergedTree = true)

    private fun checkSubtitleText(value: String, truncated: Boolean = false) {
        assertEquals(
            value,
            truncated,
            subtitleText(value).assertIsDisplayed().textLayoutResult().isLineEllipsized(0),
        )
    }

    @Composable
    private fun Header(
        label: String?,
        project: String?,
        queue: Boolean = false,
        enabled: Boolean = true,
        back: Boolean = true,
        open: () -> Unit = {},
    ) {
        val model = label?.let {
            ChatModelPickerState(
                DefaultModelState(
                    record = DefaultModelRecord(),
                    options = DefaultModelOptions(emptyList()),
                ),
                conversation = null,
                draft = DraftModelSelection(it),
                draftReady = true,
                draftEditable = enabled,
            )
        }
        WorkspaceDetailTopBar(
            title = "Chat",
            titleStyle =
                MaterialTheme.typography.titleMedium.copy(
                    fontSize = 18.sp,
                    letterSpacing = 0.sp,
                ),
            titleActionModifier = model?.let { Modifier.chatModelSelector(it, open) },
            subtitle = { ChatModelSubtitle(model, project) },
            onBack = if (back) ({}) else null,
            noBackTitleStartInset = 32.dp,
            horizontalInset = if (currentWindowSizeDp().width < 360) 8.dp else 12.dp,
            actions = {
                if (queue) ConversationQueueButton(2, {})
                IconButton({}, Modifier.testTag("more")) {}
            },
        )
    }
}
