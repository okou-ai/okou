package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.chat.ConversationMathAnnotation
import ai.okou.android.designsystem.foundations.okouColors
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import kotlin.coroutines.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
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
                val colors = okouColors(dark, palette)
                val highlight = second.highlight(colors, index = 2)
                assertEquals(4..6, highlight.activeRange)
                val styles = highlight.text.spanStyles.takeLast(2).map { it.item }
                assertNotEquals(styles.first().background, styles.last().background)
                assertEquals(colors.primaryAction, styles.last().background)
                for (style in styles) {
                    val fg = style.color.luminance()
                    val bg = style.background.luminance()
                    val contrast = (maxOf(fg, bg) + 0.05f) / (minOf(fg, bg) + 0.05f)
                    assertTrue("$palette/$dark $style contrast $contrast", contrast >= 4.5f)
                }
            }
        }
    }

    @Test
    fun findTextMatchesFindsCaseInsensitiveNonOverlappingMatchesAndHandlesBlankQueries() {
        assertEquals(TextFindMatches(emptyList(), false), findTextMatches("hello world", "   "))
        assertEquals(TextFindMatches(emptyList(), false), findTextMatches("", "hello"))

        val found = findTextMatches("Abc aBc aaaa ABC", "abc")
        assertEquals(listOf(0..2, 4..6, 13..15), found.ranges)

        val nonOverlapping = findTextMatches("aaaa", "aa")
        assertEquals(listOf(0..1, 2..3), nonOverlapping.ranges)
    }

    @Test
    fun findTextMatchesCapsAtLimitAndReportsHasMore() {
        val text = "hit ".repeat(1_050)
        val capped = findTextMatches(text, "hit", maxMatches = MAX_PREVIEW_TEXT_MATCHES)
        assertEquals(MAX_PREVIEW_TEXT_MATCHES, capped.ranges.size)
        assertTrue(capped.hasMore)

        val exactText = "hit ".repeat(MAX_PREVIEW_TEXT_MATCHES)
        val exact = findTextMatches(exactText, "hit", maxMatches = MAX_PREVIEW_TEXT_MATCHES)
        assertEquals(MAX_PREVIEW_TEXT_MATCHES, exact.ranges.size)
        assertFalse(exact.hasMore)
    }

    @Test
    fun findTextMatchesSuspendRespectsCancellation() = runTest {
        val large = "token ".repeat(2_000)
        val completed = findTextMatchesSuspend(large, "token", maxMatches = 100)
        assertEquals(100, completed.ranges.size)
        assertTrue(completed.hasMore)

        val cancelledContext = Job().apply { cancel() }
        val outcome =
            suspendCancellableCoroutine<Result<TextFindMatches>> { cont ->
                val invoke: suspend () -> TextFindMatches = {
                    findTextMatchesSuspend(large, "token")
                }
                invoke.startCoroutine(
                    object : Continuation<TextFindMatches> {
                        override val context: CoroutineContext = cancelledContext

                        override fun resumeWith(result: Result<TextFindMatches>) =
                            cont.resume(result)
                    },
                )
            }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    @Test
    fun highlightInlineMatchesAppliesSemiBoldAndContainerRoles() {
        val bg = Color(0xFFDDDDDD)
        val fg = Color(0xFF222222)
        val plain = highlightInlineMatches("auth/TokenService.kt", "", bg, fg)
        assertEquals(AnnotatedString("auth/TokenService.kt"), plain)

        val emphasized = highlightInlineMatches("auth/TokenService.kt", "token", bg, fg)
        val span = emphasized.spanStyles.single()
        assertEquals(5, span.start)
        assertEquals(10, span.end)
        assertEquals(bg, span.item.background)
        assertEquals(fg, span.item.color)
        assertEquals(FontWeight.SemiBold, span.item.fontWeight)
    }

    @Test
    fun supportsPdfTextSearchMatchesPlatformRendererCapabilities() {
        assertFalse(supportsPdfTextSearch(sdkInt = 29) { 15 })
        assertFalse(supportsPdfTextSearch(sdkInt = 30) { 12 })
        assertTrue(supportsPdfTextSearch(sdkInt = 30) { 13 })
        assertTrue(supportsPdfTextSearch(sdkInt = 35) { 0 })
    }

    private fun openFind() =
        PreviewFindController().apply {
            bind(owner = Any(), findMode = PreviewFindMode.NavigateMatches)
            open()
        }

    private fun PreviewFindController.assertMatches(index: Int, count: Int) {
        assertEquals(index, activeMatchIndex)
        assertEquals(PreviewFindStatus.Matches(activeIndex = index, count = count), status)
    }

    @Test
    fun commitQueryKeepsActiveMatchIndexUntilDebounceAppliesOrClears() {
        val controller = openFind()
        controller.commitQuery("alpha")
        controller.applyDebouncedQuery("alpha")
        controller.updateStatus(PreviewFindStatus.Matches(activeIndex = 0, count = 5))
        repeat(3) { controller.navigateMatch(forward = true) }
        controller.assertMatches(3, 5)

        controller.commitQuery("alphab")
        controller.assertMatches(3, 5)

        controller.commitQuery("alpha")
        controller.applyDebouncedQuery("alpha")
        controller.assertMatches(3, 5)

        controller.commitQuery("alphab")
        controller.applyDebouncedQuery("alphab")
        assertEquals(0, controller.activeMatchIndex)

        controller.updateStatus(PreviewFindStatus.Matches(activeIndex = 1, count = 2))
        controller.clearQuery()
        assertEquals("", controller.debouncedQuery)
        assertEquals(0, controller.activeMatchIndex)
        assertEquals(PreviewFindStatus.Idle, controller.status)
    }

    @Test
    fun updateStatusKeepsActiveMatchIndexSynchronizedWhenMatchCountShrinks() {
        val controller = openFind()
        controller.updateStatus(PreviewFindStatus.Matches(activeIndex = 0, count = 6))
        repeat(4) { controller.navigateMatch(forward = true) }
        assertEquals(4, controller.activeMatchIndex)

        controller.updateStatus(PreviewFindStatus.Matches(activeIndex = 2, count = 3))
        controller.assertMatches(2, 3)

        controller.updateStatus(PreviewFindStatus.Matches(activeIndex = 9, count = 2))
        controller.assertMatches(1, 2)

        controller.updateStatus(PreviewFindStatus.Matches(activeIndex = 1, count = 0))
        controller.assertMatches(0, 0)
    }
}
