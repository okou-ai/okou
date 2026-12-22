package ai.okou.android.chat

import androidx.compose.ui.text.style.BaselineShift
import java.util.Locale
import org.commonmark.ext.gfm.tables.TableBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownFootnotesTest {
    @Test
    fun referencesInLabelsFollowTheLinkOrImageInReadingOrder() {
        val source =
            "[**Report**[^a] here[^b]](https://example.org) and ![Chart[^a]](chart.png)\n\n" +
                "[^b]: Second note\n[^a]: First note"
        val blocks = markdownBlocks(source, interactiveLinks = true, inlineImages = true)
        val body = (blocks.first() as MarkdownBlock.Paragraph).content
        val text = body.text
        assertEquals("Report here[1][2] and Chart[1]", text.text)
        val link = text.inlineLinks("body").single().range
        assertEquals("https://example.org", link.item)
        assertEquals("Report here", text.text.substring(link.start, link.end))
        assertEquals("Chart", body.images.single().description)
        assertEquals(
            listOf("a/1", "b/1", "a/2"),
            text.getStringAnnotations(MarkdownFootnoteAnnotation, 0, text.length).map { it.item },
        )
        assertEquals(
            "Report here (https://example.org)[1][2] and Chart[1]\n\n────────\n1. First note\n2. Second note",
            parseConversationMarkdownWithLinks(source).markdownForCopy(MarkdownCopyHooks("Image")),
        )
        val start = source.indexOf("here")
        val excerpt = workspaceSearchMarkdownExcerpt(source, listOf(start until start + 4))
        assertEquals("here", excerpt.text.substring(excerpt.ranges.single()))
    }

    @Test
    fun linkedImageKeepsItsOnlyFootnoteAndLiteralMarkersStayLiteral() {
        val source =
            "[![Chart[^n]](img.png)](https://example.org) and " +
                "[\\[^n\\] `[^n]` [^missing]][site]\n\n[site]: https://example.net\n[^n]: Image note"
        val blocks = markdownBlocks(source, interactiveLinks = true, inlineImages = true)
        val body = (blocks.first() as MarkdownBlock.Paragraph).content
        assertEquals("Chart[1] and [^n] [^n] [^missing]", body.text.text)
        assertEquals("https://example.org", body.images.single().outerLink)
        assertEquals("https://example.net", body.text.inlineLinks("body").single().range.item)
        assertEquals("Image note", blocks.markdownFindPassages().last().text)
        assertEquals("Image note", markdownBlocks(source).markdownFindPassages().last().text)
    }

    @Test
    fun footnotesKeepExplicitDestinationsWithBracketsAndUrlLabels() {
        val source =
            "[Report [draft] v2[^a]][site] and [https://example.org[^b]](https://example.net)\n\n" +
                "[site]: https://example.com\n[^a]: First note\n[^b]: Second note"
        val blocks = markdownBlocks(source, interactiveLinks = true)
        val body = (blocks.first() as MarkdownBlock.Paragraph).text
        assertEquals("Report [draft] v2[1] and https://example.org[2]", body.text)
        assertEquals(
            listOf("https://example.com", "https://example.net"),
            body.inlineLinks("body").map { it.range.item },
        )
        assertEquals("First note Second note", blocks.markdownFindPassages().last().text)
    }

    @Test
    fun escapedBracketsDoNotChangeTheLinkBoundaryOrDestination() {
        val source =
            "[A \\] B[^n]](https://example.org) and \\[ [report[^n]](https://example.org/[^n])\n\n" +
                "[^n]: Source"
        val body =
            (markdownBlocks(source, interactiveLinks = true).first() as MarkdownBlock.Paragraph)
                .text
        assertEquals("A ] B[1] and [ report[1]", body.text)
        assertEquals(
            listOf("https://example.org", "https://example.org/[^n]"),
            body.inlineLinks("body").map { it.range.item },
        )
        assertEquals(
            "A ] B (https://example.org)[1] and [ report (https://example.org/[^n])[1]\n\n────────\n1. Source",
            parseHistoryMarkdownDocument(source).markdownForCopy(MarkdownCopyHooks("Image")),
        )
    }

    @Test
    fun multilineAndTableLabelsShareCopyAndSearchPositions() {
        val source =
            "[Line\r\n二💡[^a]](https://example.org)\r\n\r\n" +
                "| column |\r\n| --- |\r\n| x\\|y [说明[^a]](https://example.net) |\r\n\r\n[^a]: Note"
        val copy =
            "Line 二💡 (https://example.org)[1]\n\ncolumn\nx|y 说明 (https://example.net)[1]\n\n────────\n1. Note"
        for (document in
            listOf(parseHistoryMarkdownDocument(source), parseSearchMarkdown(source))) {
            assertEquals(copy, document.markdownForCopy(MarkdownCopyHooks("Image")))
        }
        val start = source.indexOf("说明")
        val excerpt = workspaceSearchMarkdownExcerpt(source, listOf(start until start + 2))
        assertEquals("x|y 说明[1]", excerpt.text)
        assertEquals("说明", excerpt.text.substring(excerpt.ranges.single()))
    }

    @Test
    fun nestedNotesMeasureContinuationIndentFromTheEnclosingContainer() {
        for ((marker, prefix) in listOf("10. " to "    ", "> - " to ">   ", "> > " to "> > ")) {
            val indent = prefix + "    "
            val source =
                "Read[^a]\n\n${marker}[^a]: Formula\n$prefix\n" +
                    "${indent}$$\n${indent}x = 1\n${indent}$$\n$prefix\n" +
                    "${indent}~~~kt\n${indent}val answer = 42\n${indent}~~~\n\nAfter"
            val blocks = markdownBlocks(source, interactiveLinks = true, showCode = true)
            val note = (blocks.last() as MarkdownBlock.ListItems).items.single()
            assertEquals("x = 1", (note.blocks[1] as MarkdownBlock.Math).formula.source)
            val start = source.indexOf("val answer")
            val path =
                parseSearchMarkdown(source).workspaceSearchReadingBlock(start until start + 3)
            val code = conversationMarkdownCode(source, checkNotNull(path).first)
            assertEquals("kt", code?.language)
            assertEquals("val answer = 42\n", code?.text)
            assertEquals("After", (blocks[1] as MarkdownBlock.Paragraph).text.text)
        }
    }

    @Test
    fun nestedIndentedCodeRetainsOnlyTheContentIndentAndOriginalLineEndings() {
        val source =
            "Read[^n]\r\n\r\n10. [^n]: Example\r\n\r\n" + "\t\t\t  hello\r\n\t\t\tworld\r\n\r\nDone"
        val start = source.indexOf("world")
        val path = parseSearchMarkdown(source).workspaceSearchReadingBlock(start until start + 5)
        val code = conversationMarkdownCode(source, checkNotNull(path).first)
        assertEquals("  hello\r\nworld\r\n", code?.text)
    }

    @Test
    fun linkDefinitionsInMixedNotesLeaveOnlyReadableBlocks() {
        val source =
            "Read[^a] and [site]\n\n[^a]: Detail\n\n    > [site]: https://example.org\n\n" +
                "    - [source]: https://example.net\n    - See [source]"
        val expected =
            "Read[1] and site (https://example.org)\n\n────────\n" +
                "1. Detail\n• See source (https://example.net)"
        assertEquals(
            expected,
            parseHistoryMarkdownDocument(source).markdownForCopy(MarkdownCopyHooks("Image")),
        )
        val blocks = markdownBlocks(source, interactiveLinks = true)
        assertEquals("Detail See source", blocks.markdownFindPassages().last().text)
        val start = source.indexOf("See")
        val path = parseSearchMarkdown(source).workspaceSearchReadingBlock(start until start + 3)
        assertEquals("2/0/1/0/0", path?.first)
    }

    @Test
    fun multilineMathStopsAtTheFootnoteBoundary() {
        for ((opening, closing) in listOf("$$" to "$$", "\\[" to "\\]")) {
            val source =
                "Read[^a]\n\n[^a]: Formula\n\n    $opening\n    x = 1\n    $closing\n\n" +
                    "Body once\n\n$opening\ny = 2\n$closing"
            val blocks = markdownBlocks(source, interactiveLinks = true)
            val note = (blocks.last() as MarkdownBlock.ListItems).items.single()
            assertEquals("x = 1", (note.blocks.last() as MarkdownBlock.Math).formula.source)
            assertEquals("y = 2", (blocks[2] as MarkdownBlock.Math).formula.source)
            assertEquals(
                "Read[1]\n\nBody once\n\n$opening\ny = 2\n$closing\n\n────────\n1. Formula\n$opening\nx = 1\n$closing",
                parseHistoryMarkdownDocument(source).markdownForCopy(MarkdownCopyHooks("Image")),
            )
        }
    }

    @Test
    fun incompleteNoteCannotUseTheFollowingDisplayFormulaAsItsCloser() {
        val source = "Read[^a]\n\n[^a]: $$\n    partial\n\nBody once\n\n$$\ny = 2\n$$"
        val passages = markdownBlocks(source).markdownFindPassages().map { it.text }
        assertEquals(listOf("Read[1]", "Body once", "$$\ny = 2\n$$", "", "$$ partial"), passages)
    }

    @Test
    fun linkDefinitionsDoNotKeepEmptyContainersOrNotesAlive() {
        val site = "[site]: https://example.org"
        val note = "[^a]: Detail"
        for (definitions in
            listOf(
                "- $site\n  $note",
                "> $site\n> $note",
                "> - $note\n> - $site",
                "> - $site\n> - $note",
            )) {
            val source = "Read[^a] and [site]\n\n$definitions"
            assertEquals(
                "Read[1] and site (https://example.org)\n\n────────\n1. Detail",
                parseHistoryMarkdownDocument(source).markdownForCopy(MarkdownCopyHooks("Image")),
            )
            val start = source.indexOf("Detail")
            val path =
                parseSearchMarkdown(source).workspaceSearchReadingBlock(start until start + 6)
            assertEquals("2/0/0", path?.first)
        }
        val empty = "Read[^a] and [site]\n\n[^a]: > - [site]: https://example.org"
        val body =
            markdownBlocks(empty, interactiveLinks = true).single() as MarkdownBlock.Paragraph
        assertEquals("Read[^a] and site", body.text.text)
        assertEquals("https://example.org", body.text.inlineLinks("body").single().range.item)
    }

    @Test
    fun resolvedNotesEndBareUrlsAndSurviveTimestampFormatting() {
        val source =
            "Read https://example.org/q[1][^n] at " +
                "<time datetime=\"2026-04-10T16:15:10Z\">Now[^n]</time>.\n\n[^n]: Source"
        val blocks =
            markdownBlocks(
                source,
                interactiveLinks = true,
                timeFormat = MarkdownTimeFormat(Locale.US, "UTC", "HH:mm"),
            )
        val text = (blocks.first() as MarkdownBlock.Paragraph).text
        assertEquals("Read https://example.org/q[1][1] at 16:15[1].", text.text)
        assertEquals("https://example.org/q[1]", text.inlineLinks("body").single().range.item)
        assertEquals(2, text.getStringAnnotations(MarkdownFootnoteAnnotation, 0, text.length).size)
        assertEquals(
            2,
            (blocks.last() as MarkdownBlock.ListItems).items.single().footnote?.references,
        )
    }

    @Test
    fun numbersByFirstUseWithSeparateOccurrenceTargetsAndRichEndnotes() {
        val source =
            """
            甲[^B]、乙[^a][^b]，另见 [来源](https://example.org)。

            [^a]: **Second** note

                More detail.

            [^b]: 已排除缺失数据。
            [^unused]: Hidden
            """
                .trimIndent()
        val blocks = markdownBlocks(source, interactiveLinks = true)
        val text = (blocks.first() as MarkdownBlock.Paragraph).content.text
        assertEquals("甲[1]、乙[2][1]，另见 来源。", text.text)
        assertEquals(
            "https://example.org/",
            (text.inlineLinks("body").single().link as ConversationLink.Web).url.toString(),
        )
        assertEquals(
            listOf("b/1", "a/1", "b/2"),
            text.getStringAnnotations(MarkdownFootnoteAnnotation, 0, text.length).map { it.item },
        )
        assertEquals(
            3,
            text.spanStyles.count { it.item.baselineShift == BaselineShift.Superscript },
        )
        assertEquals(MarkdownBlock.Divider, blocks[1])
        val items = (blocks.last() as MarkdownBlock.ListItems).items
        assertEquals(listOf(2, 1), items.map { it.footnote?.references })
        assertEquals(2, items.last().blocks.size)
        assertEquals("已排除缺失数据。 Second note More detail.", blocks.markdownFindPassages().last().text)
        val copy = parseHistoryMarkdownDocument(source).markdownForCopy(MarkdownCopyHooks("Image"))
        assertTrue(copy.contains("甲[1]、乙[2][1]"))
        assertTrue(copy.contains("1. 已排除缺失数据。\n2. Second note\nMore detail."))
        assertFalse(copy.contains("Hidden"))
    }

    @Test
    fun readOnlyCopyAndSeparateDocumentsKeepLiteralContent() {
        val source = "A[^a] `[^a]` \\[^a] [^missing]\n\n[^a]: 详情。"
        val blocks = markdownBlocks(source)
        val text = (blocks.first() as MarkdownBlock.Paragraph).content.text
        assertEquals("A[1] [^a] [^a] [^missing]", text.text)
        assertTrue(text.getStringAnnotations(MarkdownFootnoteAnnotation, 0, text.length).isEmpty())
        assertEquals("详情。", blocks.markdownFindPassages().last().text)
        for (unresolved in listOf("A[^a]", "A[^a]\n\n[^a]:")) {
            val plain =
                markdownBlocks(unresolved, interactiveLinks = true).single()
                    as MarkdownBlock.Paragraph
            assertEquals("A[^a]", plain.content.text.text)
        }
        val code = "```md\nA[^a]\n[^a]: literal\n```"
        assertEquals(
            "A[^a]\n[^a]: literal",
            parseHistoryMarkdownDocument(code).markdownForCopy(MarkdownCopyHooks("Image")),
        )
    }

    @Test
    fun searchExcerptShowsTheReferenceButHighlightsOnlyVisibleSourceText() {
        val source = "营收[^预估]预估值\n\n[^预估]: 仅供参考"
        val ranges = Regex("预估").findAll(source).map { it.range }.toList()

        val excerpt = workspaceSearchMarkdownExcerpt(source, ranges)

        assertEquals("营收[1]预估值", excerpt.text)
        assertEquals(listOf(5..6), excerpt.ranges)
        assertEquals(ranges[1], excerpt.sourceRange)
    }

    @Test
    fun sourceLookupsFollowReorderedDefinitionsAndTablePaths() {
        val source =
            """
            First[^b] and next[^a].

            [^a]: Alpha

            Between

            [^b]: | Name |
                | --- |
                | Beta |
            """
                .trimIndent()
        val search = parseWorkspaceSearchMarkdownDocument(source)
        fun path(word: String): String? {
            val start = source.indexOf(word)
            return search.workspaceSearchReadingBlock(start until start + word.length)?.first
        }
        assertEquals("1", path("Between"))
        assertEquals("3/1/0", path("Alpha"))
        assertEquals("3/0/0/1/0", path("Beta"))
        assertTrue(parseCodeMarkdownDocument(source).markdownBlockAt("3/0/0") is TableBlock)
    }

    @Test
    fun searchFollowsDefinitionsMovedOutOfQuotesListsAndOtherNotes() {
        val source =
            """
            > Quoted[^a]
            >
            > [^a]: Quoted detail

            - Item[^b]

              [^b]: List detail
            """
                .trimIndent()
        fun checkHit(markdown: String, word: String, path: String) {
            val start = markdown.indexOf(word)
            val range = start until start + word.length
            val excerpt = workspaceSearchMarkdownExcerpt(markdown, listOf(range))
            assertEquals(word, excerpt.text.substring(excerpt.ranges.single()))
            assertEquals(
                path,
                parseSearchMarkdown(markdown).workspaceSearchReadingBlock(range)?.first,
            )
        }
        checkHit(source, "Quoted detail", "3/0/0")
        checkHit(source, "List detail", "3/1/0")
        checkHit(source, "Item", "1/0/0")
        checkHit("Read[^a]\n\n[^a]: See [^b]\n\n    [^b]: Nested detail", "Nested detail", "2/1/0")
    }

    @Test
    fun movingDefinitionsKeepsOnlyTheSurroundingContentInTheBodyAndCopy() {
        val source = "Read[^a][^b]\n\n> - [^a]: Alpha\n\n1. First\n2. [^b]: Beta\n3. Last"
        val blocks = markdownBlocks(source)
        assertEquals(
            listOf("Read[1][2]", "First Last", "", "Alpha Beta"),
            blocks.markdownFindPassages().map { it.text },
        )
        assertEquals(
            "Read[1][2]\n\n1. First\n2. Last\n────────\n1. Alpha\n2. Beta",
            parseHistoryMarkdownDocument(source).markdownForCopy(MarkdownCopyHooks("Image")),
        )
        val index = source.indexOf("Beta")
        assertEquals(
            "3/1/0",
            parseSearchMarkdown(source).workspaceSearchReadingBlock(index until index + 4)?.first,
        )

        val siblings = "Read[^a]\n\n- [^a]: Detail\n-\n- [site]: https://example.org\n- Last"
        val list = markdownBlocks(siblings)[1] as MarkdownBlock.ListItems
        assertEquals(listOf("•", "•"), list.items.map { it.marker })
        val last = siblings.indexOf("Last")
        assertEquals(
            "1/1/0",
            parseSearchMarkdown(siblings).workspaceSearchReadingBlock(last until last + 4)?.first,
        )
    }

    @Test
    fun definitionsWithoutReadableBlocksKeepTheirMarkersLiteral() {
        val source =
            "Read[^a] and [^b] with [the link][site]\n\n" +
                "[^a]: > [^inner]: Nested\n\n[^b]: [site]: https://example.org"
        val body =
            markdownBlocks(source, interactiveLinks = true).single() as MarkdownBlock.Paragraph
        assertEquals("Read[^a] and [^b] with the link", body.text.text)
        assertEquals("https://example.org", body.text.inlineLinks("body").single().range.item)
    }

    @Test
    fun followsReferencesInsideNotesOnceEvenForACycle() {
        val source = "Read[^a]\n\n[^a]: See [^b].\n[^b]: Also [^a]."
        val notes = markdownBlocks(source).last() as MarkdownBlock.ListItems
        assertEquals(listOf(2, 1), notes.items.map { it.footnote?.references })
        assertEquals("See [2]. Also [1].", listOf(notes).markdownFindPassages().single().text)
    }
}
