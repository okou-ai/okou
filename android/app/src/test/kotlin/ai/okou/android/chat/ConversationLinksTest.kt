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
    fun streamingPartialBankingLinksWaitForATerminatingBoundary() {
        val url = bankingBlock.originalUrl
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
                "$url&reason=other",
                "$url&threadId=${bankingRequest.threadId}",
                "$url&callbackPrompt=Other",
                "$url#fragment",
                "$url&reason=%ZZ",
                url.replace(bankingRequest.threadId, BANK_ACCOUNT),
            )) assertTrue(
            invalid,
            classifyConversationActionUrl(invalid, context) is ConversationActionBlock.Unavailable,
        )
    }

    @Test
    fun bareRelativeRemoteBatchUrlsAreHintedScannedAndPromoted() {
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
        val card = action(relative) as ExternalConversationActionBlock.RemoteDevice
        assertEquals(listOf("Build"), card.request.batch?.items?.map { it.reason })
        assertNull(action("https://example.org$relative"))
        assertUnavailable("/remote/permissions/batch")
    }
}
