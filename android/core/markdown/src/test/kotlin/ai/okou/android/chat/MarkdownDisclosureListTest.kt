package ai.okou.android.chat

import org.commonmark.node.Code
import org.commonmark.node.HtmlBlock
import org.commonmark.node.OrderedList
import org.commonmark.node.Text
import org.junit.Assert.*
import org.junit.Test

class MarkdownDisclosureListTest {
    @Test
    fun aTabSharedWithAListOrQuoteKeepsTheLiteralTitleAndItsSearchOffsets() {
        val example = "<code>![Example](demo.png)</code>"
        val next = "<details><summary>Next</summary>Done</details>"
        for ((marker, indent) in listOf("- " to "\t", "> " to ">\t")) {
            val source =
                "$marker<details><summary>Inner\n$indent$example</summary>Body</details>\n\n$next"
            val document = parseSearchMarkdown(source)
            assertTrue(source, document.markdownImages().none())
            val offset = source.indexOf("Example")
            val hit = offset until offset + "Example".length
            val excerpt = workspaceSearchMarkdownExcerpt(source, listOf(hit), document)
            assertEquals(source, hit, excerpt.sourceRange)
            assertEquals(source, "Example", excerpt.text.substring(excerpt.ranges.single()))
            val blocks = markdownBlocks(source, foldSections = true)
            val titles =
                blocks.filterIsInstance<MarkdownBlock.Paragraph>().filter { it.disclosure != null }
            assertEquals(source, "Next", titles.single().text.text)
            assertTrue(source, "Inner\n  $example" in blocks.markdownFindPassages().first().text)
        }
    }

    @Test
    fun anIndentedTableExampleAfterASectionStaysCode() {
        val example = "File | Preview\n--- | ---\nAPK | ![Logo](app.png)"
        val source =
            "<details><summary>Build</summary>Ready</details>\n" +
                example.prependIndent("    ") +
                "\n" +
                "<details><summary>Next | Log</summary>Done</details>\nAfter"
        val document = parseWorkspaceSearchMarkdownDocument(source)
        assertEquals("$example\n", conversationMarkdownCode(source, "2")?.text)
        assertTrue(document.markdownImages().none())
        assertEquals("Next | Log", (document.markdownBlockAt("3") as MarkdownSummary).label.literal)
        val offset = source.indexOf("After")
        assertEquals("5", document.workspaceSearchReadingBlock(offset until offset + 5)?.first)
    }

    @Test
    fun inlineHtmlBeforeANumberedCodeExampleKeepsTheNextSection() {
        val source =
            "<details><summary>Key</summary>\n<kbd>\nEnter\n</kbd></details>\n" +
                "2. ~~~html\n   <details>\n   ~~~\nKeep\n" +
                "<details><summary>Next</summary>Ready</details>"
        val document = parseHistoryMarkdownDocument(source)
        assertEquals(1, (document.firstChild as MarkdownSummary).disclosure.bodySize)
        assertEquals("<details>\n", conversationMarkdownCode(source, "2/0/0")?.text)
        assertEquals("Keep", (document.markdownBlockAt("3")?.firstChild as Text).literal)
        assertEquals("Next", (document.markdownBlockAt("4") as MarkdownSummary).label.literal)
    }

    @Test
    fun anIndentedContinuationOfInlineCodeCannotChangeTheFollowingParagraph() {
        val source =
            "<details><summary>Key</summary>\n`First</details>\n    Last`\n\n" +
                "<kbd>\nEnter\n</kbd></details>\n2. ~~~html\n   <details>\n   ~~~\n" +
                "<details><summary>Next</summary>Ready</details>"
        val document = parseHistoryMarkdownDocument(source)
        val summary = document.firstChild as MarkdownSummary
        assertEquals(2, summary.disclosure.bodySize)
        assertEquals("First</details> Last", (summary.next.firstChild as Code).literal)
        assertEquals("Next", (document.markdownBlockAt("4") as MarkdownSummary).label.literal)
    }

    @Test
    fun aTagInIndentedCodeCannotAffectTheNextSectionOrItsFollowingList() {
        val source =
            "<details><summary>Example</summary>\nTag</details>\n    <details>\n\n" +
                "<details><summary>Build</summary>\nDone</details>\n2. Download\n3. Install"
        val document = parseHistoryMarkdownDocument(source)
        val second = document.markdownBlockAt("3") as MarkdownSummary
        assertEquals("Build", second.label.literal)
        assertEquals(1, second.disclosure.bodySize)
        val list = document.lastChild as OrderedList
        assertEquals(2, list.markerStartNumber)
        assertEquals("Install", (list.lastChild.firstChild.firstChild as Text).literal)
    }

    @Test
    fun consecutiveSectionsKeepTheFollowingNumberedCodeExamplesLiteral() {
        val example = "<details><summary>Sample</summary>**Example**</details>"
        val section =
            "<details><summary>Build</summary>Done</details>\n" +
                "2. ```md\n   $example\r\n   ```\nAfter\n"
        val fenced = section.repeat(2) + "<details><summary>Next</summary>Ready</details>"
        val parsed = parseHistoryMarkdownDocument(fenced)
        for (index in listOf(2, 6)) {
            val code = checkNotNull(conversationMarkdownCode(fenced, "$index/0/0"))
            assertTrue(code.closed)
            assertEquals("$example\r\n", code.text)
            val after = parsed.markdownBlockAt((index + 1).toString())
            assertEquals("After", (after?.firstChild as Text).literal)
        }
        assertEquals("Next", (parsed.markdownBlockAt("8") as MarkdownSummary).label.literal)
    }

    @Test
    fun aListExampleAfterALiteralNestedGroupDoesNotHideTheNextSection() {
        val outer = "<details><summary>Outer</summary>"
        val inner = "<details><summary>Inner</summary>Example</details></details>"
        val source =
            "$outer\n$inner\n2. ```md\n   <details>\n   ```\nAfter\n" +
                "<details><summary>Next</summary>Ready</details>"
        val document = parseWorkspaceSearchMarkdownDocument(source)
        assertEquals(outer, (document.firstChild as HtmlBlock).literal)
        assertEquals(inner, (document.firstChild.next as HtmlBlock).literal)
        assertEquals("<details>\n", conversationMarkdownCode(source, "2/0/0")?.text)
        val summary = document.markdownBlockAt("4") as MarkdownSummary
        assertEquals("Next", summary.label.literal)
        val start = source.indexOf("Ready")
        assertEquals("5", document.workspaceSearchReadingBlock(start until start + 5)?.first)
    }

    @Test
    fun tagsInLinkLabelsInAListAndItsFootnoteCannotChangeSectionNesting() {
        val source =
            "<details><summary>Build\n<b>log</b></summary>\n" +
                "- Read [about <details>](guide)[^a]\n\n" +
                "[^a]: Check ![Icon <details open>](icon.png)</details>\n" +
                "<details open><summary>Next</summary>Ready</details>"
        val document = parseHistoryMarkdownDocument(source)
        val first = document.firstChild as MarkdownSummary
        assertEquals("Build log", first.label.literal)
        assertEquals(MarkdownDisclosure(initiallyOpen = false, bodySize = 1), first.disclosure)
        assertEquals("a", document.footnoteReferences().single().label)
        val next = first.next.next as MarkdownSummary
        assertEquals("Next", next.label.literal)
        assertEquals(MarkdownDisclosure(initiallyOpen = true, bodySize = 1), next.disclosure)
    }

    @Test
    fun aListAfterALinkDefinitionKeepsItsCodeAndTheNextSection() {
        val source =
            "<details><summary>Build</summary>\n[Download][apk]\n\n" +
                "[apk]: https://example.com/build</details>\n" +
                "2. ~~~html\n   <details>\n   ~~~\nAfter\n" +
                "<details><summary>Next</summary>Ready</details>"
        val document = parseHistoryMarkdownDocument(source)
        assertEquals("<details>\n", conversationMarkdownCode(source, "3/0/0")?.text)
        assertEquals("After", (document.markdownBlockAt("4")?.firstChild as Text).literal)
        assertEquals("Next", (document.markdownBlockAt("5") as MarkdownSummary).label.literal)
    }

    @Test
    fun aNumberedContinuationOfInlineCodeDoesNotCloseTheSection() {
        val source =
            "<details><summary>Check</summary>`First</details>\n2. Last`\n" +
                "Done</details>\n2. Download\n<details><summary>Next</summary>Ready</details>"
        val document = parseHistoryMarkdownDocument(source)
        val summary = document.firstChild as MarkdownSummary
        assertEquals(1, summary.disclosure.bodySize)
        assertEquals("First</details> 2. Last", (summary.next.firstChild as Code).literal)
        assertEquals("Done", (summary.next.lastChild as Text).literal)
        assertEquals(2, (summary.next.next as OrderedList).markerStartNumber)
        assertEquals("Next", (summary.next.next.next as MarkdownSummary).label.literal)
    }
}
