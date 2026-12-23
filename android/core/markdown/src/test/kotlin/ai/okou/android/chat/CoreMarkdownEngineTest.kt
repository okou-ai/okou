package ai.okou.android.chat

import ai.okou.android.instructions.styleInstructionsMarkdown
import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontWeight
import io.ratex.DisplayItem
import io.ratex.DisplayList
import io.ratex.RaTeXColor
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreMarkdownEngineTest {
    private val chatId = "12345678-1234-4123-8123-123456789abc"

    @Test
    fun conversationLinkClassifiesPlatformChatWebMailAndExclusions() {
        assertEquals(
            ConversationLink.Chat(chatId, MessageLinkAnchor("evt-1", isRun = false)),
            conversationLink("/chats/$chatId#event-evt-1"),
        )
        assertEquals(
            ConversationLink.Chat(chatId, MessageLinkAnchor("run-9", isRun = true)),
            conversationLink("https://app.okou.ai/chats/$chatId/#run-run-9"),
        )
        assertEquals(
            ConversationLink.Mail("mailto:team@okou.ai"),
            conversationLink("mailto:team@okou.ai"),
        )
        assertNull(conversationLink("/computer-use/authorize/req-1"))
        assertNull(conversationLink("https://app.okou.ai/computer-use/shell/authorize/req-2"))

        val approvalUrl = "https://app.okou.ai/chats/$chatId?remoteDeviceApproval=req-1"
        assertEquals(
            ConversationLink.Web(approvalUrl.toHttpUrl()),
            conversationLink(approvalUrl),
        )
        val gmailAttachmentUrl = "https://app.okou.ai/chats/$chatId#gmail-attachment"
        assertEquals(
            ConversationLink.Web(gmailAttachmentUrl.toHttpUrl()),
            conversationLink(gmailAttachmentUrl),
        )
        assertEquals(
            ConversationLink.Chat(chatId, anchor = null),
            conversationLink(
                "https://staging.example.com/chats/$chatId",
                webOrigin = "https://staging.example.com",
            ),
        )
        assertEquals(
            ConversationLink.Web("https://staging.example.com/chats/$chatId".toHttpUrl()),
            conversationLink("https://staging.example.com/chats/$chatId"),
        )
    }

    @Test
    fun markdownBlocksParsesGenericDocumentWithoutBusinessCardHooks() {
        val source =
            """
            # Release Notes

            - [x] Done task
            - [ ] Pending {{owner}}

            | Name | Link |
            | --- | --- |
            | Site | https://example.com |

            ---

            ```html-preview
            <p>Hello</p>
            ```
            """
                .trimIndent()

        val blocks =
            markdownBlocks(
                source = source,
                interactiveLinks = true,
                showCode = true,
                htmlPreview = true,
                templateVariables = true,
            )

        assertEquals(5, blocks.size)
        val heading = blocks[0] as MarkdownBlock.Paragraph
        assertEquals(1, heading.heading)
        assertEquals("Release Notes", heading.text.text)

        val list = blocks[1] as MarkdownBlock.ListItems
        assertEquals(listOf(true, false), list.items.map { it.taskChecked })
        val pendingParagraph = list.items[1].blocks.single() as MarkdownBlock.Paragraph
        val vars =
            pendingParagraph.text.getStringAnnotations(
                ConversationTemplateVariableAnnotation,
                0,
                pendingParagraph.text.length,
            )
        assertEquals(listOf("owner"), vars.map { it.item })

        val table = blocks[2] as MarkdownBlock.Table
        assertEquals(2, table.rows.size)
        assertEquals("https://example.com", table.rows[1][1].content.text.text)

        assertEquals(MarkdownBlock.Divider, blocks[3])
        val preview = blocks[4] as MarkdownBlock.Code
        assertTrue(preview.htmlPreview)
        assertTrue(blocks.hasHtmlPreview())
        assertEquals(preview, blocks.codeAt("4"))
    }

    @Test
    fun markdownBlocksAppliesParseHooksForArtifactsActionsAndInlineImages() {
        val hooks =
            MarkdownParseHooks(
                parseArtifact = { url ->
                    if (url.startsWith("/artifacts/")) {
                        MarkdownArtifactMatch(
                            identityKey = url,
                            defaultTitle = "report.pdf",
                            previewLink = url,
                            isImage = false,
                            mayRenderInlineMedia = false,
                        )
                    } else null
                },
                classifyAction = { url, inTable, _ ->
                    if (!inTable && url == "https://app.okou.ai/options/1") "options-1" else null
                },
                standaloneParagraphAction = { url ->
                    if (url == "https://app.okou.ai/mail/drafts/9") "mail-9" else null
                },
                resolveInlineImage = { url -> url.takeIf { it.startsWith("https://img.test/") } },
            )
        val source =
            """
            See /artifacts/report.pdf and [again](/artifacts/report.pdf).

            (https://app.okou.ai/options/1)

            https://app.okou.ai/mail/drafts/9

            ![Chart](https://img.test/chart.png)
            """
                .trimIndent()

        val blocks =
            markdownBlocks(
                source = source,
                artifactCards = true,
                interactiveLinks = true,
                inlineImages = true,
                parseHooks = hooks,
            )

        assertEquals(4, blocks.size)
        val first = blocks[0] as MarkdownBlock.Paragraph
        assertEquals(1, first.cards.size)
        assertEquals("/artifacts/report.pdf", first.cards.single().link)
        assertEquals("report.pdf", first.cards.single().title)
        assertEquals(1, first.text.inlineLinks("m/0").size)

        val second = blocks[1] as MarkdownBlock.Paragraph
        assertEquals(listOf("options-1"), second.content.actions.map { it.payload })
        assertTrue(second.isStandaloneCardOnly(showArtifactCards = true, showInlineImages = true))

        val third = blocks[2] as MarkdownBlock.Paragraph
        assertEquals(listOf("mail-9"), third.content.actions.map { it.payload })

        val fourth = blocks[3] as MarkdownBlock.Paragraph
        assertEquals(1, fourth.content.images.size)
        assertEquals("https://img.test/chart.png", fourth.content.images.single().source)
        assertEquals("Chart", fourth.content.images.single().description)
    }

    @Test
    fun workspaceSearchMarkdownExcerptMatchesReadableBlockAndOffsets() {
        val source = "First line\n\nSecond **important** paragraph"
        val matchStart = source.indexOf("important")
        val matchRange = matchStart until (matchStart + "important".length)

        val excerpt = workspaceSearchMarkdownExcerpt(source, listOf(matchRange))
        assertEquals("Second important paragraph", excerpt.text)
        assertEquals(1, excerpt.ranges.size)
        val range = excerpt.ranges.single()
        assertEquals("important", excerpt.text.substring(range.first, range.last + 1))

        val document = parseSearchMarkdown(source)
        val (path, _) = checkNotNull(document.workspaceSearchReadingBlock(matchRange))
        assertEquals("1", path)
    }

    @Test
    fun markdownFindPassagesSplitsAroundInlineImagesAndHidesNonRetainedActions() {
        val hooks =
            MarkdownParseHooks(
                classifyAction = { url, _, _ ->
                    if (url == "https://app.okou.ai/options/2") "action-2" else null
                },
                resolveInlineImage = { it },
            )
        val blocks =
            markdownBlocks(
                source =
                    "Before ![Diagram](https://img.test/a.png) after\n\n" +
                        "Prefix https://app.okou.ai/options/2 suffix",
                inlineImages = true,
                parseHooks = hooks,
            )

        val passages = blocks.markdownFindPassages(mapOf("https://img.test/a.png" to "arch.png"))
        assertEquals(4, passages.size)
        assertEquals("Before ", passages[0].text)
        assertEquals("Diagram arch.png", passages[1].text)
        assertEquals("0/0", passages[1].imagePath)
        assertEquals(" after", passages[2].text)
        assertEquals("Prefix  suffix", passages[3].text)
    }

    @Test
    fun markdownForCopyPreservesTablesTaskListsAndCustomImageTargets() {
        val source =
            """
            - [x] Ship engine
            - [ ] Follow up

            | Col A | Col B |
            | --- | --- |
            | One | ![Logo](/artifacts/logo.png) |
            """
                .trimIndent()
        val hooks = MarkdownParseHooks(resolveInlineImage = { it })
        val copyHooks =
            MarkdownCopyHooks(
                imageLabel = "Image",
                authorizedNames = mapOf("/artifacts/logo.png" to "logo.png"),
                formatTarget = { src, _ -> "https://app.okou.ai$src" },
            )

        val copied =
            parseConversationMarkdownWithLinks(source)
                .markdownForCopy(copyHooks, parseHooks = hooks)

        assertTrue(copied.contains("[x] Ship engine"))
        assertTrue(copied.contains("[ ] Follow up"))
        assertTrue(copied.contains("One\tLogo [https://app.okou.ai/artifacts/logo.png]"))

        val genericCopied =
            parseConversationMarkdownWithLinks(source)
                .markdownForCopy(MarkdownCopyHooks(imageLabel = "Image"))
        assertTrue(genericCopied.contains("One\tLogo"))
        assertFalse(genericCopied.contains("/artifacts/logo.png"))
    }

    @Test
    fun mayContainUrlCandidateRecognizesSchemesAndTrustedRelativePaths() {
        assertTrue(mayContainUrlCandidate("Open https://okou.ai now"))
        assertTrue(mayContainUrlCandidate("See /chats/$chatId"))
        assertTrue(mayContainUrlCandidate("Grant /banking/access"))
        assertFalse(mayContainUrlCandidate("Plain prose with no links or paths"))
    }

    @Test
    fun instructionsMarkdownSpansUseBoldMaterial3HeadingRoles() {
        val typography = Typography()
        val headings = (1..6).map { level -> "${"#".repeat(level)} Heading $level" }
        val source = headings.joinToString("\n\n")
        val instructions = styleInstructionsMarkdown(source)
        assertEquals(source, instructions.text)
        assertEquals(headings.size, instructions.spanStyles.size)
        for ((index, span) in instructions.spanStyles.withIndex()) {
            val expected = if (index == 0) typography.titleLarge else typography.titleMedium
            assertEquals(headings[index], source.substring(span.start, span.end))
            assertEquals(FontWeight.Bold, span.item.fontWeight)
            assertEquals(expected.fontSize, span.item.fontSize)
            assertEquals(expected.letterSpacing, span.item.letterSpacing)
        }
    }

    @Test
    fun inlineMathNeverTakesItsClosingDelimiterFromTheNextLineOrParagraph() {
        val source = "unfinished \\( no\ncloser \\)\n\nfollowed by \\(x^2\\)"
        val formulas =
            parseHistoryMarkdownDocument(source)
                .descendants()
                .filterIsInstance<MarkdownMathInline>()
                .toList()
        assertEquals(listOf(MathFormula("\\(x^2\\)", "x^2")), formulas.map { it.formula })
    }

    @Test
    fun aMissingCloserKeepsFollowingParagraphsAndFencedExamplesIndependent() {
        val source =
            "> \\[\n> Paragraph.\n\n" +
                "Escaped math example:\n\n```text\n\\]\n```\n\n" +
                "\\[ x \\]\n\nEnd"
        val nodes = parseHistoryMarkdownDocument(source).descendants().toList()
        assertEquals(
            listOf("x"),
            nodes.filterIsInstance<MarkdownMathBlock>().map { it.formula.source },
        )
        assertEquals(3, nodes.filterIsInstance<Paragraph>().size)
        assertEquals("\\]\n", nodes.filterIsInstance<FencedCodeBlock>().single().literal)
    }

    @Test
    fun aSiblingListItemCannotCloseAnUnfinishedFormula() {
        val source = "- $$\n  Keep this paragraph.\n- $$\n  numerator\n  $$"
        val nodes = parseHistoryMarkdownDocument(source).descendants().toList()
        assertEquals(
            listOf("numerator"),
            nodes.filterIsInstance<MarkdownMathBlock>().map { it.formula.source },
        )
        assertEquals(1, nodes.filterIsInstance<Paragraph>().size)
    }

    @Test
    fun quotesKeepCurrencyAndMarkupLiteralAndShareBothMathModes() {
        val source = "**plain** \$5 \\\\(escaped\\\\) \\(x_2\\)\n$$\ny^2\n$$\nAfter"
        assertEquals(
            listOf(
                QuotedMathPart.Text("**plain** \$5 \\\\(escaped\\\\) "),
                QuotedMathPart.Formula(MathFormula("\\(x_2\\)", "x_2"), false),
                QuotedMathPart.Formula(MathFormula("$$\ny^2\n$$", "y^2"), true),
                QuotedMathPart.Text("After"),
            ),
            splitQuotedMath(source),
        )
    }

    @Test
    fun quotedMathSkipsEmptyDisplayBlocksHandlesEscapedClosersAndStaysLinear() {
        assertEquals(
            listOf(
                QuotedMathPart.Text("$$\n$$\nHello"),
                QuotedMathPart.Formula(MathFormula("$$\nx^2\n$$", "x^2"), true),
            ),
            splitQuotedMath("$$\n$$\nHello\n$$\nx^2\n$$"),
        )
        assertEquals(
            listOf(
                QuotedMathPart.Formula(
                    MathFormula("""\(a \\) + b\)""", """a \\) + b"""),
                    false,
                ),
            ),
            splitQuotedMath("""\(a \\) + b\)"""),
        )
        assertEquals(
            listOf(QuotedMathPart.Text("""\[a \\]""")),
            splitQuotedMath("""\[a \\]"""),
        )
        val unclosedInline = "\\( ".repeat(5_000)
        assertEquals(listOf(QuotedMathPart.Text(unclosedInline)), splitQuotedMath(unclosedInline))
        val unclosedDisplay = "\\[\n".repeat(5_000)
        assertEquals(listOf(QuotedMathPart.Text(unclosedDisplay)), splitQuotedMath(unclosedDisplay))
    }

    @Test
    fun blankAndOversizedMathKeepSourceWithoutARenderRequest() {
        val oversized = "x".repeat(MaxMathSourceLength + 1)
        val source = "\\(  \\) \\($oversized\\)\n\n\\[ \\]"
        val document = parseHistoryMarkdownDocument(source)
        val inline =
            document
                .descendants()
                .filterIsInstance<MarkdownMathInline>()
                .map { it.formula }
                .toList()
        assertEquals(
            listOf(MathFormula("\\(  \\)", null), MathFormula("\\($oversized\\)", null)),
            inline,
        )
        assertNull(
            document.descendants().filterIsInstance<MarkdownMathBlock>().single().formula.source,
        )
        assertEquals(
            "x".repeat(MaxMathSourceLength),
            renderableMathSource(" " + "x".repeat(MaxMathSourceLength)),
        )
        assertNull(renderableMathSource("x\u0000"))
    }

    @Test
    fun inlineGeometryKeepsTheMathAxisCenteredAndScalesWideFormulas() {
        val metrics = MathDisplayMetrics(20f, 0.9f, 0.4f)
        val normal = computeInlineMathLayout(metrics, 20f, 500f)
        val narrow = computeInlineMathLayout(metrics, 20f, 120f)
        assertTrue(normal.fontSizePx > narrow.fontSizePx)
        assertEquals(120f, narrow.widthPx, 0.01f)
        val center = normal.topPx + 1 + normal.fontSizePx * metrics.ascentEm - 5
        assertEquals(normal.heightPx / 2, center, 0.5f)
    }

    @Test
    fun renderBudgetRejectsExcessiveOrNonfiniteNativeDimensionsAndItemCounts() {
        val rect = DisplayItem.Rect(0.0, 0.0, 1.0, 1.0, RaTeXColor.Black)
        val ordinary = DisplayList(1.0, 1.0, 0.0, listOf(rect))
        assertNotNull(mathDrawingWeight(ordinary))
        assertNull(mathDrawingWeight(ordinary.copy(width = Double.NaN)))
        assertNull(mathDrawingWeight(ordinary.copy(height = 61.0)))
        assertNull(mathDrawingWeight(ordinary.copy(items = List(4_001) { rect })))
    }

    private fun Node.descendants(): Sequence<Node> = sequence {
        var child = firstChild
        while (child != null) {
            yield(child)
            yieldAll(child.descendants())
            child = child.next
        }
    }
}
