package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatStatusTitleTest {
    @Test
    fun addsAStatusWithoutTreatingNumbersOrPunctuationAsEmoji() {
        val title = chatStatusTitle("  Issue #42 * 3  ")
        assertEquals(ChatStatusTitle(null, "Issue #42 * 3"), title)
        assertEquals("✅ Issue #42 * 3", title.withStatus("✅"))
    }

    @Test
    fun replacesOnlyTheFirstWholeEmojiAndPreservesOtherTitleContent() {
        for (emoji in listOf("⚠️", "👩🏽‍💻", "👨‍👩‍👧‍👦", "🇨🇳", "1️⃣", "#\u20E3", "❤️")) {
            val title = chatStatusTitle(" A  B$emoji  支付 🚀  ")
            assertEquals(emoji, title.emoji)
            assertTrue(title.hasAnotherEmoji)
            assertEquals("🔥 A  B 支付 🚀", title.withStatus("🔥"))
            assertEquals("A  B 支付 🚀", title.withStatus(null))
        }
    }

    @Test
    fun aSingleEmojiCanBeReplacedWithoutAddingPlaceholderText() {
        val title = chatStatusTitle("  🧭 ")
        assertFalse(title.hasAnotherEmoji)
        assertEquals("", title.text)
        assertEquals("❓", title.withStatus("❓"))
        assertEquals(ChatStatusTitle(null, ""), chatStatusTitle("  "))
    }
}
