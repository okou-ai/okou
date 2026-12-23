package ai.okou.android.artifacts

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtifactStructuredTextTest {
    private val csv = ArtifactDocumentFormat.Csv
    private val tsv = ArtifactDocumentFormat.Tsv
    private val json = ArtifactDocumentFormat.Json
    private val markdown = ArtifactDocumentFormat.Markdown
    private val plain = ArtifactDocumentFormat.PlainText
    private val asc = TableSortDirection.Ascending
    private val desc = TableSortDirection.Descending

    private fun code(lang: String) = ArtifactDocumentFormat.Code(lang)

    @Test
    fun documentFormatDetectsExplicitMimeGenericFallbackAndConflicts() {
        val explicitCases =
            listOf(
                Triple("text/csv", "data", csv),
                Triple("text/csv; charset=utf-8", "data.txt", csv),
                Triple("text/comma-separated-values", "export", csv),
                Triple("text/tab-separated-values", "export", tsv),
                Triple("application/json", "payload", json),
                Triple("text/json; charset=utf-8", "payload", json),
                Triple("text/markdown", "notes.txt", markdown),
                // Explicit specific MIME overrides a conflicting filename extension.
                Triple("application/json", "a.csv", json),
                Triple("text/csv", "a.json", csv),
                Triple("text/tab-separated-values", "a.csv", tsv),
                Triple("application/xml", "a.json", code("xml")),
                Triple("application/x-custom", "a.json", plain),
                Triple("text/x-markdown", "README.txt", markdown),
            )
        for ((mime, name, expected) in explicitCases) {
            assertEquals(expected, artifactDocumentFormat(mime, name))
        }

        // Generic MIME falls back to file extension (case-insensitive).
        val genericExtCases =
            listOf(
                "metrics.CSV" to csv,
                "metrics.Tsv" to tsv,
                "config.JSON" to json,
                "README.MD" to markdown,
                "notes.txt" to plain,
            )
        for (generic in
            listOf("text/plain", "text/plain; charset=utf-8", "application/octet-stream", "")) {
            for ((name, expected) in genericExtCases) {
                assertEquals(expected, artifactDocumentFormat(generic, name))
            }
        }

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
            assertEquals(code(expectedLang), artifactDocumentFormat(mime, "artifact.json"))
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
            assertEquals(plain, artifactDocumentFormat("application/octet-stream", doc))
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
        assertEquals(code("html"), artifactDocumentFormat("text/html", "index.html"))
        assertEquals(code("html"), artifactDocumentFormat("text/plain", "snippet.htm"))
    }

    @Test
    fun developerDocumentsResolveAcrossDownloadsAttachmentsAndArchives() {
        val cases =
            mapOf(
                "trace.HAR" to json,
                "routes.geojson" to json,
                "settings.jsonc" to code("jsonc"),
                "data.proto" to code("proto"),
                "api.graphql" to code("graphql"),
                "query.gql" to code("graphql"),
                "main.tf" to code("tf"),
                "config.hcl" to code("hcl"),
                "sample.dart" to code("dart"),
                "index.php" to code("php"),
                "build.PS1" to code("ps1"),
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
        assertEquals(code("graphql"), artifactDocumentFormat("application/graphql", "query"))
        assertEquals(code("jsonc"), artifactDocumentFormat("application/json", "settings.jsonc"))
        assertFalse(isPreviewableDocument("application/x-protobuf", "data.proto"))
        assertFalse(isPreviewableDocument("video/mp2t", "clip.ts"))
    }

    @Test
    fun prepareCodeForPreviewNormalizesDisplayPreservesCopyAndEnforcesBudgets() {
        val raw = "fun main() {\r\n\tprintln(\"hi\")\r\n}\r\n"
        val prepared =
            checkNotNull(
                parseArtifactStructuredText(code("kt"), raw) as? ArtifactStructuredText.Code,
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
        val csvInput =
            "name,note,score\r\n" +
                "\"Ada, Lovelace\",\"She said \"\"hi\"\"\r\nline 2\",100\r\n" +
                "Bob,,\r\n\r\n"
        val table =
            checkNotNull(
                parseArtifactStructuredText(csv, csvInput) as? ArtifactStructuredText.Table,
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

        val tsvInput = "col1\tcol2\n\"a\tb\"\t\"line1\rline2\""
        val tsvTable =
            checkNotNull(
                parseArtifactStructuredText(tsv, tsvInput) as? ArtifactStructuredText.Table,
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
                parseArtifactStructuredText(json, input) as? ArtifactStructuredText.FormattedJson,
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
        assertNull(parseArtifactStructuredText(plain, "{\"a\":1}"))
        assertNull(parseArtifactStructuredText(markdown, "a,b\n1,2"))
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
        fun prefix(raw: String) = formatJsonForPreview(raw, truncatedPrefix = true)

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
        assertEquals(expected, prefix(minified))

        for ((raw, formatted) in
            listOf(
                """{"a":1,"b":"unterminated""" to "{\n  \"a\": 1",
                """{"a":1,"key""" to "{\n  \"a\": 1",
                """{"a":1,"flag":tru""" to "{\n  \"a\": 1",
                """{"nested":{"x":1},"next":{""" to "{\n  \"nested\": {\n    \"x\": 1\n  }",
            )) {
            assertEquals(formatted, prefix(raw))
        }

        assertNull(prefix("""{"a":1,bad:2"""))
        assertNull(prefix("""{"a":1,"flag":trx"""))
        assertNull(prefix("""{"blob":"very_long_unterminated"""))
    }

    @Test
    fun prepareArtifactDocumentTextCoordinatesTruncationMetadataAndLineTrimming() {
        fun prepare(
            format: ArtifactDocumentFormat,
            rawText: String,
            previewBytes: Long,
            totalBytes: Long,
            byteTruncated: Boolean = true,
        ) = prepareArtifactDocumentText(format, rawText, byteTruncated, previewBytes, totalBytes)

        val logPrepared = prepare(plain, "line1\nline2\npartial", 19L, 10_000L)
        assertEquals("line1\nline2", logPrepared.text)
        assertNull(logPrepared.structured)
        assertEquals(ArtifactTextTruncation(19L, 10_000L), logPrepared.truncation)

        val singleLinePrepared = prepare(plain, "single-line-without-breaks", 26L, 10_000L)
        assertEquals("single-line-without-breaks", singleLinePrepared.text)

        val rows505 = (1..505).joinToString("\n") { "k$it,v$it" }
        val rows505Len = rows505.length.toLong()
        val rowOnlyCsv = prepare(csv, rows505, rows505Len, rows505Len, byteTruncated = false)
        val table = checkNotNull(rowOnlyCsv.structured as? ArtifactStructuredText.Table)
        assertEquals(MAX_STRUCTURED_TABLE_ROWS, table.rows.size)
        assertEquals(
            ArtifactTextTruncation(null, null, MAX_STRUCTURED_TABLE_ROWS),
            rowOnlyCsv.truncation,
        )

        val cutCsv = prepare(csv, "a,b\n1,2\n3,4\n5,partial", 21L, 500_000L)
        assertEquals(ArtifactTextTruncation(21L, 500_000L, 3), cutCsv.truncation)

        // Stale metadata reporting totalBytes <= previewBytes is dropped on byte-truncated files.
        val staleTotalCsv = prepare(csv, "a,b\n1,2\n3,4\n5,partial", 21L, 21L)
        assertEquals(ArtifactTextTruncation(21L, null, 3), staleTotalCsv.truncation)
        val staleTotalText = prepare(plain, "line1\nline2", 21L, 10L)
        assertEquals(ArtifactTextTruncation(21L, null), staleTotalText.truncation)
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
        val first = initial.toggleColumn(1)
        assertEquals(TableSortState(1, asc), first)
        assertEquals(asc, first.directionFor(1))
        assertNull(first.directionFor(0))

        val second = first.toggleColumn(1)
        assertEquals(TableSortState(1, desc), second)
        assertEquals(desc, second.directionFor(1))

        assertNull(second.toggleColumn(1))
        assertEquals(TableSortState(2, asc), second.toggleColumn(2))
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
        fun checkSort(
            rows: List<List<String>>,
            col: Int,
            dir: TableSortDirection,
            keyCol: Int,
            vararg expected: String,
        ) {
            assertEquals(
                expected.toList(),
                sortCsvTableRows(rows, TableSortState(col, dir)).map { it[keyCol] },
            )
        }

        val dataRows =
            listOf(
                listOf("beta", "10", "first"),
                listOf("   ", "", "blank"),
                listOf("Alpha", "-5", "second"),
                listOf("alpha", "2", "third"),
                listOf("Cara", "2.0", "fourth"),
            )
        checkSort(dataRows, 1, asc, 2, "second", "third", "fourth", "first", "blank")
        checkSort(dataRows, 1, desc, 2, "first", "third", "fourth", "second", "blank")
        checkSort(dataRows, 0, asc, 2, "second", "third", "first", "fourth", "blank")
        checkSort(dataRows, 0, desc, 2, "fourth", "first", "second", "third", "blank")

        // Mixed column: numbers rank before text in ascending, and blanks stay last in both.
        val mixed = listOf("zeta", "", "100", "20", "alpha").map(::listOf)
        checkSort(mixed, 0, asc, 0, "20", "100", "alpha", "zeta", "")
        checkSort(mixed, 0, desc, 0, "zeta", "alpha", "100", "20", "")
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
        fun filterSort(dir: TableSortDirection) =
            filterAndSortCsvTableRows(rows, "core", TableSortState(1, dir)).map { it[0] }

        assertEquals(listOf("Bob", "Ada", "Dan"), filterSort(asc))
        assertEquals(listOf("Ada", "Bob", "Dan"), filterSort(desc))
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
        fun assertOrder(query: String, sort: TableSortState?, vararg expected: Int) {
            assertEquals(
                expected.toList(),
                filterAndSortSqliteRows(rawRows, formattedRows, query, sort).map {
                    it.originalIndex
                },
            )
        }

        // Column 0: exact 64-bit integer ordering, Number < Text, Null always last.
        assertOrder("", TableSortState(0, asc), 2, 0, 3, 1)
        assertOrder("", TableSortState(0, desc), 3, 0, 2, 1)

        // Column 1: empty string "" sorts as Text (before "Alpha"), while NULL stays last.
        assertOrder("", TableSortState(1, asc), 2, 3, 0, 1)

        // Column 2: BLOB sorts by byteLength, NULL stays last in both directions.
        assertOrder("", TableSortState(2, desc), 0, 3, 2, 1)

        // Filter on formatted "[BLOB," combined with ascending byteLength sort.
        assertOrder("blob", TableSortState(2, asc), 2, 3, 0)

        // Filter matching formatted "NULL".
        assertOrder("null", null, 1)
    }
}
