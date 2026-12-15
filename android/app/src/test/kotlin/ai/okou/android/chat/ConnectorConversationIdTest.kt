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
            "b55ed52e-15cf-3949-b883-dc14c793a6c6",
            id("/connectors/github/connect?threadId=$threadId&callbackPrompt=Continue"),
        )
        assertEquals(
            "9c9f3d0d-d017-3a59-b1b1-09c2cff8185a",
            id("/connectors/_my-conn/connect?threadId=$threadId"),
        )
        assertEquals(
            "245855f0-622f-3aa3-8637-40c88bf352e6",
            id("/connectors/custom:$connectorId/reconnect/$connectionId?threadId=$threadId"),
        )
        assertEquals(
            requestId,
            id(
                "/connectors/accounts/$connectionId/member-approval?kind=builtin&connectorSlug=github&requestId=$requestId&threadId=$threadId&callbackPrompt=Continue",
            ),
        )
        assertEquals(
            "50544bfd-b483-3557-97cc-55759d0e2654",
            id(
                "/connectors/permissions?ref=github&permission=read&orgId=org_1&userId=user_1&threadId=$threadId&callbackPrompt=Check+tax+%2B+fees&method=GET&path=%2Ffiles&reason=Review",
            ),
        )
        assertEquals(
            "00a20389-7e1d-3100-ae91-07b6c7629195",
            id(
                "/connectors/permissions/batch?items=%5B%7B%22connectorSlug%22:%22github%22,+%22permission%22:%22repo:read%22%7D%5D&action=allow&orgId=org_1&userId=user_1",
            ),
        )
    }
}
