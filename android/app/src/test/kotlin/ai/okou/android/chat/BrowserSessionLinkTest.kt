package ai.okou.android.chat

import org.junit.Assert.*
import org.junit.Test

class BrowserSessionLinkTest {
    private val thread = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val context = ConversationActionContext(thread)

    @Test
    fun onlyTrustedCurrentThreadBrowserPathsBecomeCards() {
        for (value in
            listOf(
                "/browsers/$thread",
                "/browsers/${thread.uppercase()}/",
                "https://app.okou.ai/browsers/$thread?mode=view#screen",
            )) {
            assertEquals(
                ConversationActionBlock.BrowserSession(value, thread),
                classifyConversationActionUrl(value, context),
            )
        }
        for (value in
            listOf(
                "/browsers/not-a-chat",
                "/browsers/01a24a49-3810-796a-a869-67ff8a19c3ff",
                "/browsers/$thread/extra",
                "https://example.org/browsers/$thread",
                "https://app.okou.ai.evil.test/browsers/$thread",
            )) {
            assertNull(value, classifyConversationActionUrl(value, context))
        }
    }

    @Test
    fun browserEventsValidateAndNormalizePayloadThreadIds() {
        assertEquals(
            ChatChanges(browserSessionThreads = setOf(thread)),
            browserSessionChange(
                """{"threadId":"${thread.uppercase()}","operationId":"ignored"}""",
            ),
        )
        for (data in
            listOf(
                null,
                "{}",
                "not json",
                """{"threadId":42}""",
                """{"threadId":"not-a-chat"}""",
            )) assertNull(browserSessionChange(data))
        assertEquals(
            setOf(thread, "11111111-1111-4111-8111-111111111111"),
            (ChatChanges(browserSessionThreads = setOf(thread)) +
                    ChatChanges(
                        browserSessionThreads = setOf("11111111-1111-4111-8111-111111111111"),
                    ))
                .browserSessionThreads,
        )
    }
}
