package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectorConversationIdTest {
    @Test
    fun existingConnectorLinksKeepTheirOriginalFollowupIds() {
        val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
        val connectorId = "33333333-3333-4333-8333-333333333333"
        val connectionId = "11111111-1111-4111-8111-111111111111"
        val requestId = "44444444-4444-4444-8444-444444444444"
        val context = ConversationActionContext(threadId, orgId = "org_1", userId = "user_1")

        fun id(url: String): String {
            val block =
                classifyConversationActionUrl(url, context) as ConversationActionBlock.Connector
            return connectorConversationId(block, "assistant-message")
        }

        assertEquals(
            "4515469b-2966-3020-ac29-46c7d1e221a2",
            id("/connectors/github/connect?threadId=$threadId&callbackPrompt=Continue"),
        )
        assertEquals(
            "a5d7f059-82c6-380d-8634-9dc8ae588e1a",
            id("/connectors/_my-conn/connect?threadId=$threadId"),
        )
        assertEquals(
            "b3a351ff-5227-3331-bf03-0e9e133a810c",
            id("/connectors/custom:$connectorId/reconnect/$connectionId?threadId=$threadId"),
        )
        assertEquals(
            requestId,
            id(
                "/connectors/accounts/$connectionId/member-approval?kind=builtin&connectorSlug=github&requestId=$requestId&threadId=$threadId&callbackPrompt=Continue",
            ),
        )
        assertEquals(
            "61aa2124-4371-32a9-a86f-a90730518bbe",
            id(
                "/connectors/permissions?ref=github&permission=read&orgId=org_1&userId=user_1&threadId=$threadId&callbackPrompt=Check+tax+%2B+fees&method=GET&path=%2Ffiles&reason=Review",
            ),
        )
        assertEquals(
            "0a544de6-f7f1-3e9a-b930-3abcb18dae93",
            id(
                "/connectors/permissions/batch?items=%5B%7B%22connectorSlug%22:%22github%22,+%22permission%22:%22repo:read%22%7D%5D&action=allow&orgId=org_1&userId=user_1",
            ),
        )
    }
}
