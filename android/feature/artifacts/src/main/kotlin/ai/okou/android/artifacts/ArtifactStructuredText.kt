package ai.okou.android.artifacts

import ai.okou.android.chat.codeDisplayText
import ai.okou.android.chat.codeLanguageName

const val MAX_STRUCTURED_TABLE_ROWS = 500
const val MAX_STRUCTURED_TABLE_COLUMNS = 64
const val MAX_STRUCTURED_TABLE_CELLS = 4_000
const val MAX_JSON_PREVIEW_DEPTH = 64
const val MAX_JSON_PREVIEW_CHARS = 512 * 1024
const val MAX_JSON_PREVIEW_LINES = 10_000
const val MAX_CODE_PREVIEW_CHARS = 512 * 1024
const val MAX_CODE_PREVIEW_LINES = 10_000

private val structuredTableCellSeparators = Regex("[\\t\\r\\n]+")

sealed interface ArtifactStructuredText {
    data class Table(val formatLabel: String, val rows: List<List<String>>) :
        ArtifactStructuredText {
        fun toClipboardTsv(): String =
            rows.joinToString("\n") { row ->
                row.joinToString("\t") { cell ->
                    cell.replace(structuredTableCellSeparators, " ")
                }
            }
    }

    data class FormattedJson(val formatted: String) : ArtifactStructuredText

    data class Code(
        val language: String,
        val label: String,
        val displayText: String,
        val copyText: String,
    ) : ArtifactStructuredText
}

fun parseArtifactStructuredText(
    format: ArtifactDocumentFormat,
    text: String,
): ArtifactStructuredText? =
    when (format) {
        ArtifactDocumentFormat.Csv ->
            parseDelimitedTable(text, delimiter = ',', formatLabel = "CSV")
        ArtifactDocumentFormat.Tsv ->
            parseDelimitedTable(text, delimiter = '\t', formatLabel = "TSV")
        ArtifactDocumentFormat.Json ->
            formatJsonForPreview(text)?.let(ArtifactStructuredText::FormattedJson)
        is ArtifactDocumentFormat.Code -> prepareCodeForPreview(text, format.language)
        ArtifactDocumentFormat.PlainText,
        ArtifactDocumentFormat.Markdown -> null
    }

/**
 * Prepares bounded source code or configuration text for syntax-highlighted card rendering.
 * Normalizes line endings and expands tabs for display while preserving original BOM-stripped
 * source for clipboard copy. Returns `null` for blank or over-budget input so callers fall back
 * cleanly to raw selectable text.
 */
fun prepareCodeForPreview(text: String, language: String): ArtifactStructuredText.Code? {
    if (text.isBlank()) return null
    val effectiveLength =
        when {
            text.endsWith("\r\n") -> text.length - 2
            text.endsWith("\n") || text.endsWith("\r") -> text.length - 1
            else -> text.length
        }
    var lines = 1
    var expandedChars = 0
    var column = 0
    var index = 0
    while (index < effectiveLength) {
        val ch = text[index]
        when (ch) {
            '\r',
            '\n' -> {
                lines++
                if (lines > MAX_CODE_PREVIEW_LINES) return null
                expandedChars++
                if (expandedChars > MAX_CODE_PREVIEW_CHARS) return null
                column = 0
                index +=
                    if (ch == '\r' && index + 1 < effectiveLength && text[index + 1] == '\n') 2
                    else 1
            }
            '\t' -> {
                val spaces = 4 - column % 4
                expandedChars += spaces
                if (expandedChars > MAX_CODE_PREVIEW_CHARS) return null
                column += spaces
                index++
            }
            else -> {
                expandedChars++
                if (expandedChars > MAX_CODE_PREVIEW_CHARS) return null
                if (!ch.isLowSurrogate()) column++
                index++
            }
        }
    }
    val displayText = codeDisplayText(text)
    if (displayText.isEmpty()) return null
    return ArtifactStructuredText.Code(
        language = language,
        label = codeLanguageName(language),
        displayText = displayText,
        copyText = text,
    )
}

/**
 * Parses strict RFC 4180 delimited data into a bounded rectangular table. Returns `null` for empty,
 * malformed, ragged, or over-budget input so the viewer falls back cleanly to raw selectable text.
 */
fun parseDelimitedTable(
    text: String,
    delimiter: Char,
    formatLabel: String,
): ArtifactStructuredText.Table? {
    if (text.isBlank()) return null
    val rows = mutableListOf<List<String>>()
    val unquotedBlankRows = mutableListOf<Boolean>()
    var row = mutableListOf<String>()
    val cell = StringBuilder()
    var quoted = false
    var closedQuote = false
    var totalCells = 0

    fun finishCell(): Boolean {
        if (row.size >= MAX_STRUCTURED_TABLE_COLUMNS) return false
        row.add(cell.toString())
        cell.setLength(0)
        closedQuote = false
        totalCells++
        return totalCells <= MAX_STRUCTURED_TABLE_CELLS + MAX_STRUCTURED_TABLE_COLUMNS
    }

    fun finishRow(): Boolean {
        val unquotedBlank = row.isEmpty() && cell.isEmpty() && !closedQuote
        if (!finishCell()) return false
        rows.add(row)
        unquotedBlankRows.add(unquotedBlank)
        row = mutableListOf()
        // Allow a few trailing EOF blank lines before trimming; bail early on huge inputs.
        return rows.size <= MAX_STRUCTURED_TABLE_ROWS + 16
    }

    var index = 0
    while (index < text.length) {
        val ch = text[index]
        if (quoted) {
            when (ch) {
                '"' -> {
                    if (index + 1 < text.length && text[index + 1] == '"') {
                        cell.append('"')
                        index += 2
                    } else {
                        quoted = false
                        closedQuote = true
                        index++
                    }
                }
                '\r' -> {
                    cell.append('\n')
                    index += if (index + 1 < text.length && text[index + 1] == '\n') 2 else 1
                }
                else -> {
                    cell.append(ch)
                    index++
                }
            }
        } else {
            when (ch) {
                delimiter -> {
                    if (!finishCell()) return null
                    index++
                }
                '\r',
                '\n' -> {
                    if (!finishRow()) return null
                    index +=
                        if (ch == '\r' && index + 1 < text.length && text[index + 1] == '\n') {
                            2
                        } else {
                            1
                        }
                }
                '"' -> {
                    if (closedQuote || cell.isNotEmpty()) return null
                    quoted = true
                    index++
                }
                else -> {
                    if (closedQuote) return null
                    cell.append(ch)
                    index++
                }
            }
        }
    }

    if (quoted) return null
    if (cell.isNotEmpty() || closedQuote || row.isNotEmpty()) {
        if (!finishRow()) return null
    }

    while (rows.isNotEmpty() && unquotedBlankRows.last()) {
        rows.removeAt(rows.lastIndex)
        unquotedBlankRows.removeAt(unquotedBlankRows.lastIndex)
    }

    if (rows.isEmpty()) return null
    val columns = rows.first().size
    if (columns == 0 || columns > MAX_STRUCTURED_TABLE_COLUMNS) return null
    if (rows.size > MAX_STRUCTURED_TABLE_ROWS || rows.size * columns > MAX_STRUCTURED_TABLE_CELLS) {
        return null
    }
    if (rows.any { it.size != columns }) return null
    if (rows.size == 1 && columns == 1 && rows[0][0].isBlank()) return null

    return ArtifactStructuredText.Table(formatLabel = formatLabel, rows = rows)
}

private enum class JsonContainer {
    Object,
    Array,
}

private enum class JsonExpect {
    Value,
    AfterValue,
}

/**
 * Iteratively validates and pretty-prints RFC 8259 JSON with 2-space indentation. Preserves key
 * order, duplicate keys, and exact token text without stack recursion. Returns `null` for invalid
 * or over-budget JSON so callers fall back cleanly to raw selectable text.
 */
fun formatJsonForPreview(text: String): String? {
    val length = text.length
    var index = skipJsonWhitespace(text, 0)
    if (index >= length) return null

    val out = StringBuilder(minOf(length + length / 2, MAX_JSON_PREVIEW_CHARS))
    val stack = ArrayDeque<JsonContainer>()
    var expect = JsonExpect.Value
    var lines = 1

    fun appendChecked(value: String): Boolean {
        if (out.length + value.length > MAX_JSON_PREVIEW_CHARS) return false
        out.append(value)
        return true
    }

    fun appendSliceChecked(start: Int, end: Int): Boolean {
        if (out.length + (end - start) > MAX_JSON_PREVIEW_CHARS) return false
        out.append(text, start, end)
        return true
    }

    fun appendNewlineIndent(depth: Int): Boolean {
        val spaces = depth * 2
        lines++
        if (lines > MAX_JSON_PREVIEW_LINES) return false
        if (out.length + 1 + spaces > MAX_JSON_PREVIEW_CHARS) return false
        out.append('\n')
        repeat(spaces) { out.append(' ') }
        return true
    }

    fun readObjectKeyAndColon(): Boolean {
        val keyEnd = scanJsonString(text, index)
        if (keyEnd < 0) return false
        if (!appendSliceChecked(index, keyEnd)) return false
        index = skipJsonWhitespace(text, keyEnd)
        if (index >= length || text[index] != ':') return false
        index = skipJsonWhitespace(text, index + 1)
        return appendChecked(": ")
    }

    while (true) {
        if (expect == JsonExpect.Value) {
            if (index >= length) return null
            when (text[index]) {
                '{' -> {
                    if (stack.size >= MAX_JSON_PREVIEW_DEPTH) return null
                    index = skipJsonWhitespace(text, index + 1)
                    if (index < length && text[index] == '}') {
                        index++
                        if (!appendChecked("{}")) return null
                        expect = JsonExpect.AfterValue
                    } else {
                        stack.addLast(JsonContainer.Object)
                        if (!appendChecked("{") || !appendNewlineIndent(stack.size)) return null
                        if (!readObjectKeyAndColon()) return null
                    }
                }
                '[' -> {
                    if (stack.size >= MAX_JSON_PREVIEW_DEPTH) return null
                    index = skipJsonWhitespace(text, index + 1)
                    if (index < length && text[index] == ']') {
                        index++
                        if (!appendChecked("[]")) return null
                        expect = JsonExpect.AfterValue
                    } else {
                        stack.addLast(JsonContainer.Array)
                        if (!appendChecked("[") || !appendNewlineIndent(stack.size)) return null
                    }
                }
                '"' -> {
                    val end = scanJsonString(text, index)
                    if (end < 0 || !appendSliceChecked(index, end)) return null
                    index = end
                    expect = JsonExpect.AfterValue
                }
                '-',
                in '0'..'9' -> {
                    val end = scanJsonNumber(text, index)
                    if (end < 0 || !appendSliceChecked(index, end)) return null
                    index = end
                    expect = JsonExpect.AfterValue
                }
                't' -> {
                    if (!text.startsWith("true", index) || !appendChecked("true")) return null
                    index += 4
                    expect = JsonExpect.AfterValue
                }
                'f' -> {
                    if (!text.startsWith("false", index) || !appendChecked("false")) return null
                    index += 5
                    expect = JsonExpect.AfterValue
                }
                'n' -> {
                    if (!text.startsWith("null", index) || !appendChecked("null")) return null
                    index += 4
                    expect = JsonExpect.AfterValue
                }
                else -> return null
            }
        } else {
            index = skipJsonWhitespace(text, index)
            if (stack.isEmpty()) {
                return if (index == length) out.toString() else null
            }
            if (index >= length) return null
            when (stack.last()) {
                JsonContainer.Object ->
                    when (text[index]) {
                        ',' -> {
                            index = skipJsonWhitespace(text, index + 1)
                            if (!appendChecked(",") || !appendNewlineIndent(stack.size)) return null
                            if (!readObjectKeyAndColon()) return null
                            expect = JsonExpect.Value
                        }
                        '}' -> {
                            index++
                            stack.removeLast()
                            if (!appendNewlineIndent(stack.size) || !appendChecked("}")) return null
                        }
                        else -> return null
                    }
                JsonContainer.Array ->
                    when (text[index]) {
                        ',' -> {
                            index = skipJsonWhitespace(text, index + 1)
                            if (!appendChecked(",") || !appendNewlineIndent(stack.size)) return null
                            expect = JsonExpect.Value
                        }
                        ']' -> {
                            index++
                            stack.removeLast()
                            if (!appendNewlineIndent(stack.size) || !appendChecked("]")) return null
                        }
                        else -> return null
                    }
            }
        }
    }
}

private fun skipJsonWhitespace(text: String, start: Int): Int {
    var index = start
    while (index < text.length) {
        when (text[index]) {
            ' ',
            '\t',
            '\n',
            '\r' -> index++
            else -> return index
        }
    }
    return index
}

private fun scanJsonString(text: String, start: Int): Int {
    if (start >= text.length || text[start] != '"') return -1
    var index = start + 1
    while (index < text.length) {
        val ch = text[index]
        when {
            ch == '"' -> return index + 1
            ch == '\\' -> {
                if (index + 1 >= text.length) return -1
                when (text[index + 1]) {
                    '"',
                    '\\',
                    '/',
                    'b',
                    'f',
                    'n',
                    'r',
                    't' -> index += 2
                    'u' -> {
                        if (index + 5 >= text.length) return -1
                        for (offset in 2..5) {
                            if (!text[index + offset].isJsonHexDigit()) return -1
                        }
                        index += 6
                    }
                    else -> return -1
                }
            }
            ch.code < 0x20 -> return -1
            else -> index++
        }
    }
    return -1
}

private fun scanJsonNumber(text: String, start: Int): Int {
    var index = start
    if (index < text.length && text[index] == '-') index++
    if (index >= text.length) return -1
    when (text[index]) {
        '0' -> index++
        in '1'..'9' -> {
            index++
            while (index < text.length && text[index] in '0'..'9') index++
        }
        else -> return -1
    }
    if (index < text.length && text[index] == '.') {
        index++
        val fractionStart = index
        while (index < text.length && text[index] in '0'..'9') index++
        if (index == fractionStart) return -1
    }
    if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
        index++
        if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
        val exponentStart = index
        while (index < text.length && text[index] in '0'..'9') index++
        if (index == exponentStart) return -1
    }
    return index
}

private fun Char.isJsonHexDigit(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
