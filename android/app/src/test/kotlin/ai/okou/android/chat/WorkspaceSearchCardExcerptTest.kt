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

    private fun String.match(term: String): IntRange = checkNotNull(Regex(term).find(this)).range
}
