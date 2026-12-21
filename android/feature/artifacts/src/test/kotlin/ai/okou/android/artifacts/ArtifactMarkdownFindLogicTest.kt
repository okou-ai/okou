package ai.okou.android.artifacts

import ai.okou.android.OkouColorPalette
import ai.okou.android.chat.ConversationMathAnnotation
import ai.okou.android.resolvePalette
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtifactMarkdownFindLogicTest {
    @Test
    fun ordersNestedItemsCellsAndImageSplitsNumericallyEvenWhenMountedOutOfOrder() = runTest {
        val paths =
            listOf(
                "0",
                "2/0/0",
                "2/0/2/1/0",
                "2/0/10",
                "2/1/0",
                "3/0/2",
                "3/0/11",
                "3/1/0",
                "4/0",
                "4/21",
                "10",
            )
        val runs = paths.reversed().map { MarkdownFindRun(it, AnnotatedString("Hit HIT")) }
        val matches = findMarkdownMatches(orderMarkdownRuns(runs), "hit")
        assertEquals(paths, matches.runs.map { it.run.path })
        assertEquals(paths.indices.map { it * 2 }, matches.runs.map { it.firstIndex })
        assertEquals(paths.size * 2, matches.count)
        assertTrue(matches.runs.all { it.ranges == listOf(0..2, 4..6) })
    }

    @Test
    fun skipsFormulaSourceAndKeepsOffsetsAfterInlineDecorations() = runTest {
        val text = buildAnnotatedString {
            append("#336699\u2060 ")
            val start = length
            append("\\(hit\\)")
            addStringAnnotation(ConversationMathAnnotation, "hit", start, length)
            append("🙂hi")
            addStyle(SpanStyle(color = Color.Red), length - 2, length)
            append("t")
        }
        val runs = listOf(MarkdownFindRun("0", text), MarkdownFindRun("1", AnnotatedString("ter")))
        val matches = findMarkdownMatches(runs, "HIT")
        assertEquals(1, matches.count)
        assertEquals(listOf(text.length - 3 until text.length), matches.runs.single().ranges)
        assertEquals(0, findMarkdownMatches(runs, "hitTer").count)
        assertEquals(0, findMarkdownMatches(runs, ")🙂").count)
        assertEquals(0, findMarkdownMatches(runs, "").count)
    }

    @Test
    fun capsTheEntirePreviewAndOnlyReportsOverflowForAnAdditionalVisibleMatch() = runTest {
        val runs =
            listOf(
                MarkdownFindRun("0", AnnotatedString("a".repeat(999))),
                MarkdownFindRun("1", AnnotatedString("A")),
                MarkdownFindRun("2", AnnotatedString("other")),
            )
        val exact = findMarkdownMatches(runs, "a")
        assertEquals(MAX_PREVIEW_TEXT_MATCHES, exact.count)
        assertFalse(exact.hasMore)
        for (extra in
            listOf(
                runs + MarkdownFindRun("3", AnnotatedString("a")),
                runs.take(1) + MarkdownFindRun("1", AnnotatedString("AA")),
            )) {
            val capped = findMarkdownMatches(extra, "a")
            assertTrue(capped.hasMore)
            assertEquals(MAX_PREVIEW_TEXT_MATCHES, capped.count)
            assertEquals(999, capped.runs.last().firstIndex)
            assertEquals(listOf(0..0), capped.runs.last().ranges)
        }
    }

    @Test
    fun bothHighlightStylesOverrideRichColorsWithReadablePairsInEveryPalette() = runTest {
        val rich = buildAnnotatedString {
            append("hit hit")
            addStyle(SpanStyle(color = Color.Red, background = Color.Blue), 0, length)
        }
        val runs = listOf(MarkdownFindRun("0", AnnotatedString("hit")), MarkdownFindRun("1", rich))
        val second = findMarkdownMatches(runs, "hit").runs.last()
        for (palette in OkouColorPalette.entries) {
            for (dark in listOf(false, true)) {
                val highlight = second.highlight(resolvePalette(palette, dark), index = 2)
                assertEquals(4..6, highlight.activeRange)
                val styles = highlight.text.spanStyles.takeLast(2).map { it.item }
                assertNotEquals(styles.first().background, styles.last().background)
                for (style in styles) {
                    val fg = style.color.luminance()
                    val bg = style.background.luminance()
                    val contrast = (maxOf(fg, bg) + 0.05f) / (minOf(fg, bg) + 0.05f)
                    assertTrue("$palette/$dark $style contrast $contrast", contrast >= 4.5f)
                }
            }
        }
    }
}
