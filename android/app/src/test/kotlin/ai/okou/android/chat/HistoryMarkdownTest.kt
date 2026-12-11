package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryMarkdownTest {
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
            candidates.afterLatestReply(listOf(latest), interactiveLinks = true),
        )
    }
}
