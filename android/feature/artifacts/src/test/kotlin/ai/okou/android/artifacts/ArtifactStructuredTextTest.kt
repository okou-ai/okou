package ai.okou.android.artifacts

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtifactStructuredTextTest {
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
        val code =
            prepareArtifactDocumentText(
                    artifactDocumentFormat("text/plain", "flags.patch"),
                    patch,
                    byteTruncated = false,
                )
                .structured as ArtifactStructuredText.Code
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
        val prefix =
            prepareArtifactDocumentText(
                ArtifactDocumentFormat.Code("diff"),
                valid + "\npartial",
                byteTruncated = true,
            )
        val code = prefix.structured as ArtifactStructuredText.Code
        assertEquals(valid, code.copyText)
        assertNotNull(prefix.truncation)
        assertNull(code.diff)
    }

    @Test
    fun documentFormatDetectsExplicitMimeGenericFallbackAndConflicts() {
        assertEquals(ArtifactDocumentFormat.Csv, artifactDocumentFormat("text/csv", "data"))
        assertEquals(
            ArtifactDocumentFormat.Csv,
            artifactDocumentFormat("text/csv; charset=utf-8", "data.txt"),
        )
        assertEquals(
            ArtifactDocumentFormat.Csv,
            artifactDocumentFormat("text/comma-separated-values", "export"),
        )
        assertEquals(
            ArtifactDocumentFormat.Tsv,
            artifactDocumentFormat("text/tab-separated-values", "export"),
        )
        assertEquals(
            ArtifactDocumentFormat.Json,
            artifactDocumentFormat("application/json", "payload"),
        )
        assertEquals(
            ArtifactDocumentFormat.Json,
            artifactDocumentFormat("text/json; charset=utf-8", "payload"),
        )
        assertEquals(
            ArtifactDocumentFormat.Markdown,
            artifactDocumentFormat("text/markdown", "notes.txt"),
        )

        // Generic MIME falls back to file extension (case-insensitive).
        for (generic in
            listOf("text/plain", "text/plain; charset=utf-8", "application/octet-stream", "")) {
            assertEquals(ArtifactDocumentFormat.Csv, artifactDocumentFormat(generic, "metrics.CSV"))
            assertEquals(ArtifactDocumentFormat.Tsv, artifactDocumentFormat(generic, "metrics.Tsv"))
            assertEquals(
                ArtifactDocumentFormat.Json,
                artifactDocumentFormat(generic, "config.JSON"),
            )
            assertEquals(
                ArtifactDocumentFormat.Markdown,
                artifactDocumentFormat(generic, "README.MD"),
            )
            assertEquals(
                ArtifactDocumentFormat.PlainText,
                artifactDocumentFormat(generic, "notes.txt"),
            )
        }

        // Explicit specific MIME overrides a conflicting filename extension.
        assertEquals(
            ArtifactDocumentFormat.Json,
            artifactDocumentFormat("application/json", "a.csv"),
        )
        assertEquals(ArtifactDocumentFormat.Csv, artifactDocumentFormat("text/csv", "a.json"))
        assertEquals(
            ArtifactDocumentFormat.Tsv,
            artifactDocumentFormat("text/tab-separated-values", "a.csv"),
        )
        assertEquals(
            ArtifactDocumentFormat.Code("xml"),
            artifactDocumentFormat("application/xml", "a.json"),
        )
        assertEquals(
            ArtifactDocumentFormat.PlainText,
            artifactDocumentFormat("application/x-custom", "a.json"),
        )
        assertEquals(
            ArtifactDocumentFormat.Markdown,
            artifactDocumentFormat("text/x-markdown", "README.txt"),
        )

        // text/json and code/config MIME types are recognized as previewable documents.
        assertTrue(isPreviewableDocument("text/json", "payload"))
        assertTrue(isPreviewableDocument("text/json; charset=utf-8", "payload.bin"))
        assertTrue(isPreviewableDocument("text/x-markdown", "notes"))
        assertFalse(isPreviewableDocument("application/zip", "payload.json"))
    }

    @Test
    fun codeAndConfigFormatsResolveMimeExtensionBasenameAndHtmlBoundary() {
        // Explicit specific code/config MIME types override extensions and work extensionless.
        val mimeCases =
            listOf(
                "application/xml" to "xml",
                "text/xml; charset=utf-8" to "xml",
                "text/yaml" to "yaml",
                "text/x-yaml" to "yaml",
                "application/yaml" to "yaml",
                "application/x-yaml" to "yaml",
                "application/toml" to "toml",
                "text/css" to "css",
                "text/javascript" to "js",
                "application/javascript" to "js",
                "text/typescript" to "ts",
                "text/x-python" to "py",
                "text/x-kotlin" to "kt",
                "text/x-java-source" to "java",
                "text/x-rust" to "rs",
                "text/x-go" to "go",
                "text/x-csharp" to "cs",
                "text/x-ruby" to "rb",
                "application/x-sh" to "sh",
                "application/sql" to "sql",
                "text/x-diff" to "diff",
                "text/x-ini" to "ini",
                "text/x-dockerfile" to "dockerfile",
                "text/x-makefile" to "makefile",
            )
        for ((mime, expectedLang) in mimeCases) {
            assertTrue("Expected previewable: $mime", isPreviewableDocument(mime, "artifact"))
            assertEquals(
                ArtifactDocumentFormat.Code(expectedLang),
                artifactDocumentFormat(mime, "artifact.json"),
            )
        }

        // Generic MIME falls back to code/config extensions and extensionless basenames.
        val extensionCases =
            listOf(
                "deploy.yaml" to "yaml",
                "deploy.YML" to "yaml",
                "manifest.xml" to "xml",
                "Cargo.toml" to "toml",
                "settings.ini" to "ini",
                "nginx.conf" to "conf",
                "local.properties" to "properties",
                ".env" to "env",
                "styles.css" to "css",
                "theme.scss" to "scss",
                "app.mjs" to "js",
                "App.tsx" to "tsx",
                "Main.kt" to "kt",
                "build.gradle" to "gradle",
                "script.py" to "py",
                "server.rs" to "rs",
                "main.go" to "go",
                "engine.hpp" to "cpp",
                "Program.cs" to "cs",
                "deploy.zsh" to "zsh",
                "schema.sql" to "sql",
                "fix.patch" to "diff",
                "rules.mk" to "makefile",
                "Dockerfile" to "dockerfile",
                "v1.0/Makefile" to "makefile",
            )
        for ((filename, expectedLang) in extensionCases) {
            for (generic in listOf("text/plain", "application/octet-stream", "")) {
                assertTrue(
                    "Expected previewable: $generic / $filename",
                    isPreviewableDocument(generic, filename),
                )
                assertEquals(
                    "Expected $expectedLang for $generic / $filename",
                    ArtifactDocumentFormat.Code(expectedLang),
                    artifactDocumentFormat(generic, filename),
                )
            }
        }

        // Extensionless plain-text docs are previewable as PlainText.
        for (doc in listOf("README", "LICENSE", "CHANGELOG", "AUTHORS")) {
            assertTrue(isPreviewableDocument("application/octet-stream", doc))
            assertEquals(
                ArtifactDocumentFormat.PlainText,
                artifactDocumentFormat("application/octet-stream", doc),
            )
        }

        // .ts resolves to text/plain instead of falling through to video/mp2ts, while explicit
        // video/mp2ts stays non-document.
        assertEquals("text/plain", artifactFileType("application/octet-stream", "ts"))
        assertTrue(isPreviewableDocument("application/octet-stream", "app.ts"))
        assertFalse(isPreviewableDocument("video/mp2ts", "clip.ts"))

        // Standalone .html/.htm remains excluded, while text-pipeline text/html or text/plain
        // highlights HTML source (e.g. inside ZIP archives).
        assertFalse(isPreviewableDocument("text/html", "index.html"))
        assertFalse(isPreviewableDocument("application/octet-stream", "index.html"))
        assertFalse(isPreviewableDocument("application/octet-stream", "page.htm"))
        assertEquals(
            ArtifactDocumentFormat.Code("html"),
            artifactDocumentFormat("text/html", "index.html"),
        )
        assertEquals(
            ArtifactDocumentFormat.Code("html"),
            artifactDocumentFormat("text/plain", "snippet.htm"),
        )
    }

    @Test
    fun developerDocumentsResolveAcrossDownloadsAttachmentsAndArchives() {
        val json = ArtifactDocumentFormat.Json
        val cases =
            mapOf(
                "trace.HAR" to json,
                "routes.geojson" to json,
                "settings.jsonc" to ArtifactDocumentFormat.Code("jsonc"),
                "data.proto" to ArtifactDocumentFormat.Code("proto"),
                "api.graphql" to ArtifactDocumentFormat.Code("graphql"),
                "query.gql" to ArtifactDocumentFormat.Code("graphql"),
                "main.tf" to ArtifactDocumentFormat.Code("tf"),
                "config.hcl" to ArtifactDocumentFormat.Code("hcl"),
                "sample.dart" to ArtifactDocumentFormat.Code("dart"),
                "index.php" to ArtifactDocumentFormat.Code("php"),
                "build.PS1" to ArtifactDocumentFormat.Code("ps1"),
            )
        for ((filename, format) in cases) {
            assertEquals(filename, ZipEntryKind.Document, ZipArchiveReader.classifyEntry(filename))
            for (type in
                listOf(
                    "application/octet-stream",
                    "text/plain",
                    ZipArchiveReader.mimeTypeForEntry(filename),
                )) {
                assertTrue(filename, isPreviewableDocument(type, filename))
                assertEquals(filename, format, artifactDocumentFormat(type, filename))
            }
        }
        assertEquals(json, artifactDocumentFormat("application/geo+json", "map"))
        assertEquals(
            ArtifactDocumentFormat.Code("graphql"),
            artifactDocumentFormat("application/graphql", "query"),
        )
        assertEquals(
            ArtifactDocumentFormat.Code("jsonc"),
            artifactDocumentFormat("application/json", "settings.jsonc"),
        )
        assertFalse(isPreviewableDocument("application/x-protobuf", "data.proto"))
        assertFalse(isPreviewableDocument("video/mp2t", "clip.ts"))
    }

    @Test
    fun prepareCodeForPreviewNormalizesDisplayPreservesCopyAndEnforcesBudgets() {
        val raw = "fun main() {\r\n\tprintln(\"hi\")\r\n}\r\n"
        val prepared =
            checkNotNull(
                parseArtifactStructuredText(ArtifactDocumentFormat.Code("kt"), raw)
                    as? ArtifactStructuredText.Code,
            )
        assertEquals("kt", prepared.language)
        assertEquals("Kotlin", prepared.label)
        assertEquals("fun main() {\n    println(\"hi\")\n}", prepared.displayText)
        assertEquals(raw, prepared.copyText)

        // Blank inputs return null so callers fall back cleanly to raw text.
        assertNull(prepareCodeForPreview("", "kt"))
        assertNull(prepareCodeForPreview("   \r\n\t  ", "yaml"))

        // Exact line budget: 10,000 lines passes, 10,001 lines returns null.
        val linesExact = (1..MAX_CODE_PREVIEW_LINES).joinToString("\n") { "x" } + "\n"
        val linesOver = (1..(MAX_CODE_PREVIEW_LINES + 1)).joinToString("\n") { "x" }
        assertNotNull(prepareCodeForPreview(linesExact, "py"))
        assertNull(prepareCodeForPreview(linesOver, "py"))

        // Tab-expanded display char budget across multi-line input: 512 KiB passes, 512 KiB + 1
        // returns null.
        val tabLine = "\t".repeat(100) + "\n" // 401 expanded chars per line
        val linesFit = MAX_CODE_PREVIEW_CHARS / 401
        val remainder = MAX_CODE_PREVIEW_CHARS - linesFit * 401
        val tabsExact = tabLine.repeat(linesFit) + "a".repeat(remainder)
        val tabsOver = tabsExact + "a"
        assertNotNull(prepareCodeForPreview(tabsExact, "makefile"))
        assertNull(prepareCodeForPreview(tabsOver, "makefile"))

        // Single-line length guard: 4,096 chars passes, 4,097 chars falls back to null.
        assertNotNull(prepareCodeForPreview("a".repeat(MAX_CODE_PREVIEW_LINE_CHARS), "js"))
        assertNull(prepareCodeForPreview("a".repeat(MAX_CODE_PREVIEW_LINE_CHARS + 1), "js"))
        assertNull(
            prepareCodeForPreview("\t".repeat(MAX_CODE_PREVIEW_LINE_CHARS / 4) + "a", "makefile"),
        )
    }

    @Test
    fun parseDelimitedTableHandlesCsvTsvQuotesNewlinesEmptyCellsAndClipboardTsv() {
        val csv =
            "name,note,score\r\n" +
                "\"Ada, Lovelace\",\"She said \"\"hi\"\"\r\nline 2\",100\r\n" +
                "Bob,,\r\n\r\n"
        val table =
            checkNotNull(
                parseArtifactStructuredText(ArtifactDocumentFormat.Csv, csv)
                    as? ArtifactStructuredText.Table,
            )
        assertEquals("CSV", table.formatLabel)
        assertEquals(
            listOf(
                listOf("name", "note", "score"),
                listOf("Ada, Lovelace", "She said \"hi\"\nline 2", "100"),
                listOf("Bob", "", ""),
            ),
            table.rows,
        )
        assertEquals(
            "name\tnote\tscore\nAda, Lovelace\tShe said \"hi\" line 2\t100\nBob\t\t",
            table.toClipboardTsv(),
        )

        val tsv = "col1\tcol2\n\"a\tb\"\t\"line1\rline2\""
        val tsvTable =
            checkNotNull(
                parseArtifactStructuredText(ArtifactDocumentFormat.Tsv, tsv)
                    as? ArtifactStructuredText.Table,
            )
        assertEquals("TSV", tsvTable.formatLabel)
        assertEquals(
            listOf(listOf("col1", "col2"), listOf("a\tb", "line1\nline2")),
            tsvTable.rows,
        )
        assertEquals("col1\tcol2\na b\tline1 line2", tsvTable.toClipboardTsv())

        // Single-row header-only and single-column tables are valid.
        val headerOnly = checkNotNull(parseDelimitedTable("id,name,status", ',', "CSV"))
        assertEquals(listOf(listOf("id", "name", "status")), headerOnly.rows)

        val singleColumn = checkNotNull(parseDelimitedTable("header\nvalue\n\"\"", ',', "CSV"))
        assertEquals(listOf(listOf("header"), listOf("value"), listOf("")), singleColumn.rows)

        // Quoted empty cell with embedded tab/newline sanitizes cleanly.
        val allEmptyRow = checkNotNull(parseDelimitedTable("a,b\n,", ',', "CSV"))
        assertEquals(listOf(listOf("a", "b"), listOf("", "")), allEmptyRow.rows)
    }

    @Test
    fun parseDelimitedTableReturnsNullForEmptyMalformedRaggedOrOverBudgetInputs() {
        assertNull(parseDelimitedTable("", ',', "CSV"))
        assertNull(parseDelimitedTable("   \r\n\n  ", ',', "CSV"))
        assertNull(parseDelimitedTable("\"unclosed", ',', "CSV"))
        assertNull(parseDelimitedTable("\"quoted\"extra,b\n1,2", ',', "CSV"))
        assertNull(parseDelimitedTable("mid\"quote,b\n1,2", ',', "CSV"))
        assertNull(parseDelimitedTable("a,b\n1", ',', "CSV"))
        assertNull(parseDelimitedTable("a,b\n1,2,3", ',', "CSV"))
        assertNull(parseDelimitedTable("a,b\n\n1,2", ',', "CSV"))

        // Column limit: 64 passes, 65 returns null.
        val cols64 = (1..MAX_STRUCTURED_TABLE_COLUMNS).joinToString(",") { "c$it" }
        val cols65 = (1..(MAX_STRUCTURED_TABLE_COLUMNS + 1)).joinToString(",") { "c$it" }
        assertNotNull(parseDelimitedTable(cols64, ',', "CSV"))
        assertNull(parseDelimitedTable(cols65, ',', "CSV"))

        // Row limit: 500 is complete, 501 returns bounded 500-row truncated prefix table.
        val rows500 = (1..MAX_STRUCTURED_TABLE_ROWS).joinToString("\n") { "r$it,v$it" }
        val rows500TrailingBlank = rows500 + "\n\n"
        val rows501 = (1..(MAX_STRUCTURED_TABLE_ROWS + 1)).joinToString("\n") { "r$it,v$it" }
        val exact500 = checkNotNull(parseDelimitedTable(rows500, ',', "CSV"))
        assertEquals(MAX_STRUCTURED_TABLE_ROWS, exact500.rows.size)
        assertFalse(exact500.truncated)
        val exact500Trailing = checkNotNull(parseDelimitedTable(rows500TrailingBlank, ',', "CSV"))
        assertEquals(MAX_STRUCTURED_TABLE_ROWS, exact500Trailing.rows.size)
        assertFalse(exact500Trailing.truncated)
        val truncated500 = checkNotNull(parseDelimitedTable(rows501, ',', "CSV"))
        assertEquals(MAX_STRUCTURED_TABLE_ROWS, truncated500.rows.size)
        assertTrue(truncated500.truncated)

        // Cell limit: 4000 (200x20) is complete, 4020 (201x20) returns 200-row truncated table.
        val row20 = (1..20).joinToString(",") { "v$it" }
        val cells4000 = (1..200).joinToString("\n") { row20 }
        val cells4020 = (1..201).joinToString("\n") { row20 }
        val exactCells = checkNotNull(parseDelimitedTable(cells4000, ',', "CSV"))
        assertEquals(200, exactCells.rows.size)
        assertFalse(exactCells.truncated)
        val truncatedCells = checkNotNull(parseDelimitedTable(cells4020, ',', "CSV"))
        assertEquals(200, truncatedCells.rows.size)
        assertTrue(truncatedCells.truncated)
    }

    @Test
    fun formatJsonForPreviewPrettyPrintsValidJsonAndPreservesOrderDuplicatesAndNumbers() {
        val input =
            """{"z":1,"a":"hello \"world\"\u00E9","a":2,"emptyObj":{ },"emptyArr":[ ],"nums":[-0,-42,3.14,1.5e-10,2E+8,9007199254740993],"flags":[true,false,null]}"""
        val expected =
            """
            {
              "z": 1,
              "a": "hello \"world\"\u00E9",
              "a": 2,
              "emptyObj": {},
              "emptyArr": [],
              "nums": [
                -0,
                -42,
                3.14,
                1.5e-10,
                2E+8,
                9007199254740993
              ],
              "flags": [
                true,
                false,
                null
              ]
            }
            """
                .trimIndent()
        val parsed =
            checkNotNull(
                parseArtifactStructuredText(ArtifactDocumentFormat.Json, input)
                    as? ArtifactStructuredText.FormattedJson,
            )
        assertEquals(expected, parsed.formatted)

        // Root primitives and empty containers are valid RFC 8259 JSON.
        assertEquals("\"hi\"", formatJsonForPreview("  \"hi\"  "))
        assertEquals("42", formatJsonForPreview("42"))
        assertEquals("true", formatJsonForPreview("true"))
        assertEquals("false", formatJsonForPreview("false"))
        assertEquals("null", formatJsonForPreview("null"))
        assertEquals("{}", formatJsonForPreview(" { \n } "))
        assertEquals("[]", formatJsonForPreview(" [ \t ] "))

        // PlainText and Markdown formats do not produce structured output.
        assertNull(parseArtifactStructuredText(ArtifactDocumentFormat.PlainText, "{\"a\":1}"))
        assertNull(parseArtifactStructuredText(ArtifactDocumentFormat.Markdown, "a,b\n1,2"))
    }

    @Test
    fun formatJsonForPreviewRejectsInvalidDepthAndOverBudgetInputsWithoutStackOverflow() {
        val invalidSamples =
            listOf(
                "",
                "   \t\r\n ",
                "{",
                "[",
                "{\"a\":1,}",
                "[1,2,]",
                "{'a':1}",
                "/* comment */ {}",
                "// comment\n{}",
                "{a:1}",
                "{} 1",
                "true1",
                "{\"a\":01}",
                "{\"a\":.5}",
                "{\"a\":1.}",
                "{\"a\":1e+}",
                "{\"a\":-}",
                "\"raw\nnewline\"",
                "\"raw\ttab\"",
                "\"bad\\x\"",
                "\"bad\\u123G\"",
                "\"bad\\u123\"",
                "{\"a\":}",
                "{\"a\" 1}",
                "[,1]",
            )
        for (sample in invalidSamples) {
            assertNull("Expected null for invalid JSON: $sample", formatJsonForPreview(sample))
        }

        // Exact depth boundary: 64 nested arrays pass, 65 returns null.
        val depth64 = "[".repeat(MAX_JSON_PREVIEW_DEPTH) + "]".repeat(MAX_JSON_PREVIEW_DEPTH)
        val depth65 =
            "[".repeat(MAX_JSON_PREVIEW_DEPTH + 1) + "]".repeat(MAX_JSON_PREVIEW_DEPTH + 1)
        assertNotNull(formatJsonForPreview(depth64))
        assertNull(formatJsonForPreview(depth65))

        // Deeply nested input (10,000 levels) must bail iteratively with zero StackOverflowError.
        val depth10000 = "[".repeat(10_000) + "]".repeat(10_000)
        assertNull(formatJsonForPreview(depth10000))

        // Line budget overflow (> 10,000 lines) returns null.
        val manyElements = "[" + (1..MAX_JSON_PREVIEW_LINES).joinToString(",") + "]"
        assertNull(formatJsonForPreview(manyElements))

        // Character budget overflow (> 512 KiB formatted) returns null.
        val hugeString = "\"" + "a".repeat(MAX_JSON_PREVIEW_CHARS) + "\""
        assertNull(formatJsonForPreview(hugeString))

        // Single-line limit: string value pushing a line over 4,096 chars falls back to null.
        val longString = """{"k":"${"x".repeat(MAX_CODE_PREVIEW_LINE_CHARS)}"}"""
        assertNull(formatJsonForPreview(longString))
    }

    @Test
    fun byteTruncatedDelimitedTableDropsPartialTrailingRowAndMidQuoteWithoutCorruptingValues() {
        val cutMidCell = "id,name,amount\n1,Alice,1000\n2,Bob,10"
        val parsed = checkNotNull(parseDelimitedTable(cutMidCell, ',', "CSV", byteTruncated = true))
        assertTrue(parsed.truncated)
        assertEquals(
            listOf(listOf("id", "name", "amount"), listOf("1", "Alice", "1000")),
            parsed.rows,
        )

        val cutMidQuote = "id,note\n1,\"hello\nworld\"\n2,\"unclosed\npartial"
        val parsedQuote =
            checkNotNull(parseDelimitedTable(cutMidQuote, ',', "CSV", byteTruncated = true))
        assertTrue(parsedQuote.truncated)
        assertEquals(
            listOf(listOf("id", "note"), listOf("1", "hello\nworld")),
            parsedQuote.rows,
        )

        assertNull(
            parseDelimitedTable(
                "id,name\n1,giant-incomplete-row",
                ',',
                "CSV",
                byteTruncated = true,
            ),
        )
    }

    @Test
    fun formatJsonForPreviewPrefixModeIndentsValidPrefixWithoutFakeClosingBrackets() {
        val minified = """{"id":1,"name":"Alice","items":[10,20,3"""
        val expected =
            """
            {
              "id": 1,
              "name": "Alice",
              "items": [
                10,
                20
            """
                .trimIndent()
        assertEquals(expected, formatJsonForPreview(minified, truncatedPrefix = true))

        assertEquals(
            "{\n  \"a\": 1",
            formatJsonForPreview("""{"a":1,"b":"unterminated""", truncatedPrefix = true),
        )
        assertEquals(
            "{\n  \"a\": 1",
            formatJsonForPreview("""{"a":1,"key""", truncatedPrefix = true),
        )
        assertEquals(
            "{\n  \"a\": 1",
            formatJsonForPreview("""{"a":1,"flag":tru""", truncatedPrefix = true),
        )
        assertEquals(
            "{\n  \"nested\": {\n    \"x\": 1\n  }",
            formatJsonForPreview("""{"nested":{"x":1},"next":{""", truncatedPrefix = true),
        )

        assertNull(formatJsonForPreview("""{"a":1,bad:2""", truncatedPrefix = true))
        assertNull(formatJsonForPreview("""{"a":1,"flag":trx""", truncatedPrefix = true))
        assertNull(
            formatJsonForPreview("""{"blob":"very_long_unterminated""", truncatedPrefix = true),
        )
    }

    @Test
    fun prepareArtifactDocumentTextCoordinatesTruncationMetadataAndLineTrimming() {
        val logPrepared =
            prepareArtifactDocumentText(
                format = ArtifactDocumentFormat.PlainText,
                rawText = "line1\nline2\npartial",
                byteTruncated = true,
                previewBytes = 19L,
                totalBytes = 10_000L,
            )
        assertEquals("line1\nline2", logPrepared.text)
        assertNull(logPrepared.structured)
        assertEquals(
            ArtifactTextTruncation(previewBytes = 19L, totalBytes = 10_000L),
            logPrepared.truncation,
        )

        val singleLinePrepared =
            prepareArtifactDocumentText(
                format = ArtifactDocumentFormat.PlainText,
                rawText = "single-line-without-breaks",
                byteTruncated = true,
                previewBytes = 26L,
                totalBytes = 10_000L,
            )
        assertEquals("single-line-without-breaks", singleLinePrepared.text)

        val rows505 = (1..505).joinToString("\n") { "k$it,v$it" }
        val rowOnlyCsv =
            prepareArtifactDocumentText(
                format = ArtifactDocumentFormat.Csv,
                rawText = rows505,
                byteTruncated = false,
                previewBytes = rows505.length.toLong(),
                totalBytes = rows505.length.toLong(),
            )
        val table = checkNotNull(rowOnlyCsv.structured as? ArtifactStructuredText.Table)
        assertEquals(MAX_STRUCTURED_TABLE_ROWS, table.rows.size)
        assertEquals(
            ArtifactTextTruncation(displayedRows = MAX_STRUCTURED_TABLE_ROWS),
            rowOnlyCsv.truncation,
        )

        val cutCsv =
            prepareArtifactDocumentText(
                format = ArtifactDocumentFormat.Csv,
                rawText = "a,b\n1,2\n3,4\n5,partial",
                byteTruncated = true,
                previewBytes = 21L,
                totalBytes = 500_000L,
            )
        assertEquals(
            ArtifactTextTruncation(previewBytes = 21L, totalBytes = 500_000L, displayedRows = 3),
            cutCsv.truncation,
        )

        // Stale metadata reporting totalBytes <= previewBytes is dropped on byte-truncated files.
        val staleTotalCsv =
            prepareArtifactDocumentText(
                format = ArtifactDocumentFormat.Csv,
                rawText = "a,b\n1,2\n3,4\n5,partial",
                byteTruncated = true,
                previewBytes = 21L,
                totalBytes = 21L,
            )
        assertEquals(
            ArtifactTextTruncation(previewBytes = 21L, totalBytes = null, displayedRows = 3),
            staleTotalCsv.truncation,
        )
        val staleTotalText =
            prepareArtifactDocumentText(
                format = ArtifactDocumentFormat.PlainText,
                rawText = "line1\nline2",
                byteTruncated = true,
                previewBytes = 21L,
                totalBytes = 10L,
            )
        assertEquals(
            ArtifactTextTruncation(previewBytes = 21L, totalBytes = null),
            staleTotalText.truncation,
        )
    }

    @Test
    fun prepareArtifactDocumentPreviewUnifiesMarkdownCodeAndTruncationHandling() = runTest {
        assertEquals(MAX_ARTIFACT_TEXT_BYTES, MAX_TEXT_BYTES)
        assertTrue(isArchiveDocumentExtension("html"))
        assertFalse(isPreviewableDocument("application/octet-stream", "index.html"))

        var parsedMarkdownCalls = 0
        val md =
            prepareArtifactDocumentPreview(
                contentType = "text/markdown",
                filename = "notes.md",
                rawText = "# Title\npartial",
                byteTruncated = true,
                previewBytes = 15L,
                totalBytes = 100L,
            ) { text ->
                parsedMarkdownCalls++
                TestArtifactMarkdownContent(text)
            }
        assertEquals(1, parsedMarkdownCalls)
        assertEquals("# Title", md.text)
        assertEquals("# Title", checkNotNull(md.markdown).text)
        assertNull(md.structured)
        assertEquals(ArtifactTextTruncation(previewBytes = 15L, totalBytes = 100L), md.truncation)

        val code =
            prepareArtifactDocumentPreview(
                contentType = "text/html",
                filename = "index.html",
                rawText = "<h1>Hi</h1>\n",
                byteTruncated = false,
            ) { text ->
                parsedMarkdownCalls++
                TestArtifactMarkdownContent(text)
            }
        assertEquals(1, parsedMarkdownCalls)
        assertNull(code.markdown)
        val structured = checkNotNull(code.structured as? ArtifactStructuredText.Code)
        assertEquals("html", structured.language)
        assertNull(code.truncation)
    }

    @Test
    fun toggleColumnCyclesAscDescUnsortedAndResetsOnColumnChange() {
        val initial: TableSortState? = null
        val asc = initial.toggleColumn(1)
        assertEquals(TableSortState(1, TableSortDirection.Ascending), asc)
        assertEquals(TableSortDirection.Ascending, asc.directionFor(1))
        assertNull(asc.directionFor(0))

        val desc = asc.toggleColumn(1)
        assertEquals(TableSortState(1, TableSortDirection.Descending), desc)
        assertEquals(TableSortDirection.Descending, desc.directionFor(1))

        val cleared = desc.toggleColumn(1)
        assertNull(cleared)

        val switched = desc.toggleColumn(2)
        assertEquals(TableSortState(2, TableSortDirection.Ascending), switched)
    }

    @Test
    fun parseTableNumberHandlesExact64BitIntegersFloatsZeroNormalizationAndRejectsInvalidTokens() {
        assertEquals(TableNumber.IntValue(0L), parseTableNumber("0"))
        assertEquals(TableNumber.IntValue(-42L), parseTableNumber(" -42 "))
        assertEquals(TableNumber.IntValue(100L), parseTableNumber("+100"))
        val bigA = checkNotNull(parseTableNumber("9007199254740992"))
        val bigB = checkNotNull(parseTableNumber("9007199254740993"))
        assertTrue(bigA is TableNumber.IntValue)
        assertTrue(bigB is TableNumber.IntValue)
        assertTrue(bigB > bigA)

        val floatMatch = checkNotNull(parseTableNumber("9007199254740992.0"))
        assertTrue(floatMatch is TableNumber.DoubleValue)
        assertEquals(0, bigA.compareTo(floatMatch))
        assertTrue(bigB > floatMatch)

        assertEquals(TableNumber.DoubleValue(0.0), parseTableNumber("-0.0"))
        assertEquals(TableNumber.DoubleValue(0.5), parseTableNumber(".5"))
        assertEquals(TableNumber.DoubleValue(1.0), parseTableNumber("1."))
        assertEquals(TableNumber.DoubleValue(0.0015), parseTableNumber("1.5e-3"))
        assertEquals(TableNumber.DoubleValue(-20000.0), parseTableNumber(" -2E+4 "))
        assertTrue(isNumericTableCell("3.14"))

        val invalid =
            listOf(
                "",
                "   ",
                "+",
                "-",
                ".",
                "+.",
                "-.",
                "1.2.3",
                "1\n2",
                "\u0661\u0662\u0663",
                "1e",
                "1e+",
                "10d",
                "3f",
                "3F",
                "0x10",
                "NaN",
                "Infinity",
                "-Infinity",
                "1e999999",
                "1".repeat(65),
                "$100",
                "1,200",
            )
        for (token in invalid) {
            assertNull("Expected null for '$token'", parseTableNumber(token))
            assertFalse("Expected non-numeric for '$token'", isNumericTableCell(token))
        }
    }

    @Test
    fun sortCsvTableRowsSortsNumericTextKeepsBlanksLastAndPreservesTieOrder() {
        val dataRows =
            listOf(
                listOf("beta", "10", "first"),
                listOf("   ", "", "blank"),
                listOf("Alpha", "-5", "second"),
                listOf("alpha", "2", "third"),
                listOf("Cara", "2.0", "fourth"),
            )

        val numericAsc = sortCsvTableRows(dataRows, TableSortState(1, TableSortDirection.Ascending))
        assertEquals(
            listOf("second", "third", "fourth", "first", "blank"),
            numericAsc.map { it[2] },
        )

        val numericDesc =
            sortCsvTableRows(dataRows, TableSortState(1, TableSortDirection.Descending))
        assertEquals(
            listOf("first", "third", "fourth", "second", "blank"),
            numericDesc.map { it[2] },
        )

        val textAsc = sortCsvTableRows(dataRows, TableSortState(0, TableSortDirection.Ascending))
        assertEquals(
            listOf("second", "third", "first", "fourth", "blank"),
            textAsc.map { it[2] },
        )

        val textDesc = sortCsvTableRows(dataRows, TableSortState(0, TableSortDirection.Descending))
        assertEquals(
            listOf("fourth", "first", "second", "third", "blank"),
            textDesc.map { it[2] },
        )

        // Mixed column: numbers rank before text in ascending, and blanks stay last in both.
        val mixed =
            listOf(
                listOf("zeta"),
                listOf(""),
                listOf("100"),
                listOf("20"),
                listOf("alpha"),
            )
        assertEquals(
            listOf("20", "100", "alpha", "zeta", ""),
            sortCsvTableRows(mixed, TableSortState(0, TableSortDirection.Ascending)).map { it[0] },
        )
        assertEquals(
            listOf("zeta", "alpha", "100", "20", ""),
            sortCsvTableRows(mixed, TableSortState(0, TableSortDirection.Descending)).map { it[0] },
        )
    }

    @Test
    fun filterAndSortCsvTableRowsComposesFilteringWithSorting() {
        val rows =
            listOf(
                listOf("Name", "Score", "Team"),
                listOf("Ada", "30", "Core"),
                listOf("Bob", "5", "Core"),
                listOf("Cara", "12", "Mobile"),
                listOf("Dan", "", "Core"),
            )

        val asc =
            filterAndSortCsvTableRows(
                rows = rows,
                query = "core",
                sort = TableSortState(1, TableSortDirection.Ascending),
            )
        assertEquals(listOf("Bob", "Ada", "Dan"), asc.map { it[0] })

        val desc =
            filterAndSortCsvTableRows(
                rows = rows,
                query = "core",
                sort = TableSortState(1, TableSortDirection.Descending),
            )
        assertEquals(listOf("Ada", "Bob", "Dan"), desc.map { it[0] })
    }

    @Test
    fun filterAndSortSqliteRowsSortsTypedCellsKeepsNullLastAndComposesWithFilter() {
        val rawRows =
            listOf(
                listOf(
                    SqliteCellValue.Number("9007199254740993"),
                    SqliteCellValue.Text("beta"),
                    SqliteCellValue.Blob(16L),
                ),
                listOf(
                    SqliteCellValue.Null,
                    SqliteCellValue.Null,
                    SqliteCellValue.Null,
                ),
                listOf(
                    SqliteCellValue.Number("9007199254740992"),
                    SqliteCellValue.Text(""),
                    SqliteCellValue.Blob(4L),
                ),
                listOf(
                    SqliteCellValue.Text("note"),
                    SqliteCellValue.Text("Alpha"),
                    SqliteCellValue.Blob(8L),
                ),
            )
        val formattedRows =
            listOf(
                listOf("9007199254740993", "beta", "[BLOB, 16 B]"),
                listOf("NULL", "NULL", "NULL"),
                listOf("9007199254740992", "", "[BLOB, 4 B]"),
                listOf("note", "Alpha", "[BLOB, 8 B]"),
            )

        // Column 0: exact 64-bit integer ordering, Number < Text, Null always last.
        val col0Asc =
            filterAndSortSqliteRows(
                rawRows,
                formattedRows,
                "",
                TableSortState(0, TableSortDirection.Ascending),
            )
        assertEquals(listOf(2, 0, 3, 1), col0Asc.map { it.originalIndex })

        val col0Desc =
            filterAndSortSqliteRows(
                rawRows,
                formattedRows,
                "",
                TableSortState(0, TableSortDirection.Descending),
            )
        assertEquals(listOf(3, 0, 2, 1), col0Desc.map { it.originalIndex })

        // Column 1: empty string "" sorts as Text (before "Alpha"), while NULL stays last.
        val col1Asc =
            filterAndSortSqliteRows(
                rawRows,
                formattedRows,
                "",
                TableSortState(1, TableSortDirection.Ascending),
            )
        assertEquals(listOf(2, 3, 0, 1), col1Asc.map { it.originalIndex })

        // Column 2: BLOB sorts by byteLength, NULL stays last in both directions.
        val col2Desc =
            filterAndSortSqliteRows(
                rawRows,
                formattedRows,
                "",
                TableSortState(2, TableSortDirection.Descending),
            )
        assertEquals(listOf(0, 3, 2, 1), col2Desc.map { it.originalIndex })

        // Filter on formatted "[BLOB," combined with ascending byteLength sort.
        val filteredBlobs =
            filterAndSortSqliteRows(
                rawRows,
                formattedRows,
                "blob",
                TableSortState(2, TableSortDirection.Ascending),
            )
        assertEquals(listOf(2, 3, 0), filteredBlobs.map { it.originalIndex })

        // Filter matching formatted "NULL".
        val filteredNull = filterAndSortSqliteRows(rawRows, formattedRows, "null", null)
        assertEquals(listOf(1), filteredNull.map { it.originalIndex })
    }
}
