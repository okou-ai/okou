package ai.okou.android.chat

import org.commonmark.node.Node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GmailAttachmentUrlTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val otherThreadId = "01a24a49-3810-796a-a869-67ff8a19c3ff"
    private val accountId = "33333333-3333-4333-8333-333333333333"
    private val requestId = "44444444-4444-4444-8444-444444444444"
    private val context = ConversationActionContext(threadId, orgId = "org_1", userId = "user_1")

    private fun bareLinks(source: String): List<BareConversationLink> {
        fun descend(parent: Node): Sequence<Node> =
            sequenceOf(parent) + generateSequence(parent.firstChild) { it.next }.flatMap(::descend)
        return descend(parseConversationMarkdownWithLinks(source))
            .filterIsInstance<BareConversationLink>()
            .toList()
    }

    @Test
    fun gmailAttachmentLinkPromotesOnlyExactTrustedCurrentThreadUrlWithoutQuery() {
        val relative = "/chats/$threadId#gmail-attachment"
        val bare = bareLinks(relative).single()
        assertEquals(relative, bare.destination)
        assertFalse(bare.terminated)
        assertTrue(bareLinks("$relative ").single().terminated)

        for (valid in
            listOf(
                relative,
                "/chats/${threadId.uppercase()}#gmail-attachment",
                "https://app.okou.ai$relative",
                "https://pr-42-app.vm7.ai$relative",
            )) {
            assertEquals(
                ConversationActionBlock.GmailAttachment(valid),
                classifyConversationActionUrl(valid, context),
            )
        }

        for (ignored in
            listOf(
                "/chats/$otherThreadId#gmail-attachment",
                "/chats/not-a-uuid#gmail-attachment",
                "/chats/$threadId/#gmail-attachment",
                "/chats/$threadId?foo=1#gmail-attachment",
                "/chats/$threadId?#gmail-attachment",
                "/chats/$threadId#gmail%2Dattachment",
                "/chats/$threadId#GMAIL-ATTACHMENT",
                "/chats/$threadId#gmail-other",
                "/chats/$threadId#event-123",
                "/chats/$threadId#run-456",
                "/chats/$threadId",
                "https://example.org$relative",
                "/foo/../chats/$threadId#gmail-attachment",
            )) {
            assertNull(ignored, classifyConversationActionUrl(ignored, context))
        }
        assertNull(classifyConversationActionUrl(relative, null))
        assertEquals(
            ConversationActionBlock.Unavailable(
                "/subscriptions/$accountId/reset?idempotencyKey=$requestId#gmail-attachment",
            ),
            classifyConversationActionUrl(
                "/subscriptions/$accountId/reset?idempotencyKey=$requestId#gmail-attachment",
                context,
            ),
        )
    }
}
