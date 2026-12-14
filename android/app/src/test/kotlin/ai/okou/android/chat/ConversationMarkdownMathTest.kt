package ai.okou.android.chat

import io.ratex.DisplayItem
import io.ratex.DisplayList
import io.ratex.RaTeXColor
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.StrongEmphasis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
    fun inlineMathNeverTakesItsClosingDelimiterFromTheNextLineOrParagraph() {
        val source = "unfinished \\( no\ncloser \\)\n\nfollowed by \\(x^2\\)"
        val formulas =
            parseHistoryMarkdownDocument(source)
                .descendants()
                .filterIsInstance<MarkdownMathInline>()
                .toList()
        assertEquals(listOf(MathFormula("\\(x^2\\)", "x^2")), formulas.map { it.formula })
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
    fun aMissingCloserKeepsFollowingParagraphsAndFencedExamplesIndependent() {
        val source =
            "> \\[\n> Paragraph.\n\n" +
                "Escaped math example:\n\n```text\n\\]\n```\n\n" +
                "\\[ x \\]\n\nEnd"
        val nodes = parseHistoryMarkdownDocument(source).descendants().toList()
        assertEquals(
            listOf("x"),
            nodes.filterIsInstance<MarkdownMathBlock>().map { it.formula.source },
        )
        assertEquals(3, nodes.filterIsInstance<Paragraph>().size)
        assertEquals("\\]\n", nodes.filterIsInstance<FencedCodeBlock>().single().literal)
    }

    @Test
    fun aSiblingListItemCannotCloseAnUnfinishedFormula() {
        val source = "- $$\n  Keep this paragraph.\n- $$\n  numerator\n  $$"
        val nodes = parseHistoryMarkdownDocument(source).descendants().toList()
        assertEquals(
            listOf("numerator"),
            nodes.filterIsInstance<MarkdownMathBlock>().map { it.formula.source },
        )
        assertEquals(1, nodes.filterIsInstance<Paragraph>().size)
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
    fun quotesKeepCurrencyAndMarkupLiteralAndShareBothMathModes() {
        val source = "**plain** \$5 \\\\(escaped\\\\) \\(x_2\\)\n$$\ny^2\n$$\nAfter"
        assertEquals(
            listOf(
                QuotedMathPart.Text("**plain** \$5 \\\\(escaped\\\\) "),
                QuotedMathPart.Formula(MathFormula("\\(x_2\\)", "x_2"), false),
                QuotedMathPart.Formula(MathFormula("$$\ny^2\n$$", "y^2"), true),
                QuotedMathPart.Text("After"),
            ),
            splitQuotedMath(source),
        )
    }

    @Test
    fun quotedMathSkipsEmptyDisplayBlocksHandlesEscapedClosersAndStaysLinear() {
        assertEquals(
            listOf(
                QuotedMathPart.Text("$$\n$$\nHello"),
                QuotedMathPart.Formula(MathFormula("$$\nx^2\n$$", "x^2"), true),
            ),
            splitQuotedMath("$$\n$$\nHello\n$$\nx^2\n$$"),
        )
        assertEquals(
            listOf(
                QuotedMathPart.Formula(
                    MathFormula("""\(a \\) + b\)""", """a \\) + b"""),
                    false,
                ),
            ),
            splitQuotedMath("""\(a \\) + b\)"""),
        )
        assertEquals(
            listOf(QuotedMathPart.Text("""\[a \\]""")),
            splitQuotedMath("""\[a \\]"""),
        )
        val unclosedInline = "\\( ".repeat(5_000)
        assertEquals(listOf(QuotedMathPart.Text(unclosedInline)), splitQuotedMath(unclosedInline))
        val unclosedDisplay = "\\[\n".repeat(5_000)
        assertEquals(listOf(QuotedMathPart.Text(unclosedDisplay)), splitQuotedMath(unclosedDisplay))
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
    fun blankAndOversizedMathKeepSourceWithoutARenderRequest() {
        val oversized = "x".repeat(MaxMathSourceLength + 1)
        val source = "\\(  \\) \\($oversized\\)\n\n\\[ \\]"
        val document = parseHistoryMarkdownDocument(source)
        val inline =
            document
                .descendants()
                .filterIsInstance<MarkdownMathInline>()
                .map { it.formula }
                .toList()
        assertEquals(
            listOf(MathFormula("\\(  \\)", null), MathFormula("\\($oversized\\)", null)),
            inline,
        )
        assertNull(
            document.descendants().filterIsInstance<MarkdownMathBlock>().single().formula.source,
        )
        assertEquals(
            "x".repeat(MaxMathSourceLength),
            renderableMathSource(" " + "x".repeat(MaxMathSourceLength)),
        )
        assertNull(renderableMathSource("x\u0000"))
    }

    @Test
    fun inlineGeometryKeepsTheMathAxisCenteredAndScalesWideFormulas() {
        val metrics = MathDisplayMetrics(20f, 0.9f, 0.4f)
        val normal = computeInlineMathLayout(metrics, 20f, 500f)
        val narrow = computeInlineMathLayout(metrics, 20f, 120f)
        assertTrue(normal.fontSizePx > narrow.fontSizePx)
        assertEquals(120f, narrow.widthPx, 0.01f)
        val center = normal.topPx + 1 + normal.fontSizePx * metrics.ascentEm - 5
        assertEquals(normal.heightPx / 2, center, 0.5f)
    }

    @Test
    fun renderBudgetRejectsExcessiveOrNonfiniteNativeDimensionsAndItemCounts() {
        val rect = DisplayItem.Rect(0.0, 0.0, 1.0, 1.0, RaTeXColor.Black)
        val ordinary = DisplayList(1.0, 1.0, 0.0, listOf(rect))
        assertNotNull(mathDrawingWeight(ordinary))
        assertNull(mathDrawingWeight(ordinary.copy(width = Double.NaN)))
        assertNull(mathDrawingWeight(ordinary.copy(height = 61.0)))
        assertNull(mathDrawingWeight(ordinary.copy(items = List(4_001) { rect })))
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
