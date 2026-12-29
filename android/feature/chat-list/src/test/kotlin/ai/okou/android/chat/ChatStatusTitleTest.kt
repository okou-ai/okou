package ai.okou.android.chat

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatStatusTitleTest {
    @Test
    fun replacesOrRemovesExactlyOneLeadingEmoji() {
        for (emoji in listOf("⚠️", "👩🏽‍💻", "👨‍👩‍👧‍👦", "🇨🇳", "1️⃣", "❤️‍🔥")) {
            val title = chatStatusTitle("\uFEFF$emoji   $emoji\uFEFF")
            assertEquals(ChatStatusTitle(emoji, emoji), title)
            assertNull(title.withStatus(emoji))
            assertEquals("🔥 $emoji", title.withStatus("🔥"))
            assertEquals(emoji, title.withStatus(null))
        }
    }

    @Test
    fun aSingleEmojiCanBeReplacedButNeverCleared() {
        val title = chatStatusTitle(" \uFEFF🧭 \uFEFF ")
        assertEquals(ChatStatusTitle("🧭", ""), title)
        assertFalse(title.canClear)
        assertNull(title.withStatus(null))
        assertEquals("❓", title.withStatus("❓"))
        assertFalse(" \uFEFF ".canSetChatStatus())
        assertFalse(null.canSetChatStatus())
    }
}
