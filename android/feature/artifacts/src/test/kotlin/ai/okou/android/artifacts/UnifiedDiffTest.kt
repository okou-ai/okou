package ai.okou.android.artifacts

import org.junit.Assert.*
import org.junit.Test

class UnifiedDiffTest {
    @Test
    fun plainUnifiedDiffGroupsNewAndDeletedFilesWithTimestampHeaders() {
        val patch =
            "--- /dev/null\n+++ a file\t2026-10-20\n@@ -0,0 +1 @@\n+hello\n" +
                "--- obsolete\t2026-10-20\n+++ /dev/null\n@@ -1 +0,0 @@\n-goodbye\n"
        val code =
            parseArtifactStructuredText(artifactDocumentFormat("text/plain", "changes.diff"), patch)
                as ArtifactStructuredText.Code
        val files = checkNotNull(code.diff).changes.map { it.file }
        assertEquals(listOf("a file", "obsolete"), files.map { it.path })
        assertEquals(listOf(1 to 0, 0 to 1), files.map { it.added to it.removed })
    }
}
