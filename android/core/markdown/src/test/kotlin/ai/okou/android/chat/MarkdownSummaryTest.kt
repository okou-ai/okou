package ai.okou.android.chat

import org.commonmark.node.HtmlBlock
import org.junit.Assert.*
import org.junit.Test

class MarkdownSummaryTest {
    @Test
    fun summaryMatchesKeepTheirOffsetsAcrossStylesAndSourceLines() {
        val source =
            "<details>\r\n<summary>\r\n  <b><i>&copy 2026</i></b>\r\n" +
                "  <code>&lt;app.apk&gt;</code>\r\n</summary>Body</details>\r\nAfter"
        val label = "© 2026 <app.apk>"
        fun excerpt(term: String, expected: String, offset: Int) {
            val start = source.indexOf(term)
            val result =
                workspaceSearchMarkdownExcerpt(source, listOf(start until start + term.length))
            assertEquals(expected, result.text)
            assertEquals(listOf(offset until offset + term.length), result.ranges)
        }
        excerpt("2026", label, 2)
        excerpt("app.apk", label, 8)
        excerpt("Body", "Body", 0)
        excerpt("After", "After", 0)
    }

    @Test
    fun rejectedSummaryMarkupLeavesTheNextSectionIndependent() {
        val next = "<details><summary>Next</summary>Done</details>"
        for (label in
            listOf(
                "<mark>  </mark>",
                "<b>Check</i>",
                "<i>First\n<b>Second</i></b>",
                "<b class='name'>Title</b>",
                "<a href='https://example.org'>Link</a>",
                "<img src='file.png'>",
                "<b>".repeat(101) + "Deep" + "</b>".repeat(101),
            )) {
            val source = "<details><summary>$label</summary>Body</details>\n$next"
            val document = parseHistoryMarkdownDocument(source)
            assertTrue(label, document.firstChild is HtmlBlock)
            val sections =
                generateSequence(document.firstChild) { it.next }
                    .filterIsInstance<MarkdownSummary>()
            assertEquals(label, "Next", sections.single().label.literal)
        }
    }

    @Test
    fun wrappingAndNestedFormattingKeepCodeAndHighlightBoundaries() {
        val source =
            "<details>\n<summary>\n  <b>校验 <mark>成功</mark></b>\n" +
                "<code>&lt;app.apk&gt;</code>\n</summary>\nBody\n</details>"
        val header = markdownBlocks(source, foldSections = true).first() as MarkdownBlock.Paragraph
        assertEquals(MarkdownDisclosure(false, 1), header.disclosure)
        val label = header.text
        assertEquals("校验 成功 <app.apk>", label.text)
        fun annotated(tag: String): String {
            val range = label.getStringAnnotations(tag, 0, label.length).single()
            return label.text.substring(range.start, range.end)
        }
        assertEquals("成功", annotated(ConversationMarkAnnotation))
        assertEquals("<app.apk>", annotated(ConversationInlineCodeAnnotation))
    }

    @Test
    fun aTitleCannotIntroduceLinkActionsOrColorSwatches() {
        val url = "https://example.org/build"
        val source = "<details><summary><u>$url</u> <code>#cc0000</code></summary>Body</details>"
        val blocks = markdownBlocks(source, interactiveLinks = true, foldSections = true)
        val title = (blocks.first() as MarkdownBlock.Paragraph).text
        assertEquals("$url #cc0000", title.text)
        assertFalse(title.hasStringAnnotations(ConversationLinkAnnotation, 0, title.length))
        assertFalse(title.hasStringAnnotations(ConversationColorAnnotation, 0, title.length))
    }

    @Test
    fun onlyTheCompleteStreamCanHideTheBody() {
        val source = "<details><summary>\n<em>Notes</em>\n</summary>First\n\nLast\n</details>"
        for (end in source.indexOf("</details>") until source.length) {
            val partial = source.take(end)
            val blocks = markdownBlocks(partial, foldSections = true, requireUrlTerminator = true)
            assertTrue(
                partial,
                blocks.filterIsInstance<MarkdownBlock.Paragraph>().all { it.disclosure == null },
            )
            assertTrue(partial, blocks.markdownFindPassages().any { "Last" in it.text })
        }
        val summary = parseHistoryMarkdownDocument(source).firstChild as MarkdownSummary
        assertEquals(MarkdownDisclosure(false, 2), summary.disclosure)
    }
}
