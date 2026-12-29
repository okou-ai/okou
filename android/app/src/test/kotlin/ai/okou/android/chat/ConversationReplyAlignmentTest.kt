package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.feature.conversation.R as ConversationR
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.width
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w400dp-h1600dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationReplyAlignmentTest : ActivityComposeFixture() {
    private val pageWidth = 360.dp

    @Composable
    private fun ReplyColumn(content: @Composable ColumnScope.() -> Unit) {
        val modifier =
            Modifier.width(pageWidth)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ConversationPageInset)
        Box(modifier) { Column(Modifier.fillMaxWidth(), content = content) }
    }

    @Test
    fun fallbackTextKeepsSixDpInsetWhileEarlierCompactUserAndShareRowsKeepZeroExtraInset() {
        val historyMessage =
            HistoryMessage(
                id = "fallback-1",
                runId = "run-1",
                role = HistoryRole.Assistant,
                blocks =
                    listOf(
                        HistoryBlock(HistoryBlockKind.Error, "Fallback error copy"),
                        HistoryBlock(HistoryBlockKind.Unsupported, ""),
                    ),
            )
        val fallbackReply = ConversationMessage(historyMessage)
        val replyWithEarlier =
            ConversationMessage(
                results = listOf(testReply("Latest reply text", id = "latest-1")),
                work = listOf(testReply("Earlier step text", id = "earlier-1")),
                summary = ReplySummary(ReplyPhase.Completed, 0L, 30_000L),
            )
        fun row(id: String, role: HistoryRole, text: String) =
            ConversationMessage(HistoryMessage(id, null, role, textBlocks(text)))
        val systemMessage = row("system-1", HistoryRole.System, "System notice text")
        val userMessage = row("user-1", HistoryRole.User, "User prompt text")
        val shareMessage = testReply("Shared prose text", id = "share-1")

        compose.setSystemThemedContent {
            ReplyColumn {
                ConversationMessageRow(fallbackReply)
                ConversationMessageRow(replyWithEarlier)
                ConversationMessageRow(systemMessage)
                ConversationMessageRow(userMessage)
                ConversationShareMessage(shareMessage)
            }
        }

        tag("conversation_reply_summary").assertIsDisplayed().clickAndSettle()

        val fallbackError = text("Fallback error copy").displayedBounds()
        val unsupportedLabel = compose.activity.getString(ConversationR.string.history_unsupported)
        val unsupported = text(unsupportedLabel).displayedBounds()
        val earlierProse = text("Earlier step text").displayedBounds()
        val systemProse = text("System notice text").displayedBounds()
        val userBubble = tag("message_body_user-1").displayedBounds()
        val shareProse = text("Shared prose text").displayedBounds()

        assertApproxDp(ConversationPageInset + ReplyBodyInset, fallbackError.left)
        assertApproxDp(ConversationPageInset + ReplyBodyInset, unsupported.left)
        assertApproxDp(ConversationPageInset + ReplyAvatarSize + ReplyBodyInset, earlierProse.left)
        assertApproxDp(ConversationPageInset, systemProse.left)
        assertApproxDp(pageWidth - ConversationPageInset, userBubble.right)
        assertApproxDp(ConversationPageInset, shareProse.left)
    }
}
