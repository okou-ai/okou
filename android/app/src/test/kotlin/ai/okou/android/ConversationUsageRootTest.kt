package ai.okou.android

import ai.okou.android.artifacts.ConfirmedWorkflowResources
import ai.okou.android.artifacts.WorkflowResource
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ConversationHistorySync
import androidx.activity.ComponentDialog
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSystemClock

private const val WORKFLOW_TITLE = "Release automation"
private const val RELATED_TITLE = "Related conversation"

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h780dp",
    application = ChatListApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationUsageRootTest : ArtifactCatalogRootTestFixture() {
    private fun openPersonalChat(waitFor: String? = "148") {
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        if (waitFor != null) awaitText(waitFor)
    }

    private fun promptEvent(id: String, seq: Long, text: String) =
        historyEventWire(
            id,
            seq,
            type = "input.prompt",
            payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}""",
        )

    private fun terminalEvent(seq: Long, type: String) =
        historyEventWire(HISTORY_LAST_EVENT, seq, type = type, payload = "null")

    private fun boundsByTag(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    private fun actionButton(description: String) =
        compose.onNode(hasContentDescription(description) and hasClickAction())

    private fun assertHiddenActionBar() {
        compose.waitUntilDoesNotExist(hasTestTag("conversation_reply_actions"), 8_000)
        compose.onNodeWithTag("conversation_finish_mark").assertIsDisplayed()
        compose.onNodeWithTag("conversation_reply_actions").assertDoesNotExist()
        compose.onNodeWithTag("conversation_reply_header").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp-420dpi")
    fun aColdUsageReadReservesItsSlotAndUsesTheSettledBreakdown() {
        val usage = ConversationUsageApiFixture(app.fixture)
        val release = CountDownLatch(1)
        usage.beforeUsage = { check(release.await(15, TimeUnit.SECONDS)) }
        val actions = compose.onNodeWithTag("conversation_reply_actions")
        val initialBounds =
            releaseLatchesResult(release) {
                openPersonalChat(waitFor = USAGE_REPLY)
                waitUntilMainIdle(8_000) { usage.reads.isNotEmpty() }
                compose.mainClock.advanceTimeBy(300)
                compose.onNodeWithContentDescription("Credit usage").assertDoesNotExist()
                compose.onNodeWithContentDescription("Share reply").assertIsDisplayed()
                actions.getUnclippedBoundsInRoot()
            }

        awaitText("148")
        assertEquals(initialBounds, actions.getUnclippedBoundsInRoot())
        assertEquals(listOf(HISTORY_RUN), usage.reads.single().chatEventIds)
        compose.onNodeWithContentDescription("Credit usage").performClick()
        awaitText("Total credits")
        compose.onNodeWithText("Recorded model name").assertIsDisplayed()
        compose.onNodeWithText("Data Search").assertIsDisplayed()
        compose.onNodeWithText("Nano Banana 2 Lite").assertIsDisplayed()
    }

    @Test
    fun aStoppedTailWithUsageKeepsStoppedRowCompactAboveReplyActions() {
        ConversationUsageApiFixture(app.fixture)
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent("51385000-0000-4000-8000-000000000011", 1, "Stop this run"),
                terminalEvent(2, "run.cancelled"),
            ),
        )
        openPersonalChat()
        val stopped = boundsByTag("conversation_stopped")
        val actions = boundsByTag("conversation_reply_actions")
        assertEquals(24.dp, stopped.bottom - stopped.top)
        assertEquals(4.dp, actions.top - stopped.bottom)
    }

    @Test
    fun dismissingCreditUsagePanelReturnsKeyboardFocusToUsageAction() {
        ConversationUsageApiFixture(app.fixture)
        compose.withKeyboardInput {
            openPersonalChat()

            val trigger = compose.onNodeWithContentDescription("Credit usage")
            trigger.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            trigger.performClick()
            awaitText("Total credits")
            compose.onNodeWithText("Credit usage").assertIsFocused()

            val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() as ComponentDialog }
            compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithTag("conversation_credit_usage_panel").assertDoesNotExist()
            trigger.assertIsFocused()
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun extraSmallReplyActionsUseCompactPitchCenterGlyphsAndTrimFinishSpacing() {
        ConversationUsageApiFixture(app.fixture)
        openPersonalChat()
        compose.waitUntilExactlyOneExists(hasContentDescription("Fork from here"), 10_000)

        val reply = compose.onNodeWithText(USAGE_REPLY).getUnclippedBoundsInRoot()
        val actions = boundsByTag("conversation_reply_actions")
        val copyButton = actionButton("Copy reply")
        val copyGlyph =
            compose.onNode(
                hasContentDescription("Copy reply") and !hasClickAction(),
                useUnmergedTree = true,
            )
        val shareButton = actionButton("Share reply")
        val forkButton = actionButton("Fork from here")
        val up = actionButton("Good response")
        val down = actionButton("Bad response")
        val usageButton = compose.onNodeWithContentDescription("Credit usage")
        val usageText = compose.onNodeWithText("148", useUnmergedTree = true)
        val finishMark = boundsByTag("conversation_finish_mark")

        assertEquals(4f, (actions.top - reply.bottom).value, 1f)
        assertEquals(32.dp, actions.bottom - actions.top)
        copyButton.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        shareButton.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        forkButton.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        up.assertTouchHeightIsEqualTo(48.dp)
        down.assertTouchHeightIsEqualTo(48.dp)
        usageButton.assertTouchHeightIsEqualTo(48.dp)

        val copyButtonBounds = copyButton.getUnclippedBoundsInRoot()
        val copyGlyphBounds = copyGlyph.getUnclippedBoundsInRoot()
        val shareButtonBounds = shareButton.getUnclippedBoundsInRoot()
        val forkButtonBounds = forkButton.getUnclippedBoundsInRoot()
        val usageButtonBounds = usageButton.getUnclippedBoundsInRoot()
        val usageTextBounds = usageText.getUnclippedBoundsInRoot()

        assertEquals(32.dp, copyButtonBounds.right - copyButtonBounds.left)
        assertEquals(32.dp, copyButtonBounds.bottom - copyButtonBounds.top)
        assertEquals(20.dp, copyGlyphBounds.right - copyGlyphBounds.left)
        assertEquals(20.dp, copyGlyphBounds.bottom - copyGlyphBounds.top)
        assertEquals(reply.left.value, copyGlyphBounds.left.value, 1f)
        assertEquals(
            (copyButtonBounds.top + copyButtonBounds.bottom).value / 2f,
            (copyGlyphBounds.top + copyGlyphBounds.bottom).value / 2f,
            1f,
        )
        assertEquals(
            (actions.top + actions.bottom).value / 2f,
            (copyButtonBounds.top + copyButtonBounds.bottom).value / 2f,
            1f,
        )
        assertEquals(32f, (shareButtonBounds.left - copyButtonBounds.left).value, 1f)
        assertEquals(32f, (forkButtonBounds.left - shareButtonBounds.left).value, 1f)
        val upBounds = up.getUnclippedBoundsInRoot()
        val downBounds = down.getUnclippedBoundsInRoot()
        assertEquals(32f, (upBounds.left - forkButtonBounds.left).value, 1f)
        assertEquals(32f, (downBounds.left - upBounds.left).value, 1f)
        assertEquals(0f, (usageButtonBounds.left - downBounds.right).value, 1f)
        assertEquals(32f, (usageButtonBounds.bottom - usageButtonBounds.top).value, 1f)
        assertEquals(
            (actions.top + actions.bottom).value / 2f,
            (usageTextBounds.top + usageTextBounds.bottom).value / 2f,
            1f,
        )
        // 12dp layout gap + 4dp top inset inside the 24dp finish row = 16dp below the 32dp visual
        // containers (22dp below the 20dp glyphs).
        assertEquals(16f, (finishMark.top - actions.bottom).value, 1f)
    }

    @Test
    fun standaloneCreditUsageAlignsWithFailureCardAndKeepsCompactEndClearance() {
        ConversationUsageApiFixture(app.fixture)
        val longPrompt = (1..24).joinToString("\\n") { "Checklist line $it" }
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent("51385000-0000-4000-8000-000000000011", 1, longPrompt),
                terminalEvent(2, "run.failed"),
            ),
        )
        openPersonalChat()

        val viewport = boundsByTag("conversation")
        val card = boundsByTag("message_$HISTORY_LAST_EVENT")
        val actions = boundsByTag("conversation_reply_actions")
        val usageButton = compose.onNodeWithContentDescription("Credit usage")
        usageButton.assertTouchHeightIsEqualTo(48.dp)
        val usageBounds = usageButton.getUnclippedBoundsInRoot()
        // Extra Small TextButton uses 6dp start padding so its 20dp icon aligns with the card edge.
        assertEquals(card.left.value, (usageBounds.left + 6.dp).value, 1f)
        assertEquals(32f, (usageBounds.bottom - usageBounds.top).value, 1f)
        assertEquals(8f, (actions.top - card.bottom).value, 1f)
        assertEquals(32.dp, actions.bottom - actions.top)
        // 12dp end spacer + 4dp composer top inset + 8dp lower glyph inset = 24dp visible
        // clearance, matching the 24dp finish-row and footer clearance.
        assertEquals(12f, (viewport.bottom - actions.bottom).value, 1f)
    }

    @Test
    fun failureCardWithoutReplyActionsKeepsTwentyDpEndClearance() {
        ConversationUsageApiFixture(app.fixture, emptyRuns = true)
        val longPrompt = (1..24).joinToString("\\n") { "Checklist line $it" }
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent("51385000-0000-4000-8000-000000000011", 1, longPrompt),
                terminalEvent(2, "run.failed"),
            ),
        )
        openPersonalChat(waitFor = "This run couldn’t finish")
        compose.waitUntilDoesNotExist(hasTestTag("conversation_reply_actions"), 8_000)

        val viewport = boundsByTag("conversation")
        val card = boundsByTag("message_$HISTORY_LAST_EVENT")
        compose.onNodeWithTag("conversation_reply_actions").assertDoesNotExist()
        // Failure cards use ConversationTaskEndSpace (20dp) + 4dp composer inset = 24dp visible
        // clearance without extra frame padding when no reply actions follow.
        assertEquals(20f, (viewport.bottom - card.bottom).value, 1f)
    }

    @Test
    fun textlessCompletedTurnShowsCreditUsageAboveFinishMark() {
        ConversationUsageApiFixture(app.fixture)
        val promptId = "51385000-0000-4000-8000-000000000021"
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent(promptId, 1, "Complete without reply"),
                terminalEvent(2, "run.completed"),
            ),
        )
        openPersonalChat()

        val prompt = boundsByTag("message_$promptId")
        val header = boundsByTag("conversation_reply_header")
        val actions = boundsByTag("conversation_reply_actions")
        val finishMark = boundsByTag("conversation_finish_mark")
        assertEquals(20f, (header.top - prompt.bottom).value, 1f)
        assertEquals(4f, (actions.top - header.bottom).value, 1f)
        assertEquals(16f, (finishMark.top - actions.bottom).value, 1f)
        compose.onNodeWithContentDescription("Copy reply").assertDoesNotExist()
        compose.onNodeWithContentDescription("Credit usage").performClick()
        awaitText("Total credits")
    }

    @Test
    fun textlessCompletedTurnHidesActionBarWhenUsageResolvesEmpty() {
        ConversationUsageApiFixture(app.fixture, emptyRuns = true)
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent("51385000-0000-4000-8000-000000000031", 1, "Silent run with no usage"),
                terminalEvent(2, "run.completed"),
            ),
        )
        openPersonalChat(waitFor = "Silent run with no usage")
        assertHiddenActionBar()
    }

    @Test
    fun steeredRunEndingWithTextlessCompletionAnchorsCreditUsageOnFinalTurn() {
        ConversationUsageApiFixture(app.fixture)
        val finalPromptId = "51385000-0000-4000-8000-000000000043"
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEvent("51385000-0000-4000-8000-000000000041", 1, "First prompt"),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000042",
                    2,
                    payload = """{"content":"First steered reply"}""",
                ),
                promptEvent(finalPromptId, 3, "Final silent steer"),
                terminalEvent(4, "run.completed"),
            ),
        )
        openPersonalChat()

        compose.onAllNodes(hasTestTag("conversation_reply_header")).assertCountEquals(2)
        compose.onAllNodes(hasTestTag("conversation_reply_actions")).assertCountEquals(2)
        val finalPrompt = boundsByTag("message_$finalPromptId")
        val finalHeader =
            compose
                .onAllNodes(hasTestTag("conversation_reply_header"))[0]
                .getUnclippedBoundsInRoot()
        val usageBounds =
            compose.onNodeWithContentDescription("Credit usage").getUnclippedBoundsInRoot()
        val copyBounds = actionButton("Copy reply").getUnclippedBoundsInRoot()
        assertEquals(20f, (finalHeader.top - finalPrompt.bottom).value, 1f)
        assertTrue(
            "Expected Credit usage ($usageBounds) below final steer header ($finalHeader)",
            usageBounds.top >= finalHeader.bottom,
        )
        assertTrue(
            "Expected earlier reply Copy ($copyBounds) above final steer prompt ($finalPrompt)",
            copyBounds.bottom <= finalPrompt.top,
        )
    }

    @Test
    fun promptlessCompletedTurnShowsCreditUsageAboveFinishMark() {
        ConversationUsageApiFixture(app.fixture)
        app.fixture.setHistoryEvents(CHAT_PERSONAL, listOf(terminalEvent(1, "run.completed")))
        openPersonalChat()

        val header = boundsByTag("conversation_reply_header")
        val actions = boundsByTag("conversation_reply_actions")
        val finishMark = boundsByTag("conversation_finish_mark")
        assertEquals(4f, (actions.top - header.bottom).value, 1f)
        assertEquals(16f, (finishMark.top - actions.bottom).value, 1f)
        compose.onNodeWithContentDescription("Credit usage").performClick()
        awaitText("Total credits")
    }

    @Test
    fun promptlessCompletedTurnHidesActionBarWhenUsageResolvesEmpty() {
        ConversationUsageApiFixture(app.fixture, emptyRuns = true)
        app.fixture.setHistoryEvents(CHAT_PERSONAL, listOf(terminalEvent(1, "run.completed")))
        openPersonalChat(waitFor = null)
        compose.waitUntil("Promptless finish mark appears", 8_000) {
            compose
                .onAllNodes(hasTestTag("conversation_finish_mark"))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertHiddenActionBar()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun conversationFindSurvivesRecreationAndRevealsOffscreenHitRowOnBack() = withHardwareKeyboard {
        val targetId = UUID(0, 1L).toString()
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val rows =
            (1..20).map { seq ->
                historyEventWire(
                    id = UUID(0, seq.toLong()).toString(),
                    seq = seq.toLong(),
                    payload = """{"content":"Launch marker %02d"}""".format(seq),
                    createdAt =
                        today
                            .minusDays((20 - seq) / 7L)
                            .atTime(12, 0)
                            .atZone(zone)
                            .toInstant()
                            .plusSeconds(seq.toLong())
                            .toString(),
                )
            } +
                historyEventWire(
                    id = HISTORY_LAST_EVENT,
                    seq = 21L,
                    type = "run.completed",
                    payload = "null",
                )
        app.fixture.setHistoryEvents(CHAT_PERSONAL, rows)
        app.responseGate.countDown()
        awaitListAndNames()
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Launch marker", partial = true)

        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        val query = compose.onNodeWithTag("conversation_find_query")
        query.performTextInput("Launch marker")
        compose.waitUntilExactlyOneExists(hasFindMatchCount(20), 10_000)
        compose.onNodeWithText("Today").assertIsDisplayed()

        compose
            .onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag("conversation_find")))
            .performScrollToKey(targetId)
        val targetRow = compose.onNodeWithText("Launch marker 01", substring = true)
        targetRow.assertIsDisplayed().performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_find_hit"), 10_000)

        recreateAt("en-rUS-w412dp-h300dp", "conversation")

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("conversation_find").assertIsDisplayed()
        query.assertTextContains("Launch marker")
        awaitText("Launch marker 01", partial = true)
        targetRow.assertIsDisplayed().assertIsFocused()
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w412dp-h840dp",
        application = ArtifactWorkflowResourcesApplication::class,
    )
    fun chatResourcesRevealsOffscreenWorkflowAndRelatedRowsAfterWindowShrink() =
        withHardwareKeyboard {
            val list = openAutomationAndRelatedResources(extraFiles = 14)

            list.performScrollToKey("workflow:$WORKFLOW_RELEASE")
            val workflowRow = compose.onNodeWithText(WORKFLOW_TITLE).assertIsDisplayed()
            workflowRow.performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("workflow_detail"), 10_000)

            recreateAt("en-rUS-w412dp-h300dp", "workflow_detail")
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            workflowRow.assertIsDisplayed().assertIsFocused()

            list.performScrollToKey("related:$CHAT_IN_PROJECT")
            val relatedRow = compose.onNodeWithText(RELATED_TITLE).assertIsDisplayed()
            relatedRow.performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)

            recreateAt("en-rUS-w412dp-h280dp", "conversation")
            compose.onNodeWithContentDescription("Back").performClick()
            relatedRow.assertIsDisplayed().assertIsFocused()
        }

    @Test
    @Config(
        qualifiers = "en-rUS-w412dp-h840dp",
        application = ArtifactWorkflowResourcesApplication::class,
    )
    fun chatResourcesFallsBackToNearestVisibleRowWhenRelatedRowDisappears() = withHardwareKeyboard {
        val hideRelated = AtomicBoolean(false)
        val list = openAutomationAndRelatedResources(hideRelated = hideRelated)

        list.performScrollToKey("related:$CHAT_IN_PROJECT")
        compose.onNodeWithText(RELATED_TITLE).assertIsDisplayed().performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)

        hideRelated.set(true)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(RELATED_TITLE).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText(WORKFLOW_TITLE).assertIsDisplayed().assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun chatListUndoTimeoutRestoresListFocusInsteadOfSettings() = withHardwareKeyboard {
        val undo = archivePersonalChatFromInbox()
        undo.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()

        advanceUndoTimeBy(5_500)
        undo.assertDoesNotExist()
        compose.onNodeWithTag("chat_list").assertIsFocused()
        compose.onNodeWithContentDescription("Settings").assertIsNotFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun chatListUndoDismissRestoresOriginatingRowWhenVisibleOrListWhenGone() =
        withHardwareKeyboard {
            // Archive CHAT_PERSONAL in Inbox, then view Archived where CHAT_PERSONAL is visible.
            archivePersonalChatFromInbox()
            val archivedRow = openArchivedFilter()

            val dismiss = compose.onNodeWithContentDescription("Dismiss")
            dismissByKeyboard(dismiss)
            archivedRow.assertIsDisplayed().assertIsFocused()

            // Now unarchive CHAT_PERSONAL while on Archived so the row leaves the list.
            archivedRow.performTouchInput { longClick() }
            compose.onNodeWithText("Unarchive chat").performClick()
            compose.waitUntilExactlyOneExists(hasText("Undo") and isEnabled(), 10_000)
            archivedRow.assertDoesNotExist()

            dismissByKeyboard(dismiss)
            compose.onNodeWithTag("chat_list").assertIsFocused()
            compose.onNodeWithContentDescription("Settings").assertIsNotFocused()
        }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun chatListUndoTimeoutPreservesManualFocusAndConversationUndoDismissRestoresActions() =
        withHardwareKeyboard {
            // Manual focus move off the list Undo Snackbar is preserved when it times out.
            val undo = archivePersonalChatFromInbox()
            undo.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val otherControl =
                compose
                    .onNodeWithContentDescription("Filter")
                    .performSemanticsAction(SemanticsActions.RequestFocus)
                    .assertIsFocused()

            advanceUndoTimeBy(5_500)
            undo.assertDoesNotExist()
            otherControl.assertIsFocused()

            // Conversation Undo Snackbar Dismiss restores focus to Chat actions.
            openArchivedFilter().performClick()
            awaitText("Native history reply")

            compose.onNodeWithContentDescription("Chat actions").performClick()
            compose.onNodeWithText("Manage chat").performClick()
            compose.onNodeWithText("Unarchive chat").performClick()
            val conversationFeedback = hasAnyAncestor(hasTestTag("conversation_feedback"))
            compose.waitUntilExactlyOneExists(
                hasText("Undo") and conversationFeedback and isEnabled(),
                10_000,
            )
            dismissByKeyboard(
                compose.onNode(hasContentDescription("Dismiss") and conversationFeedback),
            )
            compose.onNodeWithContentDescription("Chat actions").assertIsFocused()
        }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun inlineArtifactLinksInTableAndDuplicateOccurrencesOpenInAppPreviewAndReturnFocus() =
        withHardwareKeyboard {
            val fixture = ArtifactApiFixture(app.fixture)
            fixture.install()
            val body =
                """
                /artifacts/artifacts2.md

                [Open summary again](/artifacts/artifacts2.md)

                | Artifact |
                | --- |
                | /artifacts/artifacts2.md |
                | https://pv-demo.okou.app/ |
                """
                    .trimIndent()
            app.fixture.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        id = UUID(0, 1L).toString(),
                        seq = 1L,
                        payload = """{"content":"${body.replace("\n", "\\n")}"}""",
                    ),
                    historyEventWire(
                        id = HISTORY_LAST_EVENT,
                        seq = 2L,
                        type = "run.completed",
                        payload = "null",
                    ),
                ),
            )
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            compose.onNodeWithText(fixture.sourceTitle).performClick()
            awaitText("Open summary again")

            val summaryFirstLine = fixture.summaryBody.lineSequence().first().substringAfter(". ")
            listOf("Open summary again", "/artifacts/artifacts2.md").forEach { label ->
                compose.onNodeWithText(label).performFirstLinkClick()
                awaitText(summaryFirstLine, partial = true)
                assertNull(
                    "Expected in-app preview for $label",
                    shadowOf(compose.activity).nextStartedActivity,
                )
                compose.onNodeWithContentDescription("Back").performClick()
                awaitText(label)
                compose.onNode(linkMatcher(label), useUnmergedTree = true).assertIsFocused()
            }

            val capabilityUrl = "https://pv-demo.okou.app/"
            compose.onNodeWithText(capabilityUrl).performFirstLinkClick()
            awaitText("pv-demo.okou.app")
            compose.activityRule.scenario.recreate()
            awaitText("pv-demo.okou.app")
            // Simulate losing the in-memory visit that owns the capability URL.
            compose.runOnIdle { ready.chatArtifacts.showArtifactVisit(null) }
            compose.activityRule.scenario.recreate()
            awaitText(capabilityUrl)
            compose.onNode(linkMatcher(capabilityUrl), useUnmergedTree = true).assertIsFocused()
        }

    private fun recreateAt(qualifiers: String, expectedTag: String) {
        RuntimeEnvironment.setQualifiers(qualifiers)
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasTestTag(expectedTag), 10_000)
    }

    private fun openAutomationAndRelatedResources(
        extraFiles: Int = 0,
        hideRelated: AtomicBoolean = AtomicBoolean(false),
    ): SemanticsNodeInteraction {
        val fixture = ArtifactApiFixture(app.fixture, extraFiles = extraFiles)
        fixture.install()
        WorkflowApiFixture(chats = app.fixture).releaseTitle = WORKFLOW_TITLE
        installAutomationAndRelatedHistory(fixture.sourceTitle, hideRelated)
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        runBlocking {
            val store = ready.chats.cache
            val checkpoint =
                ConversationHistorySync(app.fixture.service).synchronize(CHAT_PERSONAL, null)
            val now = System.currentTimeMillis()
            store.saveHistory(checkpoint, now)
            store.saveWorkflowResources(
                CHAT_PERSONAL,
                ConfirmedWorkflowResources(
                    listOf(WorkflowResource(WORKFLOW_RELEASE, WORKFLOW_TITLE)),
                    now,
                ),
            )
        }
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        val catalog = chatCatalog
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                val state = catalog.value
                state.workflows.confirmedIds == setOf(WORKFLOW_RELEASE) &&
                    !state.workflows.checking &&
                    state.relatedChats.confirmed?.communicating != null &&
                    !state.relatedChats.checking &&
                    state.reading == null
            }
        }
        return compose.onNodeWithTag("chat_resources_list")
    }

    private fun archivePersonalChatFromInbox(): SemanticsNodeInteraction {
        val events = app.fixture.rowEventTail()
        var seq = 24L
        app.fixture.commandResponse = { request ->
            val kind =
                when (request.requestUrl?.encodedPath) {
                    "/api/chat-threads/$CHAT_PERSONAL/archive" -> "archived"
                    "/api/chat-threads/$CHAT_PERSONAL/unarchive" -> "unarchived"
                    else -> null
                }
            kind?.let {
                val nextSeq = seq++
                events.add(nextSeq to request.rowEvent(nextSeq, CHAT_PERSONAL, it))
                httpStatusResponse(204)
            }
        }
        app.responseGate.countDown()
        awaitListAndNames()
        compose.onNodeWithTag("chat_$CHAT_PERSONAL").performTouchInput { longClick() }
        compose.onNodeWithText("Archive chat").performClick()
        compose.waitUntilExactlyOneExists(hasText("Undo") and isEnabled(), 10_000)
        return compose.onNodeWithText("Undo")
    }

    private fun openArchivedFilter(): SemanticsNodeInteraction {
        compose.onNodeWithContentDescription("Filter").performClick()
        compose.onNodeWithText("Archived").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat_$CHAT_PERSONAL"), 10_000)
        return compose.onNodeWithTag("chat_$CHAT_PERSONAL")
    }

    private fun dismissByKeyboard(control: SemanticsNodeInteraction) {
        control.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        control.performKeyInput { pressKey(Key.Enter) }
        control.assertDoesNotExist()
    }

    private fun linkMatcher(label: String) =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker) and
            hasAnyAncestor(hasText(label))

    private fun installAutomationAndRelatedHistory(
        sourceTitle: String,
        hideRelated: AtomicBoolean,
    ) {
        val events = app.fixture.events
        app.fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") != null) events(request)
            else
                jsonResponse(
                    """{"events":[${chatEventWire(title = sourceTitle)},${chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 23,
                        thread = CHAT_IN_PROJECT,
                        title = RELATED_TITLE,
                    )}],"hasMore":false}""",
                )
        }
        val beforeHistory = app.fixture.historyRows
        app.fixture.historyCatchUp = { jsonResponse("""{"events":{},"notFoundThreads":[]}""") }
        app.fixture.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) beforeHistory(request)
            else {
                val launch =
                    historyEventWire(
                        id = HISTORY_RUN,
                        seq = 1,
                        type = "input.automation",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":"$WORKFLOW_TITLE"}]}}""",
                    )
                val rows =
                    if ((url.queryParameter("sinceSeqId")?.toLong() ?: 0L) == 0L)
                        "$launch,${historyEventWire(type = "run.completed", payload = "null")}"
                    else ""
                jsonResponse(
                    """{"rows":[$rows],"cursor":{"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37},"hasMore":false}""",
                )
            }
        }
        val beforeCommand = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_PERSONAL/relations/children" ->
                    jsonResponse("""{"items":[]}""")
                "/api/chat-threads/$CHAT_PERSONAL/relations/communications" ->
                    jsonResponse(
                        if (hideRelated.get()) """{"items":[]}"""
                        else
                            """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"$RELATED_TITLE","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}""",
                    )
                else -> beforeCommand(request)
            }
        }
    }

    private fun awaitListAndNames() {
        awaitText("Personal chat")
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                val state =
                    ViewModelProvider(compose.activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready
                        ?.chats
                        ?.uiState
                        ?.value ?: return@runOnIdle false
                state.confirmedAt != null &&
                    state.projectsPhase != ChatReadPhase.Loading &&
                    state.indicatorsPhase != ChatReadPhase.Loading
            }
        }
    }

    private fun advanceUndoTimeBy(millis: Long) {
        compose.runOnIdle { ShadowSystemClock.advanceBy(Duration.ofMillis(millis)) }
        compose.mainClock.advanceTimeBy(millis)
    }

    private fun withHardwareKeyboard(run: () -> Unit) = compose.withKeyboardInput {
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            run()
        } finally {
            if (RuntimeEnvironment.getQualifiers() != originalQualifiers) {
                RuntimeEnvironment.setQualifiers(originalQualifiers)
            }
        }
    }
}
