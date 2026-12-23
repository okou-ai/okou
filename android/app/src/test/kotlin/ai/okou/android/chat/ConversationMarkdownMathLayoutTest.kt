package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h780dp", application = TestOkouApplication::class)
class ConversationMarkdownMathLayoutTest {
    @get:Rule val compose = createComposeRule()

    private fun setMathContent(
        renderer: FakeMath = FakeMath(),
        vararg locals: ProvidedValue<*>,
        content: @Composable () -> Unit,
    ): FakeMath {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalConversationMathRenderer provides renderer, *locals) {
                    content()
                }
            }
        }
        return renderer
    }

    @Composable
    private fun MathMarkdown(
        source: String,
        id: String = "reply",
        highlight: ConversationFindHighlight? = null,
    ) {
        if (highlight == null) {
            HistoryMarkdown(source, MaterialTheme.typography.bodyLarge, null, id, id)
        } else {
            HistoryMarkdown(
                source,
                MaterialTheme.typography.bodyLarge,
                null,
                id,
                id,
                highlight = highlight,
            )
        }
    }

    private fun inlineFormulaNodes() =
        compose.onAllNodesWithTag("conversation_math_inline", useUnmergedTree = true)

    private fun assertHorizontalScrolls(expectNonReversed: Boolean = false) {
        val scroller =
            compose.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange),
                useUnmergedTree = true,
            )
        val range =
            scroller.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        if (expectNonReversed) assertFalse(range.reverseScrolling)
        assertTrue(range.maxValue() > 0f)
        scroller.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(90f, 0f)) }
        compose.waitUntil(timeoutMillis = 5_000) { range.value() > 0f }
    }

    @Test
    fun inlineFormulaKeepsItsTextAndShrinksToTheNarrowColumn() {
        val raw = "\\(wide\\)"
        setMathContent { Box(Modifier.width(110.dp).testTag("column")) { MathMarkdown(raw) } }
        val inline = compose.onNodeWithTag("conversation_math_inline", useUnmergedTree = true)
        inline.assertIsDisplayed()
        compose.onNodeWithText(raw, useUnmergedTree = true).assertIsDisplayed()
        val bounds = inline.getUnclippedBoundsInRoot()
        assertTrue(bounds.right - bounds.left <= 110.dp)
    }

    @Test
    fun inlineFormulaRespectsTableColumnAlignment() {
        // The header sets the column's width, well past the drawing's own.
        val header =
            "Formula of the column with a header that makes it wider than the drawing in it"
        val source =
            """
            | $header |
            | :--- |
            | \(x\) |

            | $header |
            | :---: |
            | \(x\) |

            | $header |
            | ---: |
            | \(x\) |
            """
                .trimIndent()
        setMathContent { Box(Modifier.width(240.dp)) { MathMarkdown(source) } }
        val formulas = inlineFormulaNodes()
        val tables = compose.onAllNodesWithTag("conversation_table", useUnmergedTree = true)
        val (left, center, right) =
            List(3) {
                formulas[it].getUnclippedBoundsInRoot() to tables[it].getUnclippedBoundsInRoot()
            }
        val inset = left.first.left - left.second.left
        assertTrue("The left-aligned formula should start at the cell inset", inset in 1.dp..24.dp)
        assertEquals(inset.value, (right.second.right - right.first.right).value, 1f)
        assertEquals(
            (center.first.left - center.second.left).value,
            (center.second.right - center.first.right).value,
            1f,
        )
        assertTrue(center.first.left - center.second.left > inset)
    }

    @Test
    fun wideDisplayScrollsHorizontallyAtLargeFontScale() {
        val raw = "\\[wide\\]"
        setMathContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 2f)) {
                Box(Modifier.width(260.dp)) { MathMarkdown(raw) }
            }
        }
        compose.onNodeWithContentDescription(raw).assertIsDisplayed()
        assertHorizontalScrolls()
    }

    @Test
    fun wideDisplayStartsAtLeftEdgeAndScrollsRightInRtlLayout() {
        val raw = "\\[wide\\]"
        setMathContent(locals = arrayOf(LocalLayoutDirection provides LayoutDirection.Rtl)) {
            Box(Modifier.width(260.dp).testTag("rtl_container")) { MathMarkdown(raw) }
        }
        val container = compose.onNodeWithTag("rtl_container").getUnclippedBoundsInRoot()
        val block = compose.onNodeWithTag("conversation_math_block", useUnmergedTree = true)
        block.assertIsDisplayed()
        assertEquals(container.left.value, block.getUnclippedBoundsInRoot().left.value, 1f)
        assertHorizontalScrolls(expectNonReversed = true)
    }

    @Test
    fun inlineMathRendersPreCachedAndDelayedFormulasInOneParagraph() {
        val release = CompletableDeferred<Unit>()
        val renderer =
            setMathContent(FakeMath(release, cachedSources = setOf("second"))) {
                MathMarkdown("\\(first\\) and \\(second\\)")
            }
        compose.waitUntil(timeoutMillis = 5_000) { renderer.entered.isCompleted }
        assertEquals(1, inlineFormulaNodes().fetchSemanticsNodes().size)
        compose.runOnIdle { release.complete(Unit) }
        compose.waitUntil(timeoutMillis = 5_000) {
            inlineFormulaNodes().fetchSemanticsNodes().size == 2
        }
        val formulas = inlineFormulaNodes()
        assertTrue(
            formulas[0].getUnclippedBoundsInRoot().left <
                formulas[1].getUnclippedBoundsInRoot().left,
        )
    }

    @Test
    fun streamingFenceKeepsSourceUntilRenderAndSignalsBeforeResizing() {
        val source = mutableStateOf("```math\n\\sqrt{x}")
        val release = CompletableDeferred<Unit>()
        var resized = 0
        val renderer =
            setMathContent(FakeMath(release), LocalBeforeRichContentResize provides { resized++ }) {
                MathMarkdown(source.value)
            }
        val fallback = compose.onNodeWithTag("conversation_math_fallback")
        fallback.assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(renderer.requests.isEmpty())
            source.value += "\n```"
        }
        compose.waitForIdle()
        compose.waitUntil(timeoutMillis = 5_000) { renderer.entered.isCompleted }
        fallback.assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, resized)
            release.complete(Unit)
        }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_math_block"), 5_000)
        fallback.assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, resized) }
    }

    @Test
    fun sharedReplyRendersFencesInItsOwnInkWithoutCodeActions() {
        var ink = 0
        val renderer = setMathContent {
            ink = MaterialTheme.colorScheme.onSurface.toArgb()
            ConversationShareMessage(reply("```math\nx^2\n```"))
        }
        compose.onNodeWithTag("conversation_math_block", useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(MathRenderRequest("x^2", true, ink)), renderer.requests)
        }
    }

    @Test
    fun findCanHighlightABlockWithInvalidMathAndKeepsTheSourceReadable() {
        var ink = 0
        val renderer = setMathContent {
            ink = MaterialTheme.colorScheme.onSecondaryContainer.toArgb()
            MathMarkdown(
                "Intro\n\n> \\[invalid\\]",
                highlight =
                    ConversationFindHighlight(
                        ConversationFindTarget("reply", "1/0"),
                        reveal = null,
                    ),
            )
        }
        compose.onNodeWithTag("conversation_find_hit").assertIsDisplayed()
        compose.onNodeWithText("\\[invalid\\]").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(MathRenderRequest("invalid", true, ink)), renderer.requests)
        }
    }

    @Test
    fun multipleFeedbackQuotesRenderOrdinaryMathAndKeepSuggestionSnapshotsLiteral() {
        val raw = "\\(x^2\\)"
        val suggestion = "Review $raw"
        val message =
            HistoryMessage(
                "prompt",
                null,
                HistoryRole.User,
                listOf(
                    HistoryBlock(
                        HistoryBlockKind.Feedback,
                        "",
                        feedback = HistoryFeedback("Quoted: $raw"),
                    ),
                    HistoryBlock(
                        HistoryBlockKind.Feedback,
                        "",
                        feedback =
                            HistoryFeedback(
                                "agent description",
                                HistoryFeedbackSource.Suggestion("suggestion"),
                                suggestionTitle = suggestion,
                            ),
                    ),
                ),
            )
        val renderer = setMathContent { ConversationMessageRow(ConversationMessage(message)) }
        compose
            .onNodeWithTag("conversation_math_inline", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText(suggestion).assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("x^2"), renderer.requests.map { it.source }) }
    }

    @Test
    fun wideDisplayMathContainsMidDragsAndHandsOffEdgesInsidePager() {
        var settledPage = 1
        var scrollInProgress = false
        setMathContent(FakeMath(cachedSources = setOf("wide", "x"))) {
            val pagerState = rememberPagerState(initialPage = 1, pageCount = { 3 })
            settledPage = pagerState.settledPage
            scrollInProgress = pagerState.isScrollInProgress
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize().testTag("math_pager"),
            ) { page ->
                when (page) {
                    0 -> Text("Previous page")
                    1 ->
                        Box(Modifier.fillMaxSize().testTag("math_page_1")) {
                            MathMarkdown("\\[wide\\]", "math-wide")
                        }
                    else ->
                        Box(Modifier.fillMaxSize().testTag("math_page_2")) {
                            MathMarkdown("\\[x\\]", "math-narrow")
                        }
                }
            }
        }

        fun awaitSettled(target: Int) {
            compose.waitUntil(5_000) { settledPage == target && !scrollInProgress }
            compose.waitForIdle()
        }

        val axis = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
        val mathScroll = compose.onNode(axis and hasAnyAncestor(hasTestTag("math_page_1")))
        fun range() =
            mathScroll.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(range().maxValue() > 0f)

        // Inward drag scrolls the formula without paging.
        mathScroll.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(1, settledPage)
        assertTrue(range().value() > 0f)

        // Dragging/flinging across the far edge in one gesture stays on Page 1.
        val nearEndDelta = (range().maxValue() - 20f) - range().value()
        mathScroll.performSemanticsAction(SemanticsActions.ScrollBy) {
            assertTrue(it(nearEndDelta, 0f))
        }
        compose.waitForIdle()
        mathScroll.performTouchInput { swipeLeft(durationMillis = 120) }
        compose.waitForIdle()
        assertEquals(1, settledPage)
        assertEquals(range().maxValue(), range().value(), 1f)

        // A fresh swipe started at the far edge hands off to Page 2 (narrow formula).
        mathScroll.performTouchInput { swipeLeft() }
        awaitSettled(2)

        // Narrow display math has zero horizontal overflow and passes swipes directly to the pager.
        val narrowMathScroll = compose.onNode(axis and hasAnyAncestor(hasTestTag("math_page_2")))
        assertEquals(
            0f,
            narrowMathScroll
                .fetchSemanticsNode()
                .config[SemanticsProperties.HorizontalScrollAxisRange]
                .maxValue(),
            0f,
        )
        compose
            .onNode(
                hasTestTag("conversation_math_block") and hasAnyAncestor(hasTestTag("math_page_2")),
                useUnmergedTree = true,
            )
            .assertIsDisplayed()
        narrowMathScroll.performTouchInput { swipeRight() }
        awaitSettled(1)

        // Scroll back to the start edge, then a fresh swipe right hands off to Page 0.
        mathScroll.performSemanticsAction(SemanticsActions.ScrollBy) {
            assertTrue(it(-20_000f, 0f))
        }
        compose.waitForIdle()
        assertEquals(0f, range().value(), 1f)
        mathScroll.performTouchInput { swipeRight() }
        awaitSettled(0)
    }

    private fun reply(source: String) =
        HistoryMessage(
            "reply",
            null,
            HistoryRole.Assistant,
            listOf(HistoryBlock(HistoryBlockKind.Text, source)),
        )

    private class FakeMath(
        private val release: CompletableDeferred<Unit>? = null,
        private val cachedSources: Set<String> = emptySet(),
    ) : ConversationMathRenderer {
        val requests = mutableListOf<MathRenderRequest>()
        val entered = CompletableDeferred<MathRenderRequest>()

        override fun cached(request: MathRenderRequest): MathRenderOutput? =
            if (request.source in cachedSources) ready(request) else null

        override suspend fun render(request: MathRenderRequest): MathRenderOutput {
            requests += request
            entered.complete(request)
            release?.await()
            if (request.source == "invalid") return MathRenderOutput.Unavailable
            return ready(request)
        }

        private fun ready(request: MathRenderRequest): MathRenderOutput.Ready =
            MathRenderOutput.Ready(
                MathDisplayMetrics(if (request.source == "wide") 30f else 1.2f, 0.8f, 0.2f),
            ) { size ->
                val paint = Paint().apply { color = request.ink }
                val draw: (Canvas) -> Unit = { canvas ->
                    canvas.drawRect(0f, 0f, size, size, paint)
                }
                draw
            }
    }
}
