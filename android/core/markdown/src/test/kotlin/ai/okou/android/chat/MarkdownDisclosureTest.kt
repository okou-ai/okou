package ai.okou.android.chat

import org.commonmark.node.Code
import org.commonmark.node.HtmlBlock
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.junit.Assert.*
import org.junit.Test

class MarkdownDisclosureTest {
    @Test
    fun fencedClosersStayInCodeAndTheFollowingParagraphKeepsItsSourceLocation() {
        val source =
            "Before\n<details open>\n<summary>校验信息</summary>\n" +
                "```html\n</details>\n```\n</details>\nAfter"
        val document = parseWorkspaceSearchMarkdownDocument(source)
        val summary = document.markdownBlockAt("1") as MarkdownSummary
        assertEquals("校验信息", summary.label.literal)
        assertEquals(MarkdownDisclosure(initiallyOpen = true, bodySize = 1), summary.disclosure)
        assertEquals("</details>\n", conversationMarkdownCode(source, "2")?.text)
        val after = checkNotNull(document.markdownBlockAt("3"))
        assertEquals("After", (after.firstChild as Text).literal)
        assertEquals(source.indexOf("After"), after.sourceSpans.single().inputIndex)
    }

    @Test
    fun aCompactSectionKeepsInlineCodeEmphasisAndFootnotes() {
        val source =
            "<details><summary>A &amp; B</summary>**校验值** `value`[^a]</details>\nNext\n" +
                "<summary>Unpaired</summary>[^b]</details>\n\n[^a]: Notes\n[^b]: Other"
        val summary = parseHistoryMarkdownDocument(source).firstChild as MarkdownSummary
        assertEquals("A & B", summary.label.literal)
        assertFalse(summary.disclosure.initiallyOpen)
        assertTrue(summary.next.firstChild is StrongEmphasis)
        assertEquals("value", (summary.next.lastChild.previous as Code).literal)
        assertTrue(summary.next.lastChild is MarkdownFootnoteReference)
        assertEquals("Next", (summary.next.next.firstChild as Text).literal)
        assertEquals(listOf("a"), summary.parent.footnoteReferences().map { it.label }.toList())
    }

    @Test
    fun compactMarkdownKeepsComparisonsAndClosingTagsInsideCode() {
        val source = "<details><summary>Check</summary>3 < 5 and `</details>`</details>\n**After**"
        val document = parseWorkspaceSearchMarkdownDocument(source)
        val summary = document.firstChild as MarkdownSummary
        val body = summary.next
        assertEquals("3 < 5 and ", (body.firstChild as Text).literal)
        assertEquals("</details>", (body.lastChild as Code).literal)
        assertTrue(body.next.firstChild is StrongEmphasis)
        val offset = source.indexOf("After")
        assertEquals("2", document.workspaceSearchReadingBlock(offset until offset + 5)?.first)
    }

    @Test
    fun nestedExamplesStayLiteralAndTheNextTopLevelSectionStillFolds() {
        val source =
            "<details>\n<summary>Outer</summary>\n" +
                "<details><summary>One</summary>Example[^a]</details>\n" +
                "<details>\n<summary>Two</summary>\nVisible\n</details>\n</details>\n" +
                "<details open>\n<summary>Next</summary>\nActual[^b]\n\n" +
                "[^b]: Real note\n\n</details>\nAfter\n\n[^a]: Example note"
        val document = parseHistoryMarkdownDocument(source)
        val summaries =
            generateSequence(document.firstChild) { it.next }.filterIsInstance<MarkdownSummary>()
        assertEquals(listOf("b"), document.footnoteReferences().map { it.label }.toList())
        val summary = summaries.single()
        assertEquals("Next", summary.label.literal)
        assertEquals(MarkdownDisclosure(initiallyOpen = true, bodySize = 1), summary.disclosure)
        assertEquals("After", (summary.next.next.firstChild as Text).literal)
    }

    @Test
    fun incompleteOrAmbiguousSectionsDoNotHideText() {
        val start = "<details>\n<summary>Check</summary>\n"
        for (source in
            listOf(
                start + "First\n\nLast\n</det",
                "<details>\nNo label\n</details>",
                start + start + "Nested\n</details>\n</details>",
                start + "<summary>Extra</summary>\nLast\n</details>",
                "<details><summary>Check</summary>Example \\</details>",
                "<details><summary>Check</summary>Example <!DOCTYPE html</details>",
                "<details><summary>Check</summary><summary>Extra</summary>Last</details>",
                "<details><summary>Check</summary>One</details>Two</details>",
            )) {
            val document = parseHistoryMarkdownDocument(source)
            assertTrue(source, document.firstChild is HtmlBlock)
            assertFalse(
                source,
                generateSequence(document.firstChild) { it.next }.any { it is MarkdownSummary },
            )
        }
    }
}
