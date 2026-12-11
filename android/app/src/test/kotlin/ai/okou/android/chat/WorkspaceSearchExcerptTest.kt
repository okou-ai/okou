package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceSearchExcerptTest {
    @Test
    fun richInlineLabelsKeepSourceOffsetsAfterStrippingTags() {
        val source =
            """
            || Plan |
            || --- |
            || Draft<br>**<b>review</b>** at <time datetime="2026-02-02T09:30:00Z">tomorrow</time>, www.example.org. |
            """
                .trimMargin()
        val terms = listOf("review", "tomorrow", "www.example.org")
        val ranges = terms.map { source.indexOf(it) until source.indexOf(it) + it.length }
        val excerpt = workspaceSearchMarkdownExcerpt(source, ranges)

        assertEquals("Draft review at tomorrow, www.example.org.", excerpt.text)
        assertEquals(terms, excerpt.ranges.map { excerpt.text.substring(it) })
        assertEquals(ranges.first(), excerpt.sourceRange)
    }

    @Test
    fun textAfterStandaloneBreaksKeepsItsOriginalSearchOffsetsInsideAQuote() {
        val source = "> <br>\r\n> <BR />\r\n> 📣 **review** at www.example.org"
        val terms = listOf("review", "www.example.org")
        val ranges = terms.map { source.indexOf(it) until source.indexOf(it) + it.length }
        val excerpt = workspaceSearchMarkdownExcerpt(source, ranges)

        assertEquals("📣 review at www.example.org", excerpt.text.trimStart())
        assertEquals(terms, excerpt.ranges.map { excerpt.text.substring(it) })
        assertEquals(ranges.first(), excerpt.sourceRange)
    }

    @Test
    fun formattedPassageUsesTheIndexedOccurrence() {
        val source =
            "Launch in the first paragraph.\r\n\r\n📣 Read [**Launch**](/artifacts/brief) before Launch."
        val start = source.lastIndexOf("Launch")
        val excerpt = workspaceSearchMarkdownExcerpt(source, listOf(start until start + 6))

        assertEquals("📣 Read Launch before Launch.", excerpt.text)
        val match = excerpt.text.lastIndexOf("Launch")
        assertEquals(listOf(match until match + 6), excerpt.ranges)
    }

    @Test
    fun nestedListItemAndTableCellUseTheirVisibleText() {
        val list = "1. Confirm release timing\n   - Check **approval** today\n   - Send the brief"
        val table = "| Phase | Owner |\n| --- | --- |\n| Rollout | Ask `approval` owner |"
        assertExcerpt(list, "approval", "Check approval today", 6)
        assertExcerpt(table, "approval", "Ask approval owner", 4)
    }

    @Test
    fun imageInTableUsesItsDescriptionWithoutTheLinkOrNeighbor() {
        val source =
            "| Phase | Schedule |\n| --- | --- |\n" +
                "| Review | Check [![发布<span>**排期**</span>图](/artifacts/rollout)](https://example.org) before launch |"
        assertExcerpt(source, "排期", "发布排期图", 2)
    }

    @Test
    fun imageWithoutADescriptionUsesItsSurroundingParagraph() {
        val source = "Build passed.\n\nSee the chart below.\n![](/artifacts/release)"
        val start = source.indexOf("release")
        val range = start until start + 7
        val excerpt = workspaceSearchMarkdownExcerpt(source, listOf(range))

        assertEquals("See the chart below.", excerpt.text)
        assertEquals(emptyList<IntRange>(), excerpt.ranges)
        assertEquals(range, excerpt.sourceRange)
    }

    @Test
    fun htmlInAnImageDescriptionDoesNotOutrankVisibleText() {
        val source =
            "![<span title=\"release\">Schedule</span>](/artifacts/chart)\n\nReview release notes."
        val ranges = Regex("release").findAll(source).map { it.range }.toList()
        val excerpt = workspaceSearchMarkdownExcerpt(source, ranges)

        assertEquals("Review release notes.", excerpt.text)
        assertEquals(listOf(7..13), excerpt.ranges)
        assertEquals(ranges.last(), excerpt.sourceRange)
    }

    @Test
    fun escapedTablePipesKeepFollowingMatchesWhole() {
        val source =
            "| Phase | Schedule |\n| --- | --- |\n" +
                "| Review | Mobile \\| Web \\| **approval** owner |"
        assertExcerpt(source, "approval", "Mobile | Web | approval owner", 15)
    }

    @Test
    fun linkDestinationMatchKeepsReadableContextWithoutFalseEmphasis() {
        val source = "Inspect the [schedule](https://release.example) before release."
        val start = source.indexOf("release")
        val range = start until start + 7
        val excerpt = workspaceSearchMarkdownExcerpt(source, listOf(range))
        assertEquals("Inspect the schedule before release.", excerpt.text)
        assertEquals(emptyList<IntRange>(), excerpt.ranges)
        assertEquals(range, excerpt.sourceRange)
    }

    @Test
    fun referenceDefinitionMatchUsesTheFirstReadablePassage() {
        val source = "Read the [guide][docs].\n\n[docs]: https://example.org/release"
        val start = source.indexOf("release")
        val excerpt = workspaceSearchMarkdownExcerpt(source, listOf(start until start + 7))
        assertEquals("Read the guide.", excerpt.text)
        assertEquals(emptyList<IntRange>(), excerpt.ranges)
    }

    @Test
    fun decodedInlineTextPreservesTheSelectedOccurrence() {
        val source = "&amp; Launch and Launch &amp;  \nConfirmed."
        val start = source.lastIndexOf("Launch")
        val range = start until start + 6
        val excerpt = workspaceSearchMarkdownExcerpt(source, listOf(range))
        assertEquals("& Launch and Launch & Confirmed.", excerpt.text)
        assertEquals(listOf(13..18), excerpt.ranges)
        assertEquals(range, excerpt.sourceRange)
    }

    @Test
    fun decodedEntityNameDoesNotTakeThePlaceOfVisibleText() {
        val source = "&amp; &#97;&#109;&#112;\n\nReview amp settings."
        val ranges = Regex("amp").findAll(source).map { it.range }.toList()
        val excerpt = workspaceSearchMarkdownExcerpt(source, ranges)

        assertEquals("Review amp settings.", excerpt.text)
        assertEquals(listOf(7..9), excerpt.ranges)
        assertEquals(ranges.last(), excerpt.sourceRange)
    }

    @Test
    fun repeatedTextBetweenEscapedTablePipesKeepsBothMatches() {
        val source = "| Summary |\n| --- |\n| \\\\| Launch \\| Launch \\| |"
        val ranges = Regex("Launch").findAll(source).map { it.range }.toList()
        val excerpt = workspaceSearchMarkdownExcerpt(source, ranges)

        assertEquals("| Launch | Launch |", excerpt.text)
        assertEquals(listOf(2..7, 11..16), excerpt.ranges)
        assertEquals(ranges.first(), excerpt.sourceRange)
    }

    @Test
    fun visibleAutolinkTextKeepsItsLiteralEntityNameInATable() {
        val source = "| Summary |\n| --- |\n| <https://example.org/?q=&amp;> \\| Details |"
        val text = "https://example.org/?q=&amp; | Details"
        assertExcerpt(source, "amp", text, text.indexOf("amp"))
    }

    @Test
    fun repeatedTextInMultilineCodeKeepsItsSourceOffsets() {
        val inline = "- Check ` Launch\r\n  and Launch ` now."
        val fenced = "  ```\r\n  Launch\r\n\r\n    and Launch\r\n  ```"
        for ((source, text, offsets) in
            listOf(
                Triple(inline, "Check Launch and Launch now.", listOf(6..11, 17..22)),
                Triple(fenced, "Launch\n\n  and Launch", listOf(0..5, 14..19)),
            )) {
            val ranges = Regex("Launch").findAll(source).map { it.range }.toList()
            val excerpt = workspaceSearchMarkdownExcerpt(source, ranges)

            assertEquals(text, excerpt.text)
            assertEquals(offsets, excerpt.ranges)
            assertEquals(ranges.first(), excerpt.sourceRange)
        }
    }

    @Test
    fun taskListFirstWordAndFormattedFirstChildPreserveMatchOffsets() {
        assertExcerpt("- [x] Release checklist ready", "Release", "Release checklist ready", 0)
        assertExcerpt("- [ ] **Launch** review today", "Launch", "Launch review today", 0)
        assertExcerpt("- [x] a &amp; Release note", "Release", "a & Release note", 4)
        assertExcerpt("- [x] **「完成」**后", "完成", "「完成」后", 1)
        assertExcerpt("- [x] *未闭合", "未闭合", "*未闭合", 1)
        assertExcerpt("- [x\\] Launch review", "Launch", "Launch review", 0)
    }

    @Test
    fun cjkEmphasisAndStrikethroughPreserveExactHighlightOffsets() {
        assertExcerpt("前**「初稿」**后", "初稿", "前「初稿」后", 2)
        assertExcerpt("前~~「旧价」~~后", "旧价", "前「旧价」后", 2)
        assertExcerpt("Replace ~~legacy~~ path now.", "legacy", "Replace legacy path now.", 8)
    }

    @Test
    fun blockquoteInnerBlockUsesMatchingInnerPassage() {
        val source = "> First quoted line.\n>\n> Second **approval** line."
        assertExcerpt(source, "approval", "Second approval line.", 7)
    }

    @Test
    fun blockquoteTableCellPreservesEscapedPipeHighlightOffsets() {
        val source = "> | Phase | Notes |\n> | --- | --- |\n> | QA | Web \\| **approval** ready |"
        assertExcerpt(source, "approval", "Web | approval ready", 6)
    }

    private fun assertExcerpt(source: String, keyword: String, text: String, offset: Int) {
        val start = source.indexOf(keyword)
        val excerpt =
            workspaceSearchMarkdownExcerpt(source, listOf(start until start + keyword.length))
        assertEquals(text, excerpt.text)
        assertEquals(listOf(offset until offset + keyword.length), excerpt.ranges)
    }
}
