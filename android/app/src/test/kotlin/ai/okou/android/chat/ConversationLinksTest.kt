package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

internal class ConversationLinksTest : ConversationLinkFixture() {
    @Test
    fun remoteDeviceApprovalChatUrlDoesNotMisrouteAsPlainChatJump() {
        val queries =
            listOf(
                "remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Build",
                "remoteConnectionApproval=$deviceId&remoteService=exec&actionId=$actionId&reason=Build",
                "remoteDeviceApproval=$deviceId&actionId=$actionId&reason=Build",
                "remoteConnectionApproval=$deviceId&remoteDeviceApproval=$deviceId&actionId=$actionId&reason=Build",
            )
        for (query in queries) {
            for (slash in listOf("", "/")) assertWebPath("/chats/$CHAT_IN_PROJECT$slash?$query")
        }
        for (path in listOf("/connectors/github/connect", "/artifacts/artifacts2.md")) assertNull(
            path,
            ChatResourceOrigin.External("slack", path, null).sourceLink(),
        )
        assertEquals(
            ConversationLink.Web("https://slack.com/archives/C1/p1".toHttpUrl()),
            ChatResourceOrigin.External("slack", "https://slack.com/archives/C1/p1", null)
                .sourceLink(),
        )
    }

    @Test
    fun onlyTrustedCurrentThreadBrowserPathsBecomeCards() {
        val path = "/browsers/$threadId"
        for (value in listOf(path, "https://app.okou.ai$path?mode=view#screen")) {
            assertEquals(
                ExternalConversationActionBlock.BrowserSession(value, threadId),
                action(value),
            )
        }
        assertNull(action("/browsers/$otherThreadId"))
        assertNull(action("https://example.org$path"))
        assertNull(action("https://app.okou.ai.evil.test$path"))
    }

    @Test
    fun retiredApprovalUrlsAreNotCards() {
        for (path in
            listOf(
                "/banking/access?threadId=$threadId",
                "/browser/authorize/$actionId",
                "/connectors/permissions?threadId=$threadId",
                "/connectors/oauth/confirm?attemptId=$actionId",
                "/connectors/accounts/$accountId/member-approval",
                "/connectors/github/connect",
                "/subscriptions/$accountId/reset",
                "/mail/drafts/$actionId",
                "/mail/drafts/batch?ids=$actionId",
                "/chats/$threadId#gmail-trigger?trigger=old",
                "/chats/$threadId#gmail-attachment?file=invoice",
                "/settings/slack?threadId=$threadId&callbackPrompt=old",
            )) {
            assertNull(path, action(path))
            assertNull(path, action("https://app.okou.ai$path"))
        }
        assertNull(action("https://app.link.com/activity/approve/$actionId"))
        assertNull(action("https://checkout.stripe.com/c/pay/$actionId"))
    }

    @Test
    fun bareRemoteBatchLinksRemainOrdinaryLinks() {
        val item =
            """{"deviceId":"$deviceId","service":"control","reason":"Build","operations":["exec"]}"""
        val absolute =
            "https://app.okou.ai/remote/permissions/batch"
                .toHttpUrl()
                .newBuilder()
                .addQueryParameter("threadId", threadId)
                .addQueryParameter("actionId", actionId)
                .addQueryParameter("callbackPrompt", "Resume")
                .addQueryParameter("items", "[$item]")
                .build()
        val relative = "${absolute.encodedPath}?${absolute.encodedQuery}"
        assertTrue(TrustedPlatformUrls.isTrustedPlatformRelativePath(relative))
        assertTrue(mayContainUrlCandidate("Approve $relative"))

        assertEquals(listOf(relative), bareLinks("Approve $relative ").map { it.destination })
        assertNull(action(relative))
        assertNull(action(absolute.toString()))
        assertNull(action("/remote/permissions/batch"))
    }
}
