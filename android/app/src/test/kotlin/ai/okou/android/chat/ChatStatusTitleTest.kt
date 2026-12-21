package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatStatusTitleTest {
    @Test
    fun keepsBodyTextIntactWhenSettingReplacingAndClearing() {
        for (body in
            listOf(
                "周五去 🇯🇵 出差",
                "合同 © 2026",
                "© 2026",
                "🚀发布",
                "✅🔥 Title",
                "✅\tTitle",
                "1 issue",
                "★ 4.8 🫱🏽‍🫲🏿 reviews",
                "#  A\uFEFFB",
                "Issue #42 * 3",
            )) {
            val title = chatStatusTitle("  $body  ")
            assertEquals(ChatStatusTitle(null, body), title)
            assertNull(title.withStatus(null))
            assertEquals("✅ $body", title.withStatus("✅"))
            assertEquals("🔥 $body", chatStatusTitle("✅ $body").withStatus("🔥"))
            assertEquals(body, chatStatusTitle("🔥 $body").withStatus(null))
        }
    }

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
