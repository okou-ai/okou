package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.designsystem.foundations.LocalOkouColors
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.*
import java.util.concurrent.atomic.AtomicInteger
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xxhdpi")
class ConversationInlineCodeChipsTest {
    @get:Rule val compose = createComposeRule()

    private var chipFill = Color.Unspecified
    private lateinit var bodyStyle: TextStyle
    private lateinit var density: Density

    private fun renderChips(content: @Composable (TextStyle) -> Unit) {
        compose.setContent {
            OkouTheme(dark = false) {
                chipFill = LocalOkouColors.current.tokens.gray200
                bodyStyle = MaterialTheme.typography.bodyLarge
                density = LocalDensity.current
                content(bodyStyle)
            }
        }
        compose.waitForIdle()
    }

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

                @Composable
                fun Sample(text: AnnotatedString, key: String, path: String? = null) {
                    val modifier = Modifier.testTag(key.replace('-', '_'))
                    ConversationLinkText(text, style, key, null, modifier, findPath = path)
                }

                Column {
                    Sample(plainText, "plain")
                    Sample(plainCodeText, "plain-code")
                    Sample(swatchText, "swatch")
                    Sample(swatchCodeText, "swatch-code")
                    CompositionLocalProvider(LocalMarkdownFind provides find) {
                        Sample(plainText, "plain-find", path = "0")
                    }
                }
            }
        }
        compose.waitForIdle()

        val plainModifiers = modifierCount("plain")
        val plainCodeModifiers = modifierCount("plain_code")
        val swatchModifiers = modifierCount("swatch")
        val swatchCodeModifiers = modifierCount("swatch_code")
        val message = "Expected chip modifier on code text ($plainCodeModifiers vs $plainModifiers)"
        assertTrue(message, plainCodeModifiers > plainModifiers)
        val reason =
            "Expected chip modifier on swatch code text ($swatchCodeModifiers vs $swatchModifiers)"
        assertTrue(reason, swatchCodeModifiers > swatchModifiers)
        assertTrue("Expected MarkdownFind onTextLayout callback", findLayouts.isNotEmpty())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun singleLineInlineCodeChipDrawsExpectedFillInsideComputedRect() {

        renderChips { style ->
            Column {
                ConversationLinkText(
                    AnnotatedString("Run alpha"),
                    style,
                    "plain",
                    actions = null,
                    modifier = Modifier.background(Color.White).testTag("plain"),
                )
                ConversationLinkText(
                    markdownParagraph("Run `alpha`"),
                    style,
                    "code",
                    actions = null,
                    modifier = Modifier.background(Color.White).testTag("code"),
                )
            }
        }

        val plainPixels = compose.onNodeWithTag("plain").captureToImage().toPixelMap()
        assertFalse("Plain text must not draw chip fill", plainPixels.hasColor(chipFill))

        val codeNode = compose.onNodeWithTag("code")
        val chip = computeChipRects(codeNode.textLayoutResult(), density, bodyStyle).single()
        val codePixels = codeNode.captureToImage().toPixelMap()
        assertTrue("Expected chip fill inside $chip", codePixels.hasColorInRect(chipFill, chip))
        val prefixRight = chip.left.toInt().coerceAtLeast(0)
        assertTrue("Expected plain prefix before chip, chip=$chip", prefixRight > 4)
        assertFalse(
            "Chip fill leaked into plain prefix before x=$prefixRight",
            codePixels.hasColor(chipFill, 0 until prefixRight, 0 until codePixels.height),
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wrappedInlineCodeChipDrawsDistinctNonOverlappingLineRects() {

        renderChips { style ->
            Box(Modifier.width(120.dp).background(Color.White)) {
                ConversationLinkText(
                    markdownParagraph("See `alpha beta gamma delta epsilon`"),
                    style,
                    "wrapped",
                    actions = null,
                    modifier = Modifier.testTag("wrapped_code"),
                )
            }
        }

        val node = compose.onNodeWithTag("wrapped_code")
        val rects = computeChipRects(node.textLayoutResult(), density, bodyStyle)
        assertTrue("Expected wrapped inline code across >= 2 lines, rects=$rects", rects.size >= 2)

        val pixels = node.captureToImage().toPixelMap()
        for (rect in rects) {
            assertTrue("Expected chip fill in $rect", pixels.hasColorInRect(chipFill, rect))
        }
        for (index in 0 until rects.lastIndex) {
            val upper = rects[index]
            val lower = rects[index + 1]
            assertTrue("Wrapped chips must not touch: $upper vs $lower", upper.bottom < lower.top)
            val gapY = ((upper.bottom + lower.top) / 2f).toInt()
            val diagnostic = "Chip fill leaked into line gap at y=$gapY"
            assertFalse(diagnostic, pixels.hasColor(chipFill, 0 until pixels.width, gapY..gapY))
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun mixedDirectionChipsCoverCodeButLeaveInterveningProseClear() {
        renderChips { style ->
            @Composable
            fun Sample(tag: String, source: String, modifier: Modifier = Modifier) {
                ConversationLinkText(
                    markdownParagraph(source),
                    // Keep the glyphs from obscuring the background samples.
                    style.copy(color = Color.Transparent),
                    tag,
                    actions = null,
                    modifier = modifier.background(Color.White).testTag(tag),
                )
            }
            Column {
                Sample("ltr", "See `abc אבגדה` שלום")
                Sample("period", "See `abc مرحبا`.")
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    // A single narrow letter fits inside the combined padding of two fragments.
                    Sample("rtl", "ראו `אבג abcde`i")
                    Sample("rtl-period", "ראו `אבג abcde`.")
                }
                Sample("wrapped", "See `abc مرحبا abc مرحبا abc مرحبا`", Modifier.width(120.dp))
            }
        }

        for (tag in listOf("ltr", "period", "rtl", "rtl-period", "wrapped")) {
            val node = compose.onNodeWithTag(tag)
            val layout = node.textLayoutResult()
            val pixels = node.captureToImage().toPixelMap()
            val text = layout.layoutInput.text
            val code =
                text.getStringAnnotations(ConversationInlineCodeAnnotation, 0, text.length).single()
            fun backgroundAt(offset: Int): Color {
                val center = layout.getBoundingBox(offset).center
                return pixels[center.x.toInt(), center.y.toInt()]
            }
            for (offset in text.indices) {
                if (text[offset].isWhitespace()) continue
                val expected = if (offset in code.start until code.end) chipFill else Color.White
                assertEquals("$tag at offset $offset", expected, backgroundAt(offset))
            }
            if (tag == "rtl" || tag == "rtl-period") {
                assertEquals(ResolvedTextDirection.Rtl, layout.getParagraphDirection(0))
            }
            when (tag) {
                "wrapped" ->
                    assertTrue(
                        layout.getLineForOffset(code.end - 1) > layout.getLineForOffset(code.start),
                    )
                "period",
                "rtl-period" -> {
                    // Keep padding over the leading space, but leave the trailing period clear.
                    assertEquals("$tag padding", chipFill, backgroundAt(code.start - 1))
                }
                "ltr",
                "rtl" -> {
                    // Both suffixes must actually appear between the two pieces of code.
                    val first = layout.getBoundingBox(code.start)
                    val last = layout.getBoundingBox(code.end - 1)
                    val suffixX = layout.getBoundingBox(text.lastIndex).center.x
                    assertTrue(suffixX > minOf(first.right, last.right))
                    assertTrue(suffixX < maxOf(first.left, last.left))
                }
            }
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
                    val modifier =
                        Modifier.testTag("cached_code")
                            .inlineCodeChips(ranges, style, codeFill) {
                                layoutReads.incrementAndGet()
                                measured
                            }
                            .drawBehind {
                                overlayTick.intValue
                                overlayRedraws.incrementAndGet()
                            }
                    Text(text, modifier, style = style, onTextLayout = { measured = it })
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
        val diagnostic = "Expected draw-only invalidation to re-run draw pass"
        assertTrue(diagnostic, overlayRedraws.get() > redrawsAfterInitial)
        val message = "drawWithCache must not recompute chip geometry on draw-only invalidation"
        assertEquals(message, readsAfterInitial, layoutReads.get())
        assertTrue(redrawnPixels.hasColor(codeFill))

        compose.runOnIdle { boxWidth.value = 110.dp }
        val wrappedPixels = node.captureToImage().toPixelMap()
        val failureMessage = "Layout width change must invalidate drawWithCache and re-read layout"
        assertTrue(failureMessage, layoutReads.get() > readsAfterInitial)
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
        val opened = mutableListOf<ConversationLink>()

        renderChips { style ->
            ConversationLinkText(
                markdownParagraph(
                    "Open [docs](https://example.org) and run `okou status`",
                    interactiveLinks = true,
                ),
                style,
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

        val node = compose.onNodeWithTag("rich_code")
        val rects = computeChipRects(node.textLayoutResult(), density, bodyStyle)
        assertTrue(node.captureToImage().toPixelMap().hasColorInRect(chipFill, rects.single()))

        node.performFirstLinkClick()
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
