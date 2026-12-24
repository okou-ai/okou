package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationUserTextTest {
    @Test
    fun typedWebAddressesLinkWithoutTheirSentencePunctuation() {
        assertEquals(listOf("https://example.org/a"), links("See https://example.org/a."))
        assertEquals(
            listOf("https://example.org/wiki/Okou_(cat)"),
            links("(https://example.org/wiki/Okou_(cat))"),
        )
        assertEquals(
            listOf("https://example.org/a", "http://example.com"),
            links("看https://example.org/a，还有 http://example.com！"),
        )
        assertEquals(
            listOf("www.example.org", "https://example.com"),
            links("Visit www.example.org or <https://example.com>."),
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

    @Test
    fun onlyBoundReferencesWithAnAvailableHostOpen() {
        val opened = mutableListOf<ConversationLink>()
        val host =
            UserMessageActions(
                ConversationActionContext(CHAT_PERSONAL),
                ConversationLinkActions({ link, _ -> opened += link }, null, {}),
                artifacts = null,
            ) {
                true
            }
        fun open(item: HistoryInlineReference) = host.open(UserMessageLink.Reference("item", item))
        open(HistoryInlineReference.Chat(CHAT_PERSONAL))
        open(HistoryInlineReference.Project(CHAT_PROJECT))
        open(HistoryInlineReference.Artifact(CHAT_PERSONAL))
        assertEquals(2, opened.size)
        assertEquals(ConversationLink.Chat(CHAT_PERSONAL, null), opened[0])
        assertEquals("/projects/$CHAT_PROJECT", (opened[1] as ConversationLink.Web).url.encodedPath)
    }

    private fun links(text: String): List<String> =
        userMessageUrls(text, "body", ConversationActionContext(CHAT_PERSONAL)).map {
            text.substring(it.start, it.end)
        }
}
