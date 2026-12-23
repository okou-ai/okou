package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import androidx.compose.ui.text.buildAnnotatedString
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
    }

    @Test
    fun wordsWithoutAWebSchemeStayPlain() {
        for (text in
            listOf(
                "example.org",
                "javascript:alert(1)",
                "xhttps://example.org",
                "https://",
            )) assertEquals(text, emptyList<String>(), links(text))
    }

    @Test
    fun aNamedChatOrProjectOpensAndOtherReferencesDoNot() {
        fun path(reference: HistoryInlineReference) =
            HistoryBlock(HistoryBlockKind.Reference, "", "Name", inlineReference = reference)
                .referencePath()
        assertEquals("/chats/$CHAT_PERSONAL", path(HistoryInlineReference.Chat(CHAT_PERSONAL)))
        assertEquals("/projects/p", path(HistoryInlineReference.Project("p")))
        assertEquals(null, path(HistoryInlineReference.Artifact("a")))
    }

    private fun links(text: String): List<String> = buildAnnotatedString {
        appendTyped(text)
    }
        .let {
            assertEquals(text, it.text)
            it.getStringAnnotations(ConversationLinkAnnotation, 0, it.length).map { link ->
                link.item
            }
        }
}
