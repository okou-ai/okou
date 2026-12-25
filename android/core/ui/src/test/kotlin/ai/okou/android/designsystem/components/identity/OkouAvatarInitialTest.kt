package ai.okou.android.designsystem.components.identity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OkouAvatarInitialTest {
    @Test
    fun avatarInitialPreservesWholeGraphemesAndSingleGraphemeUppercase() {
        val examples =
            mapOf(
                "𠮷田" to "𠮷",
                "𐐨 Studio" to "𐐀",
                "e\u0301lan" to "E\u0301",
                "ßeta" to "ß",
                "ﬁle" to "ﬁ",
                "  ada " to "A",
                "👩🏽‍💻 Ada" to "👩🏽‍💻",
            )
        for ((input, expected) in examples) {
            assertEquals(input, expected, okouAvatarInitial(input))
        }
        assertNull(okouAvatarInitial(null))
        assertNull(okouAvatarInitial(""))
        assertNull(okouAvatarInitial("   \t\n "))
    }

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
        assertEquals("𐐀", okouAccountInitial("𐐨 Studio", "ada@okou.ai"))
        assertEquals("E\u0301", okouAccountInitial("e\u0301lan", "ada@okou.ai"))
        assertEquals("ß", okouAccountInitial("ßeta", "ada@okou.ai"))
        assertEquals("A", okouAccountInitial("  ada ", "zoe@okou.ai"))
        assertEquals("E\u0301", okouAccountInitial("   ", "  e\u0301lan@okou.ai "))
        assertEquals("𠮷", okouAccountInitial(null, "  𠮷@okou.ai "))
        assertEquals("ß", okouAccountInitial("", "ßeta@okou.ai"))
        assertNull(okouAccountInitial("   ", "   "))
        assertNull(okouAccountInitial(null, null))
    }
}
