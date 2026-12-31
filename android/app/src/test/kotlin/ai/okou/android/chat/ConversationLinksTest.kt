package ai.okou.android.chat

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

internal class ConversationLinksTest : ConversationLinkFixture() {
    @Test
    fun aChatLinkWithSidebarSettingsOpensAtTheRequestedEvent() {
        assertEquals(
            ConversationLink.Chat(threadId, MessageLinkAnchor("event1", isRun = false)),
            conversationLink("/chats/$threadId?sb_type=agents#event-event1"),
        )
    }

    @Test
    fun paymentLinksOpenOnTheWeb() {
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
}
