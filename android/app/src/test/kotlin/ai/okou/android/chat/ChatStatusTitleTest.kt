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
        val england = "🏴\uDB40\uDC67\uDB40\uDC62\uDB40\uDC65\uDB40\uDC6E\uDB40\uDC67\uDB40\uDC7F"
        val examples =
            listOf("⚠️", "👩🏽‍💻", "👨‍👩‍👧‍👦", "🇨🇳", "1️⃣", "#\u20E3", "❤️", "❤️‍🔥", england)
        for (emoji in examples) {
            val title = chatStatusTitle(" A  B$emoji  支付 🚀  ")
            assertEquals(emoji, title.emoji)
            assertTrue(title.hasAnotherEmoji)
            assertEquals("🔥 A  B 支付 🚀", title.withStatus("🔥"))
            assertEquals("A  B 支付 🚀", title.withStatus(null))
        }
    }

    @Test
    fun keepsRatingStarsAndReplacesAJoinedStatusWithTwoSkinTones() {
        val title = chatStatusTitle("★ 4.8 🫱🏽‍🫲🏿 reviews")
        assertEquals("🫱🏽‍🫲🏿", title.emoji)
        assertFalse(title.hasAnotherEmoji)
        assertEquals("✅ ★ 4.8 reviews", title.withStatus("✅"))
    }

    @Test
    fun trimsPastedByteOrderMarksOnlyAtTitleAndEmojiBoundaries() {
        assertEquals(ChatStatusTitle("🚀", ""), chatStatusTitle("\uFEFF🚀 \uFEFF "))
        assertEquals("Alpha Beta", chatStatusTitle("Alpha\uFEFF✅\uFEFFBeta").withStatus(null))
        assertEquals("🔥 A\uFEFFB", chatStatusTitle(" \uFEFFA\uFEFFB\uFEFF").withStatus("🔥"))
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
