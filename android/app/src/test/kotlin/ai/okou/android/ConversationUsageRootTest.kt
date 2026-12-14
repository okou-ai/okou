package ai.okou.android

import androidx.activity.ComponentDialog
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h780dp",
    application = ChatListApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationUsageRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp-420dpi")
    fun aColdUsageReadReservesItsSlotAndUsesTheSettledBreakdown() {
        val usage = ConversationUsageApiFixture(app.fixture)
        val release = CountDownLatch(1)
        usage.beforeUsage = { check(release.await(15, TimeUnit.SECONDS)) }
        val actions = compose.onNodeWithTag("conversation_reply_actions")
        val initialBounds =
            try {
                app.responseGate.countDown()
                awaitText("Personal chat")
                compose.onNodeWithText("Personal chat").performClick()
                awaitText(USAGE_REPLY)
                waitUntilMainIdle(8_000) { usage.reads.isNotEmpty() }
                compose.mainClock.advanceTimeBy(300)
                compose.onNodeWithContentDescription("Credit usage").assertDoesNotExist()
                compose.onNodeWithContentDescription("Share reply").assertIsDisplayed()
                actions.getUnclippedBoundsInRoot()
            } finally {
                release.countDown()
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
                historyEventWire(
                    "51385000-0000-4000-8000-000000000011",
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Stop this run"}]}}""",
                ),
                historyEventWire(HISTORY_LAST_EVENT, 2, type = "run.cancelled", payload = "null"),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("148")
        val stopped = compose.onNodeWithTag("conversation_stopped").getUnclippedBoundsInRoot()
        val actions = compose.onNodeWithTag("conversation_reply_actions").getUnclippedBoundsInRoot()
        assertEquals(24.dp, stopped.bottom - stopped.top)
        assertEquals(4.dp, actions.top - stopped.bottom)
    }

    @Test
    fun dismissingCreditUsagePanelReturnsKeyboardFocusToUsageAction() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            ConversationUsageApiFixture(app.fixture)
            compose.activityRule.scenario.recreate()
            app.responseGate.countDown()
            awaitText("Personal chat")
            compose.onNodeWithText("Personal chat").performClick()
            awaitText("148")

            val trigger = compose.onNodeWithContentDescription("Credit usage")
            trigger.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            trigger.performClick()
            awaitText("Total credits")
            compose.onNodeWithText("Credit usage").assertIsFocused()

            val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() as ComponentDialog }
            compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithTag("conversation_credit_usage_panel").assertDoesNotExist()
            trigger.assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun extraSmallReplyActionsUseCompactPitchCenterGlyphsAndTrimFinishSpacing() {
        ConversationUsageApiFixture(app.fixture)
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("148")
        compose.waitUntilExactlyOneExists(hasContentDescription("Fork from here"), 10_000)

        val reply = compose.onNodeWithText(USAGE_REPLY).getUnclippedBoundsInRoot()
        val actions = compose.onNodeWithTag("conversation_reply_actions").getUnclippedBoundsInRoot()
        val copyButton = compose.onNode(hasContentDescription("Copy reply") and hasClickAction())
        val copyGlyph =
            compose.onNode(
                hasContentDescription("Copy reply") and !hasClickAction(),
                useUnmergedTree = true,
            )
        val shareButton = compose.onNode(hasContentDescription("Share reply") and hasClickAction())
        val forkButton =
            compose.onNode(hasContentDescription("Fork from here") and hasClickAction())
        val usageButton = compose.onNodeWithContentDescription("Credit usage")
        val usageText = compose.onNodeWithText("148", useUnmergedTree = true)
        val finishMark =
            compose.onNodeWithTag("conversation_finish_mark").getUnclippedBoundsInRoot()

        assertEquals(4f, (actions.top - reply.bottom).value, 1f)
        assertEquals(32.dp, actions.bottom - actions.top)
        copyButton.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        shareButton.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        forkButton.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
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
        assertEquals(0f, (usageButtonBounds.left - forkButtonBounds.right).value, 1f)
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
                historyEventWire(
                    "51385000-0000-4000-8000-000000000011",
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$longPrompt"}]}}""",
                ),
                historyEventWire(HISTORY_LAST_EVENT, 2, type = "run.failed", payload = "null"),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("148")

        val viewport = compose.onNodeWithTag("conversation").getUnclippedBoundsInRoot()
        val card = compose.onNodeWithTag("message_$HISTORY_LAST_EVENT").getUnclippedBoundsInRoot()
        val actions = compose.onNodeWithTag("conversation_reply_actions").getUnclippedBoundsInRoot()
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
                historyEventWire(
                    "51385000-0000-4000-8000-000000000011",
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$longPrompt"}]}}""",
                ),
                historyEventWire(HISTORY_LAST_EVENT, 2, type = "run.failed", payload = "null"),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("This run couldn’t finish")
        compose.waitUntilDoesNotExist(hasTestTag("conversation_reply_actions"), 8_000)

        val viewport = compose.onNodeWithTag("conversation").getUnclippedBoundsInRoot()
        val card = compose.onNodeWithTag("message_$HISTORY_LAST_EVENT").getUnclippedBoundsInRoot()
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
                historyEventWire(
                    promptId,
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Complete without reply"}]}}""",
                ),
                historyEventWire(HISTORY_LAST_EVENT, 2, type = "run.completed", payload = "null"),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("148")

        val prompt = compose.onNodeWithTag("message_$promptId").getUnclippedBoundsInRoot()
        val header = compose.onNodeWithTag("conversation_reply_header").getUnclippedBoundsInRoot()
        val actions = compose.onNodeWithTag("conversation_reply_actions").getUnclippedBoundsInRoot()
        val finishMark =
            compose.onNodeWithTag("conversation_finish_mark").getUnclippedBoundsInRoot()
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
                historyEventWire(
                    "51385000-0000-4000-8000-000000000031",
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Silent run with no usage"}]}}""",
                ),
                historyEventWire(HISTORY_LAST_EVENT, 2, type = "run.completed", payload = "null"),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Silent run with no usage")
        compose.waitUntilDoesNotExist(hasTestTag("conversation_reply_actions"), 8_000)
        compose.onNodeWithTag("conversation_finish_mark").assertIsDisplayed()
        compose.onNodeWithTag("conversation_reply_actions").assertDoesNotExist()
        compose.onNodeWithTag("conversation_reply_header").assertDoesNotExist()
    }

    @Test
    fun steeredRunEndingWithTextlessCompletionAnchorsCreditUsageOnFinalTurn() {
        ConversationUsageApiFixture(app.fixture)
        val finalPromptId = "51385000-0000-4000-8000-000000000043"
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    "51385000-0000-4000-8000-000000000041",
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"First prompt"}]}}""",
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000042",
                    2,
                    payload = """{"content":"First steered reply"}""",
                ),
                historyEventWire(
                    finalPromptId,
                    3,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Final silent steer"}]}}""",
                ),
                historyEventWire(HISTORY_LAST_EVENT, 4, type = "run.completed", payload = "null"),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("148")

        compose.onAllNodes(hasTestTag("conversation_reply_header")).assertCountEquals(2)
        compose.onAllNodes(hasTestTag("conversation_reply_actions")).assertCountEquals(2)
        val finalPrompt = compose.onNodeWithTag("message_$finalPromptId").getUnclippedBoundsInRoot()
        val finalHeader =
            compose
                .onAllNodes(hasTestTag("conversation_reply_header"))[0]
                .getUnclippedBoundsInRoot()
        val usageBounds =
            compose.onNodeWithContentDescription("Credit usage").getUnclippedBoundsInRoot()
        val copyBounds =
            compose
                .onNode(hasContentDescription("Copy reply") and hasClickAction())
                .getUnclippedBoundsInRoot()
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
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(HISTORY_LAST_EVENT, 1, type = "run.completed", payload = "null"),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("148")

        val header = compose.onNodeWithTag("conversation_reply_header").getUnclippedBoundsInRoot()
        val actions = compose.onNodeWithTag("conversation_reply_actions").getUnclippedBoundsInRoot()
        val finishMark =
            compose.onNodeWithTag("conversation_finish_mark").getUnclippedBoundsInRoot()
        assertEquals(4f, (actions.top - header.bottom).value, 1f)
        assertEquals(16f, (finishMark.top - actions.bottom).value, 1f)
        compose.onNodeWithContentDescription("Credit usage").performClick()
        awaitText("Total credits")
    }

    @Test
    fun promptlessCompletedTurnHidesActionBarWhenUsageResolvesEmpty() {
        ConversationUsageApiFixture(app.fixture, emptyRuns = true)
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(HISTORY_LAST_EVENT, 1, type = "run.completed", payload = "null"),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        compose.waitUntil("Promptless finish mark appears", 8_000) {
            compose
                .onAllNodes(hasTestTag("conversation_finish_mark"))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        compose.waitUntilDoesNotExist(hasTestTag("conversation_reply_actions"), 8_000)
        compose.onNodeWithTag("conversation_finish_mark").assertIsDisplayed()
        compose.onNodeWithTag("conversation_reply_actions").assertDoesNotExist()
        compose.onNodeWithTag("conversation_reply_header").assertDoesNotExist()
    }
}
