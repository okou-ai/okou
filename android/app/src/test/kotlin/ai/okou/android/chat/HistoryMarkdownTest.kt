package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryMarkdownTest {
    @Test
    fun onlyActionableArtifactLinksJoinTheReplyGallery() {
        val video = "/artifacts/recording1.mp4"
        val body =
            """
            | Recording | More |
            | --- | --- |
            | $video | [Web](https://example.org/demo.mp4) |
            | [Unsafe](/folder/../artifacts/unsafe0001.mp4) | `/artifacts/sample0001.mp4` |

            [![Chart](/artifacts/frames0001.png)](/artifacts/detail0001.pdf)

            [ ![Poster](/artifacts/poster0001.png) ](/artifacts/trailer001.mp4)
            """
                .trimIndent()
        val reply = reply(body, runId = "run")
        val markdown = ReplyMarkdown(reply.blocks, interactiveLinks = true)
        fun sources(enabled: Boolean) =
            markdown.previewPages(reply.id, reply.id) { enabled }.map { it.second.source }
        assertEquals(listOf(video), sources(true))
        assertEquals(emptyList<String>(), sources(false))
    }

    @Test
    fun imageArtifactCardsFromCollapsedTablesAreDeduplicatedAgainstTheLatestTable() {
        val chart = "https://a.okou.io/aaaaaaaaaa.png"
        val diagram = "https://a.okou.io/bbbbbbbbbb.png"
        val earlier =
            reply(
                """
                | [Chart]($chart) | Result |
                | --- | --- |
                | [Diagram]($diagram) | [Report](/artifacts/cccccccccc.pdf) |
                | [Chart again]($chart) | |
                """
                    .trimIndent(),
                id = "earlier",
                runId = "run-1",
            )
        val candidates = earlierReplyArtifacts(listOf(earlier))
        assertEquals(
            listOf(ReplyArtifact(chart, "Chart"), ReplyArtifact(diagram, "Diagram")),
            candidates,
        )

        val latest =
            HistoryBlock(
                HistoryBlockKind.Text,
                """
                | Result |
                | --- |
                | [Latest chart]($chart) |
                """
                    .trimIndent(),
            )
        assertEquals(
            ReplyArtifactGroup(listOf(ReplyArtifact(diagram, "Diagram"))),
            ReplyMarkdown(listOf(latest), interactiveLinks = true, earlier = candidates).footer,
        )
    }

    @Test
    fun workspaceSearchUsesTheReportedUtf16RangeInTheOriginalMarkdown() {
        val word = "截止时间"
        val indexed = "💬 First **$word**.\r\n\r\n$word from the second paragraph."
        val prefix = "\r\n".repeat(10) + '\uFEFF'
        val reply = reply("$prefix$indexed \r\n")
        val start = indexed.lastIndexOf(word)
        val target =
            reply.workspaceSearchTarget(start until start + word.length, inlineImages = true)
        assertEquals("1", target.markdownBlockPath)
        assertEquals(0, target.bodyIndex)
        assertNull(target.markdownImage)

        val messageOnly = reply.workspaceSearchTarget(null, inlineImages = true)
        assertEquals(reply.id, messageOnly.id)
        assertNull(messageOnly.markdownBlockPath)
    }

    @Test
    fun workspaceSearchUsesTheExactInlineImageWithADuplicateDescription() {
        val image = "![Release plan](https://example.com/plan.png)"
        val source = "Status\n\n$image before $image."
        val start = source.lastIndexOf("Release")
        val range = start until start + "Release".length
        val reply = reply(source)

        val target = reply.workspaceSearchTarget(range, inlineImages = true)
        assertEquals("1", target.markdownBlockPath)
        assertEquals("1/1", target.markdownImage)
        assertNull(reply.workspaceSearchTarget(range, inlineImages = false).markdownImage)
    }

    @Test
    fun workspaceSearchOpensAnImageAfterEscapedPipesInTheSameCell() {
        val source =
            "Read the [plan](https://example.org/Release).\n\n" +
                "| Phase | Schedule |\n| --- | --- |\n" +
                "| Review | ${"\\| ".repeat(24)}![Release chart](/artifacts/launch) |"
        val ranges = Regex("Release").findAll(source).map { it.range }.toList()
        val excerpt = workspaceSearchMarkdownExcerpt(source, ranges)
        assertEquals("Release chart", excerpt.text)
        assertEquals(listOf(0..6), excerpt.ranges)
        assertEquals(ranges.last(), excerpt.sourceRange)

        val target = reply(source).workspaceSearchTarget(excerpt.sourceRange, inlineImages = true)
        assertEquals("1/1/1", target.markdownBlockPath)
        assertEquals("1/1/1/0", target.markdownImage)
    }

    @Test
    fun workspaceSearchFocusesTheReplyWhenOnlyALinkDefinitionMatches() {
        val keyword = "release-notes"
        val source = "Read the [guide][docs].\n\n[docs]: https://example.com/$keyword"
        val start = source.indexOf(keyword)
        val message = reply(source)
        val target = message.workspaceSearchTarget(start until start + keyword.length, false)
        assertEquals(message.id, target.id)
        assertNull(target.markdownBlockPath)
    }

    @Test
    fun inlineGalleryIncludesTheImageWhenOnlyNativeMailLinksCanOpen() {
        val image = "/artifacts/image00001.png"
        val message =
            reply("[![Chart]($image)](https://example.com/report)", id = "provisional-reply")
        val markdown = ReplyMarkdown(message.blocks, interactiveLinks = true)
        assertTrue(markdown.previewPages(message.id, message.id) { true }.isEmpty())
        val mailOnly =
            ConversationLinkActions(
                open = { _, _ -> error("The outer web link cannot open") },
                restoreKey = null,
                restored = {},
                canOpenNonMail = false,
            )
        val pages = markdown.previewPages(message.id, message.id, mailOnly::canOpen)
        assertEquals(listOf(image), pages.map { it.second.source })
    }

    private fun reply(source: String, id: String = "reply", runId: String? = null) =
        HistoryMessage(
            id,
            runId,
            HistoryRole.Assistant,
            listOf(HistoryBlock(HistoryBlockKind.Text, source)),
        )
}
