package ai.okou.android.chat

import androidx.compose.ui.text.*
import org.commonmark.node.*
import org.junit.Assert.*
import org.junit.Test

class ConversationMarkdownMathTest {
    @Test
    fun mathFencePreservesCopyAndFindWithoutExposingAFullCodeCard() {
        val formula = "\\sqrt{x_1}"
        val closed = "```MaTh\n$formula\n```"
        for (source in listOf(closed, "```math\n$formula")) {
            assertEquals(formula, conversationMarkdownForCopy(source, "Image"))
            assertEquals(
                formula,
                conversationMarkdownFindPassages(source, false, emptyMap()).single().text,
            )
            assertNull(conversationMarkdownCode(source, "0"))
        }
    }

    @Test
    fun workspaceSearchFocusesTheReplyWhenOnlyALinkDefinitionMatches() {
        val keyword = "release-notes"
        val source = "Read the [guide][docs].\n\n[docs]: https://example.com/$keyword"
        val start = source.indexOf(keyword)
        val message = reply(source)
        val target = message.workspaceSearchTarget(start until start + keyword.length, false)
        assertEquals(message.id, target.id)
        assertNull(target.markdownBlockPath)
    }

    private fun reply(source: String, id: String = "reply", runId: String? = null) =
        testReply(source, id = id, runId = runId)
}
