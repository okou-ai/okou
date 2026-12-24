package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.designsystem.foundations.LocalOkouColors
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xxhdpi")
class ConversationInlineCodeChipsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun plainAndNonInteractiveSwatchTextOmitInlineCodeChipModifierWhileKeepingFindLayoutCallback() {
        val base = Modifier.testTag("empty")
        assertSame(
            base,
            base.inlineCodeChips(emptyList(), TextStyle(fontSize = 16.sp), Color.Gray) {
                error("empty ranges must not read layout")
            },
        )

        val plainText = AnnotatedString("Plain paragraph without code")
        val plainCodeText = markdownParagraph("Plain paragraph with `inline_code`")
        val swatchText = buildAnnotatedString {
            append("#336699")
            addStringAnnotation(ConversationColorAnnotation, "#336699", 0, length)
        }
        val swatchCodeText = buildAnnotatedString {
            append("#336699 ")
            addStringAnnotation(ConversationColorAnnotation, "#336699", 0, 7)
            val start = length
            append("code")
            addStringAnnotation(ConversationInlineCodeAnnotation, "", start, length)
        }
        val findLayouts = mutableListOf<TextLayoutResult>()
        val find =
            object : MarkdownFind {
                @Composable
                override fun decorate(path: String, text: AnnotatedString): MarkdownFindDecoration =
                    remember(text) { MarkdownFindDecoration(text, Modifier) { findLayouts += it } }
            }

        compose.setContent {
            OkouTheme(dark = false) {
                val style = MaterialTheme.typography.bodyLarge
                Column {
                    ConversationLinkText(
                        plainText,
                        style,
                        "plain",
                        actions = null,
                        modifier = Modifier.testTag("plain"),
                    )
                    ConversationLinkText(
                        plainCodeText,
                        style,
                        "plain-code",
                        actions = null,
                        modifier = Modifier.testTag("plain_code"),
                    )
                    ConversationLinkText(
                        swatchText,
                        style,
                        "swatch",
                        actions = null,
                        modifier = Modifier.testTag("swatch"),
                    )
                    ConversationLinkText(
                        swatchCodeText,
                        style,
                        "swatch-code",
                        actions = null,
                        modifier = Modifier.testTag("swatch_code"),
                    )
                    CompositionLocalProvider(LocalMarkdownFind provides find) {
                        ConversationLinkText(
                            plainText,
                            style,
                            "plain-find",
                            actions = null,
                            modifier = Modifier.testTag("plain_find"),
                            findPath = "0",
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val plainModifiers = modifierCount("plain")
        val plainCodeModifiers = modifierCount("plain_code")
        val swatchModifiers = modifierCount("swatch")
        val swatchCodeModifiers = modifierCount("swatch_code")
        assertTrue(
            "Expected chip modifier on code text ($plainCodeModifiers vs $plainModifiers)",
            plainCodeModifiers > plainModifiers,
        )
        assertTrue(
            "Expected chip modifier on swatch code text ($swatchCodeModifiers vs $swatchModifiers)",
            swatchCodeModifiers > swatchModifiers,
        )
        assertTrue("Expected MarkdownFind onTextLayout callback", findLayouts.isNotEmpty())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun singleLineInlineCodeChipDrawsExpectedFillInsideComputedRect() {
        var codeFill = Color.Unspecified
        lateinit var bodyStyle: TextStyle
        lateinit var density: Density

        compose.setContent {
            OkouTheme(dark = false) {
                codeFill = LocalOkouColors.current.tokens.gray200
                bodyStyle = MaterialTheme.typography.bodyLarge
                density = LocalDensity.current
                Column {
                    ConversationLinkText(
                        AnnotatedString("Run alpha"),
                        bodyStyle,
                        "plain",
                        actions = null,
                        modifier = Modifier.background(Color.White).testTag("plain"),
                    )
                    ConversationLinkText(
                        markdownParagraph("Run `alpha`"),
                        bodyStyle,
                        "code",
                        actions = null,
                        modifier = Modifier.background(Color.White).testTag("code"),
                    )
                }
            }
        }
        compose.waitForIdle()

        val plainPixels = compose.onNodeWithTag("plain").captureToImage().toPixelMap()
        assertFalse("Plain text must not draw chip fill", plainPixels.hasColor(codeFill))

        val codeNode = compose.onNodeWithTag("code")
        val rects = computeChipRects(codeNode.textLayoutResult(), density, bodyStyle)
        assertEquals(1, rects.size)
        val chip = rects.single()
        val codePixels = codeNode.captureToImage().toPixelMap()
        assertTrue("Expected chip fill inside $chip", codePixels.hasColorInRect(codeFill, chip))
        val prefixRight = chip.left.toInt().coerceAtLeast(0)
        assertTrue("Expected plain prefix before chip, chip=$chip", prefixRight > 4)
        assertFalse(
            "Chip fill leaked into plain prefix before x=$prefixRight",
            codePixels.hasColor(codeFill, 0 until prefixRight, 0 until codePixels.height),
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wrappedInlineCodeChipDrawsDistinctNonOverlappingLineRects() {
        var codeFill = Color.Unspecified
        lateinit var bodyStyle: TextStyle
        lateinit var density: Density

        compose.setContent {
            OkouTheme(dark = false) {
                codeFill = LocalOkouColors.current.tokens.gray200
                bodyStyle = MaterialTheme.typography.bodyLarge
                density = LocalDensity.current
                Box(Modifier.width(120.dp).background(Color.White)) {
                    ConversationLinkText(
                        markdownParagraph("See `alpha beta gamma delta epsilon`"),
                        bodyStyle,
                        "wrapped",
                        actions = null,
                        modifier = Modifier.testTag("wrapped_code"),
                    )
                }
            }
        }
        compose.waitForIdle()

        val node = compose.onNodeWithTag("wrapped_code")
        val rects = computeChipRects(node.textLayoutResult(), density, bodyStyle)
        assertTrue("Expected wrapped inline code across >= 2 lines, rects=$rects", rects.size >= 2)

        val pixels = node.captureToImage().toPixelMap()
        for (rect in rects) {
            assertTrue("Expected chip fill in $rect", pixels.hasColorInRect(codeFill, rect))
        }
        for (index in 0 until rects.lastIndex) {
            val upper = rects[index]
            val lower = rects[index + 1]
            assertTrue("Wrapped chips must not touch: $upper vs $lower", upper.bottom < lower.top)
            val gapY = ((upper.bottom + lower.top) / 2f).toInt()
            assertFalse(
                "Chip fill leaked into line gap at y=$gapY",
                pixels.hasColor(codeFill, 0 until pixels.width, gapY..gapY),
            )
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun drawWithCacheReusesChipGeometryOnRedrawAndInvalidatesOnLayoutChange() {
        val text = markdownParagraph("See `alpha beta gamma delta`")
        val ranges = text.getStringAnnotations(ConversationInlineCodeAnnotation, 0, text.length)
        val layoutReads = AtomicInteger(0)
        val overlayRedraws = AtomicInteger(0)
        val overlayTick = mutableIntStateOf(0)
        val boxWidth = mutableStateOf(300.dp)
        var codeFill = Color.Unspecified

        compose.setContent {
            OkouTheme(dark = false) {
                codeFill = LocalOkouColors.current.tokens.gray200
                val style = MaterialTheme.typography.bodyLarge
                var measured by remember { mutableStateOf<TextLayoutResult?>(null) }
                Box(Modifier.width(boxWidth.value).background(Color.White)) {
                    Text(
                        text,
                        Modifier.testTag("cached_code")
                            .inlineCodeChips(ranges, style, codeFill) {
                                layoutReads.incrementAndGet()
                                measured
                            }
                            .drawBehind {
                                overlayTick.intValue
                                overlayRedraws.incrementAndGet()
                            },
                        style = style,
                        onTextLayout = { measured = it },
                    )
                }
            }
        }

        val node = compose.onNodeWithTag("cached_code")
        assertTrue(node.captureToImage().toPixelMap().hasColor(codeFill))
        val readsAfterInitial = layoutReads.get()
        val redrawsAfterInitial = overlayRedraws.get()
        assertTrue("Expected cache build to read layout", readsAfterInitial >= 1)
        assertTrue("Expected initial draw pass", redrawsAfterInitial >= 1)

        compose.runOnIdle { overlayTick.intValue++ }
        val redrawnPixels = node.captureToImage().toPixelMap()
        assertTrue(
            "Expected draw-only invalidation to re-run draw pass",
            overlayRedraws.get() > redrawsAfterInitial,
        )
        assertEquals(
            "drawWithCache must not recompute chip geometry on draw-only invalidation",
            readsAfterInitial,
            layoutReads.get(),
        )
        assertTrue(redrawnPixels.hasColor(codeFill))

        compose.runOnIdle { boxWidth.value = 110.dp }
        val wrappedPixels = node.captureToImage().toPixelMap()
        assertTrue(
            "Layout width change must invalidate drawWithCache and re-read layout",
            layoutReads.get() > readsAfterInitial,
        )
        assertTrue("Expected narrow box to wrap text", node.textLayoutResult().lineCount >= 2)
        assertTrue(wrappedPixels.hasColor(codeFill))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun streamingPlainToInlineCodeAndBackUpdatesChipsCleanly() {
        var source by mutableStateOf("Plain prefix")
        var codeFill = Color.Unspecified

        compose.setContent {
            OkouTheme(dark = false) {
                codeFill = LocalOkouColors.current.tokens.gray200
                ConversationLinkText(
                    markdownParagraph(source),
                    MaterialTheme.typography.bodyLarge,
                    "stream",
                    actions = null,
                    modifier = Modifier.background(Color.White).testTag("stream"),
                )
            }
        }

        val node = compose.onNodeWithTag("stream")
        assertFalse(node.captureToImage().toPixelMap().hasColor(codeFill))

        compose.runOnIdle { source = "Plain prefix `token`" }
        assertTrue(node.captureToImage().toPixelMap().hasColor(codeFill))

        compose.runOnIdle { source = "Plain only again" }
        assertFalse(node.captureToImage().toPixelMap().hasColor(codeFill))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun richTextWithLinkAndInlineCodeDrawsChipAndPreservesLinkClick() {
        var codeFill = Color.Unspecified
        lateinit var bodyStyle: TextStyle
        lateinit var density: Density
        val opened = mutableListOf<ConversationLink>()

        compose.setContent {
            OkouTheme(dark = false) {
                codeFill = LocalOkouColors.current.tokens.gray200
                bodyStyle = MaterialTheme.typography.bodyLarge
                density = LocalDensity.current
                ConversationLinkText(
                    markdownParagraph(
                        "Open [docs](https://example.org) and run `okou status`",
                        interactiveLinks = true,
                    ),
                    bodyStyle,
                    "rich-code",
                    actions =
                        ConversationLinkActions(
                            open = { link, _ -> opened += link },
                            restoreKey = null,
                            restored = {},
                        ),
                    modifier = Modifier.background(Color.White).testTag("rich_code"),
                )
            }
        }
        compose.waitForIdle()

        val node = compose.onNodeWithTag("rich_code")
        val rects = computeChipRects(node.textLayoutResult(), density, bodyStyle)
        assertEquals(1, rects.size)
        assertTrue(node.captureToImage().toPixelMap().hasColorInRect(codeFill, rects.single()))

        node.performFirstLinkClick()
        assertEquals(1, opened.size)
        val openedUrl = (opened.single() as ConversationLink.Web).url.toString()
        assertEquals("https://example.org/", openedUrl)
    }

    private fun computeChipRects(
        layout: TextLayoutResult,
        density: Density,
        style: TextStyle,
    ): List<Rect> {
        val text = layout.layoutInput.text
        val ranges = text.getStringAnnotations(ConversationInlineCodeAnnotation, 0, text.length)
        return computeInlineCodeChipRects(layout, ranges, with(density) { style.fontSize.toPx() })
    }

    private fun modifierCount(tag: String): Int =
        compose.onNodeWithTag(tag).fetchSemanticsNode().layoutInfo.getModifierInfo().size

    private fun markdownParagraph(
        source: String,
        interactiveLinks: Boolean = false,
    ): AnnotatedString {
        val blocks = markdownBlocks(source, interactiveLinks = interactiveLinks)
        return (blocks.single() as MarkdownBlock.Paragraph).content.text
    }

    private fun SemanticsNodeInteraction.textLayoutResult(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        return layouts.single()
    }

    private fun PixelMap.hasColor(color: Color): Boolean =
        hasColor(color, 0 until width, 0 until height)

    private fun PixelMap.hasColorInRect(color: Color, rect: Rect): Boolean {
        val left = rect.left.toInt().coerceIn(0, width - 1)
        val right = rect.right.toInt().coerceIn(left, width - 1)
        val top = rect.top.toInt().coerceIn(0, height - 1)
        val bottom = rect.bottom.toInt().coerceIn(top, height - 1)
        return hasColor(color, left..right, top..bottom)
    }

    private fun PixelMap.hasColor(color: Color, xs: IntRange, ys: IntRange): Boolean = ys.any { y ->
        xs.any { x -> this[x, y] == color }
    }
}
