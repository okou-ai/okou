package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class HtmlPreviewTextTest {
    private fun copy(markdown: String, streaming: Boolean = false) =
        parseHistoryMarkdownDocument(markdown)
            .markdownForCopy(MarkdownCopyHooks("Image"), streaming = streaming, htmlPreview = true)

    @Test
    fun openFenceContributesNothingUntilItClosesOrTheStreamStops() {
        val html = "<p>Quarterly sales</p>"
        val opening = "Before\n```html-preview\n$html"
        fun find(source: String, streaming: Boolean) =
            markdownBlocks(source, htmlPreview = true, requireUrlTerminator = streaming)
                .markdownFindPassages()
                .last()
                .text

        assertEquals("Before", copy(opening, streaming = true))
        assertEquals("", find(opening, streaming = true))
        val complete = "$opening\n```"
        assertEquals("Before\n\nQuarterly sales", copy(complete, streaming = true))
        assertEquals("Quarterly sales", find(complete, streaming = true))
        assertEquals("Before\n\n$html", copy(opening))
        assertEquals(html, find(opening, streaming = false))
    }

    @Test
    fun imageOnlyPreviewOmitsMarkupButRejectedDocumentKeepsCode() {
        val image = "<img src=\"data:image/png;base64,dGVzdA==\">"
        val rejected = "<script>notify()</script>"
        val markdown = "```html-preview\n$image\n```\n\n```html-preview\n$rejected\n```"
        val blocks = markdownBlocks(markdown, showCode = true, htmlPreview = true)

        assertEquals(rejected, copy(markdown))
        assertEquals(listOf("", rejected), blocks.markdownFindPassages().map { it.text.trimEnd() })
        assertEquals("$image\n", blocks.codeAt("0")?.source?.text)
    }

    @Test
    fun textlessPreviewsDoNotLeaveQuoteOrListMarkersInTheCopy() {
        val image = "<img src=\"data:image/png;base64,dGVzdA==\">"
        val quote = "> ~~~html-preview\n> $image\n> ~~~"
        assertEquals("", copy(quote))
        assertEquals("Before\n\nAfter", copy("Before\n\n$quote\n\nAfter"))
        assertEquals("After", copy("> - ~~~html-preview\n>   $image\n>   ~~~\n\nAfter"))
        assertEquals("2. Sales", copy("1. ~~~html-preview\n   $image\n   ~~~\n2. Sales"))
        assertEquals("│ Sales", copy("$quote\n>\n> Sales"))
    }

    @Test
    fun quotedPreviewKeepsItsMarkerOnlyWhenThereIsContentToCopy() {
        val opening = "Before\n\n> ~~~html-preview\n> <p>Sales</p>"
        assertEquals("Before", copy(opening, streaming = true))
        assertEquals("Before\n\n│ Sales", copy("$opening\n> ~~~", streaming = true))
        assertEquals("Before\n\n│ <p>Sales</p>", copy(opening))
    }

    @Test
    fun onlyContainersWithContentContributeMarkersAndNumbersKeepTheirPositions() {
        assertEquals("After", copy(">\n\nAfter"))
        assertEquals("2. Sales", copy("1.\n2. Sales"))
        assertEquals("│ [x] Done", copy("> -\n> - [x] Done"))
        assertEquals("│ 3. [ ] Sales\n4. Tax", copy("> 3. [ ] Sales\n> 4. Tax"))
    }

    @Test
    fun deferredQuoteMarkersPreserveTableCellsAndExplicitBreaks() {
        val hidden = "> ~~~html-preview\n> <p style='display:none'>Draft</p>\n> ~~~\n>\n"
        assertEquals(
            "│ Name\tValue\nSales\t",
            copy(hidden + "> | Name | Value |\n> |--|--|\n> | Sales | |"),
        )
        assertEquals("│ Sales\n", copy(hidden + "> Sales<br>"))
    }

    @Test
    fun stylesheetHidingUsesTheMatchingSelectorsPriorityAndSourceOrder() {
        val html =
            """
            <style>
              #net, .metric { display: block }
              .report > .metric { display: none }
              .draft { visibility: hidden !important }
            </style>
            <style>.metric { display: none }</style>
            <div class="report">
              <div class="metric" id="net">Sales</div>
              <div class="metric">Internal</div>
              <div class="draft" style="visibility:visible">Draft</div>
            </div>
            <p class="metric">Previous</p>
            """
                .trimIndent()
        assertPreviewCopyAndFind("Sales", html)
    }

    @Test
    fun inlineHidingCanBeOverriddenInDeclarationOrderUnlessImportant() {
        assertPreviewCopyAndFind(
            "Sales Final",
            """<p>Sales</p><p style="display:none;display:block">Final</p>
                <p style="display:none!important;display:block">Draft</p>
                <p style="display:none;display:invalid">Old</p>""",
        )
    }

    @Test
    fun malformedOrConditionalRulesDoNotTurnAPreviewBackIntoCode() {
        assertPreviewCopyAndFind(
            "Sales",
            """
            <style>
              @import "https://example.invalid/theme.css";
              .value:hover { display:none }
              main > .report .draft { color: ; display:none }
            </style>
            <div class="report"><span class="value">Sales</span><span class="draft">Old</span></div>
            """
                .trimIndent(),
        )
    }

    @Test
    fun offscreenTextUsesUnconditionalStylesAtEveryWidth() {
        assertPreviewCopyAndFind(
            "Q4",
            """
            <style>
              .wide { display: none }
              @media (min-width:480px) { .wide { display:block } .compact { display:none } }
            </style>
            <style media="print">.compact { display:none }</style>
            <p class="compact">Q4</p><p class="wide">Fourth quarter</p>
            """
                .trimIndent(),
        )
    }

    @Test
    fun displayNoneSuppressesTheSubtreeButChildrenCanRestoreVisibility() {
        assertPreviewCopyAndFind(
            "Sales",
            """
            <div style="display:none"><span style="display:block">Internal</span></div>
            <div style="visibility:hidden">Draft <span>Old</span>
              <b style="visibility:visible">Sales</b>
            </div>
            """
                .trimIndent(),
        )
    }

    @Test
    fun flexGridAndBlockBoundariesSeparateLabelsWithoutBreakingInlineWords() {
        assertPreviewCopyAndFind(
            "Sales 42 Tax 3 Net 39",
            """
            <style>.metric { display:flex } .value { display:block }</style>
            <div class="metric"><span>Sa<b>les</b></span><span>42</span></div>
            <div style="display:grid"><span>Tax</span><span>3</span></div>
            <span>Net</span><span class="value">39</span>
            """
                .trimIndent(),
        )
    }

    @Test
    fun inlineAmountsStayTogetherWithoutChangingOtherBlocksOrGridItems() {
        assertPreviewCopyAndFind(
            "Sales 1,200.00 Tax 42% Net 39",
            """
            <style>.amount div, .percent, .grid span { display:inline }</style>
            <div>Sales</div><div class="amount"><div>1,</div><div>200</div><div>.00</div></div>
            <div>Tax</div><div>42<div class="percent">%</div></div>
            <div class="grid" style="display:grid"><span>Net</span><span>39</span></div>
            """
                .trimIndent(),
        )
    }

    @Test
    fun authorDisplayCanRevealAnOtherwiseHiddenLabel() {
        assertPreviewCopyAndFind(
            "Sales Final",
            """
            <style>.shown { display:block }</style>
            <div hidden class="shown">Sales</div><div hidden>Draft</div>
            <p hidden style="display:inline">Final</p>
            <div hidden class="shown" style="display:none">Stale</div>
            """
                .trimIndent(),
        )
    }

    @Test
    fun chartLabelsStaySeparateAndExcludeHiddenSvgContent() {
        val html =
            """
            <svg width="320" height="48">
              <style>.unused { display:none }</style>
              <metadata>chart-metadata</metadata>
              <text class="unused">Previous</text>
              <defs><text>Template</text></defs>
              <g display="none"><text>Draft</text></g>
              <text visibility="HIDDEN">Unpublished</text>
              <text y="20">Sales</text><text x="200" y="20"><tspan>T</tspan><tspan>ax</tspan></text>
            </svg>
            """
                .trimIndent()
        assertPreviewCopyAndFind("Sales Tax", html)
    }

    @Test
    fun staticPreviewOmitsDocumentTitlesSuggestionsAndUnopenedPopovers() {
        val html =
            """
            <h2>Regions</h2>
            <title>Dashboard metadata</title>
            <input list="regions">
            <datalist id="regions"><option>Draft West</option><option>Draft East</option></datalist>
            <aside popover>Filter suggestions</aside>
            <p>North</p>
            """
                .trimIndent()
        assertPreviewCopyAndFind("Regions North", html)
    }

    @Test
    fun staticPreviewKeepsSummariesAndOnlyShowsOpenContent() {
        val html =
            """
            <details><summary>Totals</summary>Folded</details>
            <dialog>Pending</dialog>
            <details open><summary>Label</summary>Available</details>
            """
                .trimIndent()
        assertPreviewCopyAndFind("Totals Label Available", html)
    }

    @Test
    fun hidingTheSummaryDoesNotPromoteFoldedContent() {
        assertPreviewCopyAndFind(
            "Sales",
            """
            <details><summary hidden>Old</summary><summary>Folded</summary>Draft</details>
            <details>
              <summary style="display:none">Old</summary><summary>Folded</summary>
            </details>
            <p>Sales</p>
            """
                .trimIndent(),
        )
    }

    private fun assertPreviewCopyAndFind(expected: String, html: String) {
        val markdown = "```html-preview\n$html\n```"
        assertEquals(expected, copy(markdown))
        assertEquals(
            listOf(MarkdownFindPassage(0, expected)),
            markdownBlocks(markdown, htmlPreview = true).markdownFindPassages(),
        )
    }

    @Test
    fun previewBesideAnInlineImageKeepsBothFindTargetsAndOriginalCode() {
        val source = "<p>Revenue</p>\r\n"
        val markdown =
            "> ![Chart](/artifacts/chart.png)\r\n>\r\n> ~~~html-preview\r\n> ${source}> ~~~"
        val blocks =
            markdownBlocks(
                markdown,
                inlineImages = true,
                showCode = true,
                htmlPreview = true,
                parseHooks = MarkdownParseHooks(resolveInlineImage = { it }),
            )

        assertEquals(
            listOf(MarkdownFindPassage(0, "Chart", "0/0/0"), MarkdownFindPassage(0, "Revenue")),
            blocks.markdownFindPassages(),
        )
        assertEquals(source, conversationMarkdownCode(markdown, "0/1")?.text)
    }
}
