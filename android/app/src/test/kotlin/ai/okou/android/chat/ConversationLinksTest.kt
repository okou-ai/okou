package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

internal class ConversationLinksTest : ConversationLinkFixture() {
    @Test
    fun chatLinksWithApprovalParametersAndPaymentLinksOpenOnTheWeb() {
        val query = "remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Build"
        for (slash in listOf("", "/")) assertWebPath("/chats/$CHAT_IN_PROJECT$slash?$query")
        assertWebPath("https://app.link.com/activity/approve/$actionId")
        assertWebPath("https://checkout.stripe.com/c/pay/$actionId")
    }

    @Test
    fun externalSourcesRequireAnAbsoluteAddress() {
        assertNull(
            ChatResourceOrigin.External("slack", "/artifacts/artifacts2.md", null).sourceLink(),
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
    fun bareRemoteBatchLinksRemainOrdinaryLinks() {
        val relative = "/remote/permissions/batch?threadId=$threadId&actionId=$actionId"
        assertEquals(listOf(relative), bareLinks("Approve $relative ").map { it.destination })
    }
}
