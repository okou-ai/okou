package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class HistoryMarkdownLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun touchFindCompletesTimelinePositioningBeforeScrollingToAnOffscreenCell() {
        val target = ConversationFindTarget("reply", null)
        val horizontal = ScrollState(0)
        val ready = mutableStateOf(false)
        var offsetAtPositioning = -1
        val reveal: suspend (LayoutCoordinates) -> Unit = {
            offsetAtPositioning = horizontal.value
            target.finishPositioning()
        }
        compose.setContent {
            MaterialTheme {
                Row(Modifier.width(160.dp).horizontalScroll(horizontal)) {
                    Spacer(Modifier.width(240.dp))
                    val hit =
                        ConversationFindHighlight(
                            target,
                            reveal.takeIf { ready.value && !target.positioned },
                        )
                    Text("Launch", Modifier.width(120.dp).conversationFindHighlight(hit))
                }
            }
        }

        compose.runOnIdle {
            assertEquals(-1, offsetAtPositioning)
            ready.value = true
        }
        compose.onNodeWithText("Launch").assertIsDisplayed().assertIsNotFocused()
        compose.runOnIdle {
            assertTrue(target.positioned)
            assertEquals(0, offsetAtPositioning)
            assertTrue(horizontal.value > 0)
        }
    }

    @Test
    fun keyboardFindFocusesOnlyTheMatchingNestedParagraph() = compose.withKeyboardInput {
        val sibling = "Build passed"
        val match = "Confirm the release owner."
        val source = "1. Review the rollout\n   - $sibling\n   - $match\n2. Notify the team"
        val start = source.indexOf(match)
        val target = reply(source).workspaceSearchTarget(start until start + match.length, false)
        compose.setContent {
            MaterialTheme {
                HistoryMarkdown(
                    source,
                    MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "reply",
                    artifactTurnKey = "reply",
                    highlight = ConversationFindHighlight(target, reveal = {}),
                )
            }
        }
        val focused = hasTestTag("conversation_find_hit") and isFocused()
        compose.waitUntilExactlyOneExists(focused, 5_000)
        compose.onNode(focused).assertIsDisplayed().assertTextEquals(match)
        compose.onNodeWithText(sibling).assertIsDisplayed()
    }

    private fun reply(source: String) =
        HistoryMessage(
            "reply",
            null,
            HistoryRole.Assistant,
            listOf(HistoryBlock(HistoryBlockKind.Text, source)),
        )

    @Test
    fun conversationMarkdownUsesItsFormattedHeightOnTheFirstLayout() {
        val source = "# Title\n${"\n".repeat(8)}**Subtitle**"
        val replyHeights = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(160.dp).onSizeChanged { replyHeights += it.height }) {
                    HistoryMarkdown(
                        source,
                        MaterialTheme.typography.bodyLarge,
                        artifacts = null,
                        messageId = "reply",
                        artifactTurnKey = "reply",
                    )
                }
            }
        }
        compose.waitUntilExactlyOneExists(hasText("Title"), 5_000)
        compose.runOnIdle {
            assertEquals(listOf(replyHeights.last()), replyHeights)
        }
    }
}
