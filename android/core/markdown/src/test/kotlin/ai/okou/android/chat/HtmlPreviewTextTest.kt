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
    fun chartLabelsStaySeparateAndExcludeHiddenSvgContent() {
        val html =
            """
            <svg width="320" height="48">
              <metadata>chart-metadata</metadata>
              <defs><text>Template</text></defs>
              <g display="none"><text>Draft</text></g>
              <text visibility="hidden">Unpublished</text>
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
