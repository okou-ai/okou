package ai.okou.android.artifacts

import org.junit.Assert.*
import org.junit.Test

class UnifiedDiffTest {
    @Test
    fun unifiedDiffCountsOnlyHunkEditsAndMapsGitHeadersToDisplayOffsets() {
        val patch =
            listOf(
                    "From 1111111111111111111111111111111111111111 Mon Sep 17 00:00:00 2001",
                    "Subject: [PATCH 1/2] Adjust flags",
                    "",
                    "diff --git a/src/flags b/src/flags",
                    "--- a/src/flags",
                    "+++ b/src/flags",
                    "@@ -2,2 +2,2 @@ usage",
                    " \tflags:",
                    "--- old",
                    "+++ new",
                    "@@ -9 +9 @@",
                    "-wait",
                    "\\ No newline at end of file",
                    "+retry",
                    "-- ",
                    "2.45.0",
                    "",
                    "From 2222222222222222222222222222222222222222 Mon Sep 17 00:00:00 2001",
                    "Subject: [PATCH 2/2] Rename guide",
                    "",
                    "---",
                    " 1 file changed, 0 insertions(+), 0 deletions(-)",
                    "",
                    "diff --git a/doc b/guide",
                    "similarity index 100%",
                    "rename from doc",
                    "rename to guide",
                    "-- ",
                    "2.45.0",
                    "",
                )
                .joinToString("\r\n")
        val format = artifactDocumentFormat("text/plain", "flags.patch")
        val code =
            prepareArtifactDocumentText(format, patch, byteTruncated = false).structured
                as ArtifactStructuredText.Code
        val diff = checkNotNull(code.diff)
        assertEquals(patch, code.copyText)
        assertEquals(listOf("src/flags", "src/flags", "guide"), diff.changes.map { it.file.path })
        assertEquals(2, diff.changes.first().file.added)
        assertEquals(2, diff.changes.first().file.removed)
        assertEquals(0, diff.changes.last().file.added)
        assertEquals(
            listOf("@@ -2,2 +2,2 @@ usage", "@@ -9 +9 @@", "diff --git a/doc b/guide"),
            diff.changes.map { code.displayText.substring(it.offset).substringBefore('\n') },
        )
        assertEquals(
            listOf("--- old", "+++ new", "-wait", "+retry"),
            diff.bands
                .filter { it.kind == DiffLine.Added || it.kind == DiffLine.Removed }
                .map { code.displayText.substring(it.start, it.last + 1) },
        )
    }

    @Test
    fun backgroundsGroupOnlyConsecutiveEditsOfTheSameKind() {
        val patch =
            listOf(
                    "--- a/demo",
                    "+++ b/demo",
                    "@@ -1,6 +1,6 @@",
                    "-old",
                    "-\tvalue",
                    "+new",
                    "+value",
                    " context",
                    "+isolated",
                    "",
                    "+after blank",
                    "-before marker",
                    "\\ No newline at end of file",
                    "-after marker",
                    "@@ -9 +9,3 @@",
                    "-last",
                    "+one",
                    "+two",
                    "+three",
                )
                .joinToString("\r\n")
        val code = checkNotNull(prepareCodeForPreview(patch, "diff"))
        val diff = checkNotNull(code.diff)
        assertEquals(
            listOf(
                DiffLine.File to "--- a/demo",
                DiffLine.File to "+++ b/demo",
                DiffLine.Hunk to "@@ -1,6 +1,6 @@",
                DiffLine.Removed to "-old\n-   value",
                DiffLine.Added to "+new\n+value",
                DiffLine.Added to "+isolated",
                DiffLine.Added to "+after blank",
                DiffLine.Removed to "-before marker",
                DiffLine.Removed to "-after marker",
                DiffLine.Hunk to "@@ -9 +9,3 @@",
                DiffLine.Removed to "-last",
                DiffLine.Added to "+one\n+two\n+three",
            ),
            diff.bands.map { it.kind to code.displayText.substring(it.start, it.last + 1) },
        )
        assertEquals(
            diff.changes.map { it.offset },
            diff.bands.filter { it.kind == DiffLine.Hunk }.map { it.start },
        )
        val file = diff.changes.first().file
        assertEquals(7 to 5, file.added to file.removed)
    }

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

    @Test
    fun partialAndUnsupportedPatchesKeepReadableCodeWithoutPartialStatistics() {
        val withBlankContext = "--- a/a\n+++ b/a\n@@ -1,2 +1,2 @@\n-old\n+new\n\n"
        val complete = checkNotNull(prepareCodeForPreview(withBlankContext, "diff")?.diff)
        val file = complete.changes.single().file
        assertEquals(1 to 1, file.added to file.removed)
        assertNull(checkNotNull(prepareCodeForPreview(withBlankContext.dropLast(1), "diff")).diff)

        val valid = "--- old\n+++ new\n@@ -1 +1 @@\n-one\n+two"
        for (source in
            listOf(
                valid + "\n@@ -9,2 +9 @@\n-first\n+changed",
                valid + "\n+extra",
                valid + "\ndiff --git a/log b/log\nnew file mode 100644\n--- /dev/null",
                valid + "\n@@ -8,99999999999 +8 @@",
                "diff --cc merged\n@@@ -1 -1 +1 @@@\n++merged",
            )) {
            val code = checkNotNull(prepareCodeForPreview(source, "diff"))
            assertEquals(source, code.displayText)
            assertNull(code.diff)
        }
        val format = ArtifactDocumentFormat.Code("diff")
        val prefix = prepareArtifactDocumentText(format, valid + "\npartial", byteTruncated = true)
        val code = prefix.structured as ArtifactStructuredText.Code
        assertEquals(valid, code.copyText)
        assertNotNull(prefix.truncation)
        assertNull(code.diff)
    }

    @Test
    fun gitNavigationDecodesQuotedNamesWithoutChangingThePatch() {
        val patch =
            """
            diff --git "a/\346\226\207.txt" "b/\346\226\207.txt"
            --- /dev/null
            +++ "b/\346\226\207.txt"
            @@ -0,0 +1 @@
            +hello
            diff --git "a/empty \303\251" "b/empty \303\251"
            new file mode 100644
            index 0000000..e69de29
            diff --git a/doc "b/\346\226\207\"2\""
            similarity index 100%
            rename from doc
            rename to "\346\226\207\"2\""
            diff --git b/notes b/notes
            --- /dev/null
            +++ b/notes
            @@ -0,0 +1 @@
            +notes
            """
                .trimIndent()
        val code = checkNotNull(prepareCodeForPreview(patch, "diff"))
        val changes = checkNotNull(code.diff).changes
        assertEquals(listOf("文.txt", "empty é", "文\"2\"", "b/notes"), changes.map { it.file.path })
        assertEquals(listOf(1, 0, 0, 1), changes.map { it.file.added })
        assertEquals(patch, code.displayText)
        assertEquals(patch, code.copyText)
    }
}
