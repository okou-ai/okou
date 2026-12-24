package ai.okou.android.chat

import ai.okou.android.OkouTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w800dp-h1000dp")
class MarkdownLayoutTest {
    @get:Rule val compose = createComposeRule()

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
        assertEquals(
            exactFloors,
            sharedColumnWidths(listOf(200.dp, 500.dp), exactFloors, available = 300.dp),
        )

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
        assertEquals(
            "https://example.com/a/very/long/path",
            urlText.substring(urlRange.start, urlRange.end),
        )

        val punctuated = "性能（p99_latency=123.45ms）说明"
        val punctuatedRange = checkNotNull(longestUnbreakableToken(punctuated))
        assertEquals(
            "p99_latency=123.45ms",
            punctuated.substring(punctuatedRange.start, punctuatedRange.end),
        )

        val emoji = "中文 😀 a"
        val emojiRange = checkNotNull(longestUnbreakableToken(emoji))
        assertEquals("😀", emoji.substring(emojiRange.start, emojiRange.end))
    }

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
        lateinit var measurer: TextMeasurer
        lateinit var body: TextStyle
        lateinit var baseDensity: Density
        compose.setContent {
            OkouTheme {
                measurer = rememberTextMeasurer()
                body = MaterialTheme.typography.bodyLarge
                baseDensity = LocalDensity.current
                Box(Modifier.width(320.dp)) {
                    MarkdownBlocks(
                        markdownBlocks(chineseMarkdown),
                        body,
                        "chinese-table",
                    )
                }
            }
        }
        compose.waitForIdle()
        val tableBounds = compose.onNodeWithTag("conversation_table").getUnclippedBoundsInRoot()
        val renderedWidth = tableBounds.right - tableBounds.left
        assertTrue(
            "Expected 3-column Chinese table to fit 320dp, was $renderedWidth",
            renderedWidth <= 320.5.dp,
        )
        compose.onNodeWithText("修复方案").assertIsDisplayed()

        for (available in listOf(320.dp, 400.dp, 760.dp)) {
            val zhWidths =
                computeTableColumnWidths(
                    chineseRows,
                    available,
                    showCards = false,
                    links = null,
                    measurer = measurer,
                    body = body,
                    density = baseDensity,
                )
            val enWidths =
                computeTableColumnWidths(
                    englishRows,
                    available,
                    showCards = false,
                    links = null,
                    measurer = measurer,
                    body = body,
                    density = baseDensity,
                )
            assertTrue(
                "Chinese table exceeded $available: $zhWidths",
                zhWidths.totalDp() <= available + 0.5.dp,
            )
            assertTrue(
                "English table exceeded $available: $enWidths",
                enWidths.totalDp() <= available + 0.5.dp,
            )
        }

        val largeFont = Density(baseDensity.density, fontScale = 2f)
        val zhLarge =
            computeTableColumnWidths(
                chineseRows,
                available = 320.dp,
                showCards = false,
                links = null,
                measurer = measurer,
                body = body,
                density = largeFont,
            )
        assertTrue(
            "Chinese table at 200% font scale exceeded 320dp: $zhLarge",
            zhLarge.totalDp() <= 320.5.dp,
        )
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
                            MarkdownInsert.Image(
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
        val longTextCell =
            MarkdownCell(
                MarkdownContent(AnnotatedString("这是一段很长的中文说明用于保证表格总宽度大于屏幕")),
                TextAlign.Start,
            )
        val mediaRows = listOf(listOf(imageCell, cardCell, longTextCell))
        val fiveColRows = parseTableRows(fiveColumnMarkdown)
        val wideTokenRows = parseTableRows(wideTokenMarkdown)

        lateinit var measurer: TextMeasurer
        lateinit var body: TextStyle
        lateinit var density: Density
        compose.setContent {
            OkouTheme {
                measurer = rememberTextMeasurer()
                body = MaterialTheme.typography.bodyLarge
                density = LocalDensity.current
            }
        }
        compose.waitForIdle()

        val fiveColWidths =
            computeTableColumnWidths(
                fiveColRows,
                available = 320.dp,
                showCards = false,
                links = null,
                measurer = measurer,
                body = body,
                density = density,
            )
        assertEquals(400f, fiveColWidths.totalDp().value, 0.5f)
        assertTrue(fiveColWidths.all { it >= 80.dp })

        val wideTokenWidths =
            computeTableColumnWidths(
                wideTokenRows,
                available = 320.dp,
                showCards = false,
                links = null,
                measurer = measurer,
                body = body,
                density = density,
            )
        assertEquals(558f, wideTokenWidths.totalDp().value, 0.5f)
        assertTrue(wideTokenWidths.all { it.value in 185.5f..186.5f })

        val mediaWidths =
            computeTableColumnWidths(
                mediaRows,
                available = 320.dp,
                showCards = true,
                links = null,
                measurer = measurer,
                body = body,
                density = density,
            )
        assertTrue("Expected image floor >= 170dp, was ${mediaWidths[0]}", mediaWidths[0] >= 170.dp)
        assertTrue("Expected card floor >= 240dp, was ${mediaWidths[1]}", mediaWidths[1] >= 240.dp)
        assertTrue(
            "Expected media table overflow > 320dp: $mediaWidths",
            mediaWidths.totalDp() > 320.dp,
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun tableColumnWidthsRemainStableAcrossScreenWidthsAndFontScale() {
        val mixedMarkdown =
            """
            | 组件 | 说明 | 示例 |
            | --- | --- | --- |
            | Markdown | 支持中文自动换行与英文词宽保护 | `table_v2` |
            | Layout | 适配窄屏宽屏和大字体缩放 | `okou_123` |
            """
                .trimIndent()
        val compactMarkdown =
            """
            | Key | Value |
            | --- | --- |
            | CPU | 42% |
            """
                .trimIndent()
        val mixedRows = parseTableRows(mixedMarkdown)
        val compactRows = parseTableRows(compactMarkdown)
        lateinit var measurer: TextMeasurer
        lateinit var body: TextStyle
        lateinit var baseDensity: Density
        compose.setContent {
            OkouTheme {
                measurer = rememberTextMeasurer()
                body = MaterialTheme.typography.bodyLarge
                baseDensity = LocalDensity.current
            }
        }
        compose.waitForIdle()

        val w320 =
            computeTableColumnWidths(mixedRows, 320.dp, false, null, measurer, body, baseDensity)
        val w400 =
            computeTableColumnWidths(mixedRows, 400.dp, false, null, measurer, body, baseDensity)
        val w760 =
            computeTableColumnWidths(mixedRows, 760.dp, false, null, measurer, body, baseDensity)
        val w320Repeat =
            computeTableColumnWidths(mixedRows, 320.dp, false, null, measurer, body, baseDensity)

        assertEquals(w320, w320Repeat)
        assertTrue(w320.all { it > 0.dp && it.value.isFinite() })
        assertTrue(w400.totalDp() >= w320.totalDp())
        assertTrue(w760.totalDp() >= w400.totalDp())
        assertTrue(w320.totalDp() <= 320.5.dp)
        assertTrue(w400.totalDp() <= 400.5.dp)

        val largeDensity = Density(baseDensity.density, fontScale = 2f)
        val compact1x =
            computeTableColumnWidths(compactRows, 400.dp, false, null, measurer, body, baseDensity)
        val compact2x =
            computeTableColumnWidths(compactRows, 400.dp, false, null, measurer, body, largeDensity)
        assertTrue(
            "Expected 200% font scale to widen compact table ($compact1x vs $compact2x)",
            compact2x.totalDp() > compact1x.totalDp(),
        )
    }

    @Test
    fun shortCircuitsSkipAtCapWithoutClampingMultilineOrNarrowText() {
        val density1x = Density(density = 2f, fontScale = 1f)
        val density2x = Density(density = 2f, fontScale = 2f)
        val style = TextStyle(fontSize = 17.sp)
        val wordMaxPx = with(density1x) { 160.dp.roundToPx() }
        val pageMaxPx = with(density1x) { 360.dp.roundToPx() }

        with(density1x) {
            assertTrue(
                exceedsWidthLowerBound(
                    AnnotatedString("https://example.com/" + "a".repeat(60)),
                    style,
                    wordMaxPx,
                ),
            )
            assertFalse(exceedsWidthLowerBound(AnnotatedString("a".repeat(30)), style, wordMaxPx))
            assertFalse(exceedsWidthLowerBound(AnnotatedString("i".repeat(20)), style, wordMaxPx))
            assertTrue(exceedsWidthLowerBound(AnnotatedString("中".repeat(30)), style, pageMaxPx))
            assertFalse(
                exceedsWidthLowerBound(
                    AnnotatedString("短句\n".repeat(30)),
                    style,
                    pageMaxPx,
                ),
            )
            assertFalse(
                exceedsWidthLowerBound(
                    AnnotatedString("a".repeat(80)),
                    style.copy(letterSpacing = (-1).sp),
                    wordMaxPx,
                ),
            )
            val subscript = buildAnnotatedString {
                pushStyle(SpanStyle(fontSize = 0.75.em))
                append("a".repeat(50))
                pop()
            }
            assertTrue(exceedsWidthLowerBound(AnnotatedString("a".repeat(50)), style, wordMaxPx))
            assertFalse(exceedsWidthLowerBound(subscript, style, wordMaxPx))
        }

        with(density2x) {
            assertTrue(exceedsWidthLowerBound(AnnotatedString("a".repeat(30)), style, wordMaxPx))
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationTextWidthTakesFastPathForInlineCodeAndRespectsWidthAffectingAnnotations() {
        val inlineCodeAndSource = buildAnnotatedString {
            append("run_fast_path")
            addStringAnnotation(ConversationInlineCodeAnnotation, "", 0, length)
            addStringAnnotation(MarkdownSourcePosition, "0.0", 0, length)
            addStringAnnotation("artifact", "https://example.com/file", 0, length)
        }
        assertFalse(inlineCodeAndSource.hasWidthAffectingAnnotations(includeInteractive = false))
        assertFalse(inlineCodeAndSource.hasWidthAffectingAnnotations(includeInteractive = true))

        val chatUrl =
            "${TrustedPlatformUrls.defaultWebOrigin}/chats/0195f1b2-3c4d-7e8f-9a0b-1c2d3e4f5a6b"
        assertTrue(conversationLink(chatUrl) is ConversationLink.Chat)
        val chatLinkText = buildAnnotatedString {
            append("Session")
            addStringAnnotation(ConversationLinkAnnotation, chatUrl, 0, length)
        }
        assertFalse(chatLinkText.hasWidthAffectingAnnotations(includeInteractive = false))
        assertTrue(chatLinkText.hasWidthAffectingAnnotations(includeInteractive = true))

        val footnoteText = buildAnnotatedString {
            append("Note[1]")
            addStringAnnotation(MarkdownFootnoteAnnotation, "1", 4, length)
        }
        assertFalse(footnoteText.hasWidthAffectingAnnotations(includeInteractive = false))
        assertTrue(footnoteText.hasWidthAffectingAnnotations(includeInteractive = true))

        val colorPlain = AnnotatedString("#FF5500")
        val colorAnnotated = buildAnnotatedString {
            append("#FF5500")
            addStringAnnotation(ConversationColorAnnotation, "#FF5500", 0, length)
        }
        assertTrue(colorAnnotated.hasWidthAffectingAnnotations(includeInteractive = false))
        assertTrue(colorAnnotated.hasWidthAffectingAnnotations(includeInteractive = true))

        lateinit var measurer: TextMeasurer
        lateinit var body: TextStyle
        lateinit var density: Density
        compose.setContent {
            OkouTheme {
                measurer = rememberTextMeasurer()
                body = MaterialTheme.typography.bodyLarge
                density = LocalDensity.current
            }
        }
        compose.waitForIdle()

        val constraints = Constraints(maxWidth = 1000)
        val actions = ConversationLinkActions({ _, _ -> }, null, {})
        val directLayout =
            measurer.measure(
                inlineCodeAndSource,
                body,
                softWrap = false,
                constraints = constraints,
                density = density,
            )
        val measuredInlineCode =
            measurer.conversationTextWidth(inlineCodeAndSource, body, constraints, density, actions)
        assertEquals(directLayout.size.width, measuredInlineCode)

        val plainColorWidth =
            measurer.conversationTextWidth(colorPlain, body, constraints, density, actions = null)
        val swatchColorWidth =
            measurer.conversationTextWidth(colorAnnotated, body, constraints, density, null)
        assertTrue(
            "Expected color swatch to add width ($swatchColorWidth vs $plainColorWidth)",
            swatchColorWidth > plainColorWidth,
        )

        val readOnlyChatWidth =
            measurer.conversationTextWidth(chatLinkText, body, constraints, density, actions = null)
        val interactiveChatWidth =
            measurer.conversationTextWidth(chatLinkText, body, constraints, density, actions)
        assertTrue(
            "Expected chat link icon to add width ($interactiveChatWidth vs $readOnlyChatWidth)",
            interactiveChatWidth > readOnlyChatWidth,
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun tableWidthCacheReusesMeasuredWidthsAndInvalidatesOnInputOrClear() {
        val baseSource =
            """
            | 模块 | 详细说明 | 备注 |
            | --- | --- | --- |
            | 表格 | 这是一段足够长用来触发宽度计算的中文说明文字 | 额外内容 |
            """
                .trimIndent()
        val updatedSource = "$baseSource\n| 缓存 | 新增的一行更长说明文字用于验证内容变化触发重新计算 | 更新 |"
        val cache = MarkdownTableWidthCache()
        val mounted = mutableStateOf(true)
        val blocks = mutableStateOf(markdownBlocks(baseSource))
        val width = mutableStateOf(320.dp)
        val fontScale = mutableFloatStateOf(1f)
        val layoutDirection = mutableStateOf(LayoutDirection.Ltr)
        val interactiveLinks = mutableStateOf(false)
        val showCards = mutableStateOf(false)

        compose.setContent {
            val baseDensity = LocalDensity.current
            val scaledDensity = Density(baseDensity.density, fontScale = fontScale.floatValue)
            CompositionLocalProvider(
                LocalDensity provides scaledDensity,
                LocalLayoutDirection provides layoutDirection.value,
            ) {
                OkouTheme {
                    val measurer = rememberTextMeasurer()
                    CompositionLocalProvider(
                        LocalMarkdownTableWidthCache provides cache,
                        LocalMarkdownTextMeasurer provides measurer,
                    ) {
                        if (mounted.value) {
                            Box(Modifier.width(width.value)) {
                                MarkdownBlocks(
                                    blocks.value,
                                    MaterialTheme.typography.bodyLarge,
                                    "cached-table",
                                    embeds =
                                        if (showCards.value) {
                                            MarkdownEmbedSlots(renderCard = { _, _ -> })
                                        } else {
                                            MarkdownEmbedSlots()
                                        },
                                    links =
                                        if (interactiveLinks.value) {
                                            ConversationLinkActions({ _, _ -> }, null, {})
                                        } else {
                                            null
                                        },
                                )
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        assertEquals(1, cache.size())
        val firstBounds = compose.onNodeWithTag("conversation_table").getUnclippedBoundsInRoot()

        // Unmount, re-parse into a fresh MarkdownBlock.Table instance, and remount: hits cache.
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()
        compose.runOnIdle {
            blocks.value = markdownBlocks(baseSource)
            mounted.value = true
        }
        compose.waitForIdle()
        assertEquals(1, cache.size())
        val remountBounds = compose.onNodeWithTag("conversation_table").getUnclippedBoundsInRoot()
        assertEquals(
            (firstBounds.right - firstBounds.left).value,
            (remountBounds.right - remountBounds.left).value,
            0.5f,
        )

        compose.runOnIdle { width.value = 400.dp }
        compose.waitForIdle()
        assertEquals(2, cache.size())

        compose.runOnIdle { fontScale.floatValue = 2f }
        compose.waitForIdle()
        assertEquals(3, cache.size())

        compose.runOnIdle { layoutDirection.value = LayoutDirection.Rtl }
        compose.waitForIdle()
        assertEquals(4, cache.size())

        compose.runOnIdle { interactiveLinks.value = true }
        compose.waitForIdle()
        assertEquals(5, cache.size())

        compose.runOnIdle { showCards.value = true }
        compose.waitForIdle()
        assertEquals(6, cache.size())

        compose.runOnIdle { blocks.value = markdownBlocks(updatedSource) }
        compose.waitForIdle()
        assertEquals(7, cache.size())

        cache.clear()
        assertEquals(0, cache.size())

        val bounded = MarkdownTableWidthCache(maxEntries = 2)
        val rows = parseTableRows(baseSource)
        val k1 = cacheKey(rows, availablePx = 320)
        val k2 = cacheKey(rows, availablePx = 400)
        val k3 = cacheKey(rows, availablePx = 760)
        bounded.put(k1, listOf(80.dp, 120.dp, 120.dp))
        bounded.put(k2, listOf(100.dp, 150.dp, 150.dp))
        assertEquals(2, bounded.size())
        assertNotNull(bounded.get(k1))
        bounded.put(k3, listOf(120.dp, 320.dp, 320.dp))
        assertEquals(2, bounded.size())
        assertNotNull(bounded.get(k1))
        assertNull(bounded.get(k2))
        assertNotNull(bounded.get(k3))
        bounded.clear()
        assertEquals(0, bounded.size())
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
            val table = compose.onNodeWithTag("conversation_table").getUnclippedBoundsInRoot()
            val code = compose.onNodeWithTag("conversation_code_card").getUnclippedBoundsInRoot()
            val heading = compose.onNodeWithText("Heading").getUnclippedBoundsInRoot()
            val paragraph = compose.onNodeWithText("Lead paragraph").getUnclippedBoundsInRoot()
            val marker = compose.onNodeWithText("•").getUnclippedBoundsInRoot()
            val bullet = compose.onNodeWithText("Bullet item").getUnclippedBoundsInRoot()
            val quote =
                compose.onNodeWithTag("conversation_markdown_quote").getUnclippedBoundsInRoot()
            val quotedText = compose.onNodeWithText("Quoted line").getUnclippedBoundsInRoot()
            val divider =
                compose.onNodeWithTag("conversation_markdown_divider").getUnclippedBoundsInRoot()
            val math =
                compose.onNodeWithTag("conversation_math_fallback").getUnclippedBoundsInRoot()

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
        val mediaInsert =
            MarkdownInsert.Image(12, 17, 0, "https://example.com/a.png", "Photo", null)
        val splitMediaContent =
            MarkdownContent(
                AnnotatedString("Before mediaPhotoAfter media"),
                images = listOf(mediaInsert),
            )
        val quotedCardContent =
            MarkdownContent(
                buildAnnotatedString {
                    append("Quoted.pdf")
                    addStringAnnotation("artifact", "https://example.com/quoted", 0, length)
                },
            )
        val fallbackActionContent =
            MarkdownContent(
                AnnotatedString("Unavailable mail link"),
                actions = listOf(MarkdownInsert.Action(0, 21, "fallback")),
            )
        val continuationInsert =
            MarkdownInsert.Image(0, 6, 1, "https://example.com/b.png", "Photo2", null)
        val continuationBlock =
            MarkdownBlock.Paragraph(
                MarkdownContent(
                    AnnotatedString("Photo2Continuation caption"),
                    images = listOf(continuationInsert),
                ),
                heading = 0,
            )
        val continuationSpan =
            MarkdownMediaSpan(continuationInsert, continuationInsert.end, emptyList())
        val blocks =
            listOf(
                MarkdownBlock.Paragraph(splitCardContent, heading = 0),
                MarkdownBlock.Paragraph(splitMediaContent, heading = 0),
                MarkdownBlock.Quote(
                    listOf(MarkdownBlock.Paragraph(quotedCardContent, heading = 0)),
                ),
                MarkdownBlock.Paragraph(fallbackActionContent, heading = 0),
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

        val highlights =
            MarkdownHighlightSlots(
                applyModifier = { base, path, _ ->
                    if (path == "4") base.testTag("continuation_highlight") else base
                },
            )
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
            val beforeCard = compose.onNodeWithText("Before card").getUnclippedBoundsInRoot()
            val card = compose.onNodeWithTag("embed_card_Report.pdf").getUnclippedBoundsInRoot()
            val afterCard = compose.onNodeWithText("After card").getUnclippedBoundsInRoot()
            val beforeMedia = compose.onNodeWithText("Before media").getUnclippedBoundsInRoot()
            val gallery = compose.onNodeWithTag("embed_media").getUnclippedBoundsInRoot()
            val afterMedia = compose.onNodeWithText("After media").getUnclippedBoundsInRoot()
            val quotedCard =
                compose.onNodeWithTag("embed_card_Quoted.pdf").getUnclippedBoundsInRoot()
            val fallbackText =
                compose.onNodeWithText("Unavailable mail link").getUnclippedBoundsInRoot()
            val continuationHighlight =
                compose.onNodeWithTag("continuation_highlight").getUnclippedBoundsInRoot()
            val continuationText =
                compose.onNodeWithText("Continuation caption").getUnclippedBoundsInRoot()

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

    private fun parseTableRows(markdown: String): List<List<MarkdownCell>> =
        (markdownBlocks(markdown).single() as MarkdownBlock.Table).rows

    private fun List<Dp>.totalDp(): Dp = fold(0.dp, Dp::plus)

    private fun cacheKey(rows: List<List<MarkdownCell>>, availablePx: Int) =
        MarkdownTableWidthKey(
            rows = rows,
            availablePx = availablePx,
            density = 2f,
            fontScale = 1f,
            layoutDirection = LayoutDirection.Ltr,
            body = TextStyle(fontSize = 17.sp),
            showCards = false,
            hasInteractiveLinks = false,
        )
}
