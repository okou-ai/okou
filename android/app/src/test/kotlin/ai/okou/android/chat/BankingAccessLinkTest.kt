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
        assertEquals(ChatChanges(bankingAccess = true), chatChanges("bankingAccessChanged"))
        assertTrue((ChatChanges(bankingAccess = true) + ChatChanges(list = true)).bankingAccess)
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
