package ai.okou.android.chat

import ai.okou.android.*
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w320dp-h780dp")
internal class ConversationMarkdownMathLayoutTest : ContentComposeFixture() {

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
            val style = MaterialTheme.typography.bodyLarge
            HistoryMarkdown(source, style, null, id, id, highlight = highlight)
        }
    }

    private fun inlineFormulaNodes() =
        compose.onAllNodesWithTag("conversation_math_inline", useUnmergedTree = true)

    private fun assertHorizontalScrolls(expectNonReversed: Boolean = false) {
        val matcher = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)
        val scroller = unmergedNode(matcher)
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
        val inline = unmergedTag("conversation_math_inline")
        assertDisplayed(inline, unmergedText(raw))
        val bounds = inline.bounds()
        assertTrue(bounds.right - bounds.left <= 110.dp)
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
        desc(raw).assertIsDisplayed()
        assertHorizontalScrolls()
    }

    @Test
    fun wideDisplayStartsAtLeftEdgeAndScrollsRightInRtlLayout() {
        val raw = "\\[wide\\]"
        setMathContent(locals = arrayOf(LocalLayoutDirection provides LayoutDirection.Rtl)) {
            Box(Modifier.width(260.dp).testTag("rtl_container")) { MathMarkdown(raw) }
        }
        val container = tag("rtl_container").bounds()
        val block = unmergedTag("conversation_math_block")
        block.assertIsDisplayed()
        assertEquals(container.left.value, block.bounds().left.value, 1f)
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
        onIdle { release.complete(Unit) }
        compose.waitUntil(timeoutMillis = 5_000) {
            inlineFormulaNodes().fetchSemanticsNodes().size == 2
        }
        val formulas = inlineFormulaNodes()
        val inOrder =
            formulas[0].getUnclippedBoundsInRoot().left <
                formulas[1].getUnclippedBoundsInRoot().left
        assertTrue(inOrder)
    }

    @Test
    fun sharedReplyRendersFencesInItsOwnInkWithoutCodeActions() {
        var ink = 0
        val renderer = setMathContent {
            ink = MaterialTheme.colorScheme.onSurface.toArgb()
            ConversationShareMessage(reply("```math\nx^2\n```"))
        }
        unmergedTag("conversation_math_block").assertIsDisplayed()
        onIdle { assertEquals(listOf(MathRenderRequest("x^2", true, ink)), renderer.requests) }
    }

    @Test
    fun findCanHighlightABlockWithInvalidMathAndKeepsTheSourceReadable() {
        var ink = 0
        val renderer = setMathContent {
            ink = MaterialTheme.colorScheme.onSecondaryContainer.toArgb()
            val target = ConversationFindTarget("reply", "1/0")
            val conversationFindHighlight = ConversationFindHighlight(target, reveal = null)
            MathMarkdown("Intro\n\n> \\[invalid\\]", highlight = conversationFindHighlight)
        }
        assertDisplayed(tag("conversation_find_hit"), text("\\[invalid\\]"))
        onIdle { assertEquals(listOf(MathRenderRequest("invalid", true, ink)), renderer.requests) }
    }

    private fun reply(source: String) = testReply(source)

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
