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
import androidx.compose.runtime.CompositionLocalProvider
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

    @Test
    fun inlineFormulaKeepsItsTextAndShrinksToTheNarrowColumn() {
        val renderer = FakeMath()
        val raw = "\\(wide\\)"
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalConversationMathRenderer provides renderer) {
                    Box(Modifier.width(110.dp).testTag("column")) {
                        HistoryMarkdown(
                            raw,
                            MaterialTheme.typography.bodyLarge,
                            null,
                            "reply",
                            "reply",
                        )
                    }
                }
            }
        }
        val inline = compose.onNodeWithTag("conversation_math_inline", useUnmergedTree = true)
        inline.assertIsDisplayed()
        compose.onNodeWithText(raw, useUnmergedTree = true).assertIsDisplayed()
        val bounds = inline.getUnclippedBoundsInRoot()
        assertTrue(bounds.right - bounds.left <= 110.dp)
    }

    @Test
    fun inlineFormulaRespectsTableColumnAlignment() {
        val source =
            """
            | Left |
            | :--- |
            | \(x\) |

            | Center |
            | :---: |
            | \(x\) |

            | Right |
            | ---: |
            | \(x\) |
            """
                .trimIndent()
        val renderer = FakeMath()
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalConversationMathRenderer provides renderer) {
                    Box(Modifier.width(240.dp)) {
                        HistoryMarkdown(
                            source,
                            MaterialTheme.typography.bodyLarge,
                            null,
                            "reply",
                            "reply",
                        )
                    }
                }
            }
        }
        val formulas = compose.onAllNodesWithTag("conversation_math_inline", useUnmergedTree = true)
        val left = formulas[0].getUnclippedBoundsInRoot().left
        val center = formulas[1].getUnclippedBoundsInRoot().left
        val right = formulas[2].getUnclippedBoundsInRoot().left
        assertTrue(
            "The right-aligned formula should sit toward the right edge",
            right - left > 120.dp,
        )
        assertEquals((left.value + right.value) / 2f, center.value, 1f)
    }

    @Test
    fun wideDisplayScrollsHorizontallyAtLargeFontScale() {
        val renderer = FakeMath()
        val raw = "\\[wide\\]"
        compose.setContent {
            MaterialTheme {
                val density = LocalDensity.current.density
                CompositionLocalProvider(
                    LocalDensity provides Density(density, fontScale = 2f),
                    LocalConversationMathRenderer provides renderer,
                ) {
                    Box(Modifier.width(260.dp)) {
                        HistoryMarkdown(
                            raw,
                            MaterialTheme.typography.bodyLarge,
                            null,
                            "reply",
                            "reply",
                        )
                    }
                }
            }
        }
        compose.onNodeWithContentDescription(raw).assertIsDisplayed()
        val scroller =
            compose.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange),
                useUnmergedTree = true,
            )
        val range =
            scroller.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(range.maxValue() > 0f)
        scroller.performSemanticsAction(SemanticsActions.ScrollBy) { scroll ->
            assertTrue(scroll(90f, 0f))
        }
        compose.waitUntil(timeoutMillis = 5_000) { range.value() > 0f }
    }

    @Test
    fun wideDisplayStartsAtLeftEdgeAndScrollsRightInRtlLayout() {
        val renderer = FakeMath()
        val raw = "\\[wide\\]"
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                    LocalConversationMathRenderer provides renderer,
                ) {
                    Box(Modifier.width(260.dp).testTag("rtl_container")) {
                        HistoryMarkdown(
                            raw,
                            MaterialTheme.typography.bodyLarge,
                            null,
                            "reply",
                            "reply",
                        )
                    }
                }
            }
        }
        val container = compose.onNodeWithTag("rtl_container").getUnclippedBoundsInRoot()
        val block = compose.onNodeWithTag("conversation_math_block", useUnmergedTree = true)
        block.assertIsDisplayed()
        assertEquals(container.left.value, block.getUnclippedBoundsInRoot().left.value, 1f)
        val scroller =
            compose.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange),
                useUnmergedTree = true,
            )
        val range =
            scroller.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertFalse(range.reverseScrolling)
        assertTrue(range.maxValue() > 0f)
        scroller.performSemanticsAction(SemanticsActions.ScrollBy) { scroll ->
            assertTrue(scroll(90f, 0f))
        }
        compose.waitUntil(timeoutMillis = 5_000) { range.value() > 0f }
    }

    @Test
    fun inlineMathRendersPreCachedAndDelayedFormulasInOneParagraph() {
        val release = CompletableDeferred<Unit>()
        val renderer = FakeMath(release, cachedSources = setOf("second"))
        val source = "\\(first\\) and \\(second\\)"
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalConversationMathRenderer provides renderer) {
                    HistoryMarkdown(
                        source,
                        MaterialTheme.typography.bodyLarge,
                        null,
                        "reply",
                        "reply",
                    )
                }
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) { renderer.entered.isCompleted }
        assertEquals(
            1,
            compose
                .onAllNodesWithTag("conversation_math_inline", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .size,
        )
        compose.runOnIdle { release.complete(Unit) }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose
                .onAllNodesWithTag("conversation_math_inline", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .size == 2
        }
        val formulas = compose.onAllNodesWithTag("conversation_math_inline", useUnmergedTree = true)
        assertTrue(
            formulas[0].getUnclippedBoundsInRoot().left <
                formulas[1].getUnclippedBoundsInRoot().left,
        )
    }

    @Test
    fun streamingFenceKeepsSourceUntilRenderAndSignalsBeforeResizing() {
        val source = mutableStateOf("```math\n\\sqrt{x}")
        val release = CompletableDeferred<Unit>()
        val renderer = FakeMath(release)
        var resized = 0
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalConversationMathRenderer provides renderer,
                    LocalBeforeRichContentResize provides { resized++ },
                ) {
                    HistoryMarkdown(
                        source.value,
                        MaterialTheme.typography.bodyLarge,
                        null,
                        "reply",
                        "reply",
                    )
                }
            }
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
    fun selectedShareUsesSelectionInkAndRendersFencesWithoutCodeActions() {
        val renderer = FakeMath()
        var ink = 0
        compose.setContent {
            MaterialTheme {
                ink = MaterialTheme.colorScheme.onSecondaryContainer.toArgb()
                CompositionLocalProvider(LocalConversationMathRenderer provides renderer) {
                    ConversationShareChoice(
                        reply("```math\nx^2\n```"),
                        selected = true,
                        onClick = {},
                    )
                }
            }
        }
        compose.onNodeWithTag("conversation_math_block", useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(MathRenderRequest("x^2", true, ink)), renderer.requests)
        }
    }

    @Test
    fun findCanHighlightABlockWithInvalidMathAndKeepsTheSourceReadable() {
        val renderer = FakeMath()
        val source = "Intro\n\n> \\[invalid\\]"
        val target = ConversationFindTarget("reply", "1/0")
        var ink = 0
        compose.setContent {
            MaterialTheme {
                ink = MaterialTheme.colorScheme.onSecondaryContainer.toArgb()
                CompositionLocalProvider(LocalConversationMathRenderer provides renderer) {
                    HistoryMarkdown(
                        source,
                        MaterialTheme.typography.bodyLarge,
                        null,
                        "reply",
                        "reply",
                        highlight = ConversationFindHighlight(target, reveal = null),
                    )
                }
            }
        }
        compose.onNodeWithTag("conversation_find_hit").assertIsDisplayed()
        compose.onNodeWithText("\\[invalid\\]").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(MathRenderRequest("invalid", true, ink)), renderer.requests)
        }
    }

    @Test
    fun multipleFeedbackQuotesRenderOrdinaryMathAndKeepSuggestionSnapshotsLiteral() {
        val renderer = FakeMath()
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
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalConversationMathRenderer provides renderer) {
                    ConversationMessageRow(ConversationMessage(message))
                }
            }
        }
        compose
            .onNodeWithTag("conversation_math_inline", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText(suggestion).assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("x^2"), renderer.requests.map { it.source }) }
    }

    @Test
    fun wideDisplayMathContainsMidDragsAndHandsOffEdgesInsidePager() {
        val renderer = FakeMath(cachedSources = setOf("wide", "x"))
        var settledPage = 1
        var scrollInProgress = false
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalConversationMathRenderer provides renderer) {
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
                                    HistoryMarkdown(
                                        "\\[wide\\]",
                                        MaterialTheme.typography.bodyLarge,
                                        null,
                                        "math-wide",
                                        "math-wide",
                                    )
                                }
                            else ->
                                Box(Modifier.fillMaxSize().testTag("math_page_2")) {
                                    HistoryMarkdown(
                                        "\\[x\\]",
                                        MaterialTheme.typography.bodyLarge,
                                        null,
                                        "math-narrow",
                                        "math-narrow",
                                    )
                                }
                        }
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
