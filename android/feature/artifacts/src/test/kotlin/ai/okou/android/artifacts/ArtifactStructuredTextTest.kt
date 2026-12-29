package ai.okou.android.artifacts

import ai.okou.android.artifacts.ArtifactStructuredText as StructuredText
import org.junit.Assert.*
import org.junit.Test

class ArtifactStructuredTextTest {
    private fun code(lang: String) = ArtifactDocumentFormat.Code(lang)

    @Test
    fun prepareCodeForPreviewNormalizesDisplayPreservesCopyAndEnforcesBudgets() {
        val raw = "fun main() {\r\n\tprintln(\"hi\")\r\n}\r\n"
        val artifactStructuredText =
            parseArtifactStructuredText(code("kt"), raw) as? StructuredText.Code
        val prepared = checkNotNull(artifactStructuredText)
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
    fun parseTableNumberHandlesExact64BitIntegersFloatsZeroNormalizationAndRejectsInvalidTokens() {
        val bigA = checkNotNull(parseTableNumber("9007199254740992"))
        val bigB = checkNotNull(parseTableNumber("9007199254740993"))
        assertTrue(bigB > bigA)

        val floatMatch = checkNotNull(parseTableNumber("9007199254740992.0"))
        assertEquals(0, bigA.compareTo(floatMatch))
        assertTrue(bigB > floatMatch)

        assertEquals(TableNumber.DoubleValue(0.0), parseTableNumber("-0.0"))
        assertEquals(TableNumber.DoubleValue(0.5), parseTableNumber(".5"))
        assertEquals(TableNumber.DoubleValue(0.0015), parseTableNumber("1.5e-3"))

        val invalid =
            listOf(
                "   ",
                "+",
                "1.2.3",
                "1\n2",
                "\u0661\u0662\u0663",
                "1e",
                "0x10",
                "NaN",
                "Infinity",
                "1e999999",
                "1".repeat(65),
                "1,200",
            )
        for (token in invalid) assertNull(token, parseTableNumber(token))
    }
}
