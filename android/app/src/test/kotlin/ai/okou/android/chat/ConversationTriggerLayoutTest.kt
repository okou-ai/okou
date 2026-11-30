package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.historyEventWire
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    fun triggerSourceAndSingleLineBubbleShareTheRightEdgeAndRetainTheirFullText() {
        val title = "Release checklist with a long name that must fit beside the source icons"
        val body =
            "A new email arrived with subject \"This full subject remains accessible even when its line is too long\"."
        val id = HISTORY_RUN
        val payload =
            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":"$title"},{"type":"text","text":${JsonPrimitive(body)}}]}}"""
        val event =
            HistoryEvent.decode(
                historyEventWire(id, 1, type = "input.automation", payload = payload),
            )
        val transcript =
            projectHistory(HistoryCheckpoint(CHAT_PERSONAL, listOf(event), HistoryCursor(id, 1)))
        val entry = ConversationMessage(transcript.messages.single())
        val available = mutableStateOf(true)
        var opened: ConversationLink? = null
        compose.setContent {
            OkouTheme {
                Box(Modifier.width(364.dp)) {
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
        val sourceTag = "trigger_source_$id"
        val source = compose.onNodeWithTag(sourceTag)
        val bubble = compose.onNodeWithTag("message_body_$id")
        val sourceBounds = source.getUnclippedBoundsInRoot()
        val bubbleBounds = bubble.getUnclippedBoundsInRoot()
        assertEquals(sourceBounds.right, bubbleBounds.right)
        assertEquals(8.dp, bubbleBounds.top - sourceBounds.bottom)
        val messageBounds = compose.onNodeWithTag("message_$id").getUnclippedBoundsInRoot()
        val cap = (messageBounds.right - messageBounds.left) * .85f + 1.dp
        assertTrue(sourceBounds.right - sourceBounds.left <= cap)
        assertTrue(bubbleBounds.right - bubbleBounds.left <= cap)
        source.assertTouchHeightIsEqualTo(48.dp)
        val label = "Event trigger · $title"
        for (text in listOf(label, body)) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(
                SemanticsActions.GetTextLayoutResult,
            ) {
                it(layouts)
            }
            val layout = layouts.single()
            assertEquals(1, layout.lineCount)
            assertTrue(layout.isLineEllipsized(0))
            assertEquals(if (text == label) 14.sp else 16.sp, layout.layoutInput.style.fontSize)
            assertEquals(if (text == label) 20.sp else 28.sp, layout.layoutInput.style.lineHeight)
        }
        source.performClick()
        compose.runOnIdle {
            assertEquals(ConversationLink.Workflow(WORKFLOW_RELEASE), opened)
            available.value = false
        }
        compose.onNode(hasTestTag(sourceTag) and hasClickAction()).assertDoesNotExist()
        compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
    }
}
