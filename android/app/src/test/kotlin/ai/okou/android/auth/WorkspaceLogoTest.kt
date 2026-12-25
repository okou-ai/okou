package ai.okou.android.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceLogoTest {
    @Test
    fun initialKeepsTheFirstEligibleGrapheme() {
        val examples =
            mapOf(
                "   🚀 — okou" to "O",
                "🎉 + 123 Labs" to "1",
                "💬 字节" to "字",
                "𠮷田" to "𠮷",
                "한국 팀" to "한",
                "e\u0301lan" to "E\u0301",
                "𐐨 Studio" to "𐐀",
                "ßeta" to "ß",
                "workspace-design" to "W",
            )
        for ((name, initial) in examples) {
            assertEquals(name, initial, workspaceInitial(name))
        }
    }

    @Test
    fun generatedAndSymbolOnlyNamesHaveNoInitial() {
        for (name in listOf(" workspace-3F9a2c1d ", "👩🏽‍💻 ✦", "  ", "")) {
            assertNull(name, workspaceInitial(name))
        }
    }
}
