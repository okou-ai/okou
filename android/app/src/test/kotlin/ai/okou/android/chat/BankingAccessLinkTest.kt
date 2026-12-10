package ai.okou.android.chat

import org.junit.Assert.*
import org.junit.Test

class BankingAccessLinkTest {
    @Test
    fun currentChatRequestsPreservePurposeAndStableDistinctIds() {
        val context = ConversationActionContext(bankingRequest.threadId)
        assertEquals(bankingBlock, classifyConversationActionUrl(bankingBlock.originalUrl, context))
        val key = BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)
        assertEquals(
            key,
            BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl),
        )
        assertNotEquals(key.clientEventId, key.sortEventId)
        assertNotEquals(
            key,
            BankingCardKey.forCard(bankingRequest, "other-message", bankingBlock.originalUrl),
        )
        assertEquals(3, java.util.UUID.fromString(key.clientEventId).version())
        assertEquals(
            bankingBlock,
            classifyConversationActionUrl(
                bankingBlock.originalUrl,
                ConversationActionContext(bankingRequest.threadId.uppercase()),
            ),
        )
        assertEquals(ChatChanges(bankingAccess = true), chatChanges("bankingAccessChanged"))
        assertTrue((ChatChanges(bankingAccess = true) + ChatChanges(list = true)).bankingAccess)
    }

    @Test
    fun streamingPartialBankingLinksWaitForATerminatingBoundary() {
        val url = bankingBlock.originalUrl
        fun bareLinks(source: String): List<BareConversationLink> = buildList {
            parseConversationMarkdownWithLinks(source)
                .accept(
                    object : org.commonmark.node.AbstractVisitor() {
                        override fun visit(customNode: org.commonmark.node.CustomNode) {
                            if (customNode is BareConversationLink) add(customNode)
                            visitChildren(customNode)
                        }
                    },
                )
        }
        assertFalse(bareLinks("Approve at $url").single().terminated)
        assertTrue(bareLinks("Approve at $url ").single().terminated)
        assertTrue(bareLinks("| Action |\n| --- |\n| $url |").single().terminated)
    }

    @Test
    fun ambiguousAndCrossThreadClaimsAreUnavailable() {
        val url = bankingBlock.originalUrl
        val context = ConversationActionContext(bankingRequest.threadId)
        for (invalid in
            listOf(
                url + "&reason=other",
                url + "&threadId=" + bankingRequest.threadId,
                url + "&callbackPrompt=Other",
                url + "#fragment",
                url + "&reason=%ZZ",
                url.replace(bankingRequest.threadId, BANK_ACCOUNT),
            )) {
            assertTrue(
                invalid,
                classifyConversationActionUrl(invalid, context)
                    is ConversationActionBlock.Unavailable,
            )
        }
    }
}
