package ai.okou.android.chat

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
        assertEquals(SearchMessageExcerpt(visible.text, emptyList(), matches.first()), hidden)
    }

    @Test
    fun splitPropertiesKeepTheVisiblePickerAndWorkflowStepOffsets() {
        val source = card.replace("\"label\":\"Brief\"", "\"label\"\r\n  :\r\n  \"Brief\"")
        val matches = Regex("Brief").findAll(source).map { it.range }.toList()
        assertEquals(
            SearchMessageExcerpt("📋 Plan Brief Long", listOf(8..12), matches.last()),
            workspaceSearchMessageExcerpt(source, matches),
        )

        val saved = recap.replace("\"title\":", "\"title\":\n    ")
        val range = saved.match("changes")
        val excerpt = workspaceSearchMessageExcerpt(saved, listOf(range))
        assertEquals(listOf("changes"), excerpt.ranges.map { excerpt.text.substring(it) })
        assertEquals(range, excerpt.sourceRange)
    }

    @Test
    fun anOverwrittenPropertyCannotSupplyOffsetsForTheDecodedTitle() {
        for (key in listOf("title", "\\u0074itle")) {
            val source =
                card.replace("\"📋 Plan\"", "\"Old\",\"$key\":\"\\u004Fld\"") + "\n\nOld plan."
            val matches = Regex("Old").findAll(source).map { it.range }.toList()
            assertEquals(
                SearchMessageExcerpt("Old plan.", listOf(0..2), matches.last()),
                workspaceSearchMessageExcerpt(source, matches),
            )
        }
    }

    @Test
    fun savedTitleKeepsTheSpacingUsedByTheRecapDecoder() {
        val source = recap.replace("Morning digest", " Morning digest ")
        val range = source.match("digest")
        val excerpt = workspaceSearchMessageExcerpt(source, listOf(range))
        assertEquals(listOf("digest"), excerpt.ranges.map { excerpt.text.substring(it) })
        assertEquals(range, excerpt.sourceRange)
    }

    @Test
    fun decodedFenceNamesAndEscapedTitlesUseTheValidatedCardText() {
        val source =
            card.replace("okou-options", "okou&#45;options").replace("Plan", "A \\\"Plan\\\"")
        val hidden = source.match("Draft")
        assertEquals(
            SearchMessageExcerpt("📋 A \"Plan\" Brief Long", emptyList(), hidden),
            workspaceSearchMessageExcerpt(source, listOf(hidden)),
        )
    }

    @Test
    fun aButtonOrRepeatedLabelCannotSupplyOffsetsForAnotherChoice() {
        val escaped = card.replace("\"label\":\"Brief\"", "\"label\":\"\\u0046ast\"")
        for (source in listOf(escaped.replace("Use it", "Fast"), escaped.replace("Long", "Fast"))) {
            val message = "$source\n\nFast delivery."
            val matches = Regex("Fast").findAll(message).map { it.range }.toList()
            assertEquals(
                SearchMessageExcerpt("Fast delivery.", listOf(0..3), matches.last()),
                workspaceSearchMessageExcerpt(message, matches),
            )
        }
    }

    @Test
    fun workflowStepsKeepTheirSourceOffsetsAndHiddenFieldsOnlyProvideContext() {
        val range = recap.match("changes")
        val excerpt = workspaceSearchMessageExcerpt(recap, listOf(range))
        assertEquals("Morning digest daily Fetch changes Read reports", excerpt.text)
        assertEquals(listOf("changes"), excerpt.ranges.map { excerpt.text.substring(it) })
        assertEquals(range, excerpt.sourceRange)

        for (term in listOf("workflowId", "000000000801", "flowchart")) {
            val hidden = recap.match(term)
            assertEquals(
                SearchMessageExcerpt(excerpt.text, emptyList(), hidden),
                workspaceSearchMessageExcerpt(recap, listOf(hidden)),
            )
        }
    }

    @Test
    fun diagramSourceNeverTakesPrecedenceOverReadableText() {
        val diagram = "> ~~~Mermaid example\n> flowchart LR; A[Draft]-->B\n> ~~~"
        val hidden = diagram.match("Draft")
        assertEquals(
            SearchMessageExcerpt("Mermaid", emptyList(), hidden),
            workspaceSearchMessageExcerpt(diagram, listOf(hidden)),
        )
        for (prefix in listOf(diagram, card)) {
            val source = "$prefix\n\nReview **Draft** now."
            val ranges = Regex("Draft").findAll(source).map { it.range }.toList()
            val excerpt = workspaceSearchMessageExcerpt(source, ranges)
            assertEquals(
                SearchMessageExcerpt("Review Draft now.", listOf(7..11), ranges.last()),
                excerpt,
            )
            val target =
                parseSearchMarkdown(source)
                    .workspaceSearchReadingBlock(checkNotNull(excerpt.sourceRange))
            assertEquals("1", target?.first)
        }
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
                SearchMessageExcerpt(text, emptyList(), null),
                workspaceSearchMessageExcerpt(source, emptyList()),
            )
        }
    }

    @Test
    fun literalExamplesKeepTheirBodyAndHighlight() {
        for ((source, body) in
            listOf(
                "```json\n$options\n```" to options,
                card.prependIndent("> ") to options,
                card.removeSuffix("```") to options,
                "```okou-options\n{\"title\":\"Example\"}\n```" to """{"title":"Example"}""",
                "Example\n\n$recap" to workflow,
            )) {
            val range = source.match("title")
            assertEquals(
                SearchMessageExcerpt(body, listOf(body.match("title")), range),
                workspaceSearchMessageExcerpt(source, listOf(range)),
            )
        }
    }

    @Test
    fun previewShowsOnlyReadableTextAndKeepsHiddenHitsOnTheOriginalBlock() {
        val source =
            "Intro\n\n```html-preview\n<style>.hero { color:red }</style><p>Roadmap</p>" +
                "<script>notify()</script><p hidden>Draft</p>\n```"
        val visible = source.match("Roadmap")
        assertEquals(
            SearchMessageExcerpt("Roadmap", listOf(0..6), visible),
            workspaceSearchMessageExcerpt(source, listOf(visible), htmlPreviewEnabled = true),
        )
        for (keyword in listOf("hero", "notify", "Draft")) {
            val hidden = source.match(keyword)
            val excerpt =
                workspaceSearchMessageExcerpt(source, listOf(hidden), htmlPreviewEnabled = true)
            assertEquals(SearchMessageExcerpt("Roadmap", emptyList(), hidden), excerpt)
            assertEquals(
                "1",
                parseSearchMarkdown(source)
                    .workspaceSearchReadingBlock(checkNotNull(excerpt.sourceRange))
                    ?.first,
            )
        }
    }

    @Test
    fun nestedPreviewKeepsTheIndexedOccurrenceAfterDecodingAndCollapsingSpaces() {
        val source =
            "> ~~~html-preview\r\n> <p title='Sales'>📈 Sales &amp;\r\n>    Sales</p>\r\n> ~~~"
        val matches = Regex("Sales").findAll(source).map { it.range }.toList()
        val text = "📈 Sales & Sales"
        val selected = listOf(matches.first(), matches.last())
        val excerpt = workspaceSearchMessageExcerpt(source, selected, htmlPreviewEnabled = true)
        assertEquals(SearchMessageExcerpt(text, listOf(11..15), matches.last()), excerpt)
        assertEquals(
            "0/0",
            parseSearchMarkdown(source)
                .workspaceSearchReadingBlock(checkNotNull(excerpt.sourceRange))
                ?.first,
        )
        for (hidden in listOf(matches.first(), source.match("amp"))) {
            assertEquals(
                SearchMessageExcerpt(text, emptyList(), hidden),
                workspaceSearchMessageExcerpt(source, listOf(hidden), htmlPreviewEnabled = true),
            )
        }
    }

    @Test
    fun aLaterVisibleMatchWinsOverHiddenPreviewText() {
        val preview = "```html-preview\n<details><summary>Plan</summary>Draft</details>\n```"
        val source = "$preview\n\nReview **Draft** now."
        val matches = Regex("Draft").findAll(source).map { it.range }.toList()
        val excerpt = workspaceSearchMessageExcerpt(source, matches, htmlPreviewEnabled = true)
        assertEquals(
            SearchMessageExcerpt("Review Draft now.", listOf(7..11), matches.last()),
            excerpt,
        )
        assertEquals(
            "1",
            parseSearchMarkdown(source)
                .workspaceSearchReadingBlock(checkNotNull(excerpt.sourceRange))
                ?.first,
        )
    }

    @Test
    fun visiblePreviewAfterHiddenCssUsesItsOwnBlockAndOriginalLineOffsets() {
        val first =
            "```html-preview\n<style>.draft{display:none}</style><p>Plan</p><p class='draft'>发布</p>\n```"
        val second = "1. ~~~html-preview\r\n   <p>📅 &#x26;\r\n\r\n    发布</p>\r\n   ~~~"
        val source = "$first\n\n$second"
        val matches = Regex("发布").findAll(source).map { it.range }.toList()
        val excerpt = workspaceSearchMessageExcerpt(source, matches, htmlPreviewEnabled = true)
        assertEquals(SearchMessageExcerpt("📅 & 发布", listOf(5..6), matches.last()), excerpt)
        assertEquals(
            "1/0/0",
            parseSearchMarkdown(source)
                .workspaceSearchReadingBlock(checkNotNull(excerpt.sourceRange))
                ?.first,
        )
        assertEquals(
            SearchMessageExcerpt("Plan", emptyList(), null),
            workspaceSearchMessageExcerpt(first, emptyList(), htmlPreviewEnabled = true),
        )
    }

    @Test
    fun chartLabelsKeepTheirPositionsInDisplayOrder() {
        val source =
            "```html-preview\n<svg><defs><text id='a'>Sales</text></defs>" +
                "<text hidden>Sales</text><text>Q4</text><use href='#a'/><use href='#a'/></svg>\n```"
        val matches = Regex("Sales").findAll(source).map { it.range }.toList()
        assertEquals(
            SearchMessageExcerpt("Q4 Sales Sales", listOf(3..7, 9..13), matches.first()),
            workspaceSearchMessageExcerpt(source, matches, htmlPreviewEnabled = true),
        )
    }

    @Test
    fun chartCdataMapsTheLiteralLabelWithoutItsDelimiters() {
        val source =
            "~~~html-preview\n<p hidden>Sales</p><svg><text><![CDATA[Q4 &amp;\nSales]]></text></svg>\n~~~"
        val text = "Q4 &amp; Sales"
        val matches = Regex("Sales").findAll(source).map { it.range }.toList()
        assertEquals(
            SearchMessageExcerpt(text, listOf(text.match("Sales")), matches.last()),
            workspaceSearchMessageExcerpt(source, matches, htmlPreviewEnabled = true),
        )
        val delimiter = source.match("CDATA")
        assertEquals(
            SearchMessageExcerpt(text, emptyList(), delimiter),
            workspaceSearchMessageExcerpt(source, listOf(delimiter), htmlPreviewEnabled = true),
        )
    }

    @Test
    fun onlyTheDecodedPartOfAnEntityIsExcludedFromTheHighlight() {
        val source = "~~~html-preview\n<p>&copy2026 &notin; Roadmap</p>\n~~~"
        val matches =
            listOf(source.match("copy2026"), source.match("notin"), source.match("Roadmap"))
        val text = "©2026 ∉ Roadmap"
        assertEquals(
            SearchMessageExcerpt(
                text,
                listOf(text.match("2026"), text.match("Roadmap")),
                matches.first(),
            ),
            workspaceSearchMessageExcerpt(source, matches, htmlPreviewEnabled = true),
        )
    }

    @Test
    fun aTextlessPreviewContributesNoMarkupEvenWhenItIsTheOnlyContext() {
        val image = "```html-preview\n<img src='chart.png'>\n```"
        val hidden = image.match("chart")
        for (context in listOf("", "Report")) {
            assertEquals(
                SearchMessageExcerpt(context, emptyList(), hidden),
                workspaceSearchMessageExcerpt(
                    "$image\n\n$context",
                    listOf(hidden),
                    htmlPreviewEnabled = true,
                ),
            )
        }
    }

    @Test
    fun onlyClosedEnabledAndAcceptedPreviewFencesReplaceCode() {
        val html = "<p class='hero'>Roadmap</p>"
        val preview = "```html-preview\n$html\n```"
        val rejected = "<script>hero()</script>"
        for ((source, body, enabled) in
            listOf(
                Triple(preview, html, false),
                Triple(preview.replace("html-preview", "html"), html, true),
                Triple(preview.replace("html-preview", "html-preview example"), html, true),
                Triple(preview.removeSuffix("```"), html, true),
                Triple(preview.replace(html, rejected), rejected, true),
            )) {
            val range = source.match("hero")
            assertEquals(
                SearchMessageExcerpt(body, listOf(body.match("hero")), range),
                workspaceSearchMessageExcerpt(source, listOf(range), enabled),
            )
        }
    }

    private fun String.match(term: String): IntRange = checkNotNull(Regex(term).find(this)).range
}
