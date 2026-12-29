package ai.okou.android.designsystem.components.identity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OkouAvatarInitialTest {
    @Test
    fun avatarInitialAppliesCallerPredicateAcrossGraphemes() {
        val letterOrNumber = Regex("[\\p{L}\\p{N}]")
        val matching: (String) -> Boolean = letterOrNumber::containsMatchIn
        assertEquals("O", okouAvatarInitial("   🚀 — okou", matching))
        assertEquals("E\u0301", okouAvatarInitial("🎉 e\u0301lan", matching))
        assertNull(okouAvatarInitial("👩🏽‍💻 ✦", matching))
    }

    @Test
    fun accountInitialPrefersTrimmedNameAndFallsBackToTrimmedEmail() {
        assertEquals("𠮷", okouAccountInitial("𠮷田", "ada@okou.ai"))
        assertEquals("A", okouAccountInitial("  ada ", "zoe@okou.ai"))
        assertEquals("E\u0301", okouAccountInitial("   ", "  e\u0301lan@okou.ai "))
        assertEquals("𠮷", okouAccountInitial(null, "  𠮷@okou.ai "))
        assertNull(okouAccountInitial("   ", "   "))
        assertNull(okouAccountInitial(null, null))
    }
}
