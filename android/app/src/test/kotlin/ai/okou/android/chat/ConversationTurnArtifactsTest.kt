package ai.okou.android.chat

import ai.okou.android.HISTORY_RUN
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationTurnArtifactsTest {
    @Test
    fun earlierArtifactsFollowTheLatestReplyOnlyOnce() {
        val checklist = "/artifacts/aaaaaaaaaa.md"
        val notes = "/artifacts/bbbbbbbbbb.md"
        val first = assistantMsg("first", "[Checklist]($checklist) and [Notes]($notes)")
        val second = assistantMsg("second", "[Notes again]($notes#next)")
        val latest = assistantMsg("latest", "[Current checklist]($checklist#today)")
        val earlier = earlierReplyArtifacts(listOf(first, second), WorkspaceArtifactParser)
        val footer =
            ReplyMarkdown(
                    latest.blocks,
                    interactiveLinks = true,
                    earlier = earlier,
                    artifactParser = WorkspaceArtifactParser,
                )
                .footer
        assertTrue(footer.followsCard)
        assertEquals(notes, footer.cards.single().link)
        assertEquals("Notes", footer.cards.single().title)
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

    @Test
    fun cardKeysKeepTheSameOpaqueIdentityAcrossFragments() {
        val url = "https://a.okou.io/aaaaaaaaaa.pdf?signature=example"
        val first = assistantMsg("first", "# [Read **chapter**&#10;]($url#page=1)")
        val card = earlierReplyArtifacts(listOf(first), WorkspaceArtifactParser).single()
        val next =
            ReplyMarkdown(
                textBlocks("[Appendix]($url#page=2)"),
                interactiveLinks = true,
                artifactParser = WorkspaceArtifactParser,
            )
        val insert = next.parsed.single().single().cardInserts().single()
        val id = "2d402368b504de1f6f24d2c4c533c7cf382c949617daee5e8c3b7ee3bf88c681"
        assertEquals("Read chapter", card.title)
        assertEquals("$url#page=1", card.link)
        assertEquals("$url#page=2", insert.artifact.link)
        assertEquals("turn/artifact/$id", card.turnFocusKey("turn"))
        assertEquals("image/next/0/0/card/$id", insert.viewerFocusKey("next/0", "0"))
    }

    @Test
    fun bareLiteralAndImageCardsKeepTheirRenderedLabels() {
        val bare = "https://a.okou.io/aaaaaaaaaa.pdf"
        val literal = "https://a.okou.io/bbbbbbbbbb.pdf"
        val image = "/artifacts/cccccccccc.pdf#page=3"
        val reply = assistantMsg("reply", "$bare\n\n[$literal]($literal)\n\n![Notes]($image)")
        val cards = earlierReplyArtifacts(listOf(reply), WorkspaceArtifactParser)
        assertEquals(listOf(bare, literal, image), cards.map { it.link })
        assertEquals(listOf("aaaaaaaaaa.pdf", "bbbbbbbbbb.pdf", "Notes"), cards.map { it.title })
    }

    @Test
    fun repeatedInlineImagesKeepSeparateDescriptionsAndReturnKeys() {
        val source = "/artifacts/aaaaaaaaaa.png"
        val markdown =
            ReplyMarkdown(
                textBlocks("![North]($source)\n\n![South]($source)"),
                interactiveLinks = true,
                artifactParser = WorkspaceArtifactParser,
            )
        val second = imageFocusKey("reply/0", "1/0", source)
        val opening = ReplyMediaOpen("reply", markdown, source, second, autoPlay = false)
        val pages = opening.orderedPages("turn") { true }
        assertEquals(listOf("North", "South"), pages.map { it.second.description })
        assertEquals(
            listOf(imageFocusKey("reply/0", "0/0", source), second),
            pages.map { it.first },
        )
    }

    private fun assistantMsg(id: String, text: String) =
        testReply(text, id = id, runId = HISTORY_RUN)
}
