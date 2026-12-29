package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ConversationFindHighlight as FindHighlight
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w320dp-h840dp")
internal class ConversationMarkdownRichInlineLayoutTest : ActivityComposeFixture() {
    @Test
    @KeyboardInput
    fun keyboardFindFocusesOnlyTheMatchingNestedParagraph() {
        val sibling = "Build passed"
        val match = "Confirm the release owner."
        val source = "1. Review the rollout\n   - $sibling\n   - $match\n2. Notify the team"
        val start = source.indexOf(match)
        val message = testReply(source)
        val target = message.workspaceSearchTarget(start until start + match.length, false)
        compose.setContent {
            MaterialTheme { Reply(source, highlight = FindHighlight(target, reveal = {})) }
        }
        val focused = hasTestTag("conversation_find_hit") and isFocused()
        awaitMatch(focused, 5_000).assertIsDisplayed().assertTextEquals(match)
        text(sibling).assertIsDisplayed()
    }

    @Test
    fun conversationMarkdownUsesItsFormattedHeightOnTheFirstLayout() {
        val source = "# Title\n${"\n".repeat(8)}**Subtitle**"
        val replyHeights = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(160.dp).onSizeChanged { replyHeights += it.height }) {
                    Reply(source)
                }
            }
        }
        waitExists(hasText("Title"), 5_000)
        onIdle { assertEquals(listOf(replyHeights.last()), replyHeights) }
    }

    @Composable
    private fun Reply(
        source: String,
        links: ConversationLinkActions? = null,
        highlight: FindHighlight? = null,
        streaming: Boolean = false,
    ) =
        HistoryMarkdown(
            source,
            MaterialTheme.typography.bodyLarge,
            artifacts = null,
            messageId = "reply",
            artifactTurnKey = "reply",
            links = links,
            highlight = highlight,
            requireUrlTerminator = streaming,
        )
}
