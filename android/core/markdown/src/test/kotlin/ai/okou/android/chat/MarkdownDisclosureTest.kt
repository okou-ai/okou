package ai.okou.android.chat

import org.commonmark.node.Code
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.Link
import org.commonmark.node.Paragraph
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.junit.Assert.*
import org.junit.Test

class MarkdownDisclosureImageTest {
    @Test
    fun endingASectionWithoutASummaryEndKeepsTitleExamplesLiteral() {
        val example = "![Example](example.png)[^a]"
        val code = "<code>$example</code>"
        val quoted = "Use `</summary>` here"
        for (title in listOf("$quoted\n$code", "\n$quoted\n$code", "Demo\n$code\n$quoted")) {
            val header = "<details><summary>$title"
            for (indent in listOf("", "  ")) {
                val source = "$header\n$indent</details>"
                assertLiteralExample(source, example)
                for (end in header.length..source.length) {
                    val partial = source.take(end)
                    assertTrue(
                        partial,
                        parseHistoryMarkdownDocument(partial).markdownImages().none(),
                    )
                }
            }
        }
    }

    @Test
    fun anUnfinishedTitleKeepsItsParagraphAndReleasesTheNextOne() {
        val example = "![Example](example.png)[^a]"
        val live = "![Live](live.png)[^b]"
        for (text in listOf("Use `</summary>` here", "Example")) {
            val title = "<b>\nDemo\n</b>\n$text\n<code>$example</code>"
            val source =
                "<details><summary>$title\n\n$live\n</details>\n\n[^a]: Example\n\n[^b]: Real"
            val document = parseSearchMarkdown(source)
            assertEquals(source, "live.png", document.markdownImages().single().destination)
            assertEquals(source, "b", document.footnoteReferences().single().label)
            assertTrue(source, example in document.markdownForCopy(MarkdownCopyHooks("Image")))
        }
    }

    @Test
    fun aBacktickInALiteralHeaderCannotReachIntoANestedListOrQuote() {
        val header = "<details><summary>Key `</summary>"
        val body = "See ![Actual](live.png)[^b] `end`"
        for (content in listOf("> - $header\n>   - $body", "- > $header\n  > > $body")) {
            val source =
                "<details><summary>Outer</summary>\n$content\n</details>\n</details>\n" +
                    "<details><summary>Next</summary>Done</details>\n\n[^b]: Real"
            val document = parseSearchMarkdown(source)
            assertEquals(source, "live.png", document.markdownImages().single().destination)
            assertEquals(source, "b", document.footnoteReferences().single().label)
            val blocks = markdownBlocks(source, foldSections = true)
            val buttons =
                blocks.filterIsInstance<MarkdownBlock.Paragraph>().filter { it.disclosure != null }
            assertEquals(source, "Next", buttons.single().text.text)
        }
    }

    @Test
    fun separateCodeSpansCannotEndATitleAcrossLineBreaks() {
        val example = "![Example](example.png)[^a]"
        for (gap in listOf(" ", "\n", "\r\n", "\n\n")) {
            for (tag in listOf("</summary>", "</details>")) {
                val title = "Use `</summary>`${gap}and `$tag`\n<code>$example</code>"
                val header = "<details><summary>$title</summary>"
                assertLiteralExample("$header\nKeep\n</details>", example)
            }
        }
    }

    @Test
    fun aTagInsideHtmlOrAMarkdownLinkCannotEndATitle() {
        val example = "![Example](example.png)[^a]"
        for (markup in
            listOf(
                "[Docs](guide \"</summary>\")",
                "[Docs](guide \"</summary>\n</details>\nmore\")",
                "[Docs](guide (</summary>\n</details>\nmore))",
                "![Icon](</summary>)",
                "[Read </summary> here](guide)",
                "[Read </summary> here][manual]",
                "<code>[Read </summary> here][manual]</code>",
                "<kbd>[Read </code> </summary> here](guide)</kbd>",
                "<code>[Read \\</code> </summary> here][manual]</code>",
                "![Icon </summary>][manual]",
                "[Read </summary> here][]",
                "[Read </summary>\n</details>\nmore][manual]",
                "[Read][Docs </summary>\n</details>\nmore]",
                "![Icon </summary>](icon.png)",
                "[Docs <details>](guide)",
                "[Docs <details>][manual]",
                "![Docs][about <details>]",
                "![Icon <details open>](icon.png)",
                "[Docs </summary> `]` more](guide)",
                "[Docs </summary> [term]](guide)",
                "[Read </summary>\n</details>\nmore](guide)",
                "[Docs </summary> `key\n</details>\n[inside` more](guide)",
                "[Docs </summary> <!--\n</details>\n[example --> more](guide)",
                "\n\n[guide]: docs \"</summary>\n</details>\nmore\"",
                "\n\n[guide]: docs\n  \"</summary>\n</details>\nmore\"",
                "<!-- </summary> -->",
                "<i title=\"</summary>\">Note</i>",
                "<!--\n</details>\n-->",
                "`</summary>` and <!--\n</details>\n-->",
                "<i title=\"before\n</summary>\nafter\">Note</i>",
                "<i title='</summary>\n</details>\nmore'>Note</i>",
                "<custom-label\n data-id=1 title = \"</summary>\n</details>\nmore\">Note</custom-label>",
                "<i title='first' data-info=\"</summary>\n</details>\nmore\">Note</i>",
                "<?value </summary>\n</details>\n?>",
                "<![CDATA[ </summary>\n</details>\n]]>",
            )) {
            val header = "<details><summary>Use $markup\n<code>$example</code></summary>"
            assertLiteralExample("$header\nKeep\n</details>", example)
            for (end in header.indexOf(example) + example.length..header.length) {
                val partial = header.take(end)
                val document = parseHistoryMarkdownDocument(partial)
                assertTrue(partial, example in document.markdownForCopy(MarkdownCopyHooks("Image")))
            }
        }
    }

    @Test
    fun comparisonsInLiteralTitlesLeaveTheNextSectionIndependent() {
        val example = "![Example](example.png)[^a]"
        val sections =
            listOf("Latency < 5 ms", "p<0.05", "x<y", "\"x<y\"", "x<y 'A'").joinToString("\n") {
                "<details><summary>$it\n<code>$example</code></summary>Body</details>"
            }
        assertLiteralExample(sections, example)
    }

    @Test
    fun indentedCodeInAQuoteOrListCannotSupplyTheClosingTag() {
        val next = "<details><summary>Next</summary>Ready</details>"
        for ((prefix, path) in listOf("> " to "1/0", "- " to "1/0/0")) {
            val source = "<details><summary>Use\n$prefix    </summary>\nKeep\n</details>\n$next"
            val blocks = markdownBlocks(source, foldSections = true, showCode = true)
            assertEquals(source, "</summary>\n", conversationMarkdownCode(source, path)?.text)
            val buttons =
                blocks.filterIsInstance<MarkdownBlock.Paragraph>().filter { it.disclosure != null }
            assertEquals(source, "Next", buttons.single().text.text)
            assertTrue(source, blocks.markdownFindPassages().any { it.text == "Keep" })
        }
    }

    @Test
    fun aCodeSpanAcrossAnApparentTitleEndKeepsItsExampleLiteral() {
        val image = "![Example](example.png)[^a]"
        val example = "<details><summary><b>Use</b> `</summary>\nand $image or <details>` here"
        val outer = "<details><summary>Outer</summary>"
        for (header in
            listOf(
                example,
                "<details><summary>`one\n$image` <b>bad</i></summary>",
                "<details><summary>`</summary>\nexample` and `two\n$image`",
                "$outer$example\n</details>",
                "$outer\n- " + example.replace("\n", "\n  ") + "\n</details>",
                "$outer\n" + example.prependIndent("> ") + "\n</details>",
            )) {
            assertLiteralExample("$header\nKeep\n</details>", image)
        }
    }

    @Test
    fun aStandaloneWrapperCannotInterruptAnInlineTitleExample() {
        val example = "![Example](example.png)[^a]"
        for (wrapper in
            listOf(
                "</details>",
                "  </details>",
                "<details><summary>Sample</summary>",
                "<details><summary>Sample</summary>Demo</details>",
            )) {
            val title = "Use `</summary> or\n$wrapper\nand $example` here"
            assertLiteralExample("<details><summary>$title</summary>\nKeep\n</details>", example)
        }
    }

    @Test
    fun aQuotedDetailsEndAtTheLineBreakKeepsTheCodeExampleLiteral() {
        val image = "![Example](example.png)[^a]"
        val start = "<details><summary><b>Use</b> `"
        val sample = "$start<details>Sample</details>\nand $image` here</summary>"
        val ends = "$start</summary> or </details>\nand $image` here"
        val mixed = "$start</summary> or </details>\nand <details> $image` here</summary>"
        val longer = "$start`</summary> or </details>\ntry ` or <summary> $image`` here</summary>"
        val outer = "<details><summary>Outer</summary>"
        for (header in listOf(sample, "$ends</summary>", "$ends\n  </summary>", mixed, longer)) {
            assertLiteralExample("$header\nKeep\n</details>", image)
            val quoted = header.prependIndent("> ")
            assertLiteralExample("$outer\n$quoted\n</details>\n</details>", image)
        }
    }

    @Test
    fun aTitleCodeSpanCanEndInsideApparentEmphasis() {
        val example = "![Example](example.png)[^a]"
        for (end in listOf("*key` here*", "<b>key` here</b>")) {
            val title = "Use `</summary> or </details>\nand $example $end"
            assertLiteralExample("<details><summary>$title</summary>\nKeep\n</details>", example)
        }
    }

    @Test
    fun aBacktickEntityAfterASectionCannotCompleteItsTitleCode() {
        val source =
            "<details><summary>Key `</summary>Ready</details>\n" +
                "Type &#96; before </summary> or `end`.\n" +
                "<details><summary>Next</summary>Done</details>"
        val blocks = markdownBlocks(source, foldSections = true)
        val buttons =
            blocks.filterIsInstance<MarkdownBlock.Paragraph>().filter { it.disclosure != null }
        assertEquals(listOf("Key `", "Next"), buttons.map { it.text.text })
        assertEquals(
            listOf("Key `", "Ready", "Type ` before </summary> or end.", "Next", "Done"),
            blocks.markdownFindPassages().map { it.text },
        )
    }

    @Test
    fun codeAfterACompactSectionLeavesRealImagesAndNotesActive() {
        for (title in listOf("<b>Key</b> `", "Key `<b>bad</i>")) {
            for (after in listOf("type `</summary>`", "type ` before <summary>Title</summary>")) {
                val source =
                    "<details><summary>$title</summary>Ready</details>\n" +
                        "Read ![Actual](live.png)[^b] and $after\n\n[^b]: Real"
                val document = parseSearchMarkdown(source)
                assertEquals(source, "live.png", document.markdownImages().single().destination)
                assertEquals(source, "b", document.footnoteReferences().single().label)
            }
        }
    }

    @Test
    fun aWrappedNestedTitleStaysLiteralBesideAnotherHeaderAndInContainers() {
        val example = "![Example](example.png)[^a]"
        val inner = "<details><summary>Inner\n<code>$example</code></summary>End</details>"
        for (nested in
            listOf(
                inner,
                "\n$inner",
                inner.replace("Inner\n", "Inner\n\n"),
                "\n- " + inner.replace("\n", "\n  ") + "  ",
                "\n  - " + inner.replace("\n", "\n\n    "),
                "\n" + inner.prependIndent("> "),
            )) {
            val outer = "<details><summary>Outer\n<b>Title</b></summary>$nested\n</details>"
            assertLiteralExample(outer, example)
        }
    }

    @Test
    fun aRejectedStyleKeepsTheWholeTitleLiteral() {
        val example = "![Example](example.png)[^a]"
        val code = "<code>$example</code>"
        for (title in
            listOf(
                "Report\n$code <b>Note</i>",
                "<span>Report\n$code</span>",
                "<i class='note'>Report\n`</summary>` here\n$code</i>",
                "Report\n$code <small>Note</small> and `</summary>` or `</details>`",
            )) {
            val header = "<details><summary>$title</summary>"
            assertLiteralExample("$header\nKeep\n</details>", example)
            val quoted = header.prependIndent("> ")
            assertLiteralExample(
                "<details><summary>Outer</summary>\n$quoted\n</details>\n</details>",
                example,
            )
            val body = "$header\n![Live](live.png)\n</details>"
            val document = parseHistoryMarkdownDocument(body)
            assertEquals(body, "live.png", document.markdownImages().single().destination)
            assertTrue(body, example in document.markdownForCopy(MarkdownCopyHooks("Image")))
            for (end in header.indexOf(example) + example.length..header.length) {
                val partial = header.take(end)
                assertTrue(partial, parseHistoryMarkdownDocument(partial).markdownImages().none())
            }
        }
    }

    private fun assertLiteralExample(header: String, example: String) {
        val next = "<details><summary>Next</summary>![Real](real.png)[^b]</details>"
        val source = "$header\n$next\n\n[^a]: Example\n\n[^b]: Real"
        val document = parseSearchMarkdown(source)
        assertEquals(
            source,
            listOf("real.png"),
            document.markdownImages().map { it.destination }.toList(),
        )
        assertEquals(
            source,
            listOf("b"),
            document.footnoteReferences().map { it.label }.toList(),
        )
        assertTrue(source, example in document.markdownForCopy(MarkdownCopyHooks("Image")))
        val blocks = markdownBlocks(source, foldSections = true)
        val buttons =
            blocks.filterIsInstance<MarkdownBlock.Paragraph>().filter { it.disclosure != null }
        assertEquals(source, "Next", buttons.single().text.text)
        assertTrue(source, blocks.markdownFindPassages().any { example in it.text })
        val offset = source.indexOf("Example")
        val hit = offset until offset + "Example".length
        val result = workspaceSearchMarkdownExcerpt(source, listOf(hit), document)
        assertEquals(source, hit, result.sourceRange)
        assertTrue(source, example in result.text)
        assertEquals(source, "Example", result.text.substring(result.ranges.single()))
    }

    @Test
    fun aLiteralTitleLeavesCodeInItsContainerAndTheNextSectionIntact() {
        val example = "</summary>\n![Example](image.png)"
        val next = "<details><summary>Next</summary>OK</details>"
        for (code in listOf("~~~html\n$example\n~~~", example.prependIndent("    "))) {
            val inner = "<details><summary>Inner\n\n$code\n\nVisible\n</details>"
            val source =
                "<details><summary>Outer</summary>\n" +
                    inner.prependIndent("> ") +
                    "\n</details>\n$next"
            val document = parseHistoryMarkdownDocument(source)
            assertEquals(source, "$example\n", conversationMarkdownCode(source, "1/1")?.text)
            assertTrue(source, document.markdownImages().none())
            assertEquals(
                source,
                "Next",
                (document.lastChild.previous as MarkdownSummary).label.literal,
            )
        }
    }

    @Test
    fun aRejectedSummaryCannotCreateImagesOrFootnoteReferences() {
        val image = "![Image](sample.png)[^a]"
        val start = "<details><summary>Example</summary>$image"
        val wrapped = "<details><summary>Build\n<b>Example</b></summary>$image"
        val unfinishedFence = "<details><summary>Code</summary>```html"
        for (example in
            listOf(
                start,
                wrapped,
                "$start</details>Extra",
                "$wrapped</details>Extra",
                "$unfinishedFence\n$start",
                "$unfinishedFence\n$wrapped",
            )) {
            val source = "$example\nLater\n\n[^a]: Example note"
            val document = parseHistoryMarkdownDocument(source)
            assertTrue(example, document.markdownImages().none())
            assertTrue(example, document.footnoteReferences().none())
            val lines =
                generateSequence(document.firstChild) { it.next }.filterIsInstance<HtmlBlock>()
            assertEquals(example, lines.joinToString("\n") { it.literal })
            assertEquals("Later", (document.lastChild.firstChild as Text).literal)
        }
    }

    @Test
    fun aWrappedSummaryReleasesItsInlineBodyOnlyWhenConfirmed() {
        val start = "<details><summary>Build\r\n<code>app.apk</code></summary>![Preview](image.png)"
        val next = "<details><summary>Next</summary>OK</details>"
        val source = "$start</details>Extra\r\n$next"
        val document = parseSearchMarkdown(source)
        assertTrue(document.markdownImages().none())
        val offset = source.indexOf("Preview")
        val excerpt =
            workspaceSearchMarkdownExcerpt(source, listOf(offset until offset + 7), document)
        assertEquals("Preview", excerpt.text.substring(excerpt.ranges.single()))
        assertTrue("![Preview](image.png)" in excerpt.text)
        val buttons =
            generateSequence(document.firstChild) { it.next }.filterIsInstance<MarkdownSummary>()
        assertEquals("Next", buttons.single().label.literal)

        val complete = parseHistoryMarkdownDocument("$start</details>\r\n$next")
        assertEquals("Build app.apk", (complete.firstChild as MarkdownSummary).label.literal)
        assertEquals("image.png", complete.markdownImages().single().destination)
    }

    @Test
    fun aWrappedCodeLabelKeepsImageSyntaxLiteralDuringStreaming() {
        val example = "![Preview](image.png)"
        val source = "<details><summary>Example\n<code>$example</code></summary>OK</details>"
        for (end in source.indexOf(example) + example.length..source.length) {
            val partial = source.take(end)
            val document = parseHistoryMarkdownDocument(partial)
            assertTrue(partial, document.markdownImages().none())
            val blocks = markdownBlocks(partial, foldSections = true, requireUrlTerminator = true)
            assertTrue(partial, blocks.markdownFindPassages().any { example in it.text })
            val button = (blocks.first() as MarkdownBlock.Paragraph).disclosure
            assertEquals(partial, end == source.length, button != null)
        }
    }

    @Test
    fun aTagInRejectedMultilineCodeCannotChangeTheNextSectionsPairing() {
        val example = "<details><summary>Example</summary>`one <details>\ntwo` </details> Extra"
        val section = "<details><summary>Next</summary>![Image](sample.png)[^a]</details>"
        val document = parseHistoryMarkdownDocument("$example\n$section\n\n[^a]: Note")
        val summary = document.markdownBlockAt("2") as MarkdownSummary
        assertEquals("Next", summary.label.literal)
        assertEquals(1, summary.disclosure.bodySize)
        assertEquals("sample.png", document.markdownImages().single().destination)
        assertEquals("a", document.footnoteReferences().single().label)
    }
}

class MarkdownDisclosureTitleBoundaryTest {
    @Test
    fun aMarkdownLinkCannotSupplyAMissingSummaryEnd() {
        val next = "<details><summary>Next</summary>Done</details>"
        for (link in
            listOf(
                "[Docs](https://example.org \"</summary>\")",
                "\n  [Docs](https://example.org \"</summary>\")",
                "[</summary>](guide)",
                "[</summary>][manual]",
                "[Read </summary> here]",
                "[Read </summary>\n</details>\nmore]",
                "[Read </summary> here][]",
                "![Icon </summary>][manual]",
                "[<details> </summary>](guide)",
                "![Icon </summary>](icon.png)",
                "Title\n\n[guide]: docs \"</summary>\n</details>\nmore\"",
            )) {
            val source =
                "<details><summary>$link\nVisible\n</details>\n$next" +
                    "\n[read </summary> here]: help\n[manual]: help" +
                    "\n[read </summary> </details> more]: help"
            val blocks = markdownBlocks(source, foldSections = true, interactiveLinks = true)
            val buttons =
                blocks.filterIsInstance<MarkdownBlock.Paragraph>().filter { it.disclosure != null }
            assertEquals(source, listOf("Next"), buttons.map { it.text.text })
            assertTrue(source, blocks.markdownFindPassages().any { "Visible" in it.text })
        }
    }

    @Test
    fun completeInlineCodeAndKeysNeedOnlyTheTitleAsParserInput() {
        val opening = "<details>"
        for ((label, expected) in
            listOf(
                "<kbd>&#96;</kbd>" to "Use `",
                "<kbd>`</kbd>" to "Use `",
                "<code>options[0]: true</code>" to "Use options[0]: true",
            )) {
            val header = "$opening<summary>Use\n$label</summary>"
            for (size in listOf(13, 13_000)) {
                val body = "x".repeat(size)
                val source = "$header$body</details>"
                // Keep the full document available for lookahead, but give the reader
                // only the candidate header as input.
                val reader =
                    SummaryReader(
                        opening.length + "<summary>".length,
                        emptyList(),
                        DisclosureBoundaries(source),
                    )
                val result =
                    reader.readCandidate(header, opening.length, header.indexOf("</summary>"))
                assertEquals(label, header.length, result?.end)

                val blocks = markdownBlocks(source, foldSections = true)
                val title = blocks.first() as MarkdownBlock.Paragraph
                assertEquals(label, MarkdownDisclosure(false, 1), title.disclosure)
                assertEquals(
                    label,
                    listOf(expected, body),
                    blocks.markdownFindPassages().map { it.text },
                )
            }
        }
    }

    @Test
    fun independentTitlesNeedOnlyTheirOwnSectionAsParserInput() {
        val opening = "<details>"
        for (label in
            listOf(
                "\"x<y\"",
                "x<y 'A'",
                "x<y = 'A'",
                "<?xml",
                "<!--",
                "<![CDATA[",
                "[<b>Android</b>]",
                "<kbd>[</kbd> Key",
                "[Guide][manual] and <kbd>[</kbd>",
                "[Open",
                "[Docs](guide",
                "[Docs](guide \"unfinished",
            )) {
            val title = "<summary>$label\n<code>app</code></summary>"
            val body =
                "[Guide](help \"read\") [`app`](guide) [`notes`][manual] `](url)` <i title=\"](a)\">x</i>"
            val input = "${title}Press <kbd>]</kbd> $body</details>\n"
            val section = opening + input
            val paragraph = section.repeat(36)
            val boundaries = DisclosureBoundaries("$paragraph\n?> --> ]]>")
            // Each title must resolve with only its own section as input, even when
            // a delimiter in a later paragraph could appear to finish it.
            for (offset in 0 until paragraph.length - section.length step section.length) {
                val start = offset + opening.length
                val reader = SummaryReader(start + "<summary>".length, emptyList(), boundaries)
                val result = reader.read(start, input, truncated = true)
                assertEquals(label, start + title.length, result?.end)
            }
        }
    }
}

class MarkdownDisclosureTest {
    @Test
    fun rawHtmlExamplesKeepTheirOwnDisclosureTagsLiteral() {
        val sample = "<details><summary>Example</summary>Code</details>"
        val next = "<details><summary>Next</summary>Ready</details>"
        val div = "<div>\n$sample\n</div>"
        val span = "<span>\n![Example](image.png)\n~~~\n$sample\n~~~"
        for (example in listOf(div, span)) {
            val outside = parseHistoryMarkdownDocument("$example\n\n$next")
            assertEquals(example, (outside.firstChild as HtmlBlock).literal)
            assertTrue(outside.markdownImages().none())
            assertEquals("Next", (outside.firstChild.next as MarkdownSummary).label.literal)
        }

        for (example in listOf("<pre>\n</details>\n</pre>", "<!--\n</details>\n-->")) {
            val source = "<details><summary>Check</summary>\n$example\n</details>\n$next"
            val summary = parseHistoryMarkdownDocument(source).firstChild as MarkdownSummary
            assertEquals(1, summary.disclosure.bodySize)
            assertEquals(example, (summary.next as HtmlBlock).literal)
            assertEquals("Next", (summary.next.next as MarkdownSummary).label.literal)
        }
    }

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
    fun aLinkStartingBesideTheSummaryKeepsItsContinuationAndSearchOffsets() {
        val source =
            "<details><summary>APK</summary>[Build\r\nready](https://example.com/app)</details>\r\nAfter"
        val document = parseSearchMarkdown(source)
        val summary = document.firstChild as MarkdownSummary
        assertEquals(1, summary.disclosure.bodySize)
        assertEquals("https://example.com/app", (summary.next.firstChild as Link).destination)
        val offset = source.indexOf("ready")
        val range = offset until offset + 5
        assertEquals("1", document.workspaceSearchReadingBlock(range)?.first)
        val excerpt = workspaceSearchMarkdownExcerpt(source, listOf(range))
        assertEquals("Build ready", excerpt.text)
        assertEquals(listOf(6..10), excerpt.ranges)
        assertEquals("After", (summary.next.next.firstChild as Text).literal)
    }

    @Test
    fun aMultilineCodeSpanStartingBesideTheSummaryKeepsItsLiteralCloser() {
        val source = "<details><summary>APK</summary>`Build\nready</details>`\n</details>\nAfter"
        val summary = parseHistoryMarkdownDocument(source).firstChild as MarkdownSummary
        assertEquals(1, summary.disclosure.bodySize)
        assertEquals("Build ready</details>", (summary.next.firstChild as Code).literal)
        assertEquals("After", (summary.next.next.firstChild as Text).literal)
    }

    @Test
    fun aBodyStartingOnTheSummaryLineKeepsItsSourceAndFollowingBlocks() {
        val source =
            "<details><summary>Build</summary>**First**[^a]\n\nSecond\n</details>\n" +
                "**After**\n\n[^a]: Note"
        val document = parseWorkspaceSearchMarkdownDocument(source)
        val summary = document.firstChild as MarkdownSummary
        assertEquals(MarkdownDisclosure(initiallyOpen = false, bodySize = 2), summary.disclosure)
        assertTrue(summary.next.firstChild is StrongEmphasis)
        assertEquals("a", document.footnoteReferences().single().label)
        for ((index, word) in listOf("Build", "First", "Second", "After").withIndex()) {
            val offset = source.indexOf(word)
            val hit = document.workspaceSearchReadingBlock(offset until offset + word.length)
            assertEquals(word, index.toString(), hit?.first)
        }
    }

    @Test
    fun aCloserOnTheLastBodyLineKeepsTheFollowingParagraphOutside() {
        val source =
            "<details>\r\n<summary>Build</summary>\r\nFirst\r\n  **Last**[^a]</details>  \r\n" +
                "**After**\r\n\r\n[^a]: Note"
        val document = parseWorkspaceSearchMarkdownDocument(source)
        val summary = document.firstChild as MarkdownSummary
        assertEquals(1, summary.disclosure.bodySize)
        val body = summary.next
        assertTrue(body.lastChild is MarkdownFootnoteReference)
        assertTrue(body.next.firstChild is StrongEmphasis)
        val last = body.sourceSpans.last()
        assertEquals(source.indexOf("</details>"), last.inputIndex + last.length)
        for ((index, word) in listOf("Build", "Last", "After").withIndex()) {
            val offset = source.indexOf(word)
            val hit = document.workspaceSearchReadingBlock(offset until offset + word.length)
            assertEquals(word, index.toString(), hit?.first)
        }
    }

    @Test
    fun indentedCodeAfterAnInlineCloserStaysLiteralAndKeepsItsLineEndings() {
        val section =
            "<details><summary>Build</summary>## Done ##</details>\n" +
                "<details><summary>Notes</summary>\r\nDone</details>\r\n"
        val source = section + "    **Example**\r\n    ![Image](sample.png)\nAfter"
        val document = parseWorkspaceSearchMarkdownDocument(source)
        assertEquals(1, (document.firstChild as MarkdownSummary).disclosure.bodySize)
        assertEquals(
            "**Example**\r\n![Image](sample.png)\n",
            conversationMarkdownCode(source, "4")?.text,
        )
        val offset = source.indexOf("After")
        assertEquals("5", document.workspaceSearchReadingBlock(offset until offset + 5)?.first)
        assertEquals(5, document.lastChild.sourceSpans.single().lineIndex)
    }

    @Test
    fun linkDefinitionsBesideTheCloserResolveInsideAndOutsideTheSection() {
        val url = "https://example.com/build"
        val start = "<details><summary>Build</summary>\n[Inside][apk]"
        for (middle in
            listOf(
                "</details>\n[apk]: $url",
                "\n\n[apk]: $url\n</details>",
                "\n\n[apk]: $url</details>",
                "\n\n[apk]:\n  $url</DETAILS>  ",
            )) {
            val source = "$start$middle\n\n[Outside][apk]"
            val document = parseWorkspaceSearchMarkdownDocument(source)
            for (block in listOf(document.firstChild.next, document.lastChild)) {
                assertEquals(source, url, (block.firstChild as Link).destination)
            }
            assertTrue(source, document.firstChild is MarkdownSummary)
        }
    }

    @Test
    fun aDividerOrHeadingAfterTheCloserStaysOutsideTheSection() {
        val section = "<details><summary>Build</summary>\n**Done**</details>\n"
        for (suffix in listOf("---\nAfter", "After\n---", "After\n===")) {
            val source = section + suffix
            val document = parseWorkspaceSearchMarkdownDocument(source)
            val summary = document.firstChild as MarkdownSummary
            assertEquals(1, summary.disclosure.bodySize)
            val body = summary.next
            assertTrue(body is Paragraph)
            assertTrue(body.lastChild is StrongEmphasis)
            val divider = suffix.startsWith("---")
            if (divider) assertTrue(body.next is ThematicBreak)
            val after = document.lastChild
            if (!divider) assertTrue(after is Heading)
            assertEquals("After", (after.firstChild as Text).literal)
            val offset = source.indexOf("After")
            val hit = document.workspaceSearchReadingBlock(offset until offset + 5)
            assertEquals(if (divider) "3" else "2", hit?.first)
        }
    }

    @Test
    fun aCompletedSectionStaysFoldableWhileADividerStreamsIn() {
        val section = "<details><summary>Build</summary>\nDone</details>\n"
        for (marker in listOf("-", "--", "---", "  ===")) {
            val source = section + marker
            val document = parseWorkspaceSearchMarkdownDocument(source)
            val summary = document.firstChild as MarkdownSummary
            assertEquals(1, summary.disclosure.bodySize)
            val outside = summary.next.next
            val standalone = parseHistoryMarkdownDocument(marker).firstChild
            assertEquals(standalone.javaClass, outside.javaClass)
            assertEquals(section.length, outside.sourceSpans.single().inputIndex)
            if (outside.firstChild is Text) {
                val offset = source.indexOf(marker.trim(), section.length)
                assertEquals(offset, outside.firstChild.sourceSpans.single().inputIndex)
            }
        }
    }

    @Test
    fun headingsAndDividersKeepTheirMarkdownAtTheEndOfTheBody() {
        for (body in listOf("## Done", "## Done ##", "Done\n---", "Done\n===", "***", "---")) {
            val source = "<details><summary>Build</summary>\n$body</details>\nAfter"
            val summary = parseHistoryMarkdownDocument(source).firstChild as MarkdownSummary
            assertEquals(1, summary.disclosure.bodySize)
            if (body == "***" || body == "---") {
                assertTrue(source, summary.next is ThematicBreak)
            } else {
                val heading = summary.next as Heading
                assertEquals(source, if (body.endsWith("===")) 1 else 2, heading.level)
                assertEquals("Done", (heading.lastChild as Text).literal)
            }
            assertEquals("After", (summary.next.next.firstChild as Text).literal)
        }
    }

    @Test
    fun nestedExamplesStayLiteralAndTheNextTopLevelSectionStillFolds() {
        val outer = "<details><summary>Outer</summary>"
        val inner = "<details><summary>One</summary>Example[^a]</details>"
        val starts =
            listOf(
                "<details>\n<summary>Outer</summary>\n$inner",
                "$outer$inner",
                "$outer\n<details><summary>One</summary>Example[^a]\n\nBody\n</details>",
                "$outer\n<details class=\"example\">\n<summary>One</summary>\n\nBody\n</details>",
                "$outer\n- <details><summary>One</summary>Example[^a]\n</details>",
                "$outer\n> $inner",
                "$outer\n1. Item <details><summary>One</summary>Body</details>",
                "$outer\nItem | Value\n--- | ---\nOne | <details>Body</details>",
                "${outer}Example \\</details>\n$inner",
            )
        for (start in starts) {
            val source =
                "$start\n<details>\n<summary>Two</summary>\nVisible\n</details>\n</details>\n" +
                    "<details open>\n<summary>Next</summary>\nActual[^b]\n\n" +
                    "[^b]: Real note\n\n</details>\nAfter\n\n[^a]: Example note"
            val document = parseHistoryMarkdownDocument(source)
            val summaries =
                generateSequence(document.firstChild) { it.next }
                    .filterIsInstance<MarkdownSummary>()
            assertEquals(source, listOf("Next"), summaries.map { it.label.literal }.toList())
            val summary = summaries.single()
            assertEquals(MarkdownDisclosure(initiallyOpen = true, bodySize = 1), summary.disclosure)
            assertEquals("After", (summary.next.next.firstChild as Text).literal)
            val note = document.footnoteReferences().single()
            assertEquals("b", note.label)
            assertEquals(1, note.number)
        }
    }

    @Test
    fun aCloserWithinAListCannotHideTheNextLineOrBlockTheNextSection() {
        val source =
            "<details><summary>Outer</summary>\n- Item</details>\nAfter\n" +
                "<details><summary>Next</summary>Visible</details>"
        val document = parseWorkspaceSearchMarkdownDocument(source)
        assertTrue(document.firstChild is HtmlBlock)
        assertEquals("Next", (document.firstChild.next.next as MarkdownSummary).label.literal)
        val offset = source.indexOf("After")
        assertEquals("1/0/0", document.workspaceSearchReadingBlock(offset until offset + 5)?.first)
    }

    @Test
    fun anInvalidLabelCannotConsumeTheFollowingSection() {
        val example = "<details><summary></summary>Example</details>"
        val source = "$example\n<details><summary>Next</summary>Visible</details>"
        val document = parseHistoryMarkdownDocument(source)
        assertEquals(example, (document.firstChild as HtmlBlock).literal)
        assertEquals("Next", (document.firstChild.next as MarkdownSummary).label.literal)
    }

    @Test
    fun anEmptySectionDoesNotShiftTheFollowingSearchTarget() {
        for (body in listOf("", "  ", "\n\n")) {
            val source = "<details><summary>Empty</summary>$body</details>\nAfter"
            val document = parseWorkspaceSearchMarkdownDocument(source)
            assertEquals(0, (document.firstChild as MarkdownSummary).disclosure.bodySize)
            val offset = source.indexOf("After")
            assertEquals(
                source,
                "1",
                document.workspaceSearchReadingBlock(offset until offset + 5)?.first,
            )
        }
    }

    @Test
    fun incompleteOrAmbiguousSectionsDoNotHideText() {
        val start = "<details>\n<summary>Check</summary>\n"
        for (source in
            listOf(
                start + "First\n\nLast\n</det",
                "<details><summary>\n<b>Title</b>\n</summary>First\n\nLast\n</det",
                "<details><summary>Outer</summary>\n<details><summary>\n<i>Title</i>\n</summary>\nBody\n</details>\n</details>",
                "<details>\nNo label\n</details>",
                start + start + "Nested\n</details>\n</details>",
                start + "<summary>Extra</summary>\nLast\n</details>",
                start + "Example <details><summary>Inner</summary>Text</details>\n</details>",
                start + "## Example <details><summary>Inner</summary>Text</details>\n</details>",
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
