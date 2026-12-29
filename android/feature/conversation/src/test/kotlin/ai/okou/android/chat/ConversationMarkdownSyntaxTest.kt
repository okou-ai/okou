package ai.okou.android.chat

import ai.okou.android.*
import android.util.AndroidRuntimeException
import android.webkit.WebView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

internal class ConversationMarkdownSyntaxTest : ContentComposeFixture() {
    @Test
    fun streamingClosedStrikethroughBareUrlPromotesImmediatelyWhileOpenTailWaits() {
        val source = "~~https://example.com/done~~\n\n~~https://example.com/pending"
        val links = recordingLinks()
        renderMarkdown(source, "strike-stream", links = links, requireUrlTerminator = true)
        val closed = text("https://example.com/done").annotatedText()
        assertEquals(1, closed.getLinkAnnotations(0, closed.length).size)
        val pending = text("~~https://example.com/pending").annotatedText()
        assertTrue(pending.getLinkAnnotations(0, pending.length).isEmpty())
    }

    @Test
    fun thematicBreakRendersMaterialHorizontalDividerAndReadableCopy() {
        val source = "Above\n\n---\n\nMiddle\n\n***\n\nBelow"
        renderMarkdown(source, "dividers")
        compose.onAllNodes(hasTestTag("conversation_markdown_divider")).assertCountEquals(2)
        compose.onAllNodes(hasText("────────", substring = true)).assertCountEquals(0)
        for (label in listOf("Above", "Middle", "Below")) text(label).assertIsDisplayed()
        assertTrue(conversationMarkdownForCopy(source, imageLabel = "Image").contains("────────"))
        val passages =
            conversationMarkdownFindPassages(source, artifactCards = false, imageNames = emptyMap())
        assertTrue(passages.none { it.text.contains("────────") })
    }

    private fun renderMarkdown(
        source: String,
        id: String,
        dark: Boolean = false,
        links: ConversationLinkActions? = null,
        requireUrlTerminator: Boolean = false,
        code: ConversationCodeBody? = null,
        highlight: ConversationFindHighlight? = null,
        wrapper: @Composable (@Composable () -> Unit) -> Unit = { it() },
    ) =
        compose.setOkouContent(dark) {
            wrapper {
                HistoryMarkdown(
                    source = source,
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = id,
                    artifactTurnKey = id,
                    highlight = highlight,
                    links = links,
                    code = code,
                    requireUrlTerminator = requireUrlTerminator,
                )
            }
        }

    private fun recordingLinks(opened: MutableList<ConversationLink> = mutableListOf()) =
        testLinkActions { link, _ ->
            opened += link
        }

    private fun SemanticsNodeInteraction.annotatedText(): AnnotatedString =
        fetchSemanticsNode().config[SemanticsProperties.Text].single()
}

@Implements(WebView::class)
class MissingWebViewProvider {
    companion object {
        @JvmStatic
        @Implementation
        fun getWebViewClassLoader(): ClassLoader = throw AndroidRuntimeException("Missing provider")
    }
}
