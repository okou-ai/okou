package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
    fun theWordsStayAsTypedAndANamedReferenceIsSetApart() {
        val text =
            userMessageText(
                listOf(
                    HistoryBlock(HistoryBlockKind.Text, "Compare "),
                    HistoryBlock(
                        HistoryBlockKind.Reference,
                        """{"type":"chat_thread","threadId":"$CHAT_PERSONAL","titleSnapshot":"Launch plan"}""",
                        title = "Launch plan",
                    ),
                    HistoryBlock(HistoryBlockKind.Text, " **now**"),
                ),
                SpanStyle(fontWeight = FontWeight.Medium),
            )
        assertEquals("Compare Launch plan **now**", text.text)
        val name = text.spanStyles.single()
        assertEquals("Launch plan", text.text.substring(name.start, name.end))
        assertTrue(name.item.fontWeight == FontWeight.Medium)
    }

    private fun links(text: String): List<String> =
        userMessageText(listOf(HistoryBlock(HistoryBlockKind.Text, text)), SpanStyle()).let {
            it.getStringAnnotations(ConversationLinkAnnotation, 0, it.length).map { link ->
                link.item
            }
        }
}
