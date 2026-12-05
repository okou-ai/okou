package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.historyEventWire
import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.width
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationTriggerLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun triggerSourceExtendsIntoTheEndGutterAndRetainsFullText() {
        val title = "Release checklist with a long name that must fit beside the source icons"
        val body =
            "A new email arrived with subject \"This full subject remains accessible even when its line is too long\"."
        val id = HISTORY_RUN
        val entry = workflowTriggerMessage(id, title, body)
        val available = mutableStateOf(true)
        var opened: ConversationLink? = null
        compose.setContent {
            OkouTheme {
                LazyColumn(
                    Modifier.width(412.dp),
                    contentPadding = PaddingValues(horizontal = 24.dp),
                ) {
                    item {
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
            }
        }
        val sourceTag = "trigger_source_$id"
        val source = compose.onNodeWithTag(sourceTag)
        val bubble = compose.onNodeWithTag("message_body_$id")
        val sourceBounds = source.getUnclippedBoundsInRoot()
        val bubbleBounds = bubble.getUnclippedBoundsInRoot()
        assertEquals(bubbleBounds.right + 8.dp, sourceBounds.right)
        assertEquals(8.dp, bubbleBounds.top - sourceBounds.bottom)
        val messageBounds = compose.onNodeWithTag("message_$id").getUnclippedBoundsInRoot()
        val cap = messageBounds.width * .85f + 1.dp
        assertTrue(sourceBounds.left >= messageBounds.right - cap)
        assertTrue(sourceBounds.width <= cap + 8.dp)
        assertTrue(bubbleBounds.width <= cap)
        source.assertTouchHeightIsEqualTo(48.dp)
        val label = "Event trigger · $title"
        val labelBounds =
            compose.onNodeWithText(label, useUnmergedTree = true).getUnclippedBoundsInRoot()
        // Leading 8dp action padding + 16dp icon + 8dp gap = 32dp; trailing 8dp gap + 16dp chevron
        // = 24dp.
        assertEquals(32.dp, labelBounds.left - sourceBounds.left)
        assertEquals(24.dp, bubbleBounds.right - labelBounds.right)
        for (text in listOf(label, body)) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(
                SemanticsActions.GetTextLayoutResult,
            ) {
                assertTrue(it(layouts))
            }
            val layout = layouts.single()
            assertEquals(1, layout.lineCount)
            assertTrue(layout.isLineEllipsized(0))
            assertEquals(if (text == label) 14.sp else 16.sp, layout.layoutInput.style.fontSize)
            assertEquals(if (text == label) 20.sp else 28.sp, layout.layoutInput.style.lineHeight)
        }
        source.performTouchInput { down(Offset(right - 2f, centerY)) }
        compose.runOnIdle { assertEquals(null, opened) }
        source.performTouchInput { cancel() }
        compose.runOnIdle { assertEquals(null, opened) }
        source.performTouchInput {
            down(Offset(right - 2f, centerY))
            up()
        }
        compose.runOnIdle {
            assertEquals(ConversationLink.Workflow(WORKFLOW_RELEASE), opened)
            available.value = false
        }
        compose.onNode(hasTestTag(sourceTag) and hasClickAction()).assertDoesNotExist()
        val staticBounds = source.getUnclippedBoundsInRoot()
        assertEquals(bubbleBounds.right, staticBounds.right)
        assertTrue(staticBounds.height in 28.dp..47.dp)
        compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun triggerSourceMirrorsEndGutterExtensionInRtl() {
        val id = HISTORY_RUN
        val title = "Release checklist"
        val entry = workflowTriggerMessage(id, title, "This workflow started on schedule.")
        val available = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme {
                    LazyColumn(
                        Modifier.width(412.dp),
                        contentPadding = PaddingValues(horizontal = 24.dp),
                    ) {
                        item {
                            ConversationMessageRow(
                                entry,
                                links =
                                    ConversationLinkActions(
                                        open = { _, _ -> },
                                        restoreKey = null,
                                        restored = {},
                                        canOpenTrigger = { available.value },
                                    ),
                            )
                        }
                    }
                }
            }
        }
        val source = compose.onNodeWithTag("trigger_source_$id")
        val bubble = compose.onNodeWithTag("message_body_$id")
        val sourceBounds = source.getUnclippedBoundsInRoot()
        val bubbleBounds = bubble.getUnclippedBoundsInRoot()
        assertEquals(bubbleBounds.left - 8.dp, sourceBounds.left)
        val label = "Scheduled trigger · $title"
        val labelBounds =
            compose.onNodeWithText(label, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(32.dp, sourceBounds.right - labelBounds.right)
        assertEquals(24.dp, labelBounds.left - bubbleBounds.left)

        compose.runOnIdle { available.value = false }
        val staticBounds = source.getUnclippedBoundsInRoot()
        assertEquals(bubbleBounds.left, staticBounds.left)
    }

    @Test
    fun focusedTriggerRetainsFocusWhenBecomingUnavailableWithoutGrabbingUnfocusedTrigger() {
        val focusedId = HISTORY_RUN
        val unfocusedId = "22222222-2222-4222-8222-222222222222"
        val focusedEntry = workflowTriggerMessage(focusedId, "First", "First body")
        val unfocusedEntry = workflowTriggerMessage(unfocusedId, "Second", "Second body")
        val available = mutableStateOf(true)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            compose.setContent {
                OkouTheme {
                    Column(Modifier.width(412.dp).padding(horizontal = 24.dp)) {
                        val links =
                            ConversationLinkActions(
                                open = { _, _ -> },
                                restoreKey = null,
                                restored = {},
                                canOpenTrigger = { available.value },
                            )
                        ConversationMessageRow(focusedEntry, links = links)
                        ConversationMessageRow(unfocusedEntry, links = links)
                        Box(Modifier.size(16.dp).focusable().testTag("other_focus"))
                    }
                }
            }
            val focusedTag = "trigger_source_$focusedId"
            val unfocusedTag = "trigger_source_$unfocusedId"
            val focusedNode = compose.onNodeWithTag(focusedTag)
            val unfocusedNode = compose.onNodeWithTag(unfocusedTag)
            focusedNode.performSemanticsAction(SemanticsActions.RequestFocus)
            focusedNode.assertIsFocused()
            unfocusedNode.assertIsNotFocused()

            compose.runOnIdle { available.value = false }
            compose.onNode(hasTestTag(focusedTag) and hasClickAction()).assertDoesNotExist()
            focusedNode.assertIsFocused()
            unfocusedNode.assert(isNotFocusable())

            compose
                .onNodeWithTag("other_focus")
                .performSemanticsAction(SemanticsActions.RequestFocus)
            compose.onNodeWithTag("other_focus").assertIsFocused()
            focusedNode.assert(isNotFocusable())
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun narrowEndAlignedInlineActionAlignsContentToEndEdgeWithinMinimumTouchWidth() {
        compose.setContent {
            OkouTheme {
                Box(Modifier.width(200.dp).padding(horizontal = 24.dp)) {
                    Column(
                        Modifier.width(152.dp).testTag("end_column"),
                        horizontalAlignment = Alignment.End,
                    ) {
                        ConversationTextAction(
                            onClick = {},
                            modifier = Modifier.testTag("narrow_end_action"),
                            endAligned = true,
                        ) {
                            Box(Modifier.size(16.dp).testTag("narrow_content"))
                        }
                    }
                }
            }
        }
        val columnBounds = compose.onNodeWithTag("end_column").getUnclippedBoundsInRoot()
        val action = compose.onNodeWithTag("narrow_end_action")
        val actionBounds = action.getUnclippedBoundsInRoot()
        val contentBounds =
            compose
                .onNodeWithTag("narrow_content", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        action.assertHeightIsEqualTo(48.dp)
        assertEquals(48.dp, actionBounds.width)
        assertEquals(columnBounds.right + 8.dp, actionBounds.right)
        assertEquals(columnBounds.right, contentBounds.right)
    }

    private fun workflowTriggerMessage(
        id: String,
        title: String,
        body: String,
    ): ConversationMessage {
        val payload =
            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":${JsonPrimitive(title)}},{"type":"text","text":${JsonPrimitive(body)}}]}}"""
        val event =
            HistoryEvent.decode(
                historyEventWire(id, 1, type = "input.automation", payload = payload),
            )
        val transcript =
            projectHistory(HistoryCheckpoint(CHAT_PERSONAL, listOf(event), HistoryCursor(id, 1)))
        return ConversationMessage(transcript.messages.single())
    }
}
