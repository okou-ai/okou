package ai.okou.android.artifacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtifactStructuredTextTest {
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
            ArtifactDocumentFormat.PlainText,
            artifactDocumentFormat("application/xml", "a.json"),
        )

        // text/json is recognized as a previewable document MIME type.
        assertTrue(isPreviewableDocument("text/json", "payload"))
        assertTrue(isPreviewableDocument("text/json; charset=utf-8", "payload.bin"))
        assertFalse(isPreviewableDocument("application/zip", "payload.json"))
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

        // Row limit: 500 passes, 501 returns null.
        val rows500 = (1..MAX_STRUCTURED_TABLE_ROWS).joinToString("\n") { "r$it,v$it" }
        val rows501 = (1..(MAX_STRUCTURED_TABLE_ROWS + 1)).joinToString("\n") { "r$it,v$it" }
        assertEquals(
            MAX_STRUCTURED_TABLE_ROWS,
            checkNotNull(parseDelimitedTable(rows500, ',', "CSV")).rows.size,
        )
        assertNull(parseDelimitedTable(rows501, ',', "CSV"))

        // Cell limit: 4000 (200x20) passes, 4020 (201x20) returns null.
        val row20 = (1..20).joinToString(",") { "v$it" }
        val cells4000 = (1..200).joinToString("\n") { row20 }
        val cells4020 = (1..201).joinToString("\n") { row20 }
        assertNotNull(parseDelimitedTable(cells4000, ',', "CSV"))
        assertNull(parseDelimitedTable(cells4020, ',', "CSV"))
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
    }
}
