package ai.okou.android.chat

import ai.okou.android.chat.SearchMessageExcerpt as Excerpt
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceSearchCardExcerptTest {
    private val options =
        """{"title":"📋 Plan","options":[{"id":"Brief","label":"Brief","preview":"Draft"},{"id":"two","label":"Long","preview":"Other draft"}],"actions":[{"type":"confirm","label":"Use it"}]}"""
    private val card = "```okou-options\r\n$options\r\n```"
    private val workflow =
        """{"version":1,"workflowId":"b0000000-0000-4000-a000-000000000801","name":"daily","displayName":"Morning digest","recap":{"steps":[{"title":" Fetch changes ","description":"Read reports"}],"outputs":[],"mermaid":"flowchart LR; A-->B"}}"""
    private val recap = "```workflow-recap\n$workflow\n```"

    @Test
    fun optionsHighlightThePickerLabelEvenWhenTheIdMatchesFirst() {
        val matches = Regex("Brief").findAll(card).map { it.range }.toList()
        val visible = workspaceSearchMessageExcerpt(card, matches)

        assertEquals("📋 Plan Brief Long", visible.text)
        assertEquals(listOf(8..12), visible.ranges)
        assertEquals(matches.last(), visible.sourceRange)

        val hidden = workspaceSearchMessageExcerpt(card, listOf(matches.first()))
        assertEquals(Excerpt(visible.text, emptyList(), matches.first()), hidden)
    }

    @Test
    fun savedTitleKeepsTheSpacingUsedByTheRecapDecoder() {
        assertWorkflowMatch(recap.replace("Morning digest", " Morning digest "), "digest")
    }

    @Test
    fun decodedFenceNamesAndEscapedTitlesUseTheValidatedCardText() {
        val source =
            card.replace("okou-options", "okou&#45;options").replace("Plan", "A \\\"Plan\\\"")
        assertHiddenMatch(source, "Draft", "📋 A \"Plan\" Brief Long")
    }

    @Test
    fun workflowStepsKeepTheirSourceOffsetsAndHiddenFieldsOnlyProvideContext() {
        val excerpt = assertWorkflowMatch(recap, "changes")
        assertEquals("Morning digest daily Fetch changes Read reports", excerpt.text)

        for (term in listOf("workflowId", "000000000801", "flowchart")) {
            assertHiddenMatch(recap, term, excerpt.text)
        }
    }

    @Test
    fun diagramSourceNeverTakesPrecedenceOverReadableText() {
        val diagram = "> ~~~Mermaid example\n> flowchart LR; A[Draft]-->B\n> ~~~"
        assertHiddenMatch(diagram, "Draft", "Mermaid")
        for (prefix in listOf(diagram, card)) assertLaterDraft(prefix)
    }

    @Test
    fun missingRangesUseReadableContextForEachCard() {
        for ((source, text) in
            listOf(
                card to "📋 Plan Brief Long",
                recap to "Morning digest daily Fetch changes Read reports",
                "```mermaid\ngraph TD; A-->B\n```" to "Mermaid",
            )) {
            assertEquals(
                Excerpt(text, emptyList(), null),
                workspaceSearchMessageExcerpt(source, emptyList()),
            )
        }
    }

    @Test
    fun aLaterVisibleMatchWinsOverHiddenPreviewText() {
        val preview = "```html-preview\n<details><summary>Plan</summary>Draft</details>\n```"
        assertLaterDraft(preview)
    }

    private fun assertLaterDraft(prefix: String) {
        val source = "$prefix\n\nReview **Draft** now."
        val matches = Regex("Draft").findAll(source).map { it.range }.toList()
        val excerpt = workspaceSearchMessageExcerpt(source, matches)
        assertEquals(Excerpt("Review Draft now.", listOf(7..11), matches.last()), excerpt)
        assertEquals("1", excerpt.readingBlock(source))
    }

    @Test
    fun chartLabelsKeepTheirPositionsInDisplayOrder() {
        val source =
            "```html-preview\n<svg><defs><text id='a'>Sales</text></defs>" +
                "<text hidden>Sales</text><text>Q4</text><use href='#a'/><use href='#a'/></svg>\n```"
        val matches = Regex("Sales").findAll(source).map { it.range }.toList()
        val expected = Excerpt("Q4 Sales Sales", listOf(3..7, 9..13), matches.first())
        assertEquals(expected, previewExcerpt(source, matches))
    }

    @Test
    fun onlyTheDecodedPartOfAnEntityIsExcludedFromTheHighlight() {
        val source = "~~~html-preview\n<p>&copy2026 &notin; Roadmap</p>\n~~~"
        val matches =
            listOf(source.match("copy2026"), source.match("notin"), source.match("Roadmap"))
        val text = "©2026 ∉ Roadmap"
        val expected =
            Excerpt(text, listOf(text.match("2026"), text.match("Roadmap")), matches.first())
        assertEquals(expected, previewExcerpt(source, matches))
    }

    @Test
    fun aTextlessPreviewContributesNoMarkupEvenWhenItIsTheOnlyContext() {
        val image = "```html-preview\n<img src='chart.png'>\n```"
        val hidden = image.match("chart")
        for (context in listOf("", "Report")) {
            assertEquals(
                Excerpt(context, emptyList(), hidden),
                previewExcerpt("$image\n\n$context", listOf(hidden)),
            )
        }
    }

    private fun previewExcerpt(source: String, matches: List<IntRange>) =
        workspaceSearchMessageExcerpt(source, matches)

    private fun assertWorkflowMatch(source: String, term: String): Excerpt {
        val range = source.match(term)
        val excerpt = workspaceSearchMessageExcerpt(source, listOf(range))
        assertEquals(listOf(term), excerpt.ranges.map { excerpt.text.substring(it) })
        assertEquals(range, excerpt.sourceRange)
        return excerpt
    }

    private fun assertHiddenMatch(source: String, term: String, expected: String) {
        val range = source.match(term)
        assertEquals(
            Excerpt(expected, emptyList(), range),
            workspaceSearchMessageExcerpt(source, listOf(range)),
        )
    }

    private fun Excerpt.readingBlock(source: String) =
        parseSearchMarkdown(source).workspaceSearchReadingBlock(checkNotNull(sourceRange))?.first

    private fun String.match(term: String): IntRange = checkNotNull(Regex(term).find(this)).range
}
