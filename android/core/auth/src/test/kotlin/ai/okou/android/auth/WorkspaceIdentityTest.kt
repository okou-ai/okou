package ai.okou.android.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class WorkspaceIdentityTest {
    @Test
    fun workspaceStorageKeyNormalizesOriginAndIgnoresSessionChanges() {
        val first =
            WorkspaceIdentity(
                apiOrigin = "https://api.okou.ai",
                userId = "user-a",
                sessionId = "session-1",
                workspaceId = "org-a",
                authorizationScope = "scope-1",
            )
        val second =
            WorkspaceIdentity(
                apiOrigin = "https://api.okou.ai/",
                userId = "user-a",
                sessionId = "session-2",
                workspaceId = "org-a",
                authorizationScope = "scope-2",
            )
        val differentWorkspace = first.copy(workspaceId = "org-b")

        assertEquals(first.workspaceStorageKey(), second.workspaceStorageKey())
        assertNotEquals(first.workspaceStorageKey(), differentWorkspace.workspaceStorageKey())
    }

    @Test
    fun scopeHashLengthPrefixesPartsToAvoidBoundaryCollisions() {
        assertNotEquals(scopeHash(listOf("ab", "c")), scopeHash(listOf("a", "bc")))
        assertEquals(64, scopeHash(listOf("https://api.okou.ai/", "user-a", "org-a")).length)
    }
}
