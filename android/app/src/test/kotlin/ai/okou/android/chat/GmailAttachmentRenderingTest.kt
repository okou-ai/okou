package ai.okou.android.chat

import org.junit.Assert.*
import org.junit.Test

class GmailAttachmentRenderingTest {
    private val thread = "cbd331ef-5ecf-4623-994c-53bf22525557"
    private val event = "42618d4d-105b-44ce-a9da-ab89ef5365ea"
    private val url =
        "/chats/$thread#gmail-attachment?connectionId=09d4951b-a326-4db6-8e2c-a749a1d88829" +
            "&messageId=ab123&from=a%40example.org&file=a%20b.pdf"

    private fun renders(
        source: String,
        enabled: Boolean = true,
        streaming: Boolean = false,
        id: String? = event,
    ) =
        ReplyMarkdown(
                blocks = listOf(HistoryBlock(HistoryBlockKind.Text, source)),
                interactiveLinks = true,
                requireUrlTerminator = streaming,
                actionContext = ConversationActionContext(thread),
                messageId = id,
                externalActions =
                    WorkspaceExternalActions(
                        gmailAttachmentsEnabled = enabled,
                        gmailTriggersEnabled = enabled,
                    ),
            )
            .startsWithCard

    @Test
    fun onlyCompletedAssistantRequestsPromoteAndLegacyPickerStillWorks() {
        for (link in listOf(url, "[Review]($url)", "[Review](https://app.okou.ai$url)")) {
            assertTrue(link, renders(link))
            assertFalse(renders(link, enabled = false))
            assertFalse(renders(link, streaming = true))
            assertFalse(renders(link, id = null))
        }
        assertFalse(renders("$url\n\n$url"))
        assertFalse(renders("https://wrong.invalid$url"))
        val fence = "```"
        assertFalse(renders("$fence\n$url\n$fence"))
        assertTrue(renders("/chats/$thread#gmail-attachment", enabled = false))
        assertTrue(renders("/chats/$thread#gmail-attachment"))
    }

    @Test
    fun onlyOneStandaloneTriggerInASavedAssistantOutputCanBeReviewed() {
        val trigger = GmailTriggerFixture.url
        val link = "[Review Gmail trigger]($trigger)"
        assertTrue(renders(trigger))
        assertTrue(renders(link))
        assertTrue(conversationLink(trigger) is ConversationLink.Web)
        assertFalse(renders(link, enabled = false))
        assertFalse(renders(link, streaming = true))
        assertFalse(renders(link, id = null))
        assertFalse(renders(link, id = "temporary"))
        val context = ConversationActionContext(thread)
        val externalActions =
            WorkspaceExternalActions(
                gmailAttachmentsEnabled = true,
                gmailTriggersEnabled = true,
            )
        fun hasGmailAction(
            vararg sources: String,
            status: String? = null,
            seq: Long? = 1,
        ): Boolean {
            val blocks = sources.map { HistoryBlock(HistoryBlockKind.Text, it) }
            val role = HistoryRole.Assistant
            val message =
                HistoryMessage(event, null, role, blocks, status = status, sourceSeqId = seq)
            return ReplyMarkdown(
                    blocks,
                    interactiveLinks = true,
                    actionContext = context,
                    messageId = event,
                    externalActions = externalActions,
                    isOutputReply = message.isOutputReply(),
                    hasSourceSeqId = message.sourceSeqId != null,
                )
                .parsed
                .any { markdown ->
                    markdown.hasAction {
                        it.payload is ExternalConversationActionBlock.GmailTrigger ||
                            it.payload is ExternalConversationActionBlock.GmailAttachment
                    }
                }
        }
        assertTrue(hasGmailAction("Please review.\n\n$link"))
        assertTrue(hasGmailAction("Please review.\n$link"))
        assertTrue(hasGmailAction("Please review.\n$url"))
        assertTrue(hasGmailAction("[Help](https://example.org)\n\n$link"))
        assertTrue(hasGmailAction("> Example\n\n$link"))
        assertTrue(hasGmailAction("Please review.\r\n\r\n$trigger"))
        assertFalse(hasGmailAction(link, status = "run.completed"))
        assertFalse(hasGmailAction(link, seq = null))
        assertTrue(hasGmailAction(url, seq = null))
        assertFalse(hasGmailAction(link, url))
        assertFalse(hasGmailAction(url, link))
        assertFalse(hasGmailAction(trigger, link))
        val alias = link.replace("#gmail-trigger?", "#gmail&#45;trigger?")
        val attachmentAlias = url.replace("#gmail-attachment?", "#gmail&#45;attachment?")
        for (example in
            listOf(
                link.replace(thread, event),
                "https://wrong.invalid$trigger",
                "https://app.okou.ai$trigger",
                "> $link",
                "> Example:\n$link",
                "> Example:\n$trigger",
                "> Example:\n$url",
                "- Example:\n$link",
                "$link\n\n$alias",
                "$link\n\n[Review]($attachmentAlias)",
                "~~~\n$link\n~~~\n\n$alias",
                "Example: $link",
                "`$trigger`",
                "```\n$link\n```",
                "| Example |\n| --- |\n| $link |",
                "$link\n\n$trigger",
                "$trigger\n\n$url",
                "$url\n\n$link",
                trigger + "x".repeat(8192),
            )) assertFalse(example, hasGmailAction(example))
    }
}
