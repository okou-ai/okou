package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.designsystem.foundations.LocalOkouColors
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.*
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

    private fun renderChips(content: @Composable (TextStyle) -> Unit) {
        compose.setContent {
            OkouTheme(dark = false) {
                chipFill = LocalOkouColors.current.tokens.gray200
                content(MaterialTheme.typography.bodyLarge)
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun findReceivesThePlainParagraphLayout() {
        val plainText = AnnotatedString("Plain paragraph without code")
        val findLayouts = mutableListOf<TextLayoutResult>()
        val find =
            object : MarkdownFind {
                @Composable
                override fun decorate(path: String, text: AnnotatedString): MarkdownFindDecoration =
                    remember(text) { MarkdownFindDecoration(text, Modifier) { findLayouts += it } }
            }

        renderChips { style ->
            CompositionLocalProvider(LocalMarkdownFind provides find) {
                ConversationLinkText(plainText, style, "plain", null, findPath = "0")
            }
        }
        assertEquals(plainText.text, findLayouts.last().layoutInput.text.text)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowingTheParagraphSeparatesWrappedChipsWithAnUnpaintedGap() {
        var width by mutableStateOf(380.dp)
        renderChips { style ->
            Box(Modifier.width(width).background(Color.White)) {
                ConversationLinkText(
                    markdownParagraph("`alpha beta gamma delta epsilon`"),
                    style,
                    "wrapped",
                    actions = null,
                    modifier = Modifier.testTag("wrapped_code"),
                )
            }
        }

        val node = compose.onNodeWithTag("wrapped_code")
        assertEquals(1, node.textLayoutResult().lineCount)
        compose.runOnIdle { width = 120.dp }
        val lines = node.textLayoutResult().lineCount
        assertTrue(lines > 1)
        val pixels = node.captureToImage().toPixelMap()
        // Count distinct bands in the rendered output, independent of the rectangle builder.
        val painted =
            (0 until pixels.height).map { y ->
                (0 until pixels.width).any { x -> pixels[x, y] == chipFill }
            }
        assertEquals(lines, painted.indices.count { painted[it] && (it == 0 || !painted[it - 1]) })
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
    fun streamingPlainToInlineCodeAndBackUpdatesChipsCleanly() {
        var source by mutableStateOf("Plain prefix")
        renderChips { style ->
            ConversationLinkText(
                markdownParagraph(source),
                style,
                "stream",
                actions = null,
                modifier = Modifier.background(Color.White).testTag("stream"),
            )
        }

        val node = compose.onNodeWithTag("stream")
        fun hasChip() = node.captureToImage().toPixelMap().hasColor(chipFill)
        assertFalse(hasChip())
        compose.runOnIdle { source = "Plain prefix `token`" }
        assertTrue(hasChip())
        compose.runOnIdle { source = "Plain only again" }
        assertFalse(hasChip())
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
        assertTrue(node.captureToImage().toPixelMap().hasColor(chipFill))

        node.performFirstLinkClick()
        val openedUrl = (opened.single() as ConversationLink.Web).url.toString()
        assertEquals("https://example.org/", openedUrl)
    }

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
        (0 until height).any { y -> (0 until width).any { x -> this[x, y] == color } }
}
