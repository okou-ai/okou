package ai.okou.android.chat

import org.commonmark.node.HtmlBlock
import org.junit.Assert.*
import org.junit.Test

class MarkdownSummaryTest {
    @Test
    fun literalDelimitersInCodeAndKeyboardLabelsSurviveWrapping() {
        val keys = "<code>Ctrl + `</code> or <kbd><b>`</b></kbd>"
        val expected = listOf("Ctrl + ` or `", "Use app", "After")
        for (title in
            listOf(keys, "\n    $keys\n", "\n    <code>Ctrl + `</code> or <code>`</code>\n")) {
            val source = "<details><summary>$title</summary>Use `app`</details>\nAfter"
            val blocks = markdownBlocks(source, foldSections = true)
            val header = blocks.first() as MarkdownBlock.Paragraph
            assertEquals(source, MarkdownDisclosure(false, 1), header.disclosure)
            assertEquals(source, expected, blocks.markdownFindPassages().map { it.text })
            val text = header.text
            val code =
                text.getStringAnnotations(ConversationInlineCodeAnnotation, 0, text.length).first()
            assertEquals(source, "Ctrl + `", text.text.substring(code.start, code.end))
        }

        for ((label, expected) in
            listOf(
                "<kbd>Ctrl+[</kbd>" to "Ctrl+[",
                "<code>a[i][</code>" to "a[i][",
                "<kbd><b>Ctrl+[</b></kbd>" to "Ctrl+[",
            )) {
            val source =
                "<details><summary>Use\n$label</summary>Press Ctrl+][^b]</details>\n" +
                    "<details><summary>Next</summary>Done</details>\n\n[^b]: Close"
            val document = parseHistoryMarkdownDocument(source)
            val titles =
                generateSequence(document.firstChild) { it.next }
                    .filterIsInstance<MarkdownSummary>()
            assertEquals(
                source,
                listOf("Use $expected", "Next"),
                titles.map { it.label.literal }.toList(),
            )
            assertEquals(source, "b", document.footnoteReferences().single().label)
        }
    }

    @Test
    fun aWrappedTitleCannotBorrowEndTagsFromAFencedExample() {
        val next = "<details><summary>Next</summary>Ready</details>"
        fun checkExample(fence: String, title: String, closer: String) {
            val example = "$closer\nVisible\n</details>"
            val source =
                "<details><summary>$title\n  ${fence}html\n$example\n  $fence\n" +
                    "After\n</details>\n$next"
            val blocks = markdownBlocks(source, foldSections = true)
            val buttons =
                blocks.filterIsInstance<MarkdownBlock.Paragraph>().filter { it.disclosure != null }
            assertEquals(source, "Next", buttons.single().text.text)
            assertEquals(source, "$example\n", conversationMarkdownCode(source, "1")?.text)
            assertTrue(source, blocks.markdownFindPassages().any { it.text == "After" })
        }
        checkExample("```", "Example", "</summary>")
        checkExample("~~~", "Example", "</summary>")
        checkExample("```", "<code>Example", "</code></summary>")
    }

    @Test
    fun aCodeBlockInAListOrQuoteEndsTheTitleBeforeItsContainer() {
        val image = "![Example](image.png)"
        val next = "<details><summary>Next</summary>Ready</details>"
        for ((marker, indent, path) in
            listOf(Triple("- ", "  ", "1/0/0"), Triple("> ", "> ", "1/0"))) {
            for (fence in listOf("```", "~~~")) {
                val example = "</code></summary>\nVisible\n</details>\n"
                val body = (example + fence).prependIndent(indent)
                val source =
                    "<details><summary>Report\n<code>$image\n$marker${fence}html\n$body\n" +
                        "</details>\nAfter\n$next"
                val blocks = markdownBlocks(source, foldSections = true, showCode = true)
                val code = ConversationCodeSource("html", example, closed = true)
                assertEquals(source, code, blocks.codeAt(path)?.source)
                assertEquals(source, code, conversationMarkdownCode(source, path))
                assertTrue(source, parseHistoryMarkdownDocument(source).markdownImages().none())
                val buttons =
                    blocks.filterIsInstance<MarkdownBlock.Paragraph>().filter {
                        it.disclosure != null
                    }
                assertEquals(source, "Next", buttons.single().text.text)
                assertTrue(source, blocks.markdownFindPassages().any { it.text == "After" })
            }
        }
    }

    @Test
    fun standaloneTitleStylesCannotHideAFollowingCodeExample() {
        val example = "</summary>\n\nVisible\n</details>"
        for (gap in listOf("\n", "\n\n")) {
            val source =
                "<details><summary>Before</summary>**Done**</details>\n" +
                    "<kbd>\nCtrl\n</kbd>\n" +
                    "<details><summary>Example$gap<b>\nTitle\n</b>\n" +
                    "```html\n$example\n```\nAfter\n</details>\n" +
                    "<details><summary>Next</summary>Ready</details>"
            val blocks = markdownBlocks(source, foldSections = true)
            val buttons =
                blocks.filterIsInstance<MarkdownBlock.Paragraph>().filter { it.disclosure != null }
            assertEquals(source, listOf("Before", "Next"), buttons.map { it.text.text })
            val passages = blocks.markdownFindPassages().map { it.text }
            assertTrue(source, example in passages)
            assertTrue(source, "After" in passages)
        }
    }

    @Test
    fun codeInAnUnfinishedTitleCannotConsumeTheNextSection() {
        val before = "<details><summary>Before</summary>**Done**</details>\n"
        val next = "<details><summary>Next</summary>Ready</details>"
        for (example in listOf("<p>hi</p>\n</summary>", "\\</summary>", "sample")) {
            val code = "$example\n\ntext\n"
            val source =
                "$before<details><summary>\n<b>\nDemo</b>\n" +
                    "~~~html\n${code}~~~\nAfter\n</details>\n$next"
            val blocks = markdownBlocks(source, foldSections = true, showCode = true)
            val buttons =
                blocks.filterIsInstance<MarkdownBlock.Paragraph>().filter { it.disclosure != null }
            assertEquals(source, listOf("Before", "Next"), buttons.map { it.text.text })
            assertEquals(
                ConversationCodeSource("html", code, closed = true),
                blocks.filterIsInstance<MarkdownBlock.Code>().single().source,
            )
            assertTrue(blocks.markdownFindPassages().any { it.text == "After" })
        }
    }

    @Test
    fun htmlBeforeATitleFenceKeepsImageExamplesLiteral() {
        val example = "<details><summary>Test</summary>\ninside\n</details>"
        val source =
            "<details><summary>Example\n<b>\n![Example](image.png)\n" +
                "```html\n$example\n\ntext\n```\nAfter\n</details>\n" +
                "<details><summary>Next</summary>Ready</details>"
        val document = parseHistoryMarkdownDocument(source)
        assertTrue(document.markdownImages().none())
        val blocks = markdownBlocks(source, foldSections = true, showCode = true)
        val code = ConversationCodeSource("html", "$example\n\ntext\n", closed = true)
        assertEquals(code, blocks.codeAt("1")?.source)
        assertEquals(code, conversationMarkdownCode(source, "1"))
        val sections =
            generateSequence(document.firstChild) { it.next }.filterIsInstance<MarkdownSummary>()
        assertEquals("Next", sections.single().label.literal)
    }

    @Test
    fun inlineBackticksAroundAnUnsupportedTagKeepTheHtmlLiteral() {
        val html = "<b>\nDemo</b>\n```<p>hi</p>```\n![Example](image.png)"
        val source = "<details><summary>Example\n$html\n\nAfter\n</details>"
        val document = parseHistoryMarkdownDocument(source)
        assertEquals(html, (document.firstChild.next as HtmlBlock).literal)
        assertTrue(document.markdownImages().none())
    }

    @Test
    fun anInlineExampleAfterAStandaloneStyleIsNotATitleCloser() {
        for (indent in listOf("", "    ")) {
            val source =
                "<details><summary>Example\n\n<kbd>\nCtrl\n</kbd>\n" +
                    "${indent}Use `</summary>` here\nVisible\n</details>"
            val blocks = markdownBlocks(source, foldSections = true)
            assertTrue(
                blocks.filterIsInstance<MarkdownBlock.Paragraph>().none { it.disclosure != null },
            )
            val text = blocks.markdownFindPassages().joinToString(" ") { it.text }
            assertTrue("Use </summary> here" in text)
            assertTrue("Visible" in text)
        }
    }

    @Test
    fun escapedTagsAndInlineCodeExamplesCannotSupplyTitleMarkup() {
        for (title in
            listOf(
                "Example \\<b>bold\\</b></summary>",
                "<strong>Build</strong> \\</summary>",
                "Example `<b>bold</b>`</summary>",
                "Use ``a ` or </summary>`` here",
                "<code>`</code> Use `</summary>` for the end",
                "Use `<code>` and ``</code>`` here</summary>",
                "Use `</summary>\nlabel` here",
            )) {
            val header = "<details><summary>$title"
            val source = "$header\nVisible\n</details>"
            val blocks = markdownBlocks(source, foldSections = true)
            assertTrue(
                source,
                blocks.filterIsInstance<MarkdownBlock.Paragraph>().all { it.disclosure == null },
            )
            val visible = blocks.markdownFindPassages().joinToString("\n") { it.text }
            assertTrue(source, visible.startsWith(header))
            assertTrue(source, "Visible" in visible)
        }
    }

    @Test
    fun multipleWrappersInOneCodeSpanCannotChangeSectionPairing() {
        val next = "<details><summary>Next</summary>OK</details>"
        for (example in
            listOf(
                "`</summary> or <details>`",
                "``</summary>\nor <details>``",
                "`<details>\nor </summary>`",
                "`</summary> or \\<details>`",
                "`</summary> or \\</details>\ncontinued`",
            )) {
            val source = "<details><summary><b>Use</b> $example here\nKeep\n</details>\n$next"
            val blocks = markdownBlocks(source, foldSections = true)
            val buttons =
                blocks.filterIsInstance<MarkdownBlock.Paragraph>().filter { it.disclosure != null }
            assertEquals(source, listOf("Next"), buttons.map { it.text.text })
            assertTrue(source, blocks.markdownFindPassages().any { "Keep" in it.text })
        }
    }

    @Test
    fun anInlineWrapperExampleKeepsThePrecedingHtmlLiteral() {
        val html = "<kbd>\n![Example](image.png)\n</kbd>"
        val source =
            "<details><summary>Demo\n$html\n    Use `</summary> or <details>` here\n\n" +
                "Keep\n</details>\n<details><summary>Next</summary>OK</details>"
        val document = parseHistoryMarkdownDocument(source)
        assertEquals(html, (document.firstChild.next as HtmlBlock).literal)
        assertTrue(document.markdownImages().none())
        val blocks = markdownBlocks(source, foldSections = true)
        assertTrue(
            blocks.markdownFindPassages().any { it.text == "Use </summary> or <details> here" },
        )
        val buttons =
            blocks.filterIsInstance<MarkdownBlock.Paragraph>().filter { it.disclosure != null }
        assertEquals("Next", buttons.single().text.text)
    }

    @Test
    fun codeAfterACompactSectionCannotCompleteABacktickInItsTitle() {
        val source = "<details><summary>Key `</summary>**Ready**</details>\nUse `here`"
        val blocks = markdownBlocks(source, foldSections = true)
        val title = blocks.first() as MarkdownBlock.Paragraph
        assertEquals(MarkdownDisclosure(false, 1), title.disclosure)
        assertEquals(
            listOf("Key `", "Ready", "Use here"),
            blocks.markdownFindPassages().map { it.text },
        )
    }

    @Test
    fun aCodeBlockAfterABlankLineCannotEndTheTitle() {
        val source = "<details>\n<summary>Example\n\n    </summary>\nVisible\n</details>"
        val blocks = markdownBlocks(source, foldSections = true)
        assertTrue(blocks.filterIsInstance<MarkdownBlock.Paragraph>().all { it.disclosure == null })
        assertEquals("</summary>\n", conversationMarkdownCode(source, "2")?.text)
    }

    @Test
    fun codeInTheBodyAndLiteralSymbolsInTheTitleRemainIndependent() {
        val source =
            "<details><summary>\nRelease ~~~ candidate ```inline```\n</summary>\n" +
                "```html\n</summary>\n```\n</details>"
        val title = markdownBlocks(source, foldSections = true).first() as MarkdownBlock.Paragraph
        assertEquals(MarkdownDisclosure(false, 1), title.disclosure)
        assertEquals("Release ~~~ candidate ```inline```", title.text.text)
        assertEquals("</summary>\n", conversationMarkdownCode(source, "1")?.text)
    }

    @Test
    fun plainBackticksAndAnEscapedBackslashDoNotDisableAFormattedTitle() {
        val source =
            "<details><summary>`app.apk` <b>Ready</b> <code>Ctrl</code> + ` \\\\</summary>Body</details>"
        val title = markdownBlocks(source, foldSections = true).first() as MarkdownBlock.Paragraph
        assertEquals(MarkdownDisclosure(false, 1), title.disclosure)
        assertEquals("`app.apk` Ready Ctrl + ` \\\\", title.text.text)
    }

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
