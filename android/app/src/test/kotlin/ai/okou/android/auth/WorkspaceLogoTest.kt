package ai.okou.android.auth

import org.junit.Assert.*
import org.junit.Test

class WorkspaceLogoTest {
    @Test
    fun initialSkipsSymbolsAndGeneratedNamesButAcceptsLettersAndDigits() {
        assertEquals("1", workspaceInitial("   🎉 + 123 Labs"))
        assertEquals("字", workspaceInitial("💬 字节"))
        assertEquals("𠮷", workspaceInitial("𠮷田"))
        assertEquals("한", workspaceInitial("한국 팀"))
        assertEquals("E\u0301", workspaceInitial("e\u0301lan"))
        assertEquals("W", workspaceInitial("workspace-design"))
        for (name in listOf(" workspace-3F9a2c1d ", "👩🏽‍💻 ✦", "  ", "")) {
            assertNull(name, workspaceInitial(name))
        }
    }
}
