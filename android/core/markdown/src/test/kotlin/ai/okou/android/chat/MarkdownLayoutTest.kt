package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.chat.MarkdownBlock as Block
import ai.okou.android.chat.MarkdownInsert as Insert
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

class MarkdownTableMeasurementTest {
    @Test
    fun tableColumnsKeepTheirNaturalWidthUntilThePageIsTooNarrow() {
        val natural = listOf(80.dp, 120.dp)
        val floors = listOf(60.dp, 70.dp)
        assertEquals(natural, sharedColumnWidths(natural, floors, available = 300.dp))
    }

    @Test
    fun aWideTableFitsWithinAvailableWidthAndOverflowsOnlyWhenFloorsExceedIt() {
        val natural = listOf(100.dp, 900.dp)
        val floors = listOf(60.dp, 100.dp)
        val widths = sharedColumnWidths(natural, floors, available = 300.dp)
        assertEquals(300f, widths.sumOf { it.value.toDouble() }.toFloat(), 0.5f)
        assertTrue(widths.zip(floors).all { (width, floor) -> width >= floor })
        assertTrue(widths[1] > widths[0])

        val exactFloors = listOf(120.dp, 180.dp)
        val actual = sharedColumnWidths(listOf(200.dp, 500.dp), exactFloors, available = 300.dp)
        assertEquals(exactFloors, actual)

        val words = listOf(400.dp, 400.dp)
        assertEquals(words, sharedColumnWidths(natural.map { it + 400.dp }, words, 300.dp))
    }

    @Test
    fun longestUnbreakableTokenBreaksCjkScriptsAndPreservesLatinIdentifiersAndUrls() {
        assertNull(longestUnbreakableToken(""))
        assertNull(longestUnbreakableToken("   \n\t  "))
        assertNull(longestUnbreakableToken("这是一个纯中文表格单元格，包含标点符号（测试）。"))
        assertNull(longestUnbreakableToken("テーブルの折り返しとスクロールを改善します"))
        assertNull(longestUnbreakableToken("한국어 텍스트 줄바꿈 테스트"))
        assertNull(longestUnbreakableToken("\uD840\uDC00中文扩展字符"))

        val mixed = "在Android上使用MarkdownTableWidthCache缓存"
        val mixedRange = checkNotNull(longestUnbreakableToken(mixed))
        assertEquals("MarkdownTableWidthCache", mixed.substring(mixedRange.start, mixedRange.end))

        val urlText = "See https://example.com/a/very/long/path for v1.2.3"
        val urlRange = checkNotNull(longestUnbreakableToken(urlText))
        val expectedText = "https://example.com/a/very/long/path"
        assertEquals(expectedText, urlText.substring(urlRange.start, urlRange.end))

        val punctuated = "性能（p99_latency=123.45ms）说明"
        val punctuatedRange = checkNotNull(longestUnbreakableToken(punctuated))
        val actual = punctuated.substring(punctuatedRange.start, punctuatedRange.end)
        assertEquals("p99_latency=123.45ms", actual)

        val emoji = "中文 😀 a"
        val emojiRange = checkNotNull(longestUnbreakableToken(emoji))
        assertEquals("😀", emoji.substring(emojiRange.start, emojiRange.end))
    }

    @Test
    fun shortCircuitsSkipAtCapWithoutClampingMultilineOrNarrowText() {
        val density1x = Density(density = 2f, fontScale = 1f)
        val density2x = Density(density = 2f, fontScale = 2f)
        val style = TextStyle(fontSize = 17.sp)
        val wordMaxPx = with(density1x) { 160.dp.roundToPx() }
        val pageMaxPx = with(density1x) { 360.dp.roundToPx() }

        fun Density.exceeds(text: String, limit: Int, font: TextStyle = style) =
            exceedsWidthLowerBound(AnnotatedString(text), font, limit)

        with(density1x) {
            assertTrue(exceeds("https://example.com/" + "a".repeat(60), wordMaxPx))
            assertFalse(exceeds("a".repeat(30), wordMaxPx))
            assertFalse(exceeds("i".repeat(20), wordMaxPx))
            assertTrue(exceeds("中".repeat(30), pageMaxPx))
            assertFalse(exceeds("短句\n".repeat(30), pageMaxPx))
            assertFalse(exceeds("a".repeat(80), wordMaxPx, style.copy(letterSpacing = (-1).sp)))
            val subscript = buildAnnotatedString {
                pushStyle(SpanStyle(fontSize = 0.75.em))
                append("a".repeat(50))
                pop()
            }
            assertTrue(exceeds("a".repeat(50), wordMaxPx))
            assertFalse(exceedsWidthLowerBound(subscript, style, wordMaxPx))
        }

        with(density2x) { assertTrue(exceeds("a".repeat(30), wordMaxPx)) }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w800dp-h1000dp")
class MarkdownLayoutTest {
    @get:Rule val compose = createComposeRule()

    private fun tagBounds(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    private fun textBounds(text: String) = compose.onNodeWithText(text).getUnclippedBoundsInRoot()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun threeColumnChineseAndEnglishProseTablesFitInsideAvailableWidth() {
        val chineseMarkdown =
            """
            | 模块 | 问题描述 | 修复方案 |
            | --- | --- | --- |
            | 表格 | 中文整句在旧实现中被当作单个不可断词导致列宽强制膨胀到超出屏幕 | 按字符扫描识别中文可断行并在可用宽度内按比例分配列宽 |
            | 滚动 | 列表回收后会重复测量每个单元格造成主线程掉帧卡顿 | 复用会话级文本测量器并缓存列宽计算结果 |
            """
                .trimIndent()
        val englishMarkdown =
            """
            | Area | Mode | Summary |
            | --- | --- | --- |
            | Chat | Wrap | Keeps prose clean and easy to read on small phones |
            | Docs | Fit | Shares extra room across wide cells inside the page |
            """
                .trimIndent()
        val chineseRows = parseTableRows(chineseMarkdown)
        val englishRows = parseTableRows(englishMarkdown)
        val metrics = measureContent { body ->
            Box(Modifier.width(320.dp)) {
                MarkdownBlocks(markdownBlocks(chineseMarkdown), body, "chinese-table")
            }
        }
        val tableBounds = tagBounds("conversation_table")
        val renderedWidth = tableBounds.right - tableBounds.left
        val diagnostic = "Expected 3-column Chinese table to fit 320dp, was $renderedWidth"
        assertTrue(diagnostic, renderedWidth <= 320.5.dp)
        compose.onNodeWithText("修复方案").assertIsDisplayed()

        for (available in listOf(320.dp, 400.dp, 760.dp)) {
            val zhWidths = metrics.widths(chineseRows, available)
            val enWidths = metrics.widths(englishRows, available)
            val message = "Chinese table exceeded $available: $zhWidths"
            assertTrue(message, zhWidths.totalDp() <= available + 0.5.dp)
            val failureMessage = "English table exceeded $available: $enWidths"
            assertTrue(failureMessage, enWidths.totalDp() <= available + 0.5.dp)
        }

        val largeFont = Density(metrics.baseDensity.density, fontScale = 2f)
        val zhLarge = metrics.widths(chineseRows, 320.dp, largeFont)
        val message = "Chinese table at 200% font scale exceeded 320dp: $zhLarge"
        assertTrue(message, zhLarge.totalDp() <= 320.5.dp)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun fiveColumnAndWideTokenOrMediaTablesOverflowNaturallyToFloorTotal() {
        val fiveColumnMarkdown =
            """
            | 一列标题 | 二列标题 | 三列标题 | 四列标题 | 五列标题 |
            | --- | --- | --- | --- | --- |
            | 这是一段足够长的第一列中文说明文字用来保证单行自然宽度超过最小列宽 | 这是一段足够长的第二列中文说明文字用来保证单行自然宽度超过最小列宽 | 这是一段足够长的第三列中文说明文字用来保证单行自然宽度超过最小列宽 | 这是一段足够长的第四列中文说明文字用来保证单行自然宽度超过最小列宽 | 这是一段足够长的第五列中文说明文字用来保证单行自然宽度超过最小列宽 |
            """
                .trimIndent()
        val wideUrl = "https://example.com/very/long/unbreakable/path/segment/alpha"
        val wideTokenMarkdown =
            """
            | ColA | ColB | ColC |
            | --- | --- | --- |
            | $wideUrl | $wideUrl | $wideUrl |
            """
                .trimIndent()
        val imageCell =
            MarkdownCell(
                MarkdownContent(
                    AnnotatedString("Photo"),
                    images =
                        listOf(
                            Insert.Image(
                                0,
                                5,
                                0,
                                "https://example.com/a.png",
                                "Photo",
                                null,
                            ),
                        ),
                ),
                TextAlign.Start,
            )
        val cardCell =
            MarkdownCell(
                MarkdownContent(
                    buildAnnotatedString {
                        append("Report.pdf")
                        addStringAnnotation("artifact", "https://example.com/r", 0, length)
                    },
                ),
                TextAlign.Start,
            )
        val content = MarkdownContent(AnnotatedString("这是一段很长的中文说明用于保证表格总宽度大于屏幕"))
        val longTextCell = MarkdownCell(content, TextAlign.Start)
        val mediaRows = listOf(listOf(imageCell, cardCell, longTextCell))
        val fiveColRows = parseTableRows(fiveColumnMarkdown)
        val wideTokenRows = parseTableRows(wideTokenMarkdown)

        val metrics = measureContent()

        val fiveColWidths = metrics.widths(fiveColRows, 320.dp)
        assertEquals(400f, fiveColWidths.totalDp().value, 0.5f)
        assertTrue(fiveColWidths.all { it >= 80.dp })

        val wideTokenWidths = metrics.widths(wideTokenRows, 320.dp)
        assertEquals(558f, wideTokenWidths.totalDp().value, 0.5f)
        assertTrue(wideTokenWidths.all { it.value in 185.5f..186.5f })

        val mediaWidths = metrics.widths(mediaRows, 320.dp, showCards = true)
        assertTrue("Expected image floor >= 170dp, was ${mediaWidths[0]}", mediaWidths[0] >= 170.dp)
        assertTrue("Expected card floor >= 240dp, was ${mediaWidths[1]}", mediaWidths[1] >= 240.dp)
        val diagnostic = "Expected media table overflow > 320dp: $mediaWidths"
        assertTrue(diagnostic, mediaWidths.totalDp() > 320.dp)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cachedTableResizesWhenTextOrFontScaleChanges() {
        val cache = MarkdownTableWidthCache()
        var value by mutableStateOf("42%")
        var scale by mutableFloatStateOf(1f)
        compose.setContent {
            val density = Density(LocalDensity.current.density, fontScale = scale)
            CompositionLocalProvider(
                LocalDensity provides density,
                LocalMarkdownTableWidthCache provides cache,
            ) {
                OkouTheme {
                    Box(Modifier.width(320.dp)) {
                        val table =
                            markdownBlocks("| Key | Value |\n| --- | --- |\n| CPU | $value |")
                        MarkdownBlocks(table, MaterialTheme.typography.bodyLarge, "cached-table")
                    }
                }
            }
        }
        fun width() = tagBounds("conversation_table").width
        val compact = width()
        assertEquals(1, cache.size())

        compose.runOnIdle { scale = 2f }
        val enlarged = width()
        assertTrue("Font scaling should widen the table", enlarged > compact)

        compose.runOnIdle { scale = 1f }
        assertEquals(compact, width())
        assertEquals(2, cache.size())
        compose.runOnIdle { value = "42% across all cores" }
        assertTrue("Longer content should widen the table", width() > compact)
        cache.clear()
        assertEquals(0, cache.size())
    }

    @Test
    fun aStartedParseLandsWhileTheTextKeepsGrowingAndTheNewestTextFollows() {
        val input = mutableStateOf(0)
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val firstShown = CountDownLatch(1)
        val shown = mutableListOf<Int>()
        compose.setContent {
            val layout =
                rememberMarkdownLayout(input.value) { text ->
                    if (text == 1) {
                        started.countDown()
                        check(finish.await(30, TimeUnit.SECONDS))
                    } else if (text > 1) check(firstShown.await(30, TimeUnit.SECONDS))
                    text
                }
            if (shown.lastOrNull() != layout) shown += layout
            if (layout == 1) firstShown.countDown()
        }
        compose.runOnIdle { input.value = 1 }
        compose.waitUntil(20_000) { compose.runOnIdle { started.count == 0L } }
        for (next in 2..5) compose.runOnIdle { input.value = next }
        finish.countDown()
        compose.waitUntil(20_000) { compose.runOnIdle { shown.last() == 5 } }

        assertEquals(listOf(0, 1), shown.take(2))
        // Whatever arrived during the parse is skipped, not worked through.
        assertTrue("shown $shown", shown.size <= 4)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun proseStartInsetIndentsProseBlocksWithoutShiftingTablesCodeCardsOrNestedItems() {
        val pageInset = 20.dp
        val proseInset = 6.dp
        val pageWidth = 360.dp
        val markdown =
            """
            # Heading

            Lead paragraph

            | Col One | Col Two | Col Three |
            | --- | --- | --- |
            | First table cell text goes here | Second table cell text goes here | Third table cell text goes here |

            ```kotlin
            val answer = 42
            ```

            - Bullet item

            > Quoted line

            ---

            \[invalid\]
            """
                .trimIndent()
        val blocks = markdownBlocks(markdown, showCode = true)
        val direction = mutableStateOf(LayoutDirection.Ltr)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                OkouTheme {
                    Box(Modifier.width(pageWidth).padding(horizontal = pageInset)) {
                        MarkdownBlocks(
                            blocks = blocks,
                            style = MaterialTheme.typography.bodyLarge,
                            focusPrefix = "reply-inset",
                            proseStartInset = proseInset,
                        )
                    }
                }
            }
        }

        for (layoutDirection in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle { direction.value = layoutDirection }
            compose.waitForIdle()
            val table = tagBounds("conversation_table")
            val code = tagBounds("conversation_code_card")
            val heading = textBounds("Heading")
            val paragraph = textBounds("Lead paragraph")
            val marker = textBounds("•")
            val bullet = textBounds("Bullet item")
            val quote = tagBounds("conversation_markdown_quote")
            val quotedText = textBounds("Quoted line")
            val divider = tagBounds("conversation_markdown_divider")
            val math = tagBounds("conversation_math_fallback")

            assertEquals(pageInset.value, table.left.value, 1f)
            assertEquals((pageWidth - pageInset).value, table.right.value, 1f)
            assertEquals(pageInset.value, code.left.value, 1f)
            assertEquals((pageWidth - pageInset).value, code.right.value, 1f)

            if (layoutDirection == LayoutDirection.Ltr) {
                val proseStart = (pageInset + proseInset).value
                assertEquals(proseStart, heading.left.value, 1f)
                assertEquals(proseStart, paragraph.left.value, 1f)
                assertEquals(proseStart, marker.left.value, 1f)
                assertEquals((marker.right + 7.dp).value, bullet.left.value, 1f)
                assertEquals(proseStart, quote.left.value, 1f)
                assertEquals((quote.left + 13.dp).value, quotedText.left.value, 1f)
                assertEquals(proseStart, divider.left.value, 1f)
                assertEquals((pageWidth - pageInset).value, divider.right.value, 1f)
                assertEquals(proseStart, math.left.value, 1f)
            } else {
                val proseStart = (pageWidth - pageInset - proseInset).value
                assertEquals(proseStart, heading.right.value, 1f)
                assertEquals(proseStart, paragraph.right.value, 1f)
                assertEquals(proseStart, marker.right.value, 1f)
                assertEquals((marker.left - 7.dp).value, bullet.right.value, 1f)
                assertEquals(proseStart, quote.right.value, 1f)
                assertEquals((quote.right - 13.dp).value, quotedText.right.value, 1f)
                assertEquals(proseStart, divider.right.value, 1f)
                assertEquals(pageInset.value, divider.left.value, 1f)
                assertEquals(proseStart, math.right.value, 1f)
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun proseStartInsetSplitsAroundInlineEmbedsWithoutShiftingCardsOrStandaloneCardQuotes() {
        val pageInset = 20.dp
        val proseInset = 6.dp
        val pageWidth = 360.dp
        val splitCardContent =
            MarkdownContent(
                buildAnnotatedString {
                    append("Before card")
                    val start = length
                    append("Report.pdf")
                    addStringAnnotation("artifact", "https://example.com/report", start, length)
                    append("After card")
                },
            )
        val mediaInsert = Insert.Image(12, 17, 0, "https://example.com/a.png", "Photo", null)
        val splitMediaContent =
            MarkdownContent(AnnotatedString("Before mediaPhotoAfter media"), listOf(mediaInsert))
        val quotedCardContent =
            MarkdownContent(
                buildAnnotatedString {
                    append("Quoted.pdf")
                    addStringAnnotation("artifact", "https://example.com/quoted", 0, length)
                },
            )
        val text = AnnotatedString("Unavailable mail link")
        val fallbackActionContent =
            MarkdownContent(text, actions = listOf(Insert.Action(0, 21, "fallback")))
        val continuationInsert = Insert.Image(0, 6, 1, "https://example.com/b.png", "Photo2", null)
        val annotatedString = AnnotatedString("Photo2Continuation caption")
        val markdownContent = MarkdownContent(annotatedString, images = listOf(continuationInsert))
        val continuationBlock = Block.Paragraph(markdownContent, heading = 0)
        val continuationSpan =
            MarkdownMediaSpan(continuationInsert, continuationInsert.end, emptyList())
        val blocks =
            listOf(
                Block.Paragraph(splitCardContent, heading = 0),
                Block.Paragraph(splitMediaContent, heading = 0),
                Block.Quote(listOf(Block.Paragraph(quotedCardContent, heading = 0))),
                Block.Paragraph(fallbackActionContent, heading = 0),
                continuationBlock,
            )
        fun embedSlots(media: Map<String, List<MarkdownMediaSpan>> = emptyMap()) =
            MarkdownEmbedSlots(
                media = media,
                renderMedia = { Box(Modifier.fillMaxWidth().height(32.dp).testTag("embed_media")) },
                renderCard = { insert, _ ->
                    Box(Modifier.fillMaxWidth().height(32.dp).testTag("embed_card_${insert.title}"))
                },
                renderAction = { insert, _, inlineText ->
                    if (insert.payload == "fallback") inlineText()
                    else Box(Modifier.fillMaxWidth().height(32.dp).testTag("embed_action"))
                },
                renderImage = { _, _ ->
                    Box(Modifier.fillMaxWidth().height(32.dp).testTag("embed_image"))
                },
            )
        val embeds =
            embedSlots(
                mapOf(
                    "1" to
                        listOf(
                            MarkdownMediaSpan(
                                mediaInsert,
                                mediaInsert.end,
                                listOf(
                                    MarkdownMediaItem(
                                        "https://example.com/a.png",
                                        "Photo",
                                        "img/0",
                                    ),
                                ),
                            ),
                        ),
                    "4" to listOf(continuationSpan),
                ),
            )
        assertTrue(blocks.hasTopLevelFramedSurface(embeds, compactReply = false))
        assertFalse(
            markdownBlocks("Just prose\n\nSecond prose\n\n- List item\n\n> Quote")
                .hasTopLevelFramedSurface(embedSlots(), compactReply = false),
        )
        val continuationBlocks = listOf(continuationBlock)
        val continuationEmbeds = embedSlots(mapOf("0" to listOf(continuationSpan)))
        assertFalse(continuationBlocks.hasTopLevelFramedSurface(continuationEmbeds, false))

        val highlights = MarkdownHighlightSlots { base, path, _ ->
            if (path == "4") base.testTag("continuation_highlight") else base
        }
        val direction = mutableStateOf(LayoutDirection.Ltr)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                OkouTheme {
                    Box(Modifier.width(pageWidth).padding(horizontal = pageInset)) {
                        MarkdownBlocks(
                            blocks = blocks,
                            style = MaterialTheme.typography.bodyLarge,
                            focusPrefix = "split-embeds",
                            embeds = embeds,
                            highlights = highlights,
                            proseStartInset = proseInset,
                        )
                    }
                }
            }
        }

        for (layoutDirection in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle { direction.value = layoutDirection }
            compose.waitForIdle()
            val beforeCard = textBounds("Before card")
            val card = tagBounds("embed_card_Report.pdf")
            val afterCard = textBounds("After card")
            val beforeMedia = textBounds("Before media")
            val gallery = tagBounds("embed_media")
            val afterMedia = textBounds("After media")
            val quotedCard = tagBounds("embed_card_Quoted.pdf")
            val fallbackText = textBounds("Unavailable mail link")
            val continuationHighlight = tagBounds("continuation_highlight")
            val continuationText = textBounds("Continuation caption")

            for (surface in listOf(card, gallery, quotedCard)) {
                assertEquals(pageInset.value, surface.left.value, 1f)
                assertEquals((pageWidth - pageInset).value, surface.right.value, 1f)
            }
            if (layoutDirection == LayoutDirection.Ltr) {
                val proseStart = (pageInset + proseInset).value
                assertEquals(proseStart, beforeCard.left.value, 1f)
                assertEquals(proseStart, afterCard.left.value, 1f)
                assertEquals(proseStart, beforeMedia.left.value, 1f)
                assertEquals(proseStart, afterMedia.left.value, 1f)
                assertEquals(proseStart, fallbackText.left.value, 1f)
                assertEquals(proseStart, continuationHighlight.left.value, 1f)
                assertEquals(proseStart, continuationText.left.value, 1f)
            } else {
                val proseStart = (pageWidth - pageInset - proseInset).value
                assertEquals(proseStart, beforeCard.right.value, 1f)
                assertEquals(proseStart, afterCard.right.value, 1f)
                assertEquals(proseStart, beforeMedia.right.value, 1f)
                assertEquals(proseStart, afterMedia.right.value, 1f)
                assertEquals(proseStart, fallbackText.right.value, 1f)
                assertEquals(proseStart, continuationHighlight.right.value, 1f)
                assertEquals(proseStart, continuationText.right.value, 1f)
            }
        }
    }

    private data class TextMetrics(
        val measurer: TextMeasurer,
        val body: TextStyle,
        val baseDensity: Density,
    ) {
        fun widths(
            rows: List<List<MarkdownCell>>,
            available: Dp,
            density: Density = baseDensity,
            showCards: Boolean = false,
        ) = computeTableColumnWidths(rows, available, showCards, null, measurer, body, density)
    }

    private fun measureContent(content: @Composable (TextStyle) -> Unit = {}): TextMetrics {
        lateinit var metrics: TextMetrics
        compose.setContent {
            OkouTheme {
                metrics =
                    TextMetrics(
                        rememberTextMeasurer(),
                        MaterialTheme.typography.bodyLarge,
                        LocalDensity.current,
                    )
                content(metrics.body)
            }
        }
        compose.waitForIdle()
        return metrics
    }

    private fun parseTableRows(markdown: String): List<List<MarkdownCell>> =
        (markdownBlocks(markdown).single() as Block.Table).rows

    private fun List<Dp>.totalDp(): Dp = fold(0.dp, Dp::plus)
}
