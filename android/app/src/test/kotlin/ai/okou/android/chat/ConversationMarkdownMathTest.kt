package ai.okou.android.chat

import ai.okou.android.OkouMonoFontFamily
import ai.okou.android.instructions.styleInstructionsMarkdown
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import org.commonmark.node.*
import org.commonmark.node.Paragraph
import org.junit.Assert.*
import org.junit.Test

class ConversationMarkdownMathTest {
    @Test
    fun inlineSyntaxStaysAtomicInsideProseListsQuotesAndTables() {
        val formula = """\(a_1 * b ~~ \sqrt{c} \text{甲 <b>#123456 https://okou.ai</b>}\)"""
        val row = "| Expression |\n| --- |\n| $formula |"
        val source = "甲**$formula**乙\n\n- $formula\n\n> $formula\n\n$row"
        val document = parseConversationMarkdownWithLinks(source)
        val formulas = document.descendants().filterIsInstance<MarkdownMathInline>().toList()
        val expectedList = List(4) { formula.substring(2, formula.length - 2) }
        assertEquals(expectedList, formulas.map { it.formula.source })
        assertTrue(formulas.all { it.firstChild == null })
        val actual =
            Regex(Regex.escape(formula))
                .findAll(conversationMarkdownForCopy(source, "Image"))
                .count()
        assertEquals(4, actual)
    }

    @Test
    fun inlineDelimitersStayLiteralInCodeDestinationsAndAttributes() {
        val source =
            "Currency: \$10 and \$20. Escaped: \\\\(not math\\\\).\n\n" +
                "Code: `\\(code\\)`.\n\n" +
                "[link](<https://okou.ai/\\(destination\\)>) <span title=\"\\(attribute\\)\">label</span>\n\n" +
                "    \\(indented\\)\n\n```text\n\\(fenced\\)\n$$\n```"
        val ast = parseConversationMarkdownWithLinks(source)
        assertTrue(ast.descendants().none { it is MarkdownMathInline || it is MarkdownMathBlock })
        val copy = conversationMarkdownForCopy(source, "Image")
        assertTrue(copy.contains("\$10 and \$20"))
        assertTrue(copy.contains("\\(not math\\)"))
        assertTrue(copy.contains("\\(fenced\\)"))
    }

    @Test
    fun displayBracketAndDollarSyntaxSupportsOneLineAndContainers() {
        val source =
            "\\[ x^2 \\]\n\n" +
                "> - $$\r\n>   \\frac{a}{b}\r\n>   $$\r\n\r\n" +
                "\$\$\\sqrt{3}\$\$\n\n" +
                "> \\[\n> \\begin{aligned} a &= b \\\\\n> c &= d \\end{aligned}\n> \\]"
        val expected =
            listOf(
                "x^2",
                "\\frac{a}{b}",
                "\\sqrt{3}",
                "\\begin{aligned} a &= b \\\\\nc &= d \\end{aligned}",
            )
        for (document in
            listOf(
                parseHistoryMarkdownDocument(source),
                parseCodeMarkdownDocument(source),
                parseWorkspaceSearchMarkdownDocument(source),
                parseConversationMarkdownWithLinks(source),
            )) {
            val actual =
                document
                    .descendants()
                    .filterIsInstance<MarkdownMathBlock>()
                    .map { it.formula.source }
                    .toList()
            assertEquals(expected, actual)
        }
    }

    @Test
    fun unclosedDisplayOpenersKeepOrdinaryMarkdownAndInlineMathIntact() {
        val citation = """\[1] See **bold** and [docs](https://okou.ai) with \(x^2\)"""
        val shell = """$$ expands to **PID** and `echo $$`"""
        val wrapped = "Click\n\\[Continue] **now**\n\nThe shell variable\n$$\nis the PID."
        val streaming = """\[\frac{a_1}{b}""" + "\n\nNext paragraph."

        val citationNodes = parseConversationMarkdownWithLinks(citation).descendants().toList()
        assertTrue(citationNodes.none { it is MarkdownMathBlock })
        assertEquals(1, citationNodes.filterIsInstance<StrongEmphasis>().size)
        assertEquals("https://okou.ai", citationNodes.filterIsInstance<Link>().single().destination)
        assertEquals(
            listOf("x^2"),
            citationNodes.filterIsInstance<MarkdownMathInline>().map { it.formula.source },
        )

        val shellNodes = parseHistoryMarkdownDocument(shell).descendants().toList()
        assertTrue(shellNodes.none { it is MarkdownMathBlock })
        assertEquals(1, shellNodes.filterIsInstance<StrongEmphasis>().size)
        assertEquals("echo $$", shellNodes.filterIsInstance<Code>().single().literal)

        val wrappedNodes = parseHistoryMarkdownDocument(wrapped).descendants().toList()
        assertTrue(wrappedNodes.none { it is MarkdownMathBlock })
        assertEquals(2, wrappedNodes.filterIsInstance<Paragraph>().size)

        val streamingNodes = parseHistoryMarkdownDocument(streaming).descendants().toList()
        assertTrue(streamingNodes.none { it is MarkdownMathBlock })
        assertEquals(2, streamingNodes.filterIsInstance<Paragraph>().size)
        assertEquals(
            listOf("[\\frac{a_1}{b}", "Next paragraph."),
            conversationMarkdownFindPassages(streaming, false, emptyMap()).map { it.text },
        )
    }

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
    fun findCopyAndWorkspaceSearchPreserveOriginalLatexAndNestedBlockPath() {
        val term = "\\frac{α_1}{β}"
        val source = "📐 Inline \\($term\\)\r\n\r\n> - \\[\r\n>   $term\r\n>   \\]"
        val copy = conversationMarkdownForCopy(source, "Image")
        assertEquals(2, Regex(Regex.escape(term)).findAll(copy).count())
        assertTrue(
            conversationMarkdownFindPassages(source, false, emptyMap()).all { term in it.text },
        )
        val start = source.lastIndexOf(term)
        val range = start until start + term.length
        val excerpt = workspaceSearchMarkdownExcerpt(source, listOf(range))
        assertEquals(term, excerpt.text.substring(excerpt.ranges.single()))
        assertEquals(range, excerpt.sourceRange)
        val message = testReply(source)
        assertEquals("1/0/0/0", message.workspaceSearchTarget(range, false).markdownBlockPath)
    }

    @Test
    fun mathInTableKeepsTheAuthoredPipeEscapesInCopyAndSearch() {
        val raw = """\(\left\\|a\right\\|\)"""
        val source = "| Formula |\n| --- |\n| Value $raw |"
        val start = source.indexOf(raw)
        val range = start until start + raw.length
        val excerpt = workspaceSearchMarkdownExcerpt(source, listOf(range))
        assertEquals(raw, excerpt.text.substring(excerpt.ranges.single()))
        assertTrue(raw in conversationMarkdownForCopy(source, "Image"))
        assertTrue(raw in conversationMarkdownFindPassages(source, false, emptyMap()).single().text)
        val formula =
            parseHistoryMarkdownDocument(source)
                .descendants()
                .filterIsInstance<MarkdownMathInline>()
                .single()
                .formula
        assertEquals("""\left\|a\right\|""", formula.source)
    }

    @Test
    fun onlyActionableArtifactLinksJoinTheReplyGallery() {
        val video = "/artifacts/recording1.mp4"
        val body =
            """
            | Recording | More |
            | --- | --- |
            | $video | [Web](https://example.org/demo.mp4) |
            | [Unsafe](/folder/../artifacts/unsafe0001.mp4) | `/artifacts/sample0001.mp4` |

            [![Chart](/artifacts/frames0001.png)](/artifacts/detail0001.pdf)

            [ ![Poster](/artifacts/poster0001.png) ](/artifacts/trailer001.mp4)
            """
                .trimIndent()
        val reply = reply(body, runId = "run")
        val markdown =
            ReplyMarkdown(
                reply.blocks,
                interactiveLinks = true,
                artifactParser = WorkspaceArtifactParser,
            )
        fun sources(enabled: Boolean) =
            markdown.previewPages(reply.id, reply.id) { enabled }.map { it.second.source }
        assertEquals(listOf(video), sources(true))
        assertEquals(emptyList<String>(), sources(false))
    }

    @Test
    fun imageArtifactCardsFromCollapsedTablesAreDeduplicatedAgainstTheLatestTable() {
        val chart = "https://a.okou.io/aaaaaaaaaa.png"
        val diagram = "https://a.okou.io/bbbbbbbbbb.png"
        val earlier =
            reply(
                """
                | [Chart]($chart) | Result |
                | --- | --- |
                | [Diagram]($diagram) | [Report](/artifacts/cccccccccc.pdf) |
                | [Chart again]($chart) | |
                """
                    .trimIndent(),
                id = "earlier",
                runId = "run-1",
            )
        val candidates = earlierReplyArtifacts(listOf(earlier), WorkspaceArtifactParser)
        val expectedList =
            listOf(
                ReplyArtifact(chart, "Chart").toConversationReplyArtifact(),
                ReplyArtifact(diagram, "Diagram").toConversationReplyArtifact(),
            )
        assertEquals(expectedList, candidates)

        val latest =
            HistoryBlock(
                HistoryBlockKind.Text,
                """
                | Result |
                | --- |
                | ![Latest chart]($chart) |
                """
                    .trimIndent(),
            )
        assertEquals(
            ReplyArtifactGroup(
                listOf(ReplyArtifact(diagram, "Diagram").toConversationReplyArtifact()),
            ),
            ReplyMarkdown(
                    listOf(latest),
                    interactiveLinks = true,
                    earlier = candidates,
                    artifactParser = WorkspaceArtifactParser,
                )
                .footer,
        )
    }

    @Test
    fun workspaceSearchUsesTheReportedUtf16RangeInTheOriginalMarkdown() {
        val word = "截止时间"
        val indexed = "💬 First **$word**.\r\n\r\n$word from the second paragraph."
        val prefix = "\r\n".repeat(10) + '\uFEFF'
        val reply = reply("$prefix$indexed \r\n")
        val start = indexed.lastIndexOf(word)
        val target =
            reply.workspaceSearchTarget(start until start + word.length, inlineImages = true)
        assertEquals("1", target.markdownBlockPath)
        assertEquals(0, target.bodyIndex)
        assertNull(target.markdownImage)

        val messageOnly = reply.workspaceSearchTarget(null, inlineImages = true)
        assertEquals(reply.id, messageOnly.id)
        assertNull(messageOnly.markdownBlockPath)
    }

    @Test
    fun workspaceSearchUsesTheExactInlineImageWithADuplicateDescription() {
        val image = "![Release plan](https://example.com/plan.png)"
        val source = "Status\n\n$image before $image."
        val start = source.lastIndexOf("Release")
        val range = start until start + "Release".length
        val reply = reply(source)

        val target = reply.workspaceSearchTarget(range, inlineImages = true)
        assertEquals("1", target.markdownBlockPath)
        assertEquals("1/1", target.markdownImage)
        assertNull(reply.workspaceSearchTarget(range, inlineImages = false).markdownImage)
    }

    @Test
    fun workspaceSearchOpensAnImageAfterEscapedPipesInTheSameCell() {
        val source =
            "Read the [plan](https://example.org/Release).\n\n" +
                "| Phase | Schedule |\n| --- | --- |\n" +
                "| Review | ${"\\| ".repeat(24)}![Release chart](/artifacts/launch) |"
        val ranges = Regex("Release").findAll(source).map { it.range }.toList()
        val excerpt = workspaceSearchMarkdownExcerpt(source, ranges)
        assertEquals("Release chart", excerpt.text)
        assertEquals(listOf(0..6), excerpt.ranges)
        assertEquals(ranges.last(), excerpt.sourceRange)

        val target = reply(source).workspaceSearchTarget(excerpt.sourceRange, inlineImages = true)
        assertEquals("1/1/1", target.markdownBlockPath)
        assertEquals("1/1/1/0", target.markdownImage)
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

    @Test
    fun inlineGalleryIncludesTheImageWhenOnlyNativeMailLinksCanOpen() {
        val image = "/artifacts/image00001.png"
        val message =
            reply("[![Chart]($image)](https://example.com/report)", id = "provisional-reply")
        val markdown =
            ReplyMarkdown(
                message.blocks,
                interactiveLinks = true,
                artifactParser = WorkspaceArtifactParser,
            )
        assertTrue(markdown.previewPages(message.id, message.id) { true }.isEmpty())
        val mailOnly =
            ConversationLinkActions(
                open = { _, _ -> error("The outer web link cannot open") },
                restoreKey = null,
                restored = {},
                canOpenNonMail = false,
            )
        val pages = markdown.previewPages(message.id, message.id, mailOnly::canOpen)
        assertEquals(listOf(image), pages.map { it.second.source })
    }

    @Test
    fun taskListItemsPreserveCopyOutputFullCodeLookupAndSearchTargets() {
        val source =
            "- [x] Run checks\n\n" +
                "  ```kotlin\n" +
                "  println(\"ok\")\n" +
                "  ```\n" +
                "- [ ] Update docs\n\n" +
                "1. [x] Ordered step"

        val copied = conversationMarkdownForCopy(source, imageLabel = "Image")
        assertTrue(copied.contains("[x] Run checks"))
        assertTrue(copied.contains("[ ] Update docs"))
        assertTrue(copied.contains("1. [x] Ordered step"))

        val code = conversationMarkdownCode(source, "0/0/1")
        assertEquals("kotlin", code?.language)
        assertEquals("println(\"ok\")", code?.text?.trim())

        val message = reply(source, id = "syntax-reply")
        fun searchTarget(token: String): ConversationFindTarget {
            val start = source.indexOf(token)
            return message.workspaceSearchTarget(start until start + token.length, false)
        }
        assertEquals("0/0/0", searchTarget("checks").markdownBlockPath)
        assertEquals("0/0/1", searchTarget("println").markdownBlockPath)
    }

    @Test
    fun instructionsMarkdownStylesStrikethroughTaskMarkersAndCjkWithExactOffsets() {
        val source =
            "- [x] ~~Old rule~~ and ~~[link](https://example.com)~~ and [keep ~~old~~ text](https://example.com/part)\n" +
                "- [ ] Keep ~100 to ~200 literal\n" +
                "不要**「跳过」**检查"
        val styled = styleInstructionsMarkdown(source)
        assertEquals(source, styled.text)

        assertExactSpan(styled, "[x] ") { it.fontFamily == OkouMonoFontFamily }
        assertExactSpan(styled, "~~Old rule~~") { it.textDecoration.hasStrike() }
        assertExactSpan(styled, "[link](https://example.com)") {
            it.textDecoration.hasUnderline() && it.textDecoration.hasStrike()
        }
        assertExactSpan(styled, "~~old~~") {
            it.textDecoration.hasUnderline() && it.textDecoration.hasStrike()
        }
        assertExactSpan(styled, "**「跳过」**") { it.fontWeight == FontWeight.Bold }
        val tildeStart = source.indexOf("~100")
        assertTrue(
            styled.spanStyles.none {
                it.start <= tildeStart && it.end > tildeStart && it.item.textDecoration.hasStrike()
            },
        )
    }

    @Test
    fun cjkDelimiterProcessorCapsDeepNestingAndStaysLinearOnInterleavedDelimiters() {
        val deepNested = "中 " + "*a ".repeat(250) + "a*".repeat(250) + " **「后续」**"
        val deepRun = "中 " + "*".repeat(250) + "a" + "*".repeat(250)
        val interleaved = "中 " + "* ".repeat(500) + "a~~ * ".repeat(500)

        val deepDoc = parseHistoryMarkdownDocument(deepNested)
        assertEquals(100, maxInlineDepth(deepDoc))
        assertTrue(deepDoc.descendants().any { it is StrongEmphasis })

        for (source in listOf(deepNested, deepRun, interleaved)) {
            val doc = parseHistoryMarkdownDocument(source)
            assertTrue(maxInlineDepth(doc) <= 100)
            assertTrue(conversationMarkdownForCopy(source, imageLabel = "Image").isNotEmpty())
            assertEquals(source, styleInstructionsMarkdown(source).text)
            assertTrue(workspaceSearchMarkdownExcerpt(source, emptyList()).text.isNotEmpty())
        }
    }

    @Test
    fun earlierReplyBareArtifactsDeduplicateAndKeepCopyReplyAndSearchAligned() {
        val a1 = "https://a.okou.io/aaaaaaaaaa.pdf"
        val a2 = "https://a.okou.io/bbbbbbbbbb.pdf"
        val first = reply("Created $a1 and $a2", id = "earlier-1", runId = "run-1")
        val latest = reply("Updated $a1", id = "latest-1", runId = "run-1")
        val group =
            ReplyMarkdown(
                    latest.blocks,
                    interactiveLinks = true,
                    earlier = earlierReplyArtifacts(listOf(first), WorkspaceArtifactParser),
                    artifactParser = WorkspaceArtifactParser,
                )
                .footer
        assertEquals(
            listOf(ReplyArtifact(a2, "bbbbbbbbbb.pdf").toConversationReplyArtifact()),
            group.cards,
        )
        assertTrue(group.followsCard)

        val pages =
            ReplyMarkdown(
                    first.blocks,
                    interactiveLinks = true,
                    artifactParser = WorkspaceArtifactParser,
                )
                .previewPages(first.id, first.id) { true }
        assertEquals(listOf(a1, a2), pages.map { it.second.source })

        // Copy reply preserves raw URL text without injecting card UI chrome
        assertEquals("Check $a1", conversationMarkdownForCopy("Check $a1", "Image"))

        // Workspace search block indices remain aligned when bare URLs are present
        val multi = "Intro $a1\n\nTarget paragraph here."
        val targetStart = multi.indexOf("Target")
        val target =
            reply(multi, id = "search-1", runId = null)
                .workspaceSearchTarget(
                    targetStart until targetStart + "Target".length,
                    inlineImages = true,
                )
        assertEquals("1", target.markdownBlockPath)
        assertNull(target.markdownImage)
    }

    private fun reply(source: String, id: String = "reply", runId: String? = null) =
        testReply(source, id = id, runId = runId)

    private fun TextDecoration?.hasStrike() = this?.contains(TextDecoration.LineThrough) == true

    private fun TextDecoration?.hasUnderline() = this?.contains(TextDecoration.Underline) == true

    private fun assertExactSpan(
        styled: AnnotatedString,
        substring: String,
        predicate: (SpanStyle) -> Boolean,
    ) {
        val start = styled.text.indexOf(substring)
        assertTrue(
            styled.spanStyles.any {
                it.start == start && it.end == start + substring.length && predicate(it.item)
            },
        )
    }

    private fun maxInlineDepth(node: Node, depth: Int = 0): Int {
        val nextDepth =
            when {
                node is Block -> 0
                node.firstChild != null -> depth + 1
                else -> depth
            }
        var max = nextDepth
        var child = node.firstChild
        while (child != null) {
            max = maxOf(max, maxInlineDepth(child, nextDepth))
            child = child.next
        }
        return max
    }

    private fun Node.descendants(): Sequence<Node> = sequence {
        var child = firstChild
        while (child != null) {
            yield(child)
            yieldAll(child.descendants())
            child = child.next
        }
    }
}
