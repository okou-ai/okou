package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.instructions.styleInstructionsMarkdown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ConversationMarkdownSyntaxTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun doubleTildeStrikethroughRendersLineThroughWhileSingleTildeStaysLiteral() {
        val source =
            "Keep ~~old price~~ and **~~bold strike~~** and ~~*italic strike*~~.\n\n" +
                "Range ~100 to ~200 stays plain with ~~~.\n\n" +
                "| Plan | Price |\n| --- | --- |\n| Pro | ~~$20~~ $15 |"

        renderMarkdown(source, "strike-basic")

        val firstText = compose.onNodeWithText("Keep old price", substring = true).annotatedText()
        assertSpan(firstText, "old price") { it.textDecoration.hasStrike() }
        assertSpan(firstText, "bold strike") { it.textDecoration.hasStrike() }
        assertSpan(firstText, "bold strike") { it.fontWeight == FontWeight.Bold }
        assertSpan(firstText, "italic strike") { it.textDecoration.hasStrike() }
        assertSpan(firstText, "italic strike") { it.fontStyle == FontStyle.Italic }

        val literalText =
            compose.onNodeWithText("Range ~100 to ~200", substring = true).annotatedText()
        assertEquals("Range ~100 to ~200 stays plain with ~~~.", literalText.text)
        assertTrue(literalText.spanStyles.none { it.item.textDecoration.hasStrike() })

        val cellText = compose.onNodeWithText("$20 $15").annotatedText()
        assertSpan(cellText, "$20") { it.textDecoration.hasStrike() }
    }

    @Test
    fun strikethroughLinksCombineUnderlineAndLineThroughAndPreserveSingleTildeUrls() {
        val opened = mutableListOf<ConversationLink>()
        val source =
            "~~[Old docs](https://example.com/old)~~ and [keep ~~old~~ text](https://example.com/part).\n\n" +
                "~~https://example.com/bare~~ and ~~https://example.com/~user~~ and https://example.com/~kept.\n\n" +
                "Literal ~https://example.com/single~ stays plain."

        renderMarkdown(source, "strike-links", links = recordingLinks(opened))

        val firstParagraph =
            compose.onNodeWithText("Old docs and keep old text.", substring = true).annotatedText()
        assertLinkDecoration(firstParagraph, "Old docs", underline = true, lineThrough = true)
        assertLinkDecoration(firstParagraph, "keep old text", underline = true, lineThrough = false)
        assertSpan(firstParagraph, "old") {
            it.textDecoration.hasUnderline() && it.textDecoration.hasStrike()
        }

        val secondParagraph =
            compose.onNodeWithText("https://example.com/bare", substring = true).annotatedText()
        assertEquals(
            "https://example.com/bare and https://example.com/~user and https://example.com/~kept.",
            secondParagraph.text,
        )
        assertEquals(3, secondParagraph.getLinkAnnotations(0, secondParagraph.length).size)
        assertLinkDecoration(
            secondParagraph,
            "https://example.com/bare",
            underline = true,
            lineThrough = true,
        )
        assertLinkDecoration(
            secondParagraph,
            "https://example.com/~user",
            underline = true,
            lineThrough = true,
        )

        val singleTildeParagraph =
            compose
                .onNodeWithText("Literal ~https://example.com/single~ stays plain.")
                .annotatedText()
        assertTrue(
            singleTildeParagraph.getLinkAnnotations(0, singleTildeParagraph.length).isEmpty(),
        )
    }

    @Test
    fun streamingClosedStrikethroughBareUrlPromotesImmediatelyWhileOpenTailWaits() {
        val source = "~~https://example.com/done~~\n\n~~https://example.com/pending"
        renderMarkdown(
            source,
            "strike-stream",
            links = recordingLinks(),
            requireUrlTerminator = true,
        )

        val closed = compose.onNodeWithText("https://example.com/done").annotatedText()
        assertEquals(1, closed.getLinkAnnotations(0, closed.length).size)

        val pending = compose.onNodeWithText("~~https://example.com/pending").annotatedText()
        assertTrue(pending.getLinkAnnotations(0, pending.length).isEmpty())
    }

    @Test
    fun taskListItemsRenderReadOnlyIconsWithTalkBackAndOrderedNumbering() {
        val source =
            "- [x] Ship strikethrough\n" +
                "- [X] **Verify** formatted first child\n" +
                "- [ ] Write follow-up\n" +
                "  - [x] Nested done\n\n" +
                "1. [x] First ordered task\n" +
                "2. [ ] Second ordered task"

        renderMarkdown(source, "tasks-ui")

        for (label in
            listOf(
                "Ship strikethrough",
                "Verify formatted first child",
                "Write follow-up",
                "Nested done",
                "1.",
                "2.",
                "First ordered task",
                "Second ordered task",
            )) {
            compose.onNodeWithText(label).assertIsDisplayed()
        }
        // Unordered task items replace the bullet with the checkbox icon.
        compose.onAllNodes(hasText("•")).assertCountEquals(0)

        val completedNodes = compose.onAllNodes(hasContentDescription("Completed"))
        completedNodes.assertCountEquals(4)
        completedNodes[0].assertHasNoClickAction()
        val incompleteNodes = compose.onAllNodes(hasContentDescription("Not completed"))
        incompleteNodes.assertCountEquals(2)
        incompleteNodes[0].assertHasNoClickAction()
    }

    @Test
    fun taskListItemsPreserveCopyOutputFullCodeLookupAndSearchTargets() {
        val source =
            "- [x] Run checks\n\n" +
                "  ```kotlin\n" +
                "  println(\"ok\")\n" +
                "  ```\n" +
                "- [ ] Update docs\n\n" +
                "1. [x] Ordered step"

        val copied = conversationMarkdownForCopy(source, imageLabel = "Image")
        assertTrue(copied.contains("[x] Run checks"))
        assertTrue(copied.contains("[ ] Update docs"))
        assertTrue(copied.contains("1. [x] Ordered step"))

        val code = conversationMarkdownCode(source, "0/0/1")
        assertNotNull(code)
        assertEquals("kotlin", code?.language)
        assertEquals("println(\"ok\")", code?.text?.trim())

        val message = syntaxReply(source)
        assertEquals("0/0/0", searchTarget(message, source, "checks").markdownBlockPath)
        assertEquals("0/0/1", searchTarget(message, source, "println").markdownBlockPath)
    }

    @Test
    fun cjkEmphasisAndStrikethroughFlankingMatchWebParityAcrossScripts() {
        val cases =
            listOf(
                Triple("前**「初稿」**后", "前「初稿」后", "「初稿」"),
                Triple("前**「初稿**后", "前「初稿后", "「初稿"),
                Triple("甲**终稿」**乙", "甲终稿」乙", "终稿」"),
                Triple("甲**「一**和**二」**乙", "甲「一和二」乙", "「一"),
                Triple("foo**“中文”**bar", "foo“中文”bar", "“中文”"),
                Triple("日本語**（確認）**完了", "日本語（確認）完了", "（確認）"),
                Triple("한국어**「완료」**끝", "한국어「완료」끝", "「완료」"),
            )
        val source =
            (cases.map { it.first } +
                    listOf(
                        "开*(复核)*关",
                        "前***「紧急」***后",
                        "前**（外层 *内层*）**乙",
                        "前~~「旧价」~~后",
                    ))
                .joinToString("\n\n")

        renderMarkdown(source, "cjk-positive")

        for ((_, expectedText, expectedBold) in cases) {
            val rendered = compose.onNodeWithText(expectedText).annotatedText()
            assertEquals(expectedText, rendered.text)
            assertSpan(rendered, expectedBold) { it.fontWeight == FontWeight.Bold }
        }
        assertSpan(compose.onNodeWithText("甲「一和二」乙").annotatedText(), "二」") {
            it.fontWeight == FontWeight.Bold
        }
        assertSpan(compose.onNodeWithText("开(复核)关").annotatedText(), "(复核)") {
            it.fontStyle == FontStyle.Italic
        }
        val boldItalic = compose.onNodeWithText("前「紧急」后").annotatedText()
        assertSpan(boldItalic, "「紧急」") { it.fontWeight == FontWeight.Bold }
        assertSpan(boldItalic, "「紧急」") { it.fontStyle == FontStyle.Italic }

        val nested = compose.onNodeWithText("前（外层 内层）乙").annotatedText()
        assertSpan(nested, "（外层 内层）") { it.fontWeight == FontWeight.Bold }
        assertSpan(nested, "内层") { it.fontStyle == FontStyle.Italic }

        assertSpan(compose.onNodeWithText("前「旧价」后").annotatedText(), "「旧价」") {
            it.textDecoration.hasStrike()
        }
    }

    @Test
    fun cjkNegativeCasesPreserveCodeEscapesUrlsAndStreamingPartials() {
        val opened = mutableListOf<ConversationLink>()
        val source =
            "甲**（通知）**乙\n\n" +
                "内联 `**样例**` 及 \\*字面\\* 与 file*.csv 和 a*(b)*c\n\n" +
                "[链接](https://example.org/a*b) 和 https://example.org/c*d\n\n" +
                "**https://example.org/bold-url**（见下）\n\n" +
                "前**「见 https://example.org/in-cjk**」后\n\n" +
                "开始**（预算草稿）*\n\n" +
                "开始**（预算草稿）*）**后文"

        renderMarkdown(source, "cjk-negative", links = recordingLinks(opened))

        val mixed = compose.onNodeWithText("内联 **样例** 及 *字面* 与 file*.csv 和 a*(b)*c").annotatedText()
        assertSpan(mixed, "**样例**") { it.fontFamily == FontFamily.Monospace }
        assertTrue(mixed.spanStyles.none { it.item.fontWeight == FontWeight.Bold })
        assertTrue(mixed.spanStyles.none { it.item.fontStyle == FontStyle.Italic })

        val urls = compose.onNodeWithText("链接 和 https://example.org/c*d").annotatedText()
        assertEquals(2, urls.getLinkAnnotations(0, urls.length).size)

        val boldUrl = compose.onNodeWithText("https://example.org/bold-url（见下）").annotatedText()
        assertEquals(1, boldUrl.getLinkAnnotations(0, boldUrl.length).size)
        assertSpan(boldUrl, "https://example.org/bold-url") { it.fontWeight == FontWeight.Bold }

        val cjkBareUrl = compose.onNodeWithText("前「见 https://example.org/in-cjk」后").annotatedText()
        assertEquals(1, cjkBareUrl.getLinkAnnotations(0, cjkBareUrl.length).size)
        assertSpan(cjkBareUrl, "「见 ") { it.fontWeight == FontWeight.Bold }
        assertSpan(cjkBareUrl, "https://example.org/in-cjk") { it.fontWeight == FontWeight.Bold }

        val partial = compose.onNodeWithText("开始**（预算草稿）*").annotatedText()
        assertTrue(partial.spanStyles.none { it.item.fontWeight == FontWeight.Bold })
        assertTrue(partial.spanStyles.none { it.item.fontStyle == FontStyle.Italic })

        assertSpan(compose.onNodeWithText("开始（预算草稿）*）后文").annotatedText(), "（预算草稿）*）") {
            it.fontWeight == FontWeight.Bold
        }
    }

    @Test
    fun htmlPreviewWaitsForItsClosingFenceAndRespectsTheWorkspaceSwitch() {
        val opening = "```html-preview\n<p>Sales</p>"
        val complete = "$opening\n```\n\nMore details"
        val text = mutableStateOf(opening)
        val enabled = mutableStateOf(true)
        val streaming = mutableStateOf(true)
        val viewport = ConversationHtmlViewport(LazyListState()) { CompletableDeferred(true) }
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalHtmlViewport provides viewport) {
                    Box(Modifier.layoutBounds(viewport.bounds)) {
                        HistoryMarkdown(
                            source = text.value,
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "reply",
                            artifactTurnKey = "reply",
                            requireUrlTerminator = streaming.value,
                            actionContext =
                                ConversationActionContext(
                                    "thread",
                                    htmlPreviewEnabled = enabled.value,
                                ),
                            code = dummyCodeBody("reply"),
                        )
                    }
                }
            }
        }
        val preview = "conversation_html_preview"
        val placeholder = "conversation_html_placeholder"
        val code = "conversation_code_card"
        compose.onNodeWithTag(placeholder).assertIsDisplayed()
        compose.onNodeWithTag(preview).assertDoesNotExist()
        compose.onNodeWithTag(code).assertDoesNotExist()
        compose.runOnIdle { text.value = complete }
        compose.waitUntilExactlyOneExists(hasTestTag(preview), 5_000)
        compose.onNodeWithText("More details").assertIsDisplayed()
        compose.runOnIdle { enabled.value = false }
        compose.waitUntilExactlyOneExists(hasTestTag(code), 5_000)
        compose.onNodeWithTag(preview).assertDoesNotExist()
        compose.runOnIdle {
            enabled.value = true
            text.value = opening
        }
        compose.waitUntilExactlyOneExists(hasTestTag(placeholder), 5_000)
        compose.runOnIdle { streaming.value = false }
        compose.waitUntilExactlyOneExists(hasTestTag(code), 5_000)
        compose.onNodeWithTag(placeholder).assertDoesNotExist()
        compose.runOnIdle { text.value = complete.replace("html-preview", "html") }
        compose.waitUntilExactlyOneExists(hasText("More details"), 5_000)
        compose.onNodeWithTag(code).assertIsDisplayed()
        compose.onNodeWithTag(preview).assertDoesNotExist()
    }

    @Test
    fun cjkEmphasisWorksWithFencedCodeBlocksAndCleanCopy() {
        val source = "前**「说明」**后\n\n```kotlin\nval x = 1 * 2\n```"
        renderMarkdown(source, "cjk-code", code = dummyCodeBody("cjk-code"))

        assertSpan(compose.onNodeWithText("前「说明」后").annotatedText(), "「说明」") {
            it.fontWeight == FontWeight.Bold
        }
        compose.onNodeWithTag("conversation_code_card").assertIsDisplayed()

        val copied = conversationMarkdownForCopy(source, imageLabel = "Image")
        assertTrue(copied.startsWith("前「说明」后"))
        assertTrue(copied.contains("val x = 1 * 2"))
    }

    @Test
    fun structuredBlockQuoteRendersNestedBlocksWithoutLiteralPipeCharacter() {
        val source =
            "> ## Quoted heading\n>\n" +
                "> First paragraph wrapping across a narrow phone width to verify full border height.\n>\n" +
                "> - [x] Quoted task\n>\n" +
                "> | Col | Val |\n> | --- | --- |\n> | A | 1 |\n>\n" +
                "> > Nested quote paragraph"

        renderMarkdown(source, "quote-nested") { Box(Modifier.width(240.dp)) { it() } }

        compose.onAllNodes(hasTestTag("conversation_markdown_quote")).assertCountEquals(2)
        compose.onAllNodes(hasText("│", substring = true)).assertCountEquals(0)
        compose.onNodeWithText("Quoted heading").assertIsDisplayed()
        compose.onNodeWithText("First paragraph wrapping", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Quoted task").assertIsDisplayed()
        compose.onNodeWithText("Nested quote paragraph").assertIsDisplayed()

        val copied = conversationMarkdownForCopy(source, imageLabel = "Image")
        assertTrue(copied.contains("│ "))
        assertTrue(copied.contains("[x] Quoted task"))
    }

    @Test
    fun structuredBlockQuoteSupportsRtlFindHighlightAndWorkspaceSearchTarget() {
        val source =
            "> First quoted paragraph.\n>\n" +
                "> Second target paragraph.\n>\n" +
                "> | Key | Value |\n> | --- | --- |\n> | Row | CellHit |\n>\n" +
                "> ![Release chart](https://example.com/chart.png)"
        val message = syntaxReply(source)
        assertEquals("0/1", searchTarget(message, source, "target").markdownBlockPath)
        assertEquals("0/2/1/1", searchTarget(message, source, "CellHit").markdownBlockPath)
        val chartTarget = searchTarget(message, source, "Release", inlineImages = true)
        assertEquals("0/3", chartTarget.markdownBlockPath)
        assertEquals("0/3/0", chartTarget.markdownImage)
        val quoteFallback = message.workspaceSearchTarget(0..source.lastIndex, inlineImages = true)
        assertEquals("0", quoteFallback.markdownBlockPath)
        assertEquals(null, quoteFallback.markdownImage)

        renderMarkdown(
            source = "> - [x] RTL highlighted quote",
            id = "quote-rtl",
            dark = true,
            highlight =
                ConversationFindHighlight(
                    target =
                        ConversationFindTarget(
                            id = "quote-rtl",
                            markdownBlockPath = "0",
                            initiallyHighlighted = true,
                        ),
                    reveal = null,
                ),
        ) { content ->
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalDensity provides Density(baseDensity.density, fontScale = 2f),
            ) {
                Box(Modifier.width(320.dp)) { content() }
            }
        }

        compose.onNodeWithTag("conversation_find_hit").assertIsDisplayed()
        compose
            .onNodeWithTag("conversation_markdown_quote", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText("RTL highlighted quote", useUnmergedTree = true).assertIsDisplayed()
        compose
            .onNode(hasContentDescription("Completed"), useUnmergedTree = true)
            .assertIsDisplayed()
    }

    @Test
    fun thematicBreakRendersMaterialHorizontalDividerAndReadableCopy() {
        val source = "Above\n\n---\n\nMiddle\n\n***\n\nBelow"
        renderMarkdown(source, "dividers")

        compose.onAllNodes(hasTestTag("conversation_markdown_divider")).assertCountEquals(2)
        compose.onAllNodes(hasText("────────", substring = true)).assertCountEquals(0)
        for (label in listOf("Above", "Middle", "Below")) {
            compose.onNodeWithText(label).assertIsDisplayed()
        }

        val copied = conversationMarkdownForCopy(source, imageLabel = "Image")
        assertTrue(copied.contains("────────"))
        val passages =
            conversationMarkdownFindPassages(
                source,
                artifactCards = false,
                imageNames = emptyMap(),
            )
        assertTrue(passages.none { it.text.contains("────────") })
    }

    @Test
    fun instructionsMarkdownStylesStrikethroughTaskMarkersAndCjkWithExactOffsets() {
        val source =
            "- [x] ~~Old rule~~ and ~~[link](https://example.com)~~ and [keep ~~old~~ text](https://example.com/part)\n" +
                "- [ ] Keep ~100 to ~200 literal\n" +
                "不要**「跳过」**检查"
        val styled = styleInstructionsMarkdown(source)
        assertEquals(source, styled.text)

        assertExactSpan(styled, "[x] ") { it.fontFamily == FontFamily.Monospace }
        assertExactSpan(styled, "~~Old rule~~") { it.textDecoration.hasStrike() }
        assertExactSpan(styled, "[link](https://example.com)") {
            it.textDecoration.hasUnderline() && it.textDecoration.hasStrike()
        }
        assertExactSpan(styled, "~~old~~") {
            it.textDecoration.hasUnderline() && it.textDecoration.hasStrike()
        }
        assertExactSpan(styled, "**「跳过」**") { it.fontWeight == FontWeight.Bold }
        val tildeStart = source.indexOf("~100")
        assertTrue(
            styled.spanStyles.none {
                it.start <= tildeStart && it.end > tildeStart && it.item.textDecoration.hasStrike()
            },
        )
    }

    @Test
    fun struckThroughLinkClickStillInvokesLinkHandler() {
        val opened = mutableListOf<ConversationLink>()
        renderMarkdown(
            "~~https://example.com/clickable~~",
            "strike-click",
            links = recordingLinks(opened),
        )

        compose.onNodeWithText("https://example.com/clickable").performFirstLinkClick()
        assertEquals(1, opened.size)
    }

    @Test
    fun cjkDelimiterProcessorCapsDeepNestingAndStaysLinearOnInterleavedDelimiters() {
        val deepNested = "中 " + "*a ".repeat(250) + "a*".repeat(250) + " **「后续」**"
        val deepRun = "中 " + "*".repeat(250) + "a" + "*".repeat(250)
        val interleaved = "中 " + "* ".repeat(500) + "a~~ * ".repeat(500)

        val deepDoc = parseHistoryMarkdownDocument(deepNested)
        assertEquals(100, maxInlineDepth(deepDoc))
        assertTrue(hasStrongEmphasis(deepDoc))

        for (source in listOf(deepNested, deepRun, interleaved)) {
            val doc = parseHistoryMarkdownDocument(source)
            assertTrue(maxInlineDepth(doc) <= 100)
            assertTrue(conversationMarkdownForCopy(source, imageLabel = "Image").isNotEmpty())
            assertEquals(source, styleInstructionsMarkdown(source).text)
            assertTrue(workspaceSearchMarkdownExcerpt(source, emptyList()).text.isNotEmpty())
        }
    }

    private fun renderMarkdown(
        source: String,
        id: String,
        dark: Boolean = false,
        links: ConversationLinkActions? = null,
        requireUrlTerminator: Boolean = false,
        code: ConversationCodeBody? = null,
        highlight: ConversationFindHighlight? = null,
        wrapper: @Composable (@Composable () -> Unit) -> Unit = { it() },
    ) {
        compose.setContent {
            OkouTheme(dark = dark) {
                wrapper {
                    HistoryMarkdown(
                        source = source,
                        style = MaterialTheme.typography.bodyLarge,
                        artifacts = null,
                        messageId = id,
                        artifactTurnKey = id,
                        highlight = highlight,
                        links = links,
                        code = code,
                        requireUrlTerminator = requireUrlTerminator,
                    )
                }
            }
        }
    }

    private fun recordingLinks(opened: MutableList<ConversationLink> = mutableListOf()) =
        ConversationLinkActions(
            open = { link, _ -> opened += link },
            restoreKey = null,
            restored = {},
        )

    private fun dummyCodeBody(id: String) =
        ConversationCodeBody(
            ConversationCodeActions(
                open = { _, _ -> },
                returning = null,
                restored = {},
                feedback = {},
            ),
            id,
            0,
            {},
        )

    private fun searchTarget(
        message: HistoryMessage,
        source: String,
        token: String,
        inlineImages: Boolean = false,
    ): ConversationFindTarget {
        val start = source.indexOf(token)
        return message.workspaceSearchTarget(start until start + token.length, inlineImages)
    }

    private fun TextDecoration?.hasStrike() = this?.contains(TextDecoration.LineThrough) == true

    private fun TextDecoration?.hasUnderline() = this?.contains(TextDecoration.Underline) == true

    private fun assertLinkDecoration(
        text: AnnotatedString,
        substring: String,
        underline: Boolean,
        lineThrough: Boolean,
    ) {
        val start = text.text.indexOf(substring)
        val dec =
            text
                .getLinkAnnotations(start, start + substring.length)
                .single()
                .item
                .styles
                ?.style
                ?.textDecoration
        assertEquals(underline, dec.hasUnderline())
        assertEquals(lineThrough, dec.hasStrike())
    }

    private fun assertExactSpan(
        styled: AnnotatedString,
        substring: String,
        predicate: (SpanStyle) -> Boolean,
    ) {
        val start = styled.text.indexOf(substring)
        assertTrue(
            styled.spanStyles.any {
                it.start == start && it.end == start + substring.length && predicate(it.item)
            },
        )
    }

    private fun maxInlineDepth(node: org.commonmark.node.Node, depth: Int = 0): Int {
        val nextDepth =
            when {
                node is org.commonmark.node.Block -> 0
                node.firstChild != null -> depth + 1
                else -> depth
            }
        var max = nextDepth
        var child = node.firstChild
        while (child != null) {
            max = maxOf(max, maxInlineDepth(child, nextDepth))
            child = child.next
        }
        return max
    }

    private fun hasStrongEmphasis(node: org.commonmark.node.Node): Boolean {
        if (node is org.commonmark.node.StrongEmphasis) return true
        var child = node.firstChild
        while (child != null) {
            if (hasStrongEmphasis(child)) return true
            child = child.next
        }
        return false
    }

    private fun SemanticsNodeInteraction.annotatedText(): AnnotatedString =
        fetchSemanticsNode().config[SemanticsProperties.Text].single()

    private fun assertSpan(
        text: AnnotatedString,
        substring: String,
        predicate: (SpanStyle) -> Boolean,
    ) {
        val start = text.text.indexOf(substring)
        assertTrue("Expected '$substring' in '${text.text}'", start >= 0)
        val end = start + substring.length
        assertTrue(
            "Expected matching SpanStyle covering '$substring' ($start..$end) in ${text.spanStyles}",
            text.spanStyles.any { it.start <= start && it.end >= end && predicate(it.item) },
        )
    }
}

private fun syntaxReply(text: String) =
    HistoryMessage(
        id = "syntax-reply",
        runId = null,
        role = HistoryRole.Assistant,
        blocks = listOf(HistoryBlock(HistoryBlockKind.Text, text)),
    )
