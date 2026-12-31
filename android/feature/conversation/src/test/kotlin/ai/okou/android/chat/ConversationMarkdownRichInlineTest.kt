package ai.okou.android.chat

import org.commonmark.node.*
import org.junit.Assert.*
import org.junit.Test

class ConversationMarkdownRichInlineTest {
    private fun passages(source: String) =
        conversationMarkdownFindPassages(source, false, emptyMap())

    private fun assertCopy(expected: String, source: String, format: MarkdownTimeFormat? = null) =
        assertEquals(
            source,
            expected,
            conversationMarkdownForCopy(source, "Image", timeFormat = format),
        )

    @Test
    fun copyUsesLineBreaksInProseAndSpacesInTableCells() {
        val source =
            "First<br>second<br/>third<BR />fourth.\n\n" +
                "| Name |\n| --- |\n| Top<br>Bottom |\n\n" +
                "Code: `<br>`\n\n```html\n<br>\n```"
        val expected = "First\nsecond\nthird\nfourth.\n\nName\nTop Bottom\n\nCode: <br>\n\n<br>"
        assertCopy(expected, source)
        assertCopy("\n", "<br />")
        assertCopy("Trailing\n", "Trailing<br>")
        assertCopy("One\ntwo\nthree", "One<br>\ntwo\n<br/>\nthree")
    }

    @Test
    fun aFormattedSummaryKeepsOneLabelForDisplayCopyAndFind() {
        val title = "<strong>Build &amp; test</strong> <code>app.apk</code>"
        val wrapped = title.replace(" <code>", "\n  <code>")
        val expected = listOf("Build & test app.apk", "Ready", "After")
        for (label in listOf(title, "\n  $wrapped\n")) {
            val source = "<details open><summary>$label</summary>**Ready**</details>\nAfter"
            val blocks = markdownBlocks(source, foldSections = true)
            val summary = blocks.first() as MarkdownBlock.Paragraph
            assertEquals(source, MarkdownDisclosure(true, 1), summary.disclosure)
            assertEquals(source, expected.first(), summary.text.text)
            assertTrue((blocks[1] as MarkdownBlock.Paragraph).text.spanStyles.isNotEmpty())
            assertCopy(expected.joinToString("\n\n"), source)
            assertEquals(source, expected, passages(source).map { it.text })
        }
    }

    @Test
    fun singleAndMultilineDisclosuresKeepTheSameFormattingCopyAndFindTargets() {
        assertDisclosureBody("**校验值** 3 < 5 and `</details>`", "校验值 3 < 5 and </details>")
        assertDisclosureBody("**Build\nready**", "Build ready")
        assertDisclosureBody("`Build\nready</details>`", "Build ready</details>")
        val url = "https://example.com/app"
        assertDisclosureBody("[Build\nready]($url)", "Build ready", url)
    }

    private fun assertDisclosureBody(body: String, visible: String, link: String? = null) {
        val formatted = (markdownBlocks(body).single() as MarkdownBlock.Paragraph).text
        val copied = if (link == null) visible else "$visible ($link)"
        val expected = listOf("Check", visible, "After")
        val targets = expected.mapIndexed { index, text -> MarkdownFindPassage(index, text) }
        val sections =
            listOf(
                "<details><summary>Check</summary>$body</details>",
                "<details><summary>Check</summary>$body\n</details>",
                "<details>\n<summary>Check</summary>\n$body</details>",
                "<details>\n<summary>Check</summary>\n$body\n</details>",
            )
        for (section in sections) {
            val source = "$section\n**After**"
            val blocks = markdownBlocks(source, interactiveLinks = true, foldSections = true)
            val text = (blocks[1] as MarkdownBlock.Paragraph).text
            if (link == null) assertEquals(source, formatted, text)
            else {
                val target =
                    text.getStringAnnotations(ConversationLinkAnnotation, 0, text.length).single()
                assertEquals(source, link, target.item)
                assertEquals(source, visible, text.text.substring(target.start, target.end))
            }
            assertCopy("Check\n\n$copied\n\nAfter", source)
            assertEquals(source, targets, passages(source))
        }
    }

    @Test
    fun aStandaloneHtmlTagBeforeTheCloserStaysLiteralAndDoesNotSwallowTheNextSection() {
        val expected = listOf("Check", "<img src=\"a.png\">", "After", "Next", "Done")
        val next = "**After**\n<details><summary>Next</summary>Done</details>"
        for (gap in listOf("", "\n")) {
            val source =
                "<details><summary>Check</summary>$gap<img src=\"a.png\">$gap</details>\n$next"
            assertSeparateSections(source, expected)
        }
    }

    @Test
    fun copyAndFindKeepTextAfterATableAndAnUnusedNote() {
        val source =
            "<details><summary>Files</summary>\nFile | Size\n--- | ---\nAPK | 12</details>\n" +
                "Keep | this | visible\n" +
                "<details><summary>Build</summary>\nReady\n\n[^n]: Note</details>\nAfter"
        assertCopy(
            "Files\n\nFile\tSize\nAPK\t12\n\nKeep | this | visible\n\nBuild\n\nReady\n\nAfter",
            source,
        )
        val results = passages(source)
        assertEquals(MarkdownFindPassage(2, "Keep | this | visible"), results[2])
        assertEquals(MarkdownFindPassage(5, "After"), results.last())
    }

    @Test
    fun copyAndFindKeepTheParagraphBetweenANoteTableAndARawExample() {
        val source =
            "<details><summary>Files</summary>\nBuild\n\n" +
                "[^n]: File | Size\n    --- | ---\n    APK | 12 |</details>\nKeep this line.\n" +
                "<details><summary>Log</summary>\n<pre>Ready</pre></details>"
        assertSeparateSections(
            source,
            listOf("Files", "Build", "Keep this line.", "Log", "<pre>Ready</pre>"),
        )
    }

    @Test
    fun separatePriceLabelsCannotTurnTheInterveningParagraphIntoMath() {
        val source =
            "<details><summary>Lunch</summary>\n$$\n</details>\nAfter\n" +
                "<details><summary>Dinner</summary>\n$$\n</details>"
        assertSeparateSections(source, listOf("Lunch", "$$", "After", "Dinner", "$$"))
    }

    private fun assertSeparateSections(source: String, expected: List<String>) {
        assertCopy(expected.joinToString("\n\n"), source)
        assertEquals(source, expected, passages(source).map { it.text })
        val blocks = markdownBlocks(source, foldSections = true)
        val section = MarkdownDisclosure(initiallyOpen = false, bodySize = 1)
        assertEquals(
            source,
            listOf(section, null, null, section, null),
            blocks.map { (it as MarkdownBlock.Paragraph).disclosure },
        )
    }

    @Test
    fun anUnfinishedDisclosureKeepsLaterContentVisibleWhileStreaming() {
        val source = "<details>\n<summary>Check</summary>\n\nFirst\n\nLast\n\n</det"
        val parts =
            ReplyMarkdown(
                    listOf(HistoryBlock(HistoryBlockKind.Text, source)),
                    interactiveLinks = true,
                    requireUrlTerminator = true,
                )
                .parsed
                .single()
        assertTrue(parts.filterIsInstance<MarkdownBlock.Paragraph>().all { it.disclosure == null })
        assertEquals(
            listOf("<details>", "<summary>Check</summary>", "First", "Last", "</det"),
            parts.markdownFindPassages().map { it.text },
        )
    }

    @Test
    fun escapedAndCodeExamplesKeepLiteralDisclosureTags() {
        val example = "<details><summary>Check</summary>Body</details>"
        val escaped = example.replace("<", "\\<")
        assertCopy(
            "$example\n\n$example\n\n$example",
            "$escaped\n\n`$example`\n\n```html\n$example\n```",
        )
        assertEquals(
            example,
            optionsPreviewBlocks(example, false).markdownFindPassages().single().text,
        )
    }

    @Test
    fun copyAndFindKeepHighlightedAndUnderlinedTextInProseAndTables() {
        val source =
            "Ship by <mark>Friday</mark>. Review the <u>release notes</u>.\n" +
                "Updated target: <del>Monday</del> <ins>Tuesday</ins>.\n\n" +
                "| Date | Change |\n| --- | --- |\n| <mark>**May**</mark> | <u>New</u> |"
        val prose = "Ship by Friday. Review the release notes. Updated target: Monday Tuesday."
        assertCopy("$prose\n\nDate\tChange\nMay\tNew", source)
        assertEquals(listOf(prose, "Date Change May New"), passages(source).map { it.text })
    }

    @Test
    fun highlightAndUnderlineExamplesStayLiteral() {
        val example = "<mark>April</mark> <u>May</u> <ins>June</ins>"
        val escaped = example.replace("<", "\\<")
        val literal = "<mark id=x>one</mark> <u>two</ins> <ins>unfinished"
        val source = "$escaped\n\n`$example`\n\n```html\n$example\n```\n\n$literal"
        assertCopy("$example\n\n$example\n\n$example\n\n$literal", source)
        assertEquals(
            example,
            optionsPreviewBlocks(example, false).markdownFindPassages().single().text,
        )
    }

    @Test
    fun malformedAndUnsafeTagsRemainLiteralWhileValidPairsCanNest() {
        val literal =
            "<b><i>crossed</b></i> <del>unclosed <b id=x>attributed</b> " +
                "<script>x</script> <OrganizationSwitcher> <a href=\"javascript:x\">link</a>"
        assertCopy("Nested x. $literal", "Nested <STRONG><em>x</em></STRONG>. $literal")
    }

    @Test
    fun deeplyNestedHtmlKeepsExcessTagsLiteralAndLeavesLaterPairsUsable() {
        val source = "Start " + "<b>".repeat(300) + "x" + "</b>".repeat(300) + " <em>after</em>"
        val firstBlock = parseHistoryMarkdownDocument(source).firstChild
        var node: Node? = firstBlock.firstChild.next
        var depth = 0
        while (node is SafeHtmlSpanNode) {
            depth++
            node = node.firstChild
        }
        assertEquals(100, depth)
        assertTrue(node is HtmlInline)
        assertTrue(conversationMarkdownForCopy(source, "Image").endsWith(" after"))
    }

    @Test
    fun swatchesMatchOnlyCompleteProseTokensAndLeaveCopyAndFindTextClean() {
        val prose = "#123456 foo#666666 #999999_ #1010101 前#FFffff and (#000000)."
        val expectedList = listOf("#123456", "#FFffff", "#000000")
        assertEquals(expectedList, findHexRgbColors(prose).map { it.value }.toList())
        assertTrue(isExactHexRgbColor("#aBcDeF"))
        val source = "$prose `#f0f0f0`"
        val expected = "$prose #f0f0f0"
        assertCopy(expected, source)
        assertEquals(expected, passages(source).single().text)
    }

    @Test
    fun bareUrlsWaitAtIncompleteUnknownOrAttributedStyleTags() {
        val url = "https://example.org/path"
        for (suffix in listOf("<br", "<b", "<span>text</span>", "<b id=x>text</b>", "<2")) {
            val link =
                childrenOf(parseConversationMarkdownWithLinks("Open $url$suffix"))
                    .filterIsInstance<BareConversationLink>()
                    .single()
            assertEquals(suffix, url, link.destination)
            assertEquals(suffix, false, link.terminated)
        }
    }

    private fun childrenOf(parent: Node): Sequence<Node> = sequence {
        for (child in generateSequence(parent.firstChild) { it.next }) {
            yield(child)
            yieldAll(childrenOf(child))
        }
    }
}
