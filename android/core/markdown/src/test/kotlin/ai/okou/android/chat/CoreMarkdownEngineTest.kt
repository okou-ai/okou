package ai.okou.android.chat

import ai.okou.android.chat.MarkdownMathBlock as MathBlock
import io.ratex.*
import org.commonmark.node.*
import org.junit.Assert.*
import org.junit.Test

class CoreMarkdownEngineTest {
    private val chatId = "12345678-1234-4123-8123-123456789abc"

    @Test
    fun mayContainUrlCandidateRecognizesSchemesAndTrustedRelativePaths() {
        assertTrue(mayContainUrlCandidate("Open https://okou.ai now"))
        assertTrue(mayContainUrlCandidate("See /chats/$chatId"))
        assertTrue(mayContainUrlCandidate("Grant /banking/access"))
        assertFalse(mayContainUrlCandidate("Plain prose with no links or paths"))
    }

    @Test
    fun inlineMathNeverTakesItsClosingDelimiterFromTheNextLineOrParagraph() {
        val formulas =
            parseHistoryMarkdownDocument("unfinished \\( no\ncloser \\)\n\nfollowed by \\(x^2\\)")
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
        assertEquals(listOf("x"), nodes.filterIsInstance<MathBlock>().map { it.formula.source })
        assertEquals(3, nodes.filterIsInstance<Paragraph>().size)
        assertEquals("\\]\n", nodes.filterIsInstance<FencedCodeBlock>().single().literal)
    }

    @Test
    fun aSiblingListItemCannotCloseAnUnfinishedFormula() {
        val source = "- $$\n  Keep this paragraph.\n- $$\n  numerator\n  $$"
        val nodes = parseHistoryMarkdownDocument(source).descendants().toList()
        val expectedList = listOf("numerator")
        assertEquals(expectedList, nodes.filterIsInstance<MathBlock>().map { it.formula.source })
        assertEquals(1, nodes.filterIsInstance<Paragraph>().size)
    }

    @Test
    fun quotesKeepCurrencyAndMarkupLiteralAndShareBothMathModes() {
        val source = "**plain** \$5 \\\\(escaped\\\\) \\(x_2\\)\n$$\ny^2\n$$\nAfter"
        val expected =
            listOf(
                QuotedMathPart.Text("**plain** \$5 \\\\(escaped\\\\) "),
                QuotedMathPart.Formula(MathFormula("\\(x_2\\)", "x_2"), false),
                QuotedMathPart.Formula(MathFormula("$$\ny^2\n$$", "y^2"), true),
                QuotedMathPart.Text("After"),
            )
        assertEquals(expected, splitQuotedMath(source))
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
