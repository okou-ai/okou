package ai.okou.android.chat

import org.junit.Assert.assertEquals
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
        val reply =
            HistoryMessage(
                "reply",
                "run",
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, body)),
            )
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
            HistoryMessage(
                "earlier",
                "run-1",
                HistoryRole.Assistant,
                listOf(
                    HistoryBlock(
                        HistoryBlockKind.Text,
                        """
                        | [Chart]($chart) | Result |
                        | --- | --- |
                        | [Diagram]($diagram) | [Report](/artifacts/cccccccccc.pdf) |
                        | [Chart again]($chart) | |
                        """
                            .trimIndent(),
                    ),
                ),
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
}
