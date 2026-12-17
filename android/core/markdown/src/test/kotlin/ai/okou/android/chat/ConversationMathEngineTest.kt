package ai.okou.android.chat

import io.ratex.DisplayItem
import io.ratex.DisplayList
import io.ratex.RaTeXColor
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationMathEngineTest {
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
