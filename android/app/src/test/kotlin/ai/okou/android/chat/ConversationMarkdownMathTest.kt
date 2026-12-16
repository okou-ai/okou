package ai.okou.android.chat

import org.commonmark.node.Code
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.StrongEmphasis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationMarkdownMathTest {
    @Test
    fun inlineSyntaxStaysAtomicInsideProseListsQuotesAndTables() {
        val formula = """\(a_1 * b ~~ \sqrt{c} \text{甲 <b>#123456 https://okou.ai</b>}\)"""
        val row = "| Expression |\n| --- |\n| $formula |"
        val source = "甲**$formula**乙\n\n- $formula\n\n> $formula\n\n$row"
        val document = parseConversationMarkdownWithLinks(source)
        val formulas = document.descendants().filterIsInstance<MarkdownMathInline>().toList()
        assertEquals(
            List(4) { formula.substring(2, formula.length - 2) },
            formulas.map { it.formula.source },
        )
        assertTrue(formulas.all { it.firstChild == null })
        assertEquals(
            4,
            Regex(Regex.escape(formula))
                .findAll(conversationMarkdownForCopy(source, "Image"))
                .count(),
        )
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
            assertEquals(
                expected,
                document
                    .descendants()
                    .filterIsInstance<MarkdownMathBlock>()
                    .map { it.formula.source }
                    .toList(),
            )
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
        val open = "```math\n$formula"
        for (source in listOf(closed, open)) {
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
        val message =
            HistoryMessage(
                "reply",
                null,
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, source)),
            )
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

    private fun Node.descendants(): Sequence<Node> = sequence {
        var child = firstChild
        while (child != null) {
            yield(child)
            yieldAll(child.descendants())
            child = child.next
        }
    }
}
