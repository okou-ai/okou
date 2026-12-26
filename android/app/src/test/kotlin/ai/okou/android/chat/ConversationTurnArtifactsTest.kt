package ai.okou.android.chat

import ai.okou.android.HISTORY_RUN
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationTurnArtifactsTest {
    @Test
    fun earlierArtifactsFollowTheLatestReplyOnlyOnce() {
        val checklist = "/artifacts/aaaaaaaaaa.md"
        val notes = "/artifacts/bbbbbbbbbb.md"
        val first = assistantMsg("first", "[Checklist]($checklist) and [Notes]($notes)")
        val second = assistantMsg("second", "[Notes again]($notes)")
        val latest = assistantMsg("latest", "[Current checklist]($checklist)")
        val earlier = earlierReplyArtifacts(listOf(first, second), WorkspaceArtifactParser)
        assertEquals(
            ReplyArtifactGroup(
                listOf(ReplyArtifact(notes, "Notes").toConversationReplyArtifact()),
                followsCard = true,
            ),
            ReplyMarkdown(
                    latest.blocks,
                    interactiveLinks = true,
                    earlier = earlier,
                    artifactParser = WorkspaceArtifactParser,
                )
                .footer,
        )
        val recap = projectEvents(recapEvent(1)).messages.single()
        assertEquals(
            ReplyArtifactGroup(earlier, followsCard = true),
            ReplyMarkdown(
                    recap.blocks,
                    interactiveLinks = true,
                    earlier = earlier,
                    artifactParser = WorkspaceArtifactParser,
                )
                .footer,
        )
    }

    private fun assistantMsg(id: String, text: String) =
        testReply(text, id = id, runId = HISTORY_RUN)
}
