package ai.okou.android.chat

import ai.okou.android.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationUserTextTest {
    @Test
    fun normalizedPathsAndExternalOriginsCannotPromoteUserLinksToChatJumps() {
        val traversed = "https://app.okou.ai/old/%2e./chats/$CHAT_PERSONAL"
        val external = "https://example.org/chats/$CHAT_PERSONAL"
        val text = "$traversed $external /chats/old/../$CHAT_PERSONAL"
        val urls = userMessageUrls(text, "body", ConversationActionContext(CHAT_PERSONAL))
        assertEquals(
            listOf(
                ConversationLink.Web(traversed.toHttpUrl(), hasParentTraversal = true),
                ConversationLink.Web(external.toHttpUrl()),
            ),
            urls.map { it.link },
        )
    }

    @Test
    fun incompleteAndUnsupportedAddressesStayPlain() {
        for (text in
            listOf(
                "example.org",
                "javascript:alert(1)",
                "xhttps://example.org",
                "https://",
            )) assertEquals(text, emptyList<String>(), links(text))
    }

    private fun links(text: String): List<String> =
        userMessageUrls(text, "body", ConversationActionContext(CHAT_PERSONAL)).map {
            text.substring(it.start, it.end)
        }
}
