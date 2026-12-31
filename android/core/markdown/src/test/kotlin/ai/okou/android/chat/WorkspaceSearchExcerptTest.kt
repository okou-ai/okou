package ai.okou.android.chat

import org.commonmark.node.HtmlBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceSearchExcerptTest {
    @Test
    fun summaryHighlightsFollowTrimmedAndDecodedText() {
        val source = "<details>\r\n<summary>  🧾 &amp; 校验  </summary>\r\nBody\r\n</details>"
        assertExcerpt(source, "校验", "🧾 & 校验", 5)
        assertExcerpt("<details><summary>&copy 2026</summary>Body</details>", "2026", "© 2026", 2)
    }

    @Test
    fun textAfterAFootnoteDefinitionStaysOutsideTheSectionAndTheNote() {
        val notes =
            listOf(
                "Package",
                "File | Type\n    --- | ---\n    app | Package",
                "Package\n\n    [download]: https://example.com/app",
                "Package\n\n    <pre>log</pre>",
            )
        for (note in notes) {
            for (reference in listOf("", "[^apk]")) {
                val source =
                    "<details><summary>Build</summary>\nReady$reference\n\n" +
                        "[^apk]: $note</details>\nKeep this line visible.\n" +
                        "<details><summary>Next</summary>Done</details>"
                val document = parseWorkspaceSearchMarkdownDocument(source)
                val start = source.indexOf("Keep")
                assertEquals(
                    source,
                    "2",
                    document.workspaceSearchReadingBlock(start until start + 4)?.first,
                )
                assertEquals(1, (document.firstChild as MarkdownSummary).disclosure.bodySize)
                assertEquals(
                    "Next",
                    (document.markdownBlockAt("3") as MarkdownSummary).label.literal,
                )
                assertExcerpt(source, "Keep", "Keep this line visible.", 0)
                if (reference.isNotEmpty()) assertExcerpt(source, "Package", "Package", 0)
            }
        }
    }

    @Test
    fun aTagAfterRawHtmlClosesTheSectionButAnExampleInsideStaysLiteral() {
        for (html in listOf("<!--note-->", "<pre>log</pre>", "<pre>\ncode</details>\n</pre>")) {
            val source =
                "<details><summary>Log</summary>\n$html</details>\r\nKeep\r\n" +
                    "<details><summary>Next</summary>Done</details>"
            val document = parseWorkspaceSearchMarkdownDocument(source)
            val summary = document.firstChild as MarkdownSummary
            assertEquals(1, summary.disclosure.bodySize)
            assertEquals(html, (summary.next as HtmlBlock).literal)
            assertEquals("Next", (document.markdownBlockAt("3") as MarkdownSummary).label.literal)
            assertExcerpt(source, "Keep", "Keep", 0)
        }
    }

    @Test
    fun literalMarkersCannotCloseTheSection() {
        val examples =
            listOf(
                "<!DOCTYPE html</details>",
                "A[^n]\n\n[^n]: Use <details>Example</details>",
                "A[^n]\n\n[^n]: Tag | Example\n    --- | ---\n    A | Use <details>Example</details>",
                "A[^n]\n\n[^n]: Use <details class='sample'>Example</details>",
                "A[^n]\n\n[^n]: `Text</details>\nstill code`",
                "A[^n]\n\n[^n]: Text \\</details>",
                "File | Size\n--- | ---\nAPK | `</details>`",
                "File | Size\n--- | ---\nAPK | \\</details>",
            )
        for (example in examples) {
            val source = "<details><summary>Info</summary>\n$example\n\nInside\n</details>\nAfter"
            val document = parseWorkspaceSearchMarkdownDocument(source)
            assertEquals(source, 2, (document.firstChild as MarkdownSummary).disclosure.bodySize)
            assertExcerpt(source, "After", "After", 0)
        }
    }

    @Test
    fun aDividerAfterTheCloserCannotTurnTheBodyIntoATableHeader() {
        val source = "<details><summary>Info</summary>\nFile | Size</details>\n--- | ---\nAfter"
        assertExcerpt(source, "Size", "File | Size", 7)
        assertExcerpt(source, "After", "--- | --- After", 10)
    }

    @Test
    fun aTableCannotConsumeTheParagraphAfterTheCloser() {
        val first = "<details><summary>Build</summary>\n| File | Status |\n| --- | --- |\n"
        for (last in listOf("| APK | Ready |", "| APK | Ready", "- APK | Ready")) {
            val source =
                "$first$last</details>\nKeep | this | visible\n" +
                    "<details><summary>Next</summary>Done</details>"
            assertExcerpt(source, "Ready", "Ready", 0)
            assertExcerpt(source, "visible", "Keep | this | visible", 14)
            assertExcerpt(source, "Next", "Next", 0)
            val summary = parseHistoryMarkdownDocument(source).firstChild as MarkdownSummary
            assertEquals(1, summary.disclosure.bodySize)
        }
    }

    @Test
    fun consecutiveTablesKeepSeparateControlsAndSearchTargets() {
        val first = "<details><summary>One</summary>File | Size\n--- | ---\nAPK | 12</details>"
        val second = "<details><summary>Two</summary>File | Size\n--- | ---\nAAB | 10</details>"
        val source = "$first\n$second\nAfter"
        assertExcerpt(source, "Two", "Two", 0)
        assertExcerpt(source, "AAB", "AAB", 0)
        assertExcerpt(source, "After", "After", 0)
    }

    @Test
    fun aQuotedLineAfterTheCloserCannotBecomeALinkTitle() {
        val start = "<details><summary>Build</summary>\n[Download][apk]\n\n"
        val address = "[apk]: https://example.com/app.apk"
        val source = "$start$address</details>\r\n\"After\""
        assertExcerpt(source, "After", "\"After\"", 1)
        val escaped = "$start$address\\</details>\nStill inside\n</details>\nAfter"
        val summary = parseHistoryMarkdownDocument(escaped).firstChild as MarkdownSummary
        assertEquals(3, summary.disclosure.bodySize)
        assertExcerpt(escaped, "After", "After", 0)
    }

    @Test
    fun inlineHtmlAtTheEndOfADisclosureKeepsTheNextSearchTargetsSeparate() {
        val start = "<details><summary>Example</summary>"
        val after = "<kbd>\n**After**\n</kbd>\n<details><summary>Next</summary>Done</details>"
        for (gap in listOf("", "\r\n")) {
            val source = "$start<img src=\"a.png\">$gap</details>\n$after"
            assertExcerpt(source, "a.png", "<img src=\"a.png\">", 10)
            assertExcerpt(source, "After", " After", 1)
            assertExcerpt(source, "Next", "Next", 0)
        }
    }

    @Test
    fun rawHtmlAfterADisclosureKeepsItsImageAndFootnoteSyntaxLiteral() {
        val example = "<span>\n![Example](image.png)[^a]\n</span>"
        val next = "<details><summary>Next</summary>Done</details>"
        for (gap in listOf("", "\n")) {
            val source =
                "<details><summary>Check</summary>Body$gap</details>\n$example\n\n$next\n\n[^a]: Note"
            assertExcerpt(source, "Example", example, example.indexOf("Example"))
            assertExcerpt(source, "Next", "Next", 0)
            val document = parseHistoryMarkdownDocument(source)
            assertTrue(document.markdownImages().none())
            assertTrue(document.footnoteReferences().none())
        }
    }

    @Test
    fun aClosingTagInCodeCannotBlockTheActualEndAfterAnInlineTag() {
        val source =
            "<details><summary>Check</summary>\n<img src=\"a.png\">\n" +
                "~~~html\n</details>\n~~~\n</details>\n**After**"
        assertEquals("</details>\n", conversationMarkdownCode(source, "2")?.text)
        assertExcerpt(source, "After", "After", 0)
    }

    @Test
    fun displayDelimitersCannotPairAcrossSectionsRegardlessOfCloserPlacement() {
        val next = "<details><summary>Next</summary>\nSecond\n$$"
        val endings = listOf("</details>", "\n</details>")
        for (body in listOf("$$", "$$\nFirst")) {
            for (firstEnd in endings) {
                val prefix = "<details><summary>Cost</summary>\n$body$firstEnd\r\nAfter\r\n$next"
                assertExcerpt(prefix, "After", "After", 0)
                for (lastEnd in endings) {
                    val source = prefix + lastEnd
                    assertExcerpt(source, "After", "After", 0)
                    assertExcerpt(source, "Next", "Next", 0)
                }
            }
        }
    }

    @Test
    fun aPairOfBackslashesLeavesTheClosingTagActive() {
        val source = "<details><summary>Cost</summary>\n$$\nValue\\\\</details>\nAfter\n\n$$"
        assertExcerpt(source, "Cost", "Cost", 0)
        assertExcerpt(source, "After", "After", 0)
    }

    @Test
    fun markersInFormulasKeepTheFormulaAndTheFollowingHit() {
        val formulas =
            listOf(
                "\\[\nValue \\</details>\n\\]",
                "$$\n\\text{Value </details>}\n$$",
                "$$\nValue \\</details>\n\\text{</details>}\n$$",
                "$$\n<details>\nValue\n$$",
            )
        for (formula in formulas) {
            for (gap in listOf("", "\n")) {
                val source = "<details><summary>Example</summary>\n$formula$gap</details>\nAfter"
                assertExcerpt(source, "Example", "Example", 0)
                assertExcerpt(source, "Value", formula, formula.indexOf("Value"))
                assertExcerpt(source, "After", "After", 0)
            }
        }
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
    fun escapedTablePipesKeepFollowingMatchesWhole() {
        val row = "| Review | Mobile \\| Web \\| **approval** owner |"
        val quoted = "> | Phase | Notes |\n> | --- | --- |\n> | QA | Web \\| **approval** ready |"
        assertExcerpt(
            "| Phase | Schedule |\n| --- | --- |\n$row",
            "approval",
            "Mobile | Web | approval owner",
            15,
        )
        assertExcerpt(quoted, "approval", "Web | approval ready", 6)
    }

    @Test
    fun visibleAutolinkTextKeepsItsLiteralEntityNameInATable() {
        val source = "| Summary |\n| --- |\n| <https://example.org/?q=&amp;> \\| Details |"
        val text = "https://example.org/?q=&amp; | Details"
        assertExcerpt(source, "amp", text, text.indexOf("amp"))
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

    private fun assertExcerpt(source: String, keyword: String, text: String, offset: Int) {
        val start = source.indexOf(keyword)
        val excerpt =
            workspaceSearchMarkdownExcerpt(source, listOf(start until start + keyword.length))
        assertEquals(source, text, excerpt.text)
        assertEquals(source, listOf(offset until offset + keyword.length), excerpt.ranges)
    }
}
