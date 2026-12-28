package ai.okou.android.artifacts

import ai.okou.android.chat.codeDisplayText
import ai.okou.android.chat.codeLanguageName
import ai.okou.android.chat.codeTabWidth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val MAX_STRUCTURED_TABLE_ROWS = 500
const val MAX_STRUCTURED_TABLE_COLUMNS = 64
const val MAX_STRUCTURED_TABLE_CELLS = 4_000
const val MAX_JSON_PREVIEW_DEPTH = 64
const val MAX_JSON_PREVIEW_CHARS = 512 * 1024
const val MAX_JSON_PREVIEW_LINES = 10_000
const val MAX_CODE_PREVIEW_CHARS = 512 * 1024
const val MAX_CODE_PREVIEW_LINES = 10_000
const val MAX_CODE_PREVIEW_LINE_CHARS = 4_096

private const val JSON_SCAN_INVALID = -1
private const val JSON_SCAN_TRUNCATED = -2

private val structuredTableCellSeparators = Regex("[\\t\\r\\n]+")

data class ArtifactTextTruncation(
    val previewBytes: Long? = null,
    val totalBytes: Long? = null,
    val displayedRows: Int? = null,
)

data class PreparedArtifactText(
    val text: String,
    val structured: ArtifactStructuredText?,
    val truncation: ArtifactTextTruncation?,
)

data class PreparedArtifactDocument<M : ArtifactMarkdownContent>(
    val text: String,
    val markdown: M?,
    val structured: ArtifactStructuredText?,
    val truncation: ArtifactTextTruncation?,
)

suspend fun <M : ArtifactMarkdownContent> prepareArtifactDocumentPreview(
    contentType: String,
    filename: String,
    rawText: String,
    byteTruncated: Boolean,
    previewBytes: Long? = null,
    totalBytes: Long? = null,
    parseMarkdown: (String) -> M? = { null },
): PreparedArtifactDocument<M> =
    withContext(Dispatchers.Default) {
        val format = artifactDocumentFormat(contentType, filename)
        val prepared =
            prepareArtifactDocumentText(
                format = format,
                rawText = rawText,
                byteTruncated = byteTruncated,
                previewBytes = previewBytes,
                totalBytes = totalBytes,
            )
        val markdown =
            if (format == ArtifactDocumentFormat.Markdown) {
                parseMarkdown(prepared.text)
            } else null
        PreparedArtifactDocument(
            text = prepared.text,
            markdown = markdown,
            structured = prepared.structured,
            truncation = prepared.truncation,
        )
    }

sealed interface ArtifactStructuredText {
    data class Table(
        val formatLabel: String,
        val rows: List<List<String>>,
        val truncated: Boolean = false,
    ) : ArtifactStructuredText {
        fun toClipboardTsv(): String =
            rows.joinToString("\n") { row ->
                row.joinToString("\t") { cell ->
                    cell.replace(structuredTableCellSeparators, " ")
                }
            }
    }

    data class FormattedJson(val formatted: String, val truncated: Boolean = false) :
        ArtifactStructuredText {
        internal val structure = if (truncated) null else documentStructure("json", formatted)
    }

    data class Code(
        val language: String,
        val label: String,
        val displayText: String,
        val copyText: String,
        val truncated: Boolean = false,
    ) : ArtifactStructuredText {
        internal val diff =
            if (language == "diff" && !truncated) indexUnifiedDiff(copyText, displayText) else null
        internal val structure = if (truncated) null else documentStructure(language, copyText)
    }
}

fun prepareArtifactDocumentText(
    format: ArtifactDocumentFormat,
    rawText: String,
    byteTruncated: Boolean,
    previewBytes: Long? = null,
    totalBytes: Long? = null,
): PreparedArtifactText {
    val effectivePreviewBytes = previewBytes.takeIf { byteTruncated }
    val effectiveTotalBytes = totalBytes?.takeIf {
        byteTruncated && (effectivePreviewBytes == null || it > effectivePreviewBytes)
    }
    val byteTruncation =
        if (byteTruncated) {
            ArtifactTextTruncation(
                previewBytes = effectivePreviewBytes,
                totalBytes = effectiveTotalBytes,
            )
        } else null
    return when (format) {
        ArtifactDocumentFormat.Csv,
        ArtifactDocumentFormat.Tsv -> {
            val table =
                parseDelimitedTable(
                    text = rawText,
                    delimiter = if (format == ArtifactDocumentFormat.Csv) ',' else '\t',
                    formatLabel = if (format == ArtifactDocumentFormat.Csv) "CSV" else "TSV",
                    byteTruncated = byteTruncated,
                )
            if (table != null) {
                val truncation =
                    if (table.truncated) {
                        ArtifactTextTruncation(
                            previewBytes = effectivePreviewBytes,
                            totalBytes = effectiveTotalBytes,
                            displayedRows = table.rows.size,
                        )
                    } else null
                PreparedArtifactText(text = rawText, structured = table, truncation = truncation)
            } else {
                val displayText =
                    if (byteTruncated) trimIncompleteTrailingLine(rawText) else rawText
                PreparedArtifactText(
                    text = displayText,
                    structured = null,
                    truncation = byteTruncation,
                )
            }
        }
        ArtifactDocumentFormat.Json -> {
            val formatted = formatJsonForPreview(rawText, truncatedPrefix = byteTruncated)
            if (formatted != null) {
                PreparedArtifactText(
                    text = rawText,
                    structured = ArtifactStructuredText.FormattedJson(formatted, byteTruncated),
                    truncation = byteTruncation,
                )
            } else {
                val displayText =
                    if (byteTruncated) trimIncompleteTrailingLine(rawText) else rawText
                PreparedArtifactText(
                    text = displayText,
                    structured = null,
                    truncation = byteTruncation,
                )
            }
        }
        is ArtifactDocumentFormat.Code -> {
            val displayText = if (byteTruncated) trimIncompleteTrailingLine(rawText) else rawText
            val code = prepareCodeForPreview(displayText, format.language, byteTruncated)
            PreparedArtifactText(
                text = displayText,
                structured = code,
                truncation = byteTruncation,
            )
        }
        ArtifactDocumentFormat.Markdown,
        ArtifactDocumentFormat.PlainText -> {
            val displayText = if (byteTruncated) trimIncompleteTrailingLine(rawText) else rawText
            PreparedArtifactText(
                text = displayText,
                structured = null,
                truncation = byteTruncation,
            )
        }
    }
}

internal fun trimIncompleteTrailingLine(text: String): String {
    val lastBreak = text.lastIndexOfAny(charArrayOf('\n', '\r'))
    if (lastBreak <= 0) return text
    val end =
        if (text[lastBreak] == '\n' && text[lastBreak - 1] == '\r') lastBreak - 1 else lastBreak
    return if (end > 0) text.substring(0, end) else text
}

fun parseArtifactStructuredText(
    format: ArtifactDocumentFormat,
    text: String,
    byteTruncated: Boolean = false,
): ArtifactStructuredText? =
    when (format) {
        ArtifactDocumentFormat.Csv ->
            parseDelimitedTable(
                text = text,
                delimiter = ',',
                formatLabel = "CSV",
                byteTruncated = byteTruncated,
            )
        ArtifactDocumentFormat.Tsv ->
            parseDelimitedTable(
                text = text,
                delimiter = '\t',
                formatLabel = "TSV",
                byteTruncated = byteTruncated,
            )
        ArtifactDocumentFormat.Json ->
            formatJsonForPreview(text, truncatedPrefix = byteTruncated)?.let {
                ArtifactStructuredText.FormattedJson(it, byteTruncated)
            }
        is ArtifactDocumentFormat.Code ->
            prepareCodeForPreview(text, format.language, byteTruncated)
        ArtifactDocumentFormat.PlainText,
        ArtifactDocumentFormat.Markdown -> null
    }

/**
 * Prepares bounded source code or configuration text for syntax-highlighted card rendering.
 * Normalizes line endings and expands tabs for display while preserving original BOM-stripped
 * source for clipboard copy. Returns `null` for blank or over-budget input so callers fall back
 * cleanly to raw selectable text.
 */
fun prepareCodeForPreview(
    text: String,
    language: String,
    byteTruncated: Boolean = false,
): ArtifactStructuredText.Code? {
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
                val spaces = codeTabWidth(column)
                expandedChars += spaces
                if (expandedChars > MAX_CODE_PREVIEW_CHARS) return null
                column += spaces
                if (column > MAX_CODE_PREVIEW_LINE_CHARS) return null
                index++
            }
            else -> {
                expandedChars++
                if (expandedChars > MAX_CODE_PREVIEW_CHARS) return null
                if (!ch.isLowSurrogate()) {
                    column++
                    if (column > MAX_CODE_PREVIEW_LINE_CHARS) return null
                }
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
        truncated = byteTruncated,
    )
}

/**
 * Parses strict RFC 4180 delimited data into a bounded rectangular table. Stops cleanly and marks
 * the returned table as truncated when rows reach [MAX_STRUCTURED_TABLE_ROWS] or cells reach
 * [MAX_STRUCTURED_TABLE_CELLS]. When [byteTruncated] is true, discards any incomplete trailing
 * record at EOF so a partial last column or unclosed quoted field never corrupts table cells, and
 * requires at least two complete rows. Returns `null` for empty, malformed, ragged, or over-column
 * inputs so the viewer falls back cleanly to raw selectable text.
 */
fun parseDelimitedTable(
    text: String,
    delimiter: Char,
    formatLabel: String,
    byteTruncated: Boolean = false,
): ArtifactStructuredText.Table? {
    if (text.isBlank()) return null
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val cell = StringBuilder()
    var quoted = false
    var closedQuote = false
    var headerColumns = -1
    var pendingBlankRows = 0
    var rowsTruncated = false

    fun hasCapacityForNextRow(): Boolean {
        val cols = headerColumns
        if (cols <= 0) return true
        return rows.size < MAX_STRUCTURED_TABLE_ROWS &&
            (rows.size + 1) * cols <= MAX_STRUCTURED_TABLE_CELLS
    }

    fun finishCell(): Boolean {
        if (row.size >= MAX_STRUCTURED_TABLE_COLUMNS) return false
        row.add(cell.toString())
        cell.setLength(0)
        closedQuote = false
        return true
    }

    /** Returns `true` to keep parsing, `false` to abort with null, or sets [rowsTruncated]. */
    fun finishRow(): Boolean {
        val unquotedBlank = row.isEmpty() && cell.isEmpty() && !closedQuote
        if (unquotedBlank) {
            if (headerColumns < 0) {
                // Leading blank line establishes a 1-column header, matching strict RFC 4180.
                rows.add(listOf(""))
                headerColumns = 1
            } else {
                pendingBlankRows++
            }
            row = mutableListOf()
            return true
        }
        if (!finishCell()) return false
        val finished = row
        row = mutableListOf()
        if (headerColumns < 0) {
            if (finished.isEmpty() || finished.size > MAX_STRUCTURED_TABLE_COLUMNS) return false
            headerColumns = finished.size
            if (headerColumns > MAX_STRUCTURED_TABLE_CELLS) return false
            rows.add(finished)
            return true
        }
        if (pendingBlankRows > 0) {
            if (headerColumns != 1) return false
            while (pendingBlankRows > 0) {
                if (!hasCapacityForNextRow()) {
                    rowsTruncated = true
                    return true
                }
                rows.add(listOf(""))
                pendingBlankRows--
            }
        }
        if (finished.size != headerColumns) return false
        if (!hasCapacityForNextRow()) {
            rowsTruncated = true
            return true
        }
        rows.add(finished)
        return true
    }

    var index = 0
    while (index < text.length && !rowsTruncated) {
        if (
            headerColumns > 0 &&
                !hasCapacityForNextRow() &&
                row.isEmpty() &&
                cell.isEmpty() &&
                !quoted &&
                !closedQuote
        ) {
            // Budget is already full; check whether any non-blank content follows.
            var lookahead = index
            while (
                lookahead < text.length && (text[lookahead] == '\r' || text[lookahead] == '\n')
            ) {
                lookahead++
            }
            if (lookahead < text.length) {
                rowsTruncated = true
            }
            break
        }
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

    if (!rowsTruncated && !byteTruncated) {
        if (quoted) return null
        if (cell.isNotEmpty() || closedQuote || row.isNotEmpty()) {
            if (!finishRow()) return null
        }
    }

    if (rows.isEmpty()) return null
    val columns = rows.first().size
    if (columns == 0 || columns > MAX_STRUCTURED_TABLE_COLUMNS) return null
    if (byteTruncated && rows.size < 2) return null
    if (rows.size == 1 && columns == 1 && rows[0][0].isBlank()) return null

    return ArtifactStructuredText.Table(
        formatLabel = formatLabel,
        rows = rows,
        truncated = rowsTruncated || byteTruncated,
    )
}

private enum class JsonContainer {
    Object,
    Array,
}

private enum class JsonExpect {
    Value,
    AfterValue,
}

private enum class JsonAppendResult {
    Ok,
    BudgetExceeded,
    LineTooLong,
}

/**
 * Iteratively validates and pretty-prints RFC 8259 JSON with 2-space indentation. Preserves key
 * order, duplicate keys, and exact token text without stack recursion. When [truncatedPrefix] is
 * true, formats the valid prefix up to the last complete value before EOF or size/line budgets
 * without fabricating closing brackets; real syntax errors before EOF or lines exceeding
 * [MAX_CODE_PREVIEW_LINE_CHARS] still return `null` so callers fall back to raw selectable text.
 */
fun formatJsonForPreview(text: String, truncatedPrefix: Boolean = false): String? {
    val length = text.length
    var index = skipJsonWhitespace(text, 0)
    if (index >= length) return null

    val out = StringBuilder(minOf(length + length / 2, MAX_JSON_PREVIEW_CHARS))
    val stack = ArrayDeque<JsonContainer>()
    var expect = JsonExpect.Value
    var lines = 1
    var currentLineLength = 0
    var lastCompleteOutLength = 0
    var hasCompleteValue = false

    fun finishTruncatedPrefix(): String? =
        if (truncatedPrefix && hasCompleteValue && lastCompleteOutLength > 0) {
            out.substring(0, lastCompleteOutLength)
        } else null

    fun markCompleteValue() {
        lastCompleteOutLength = out.length
        hasCompleteValue = true
    }

    fun appendChecked(value: String): JsonAppendResult {
        if (currentLineLength + value.length > MAX_CODE_PREVIEW_LINE_CHARS) {
            return JsonAppendResult.LineTooLong
        }
        if (out.length + value.length > MAX_JSON_PREVIEW_CHARS) {
            return JsonAppendResult.BudgetExceeded
        }
        out.append(value)
        currentLineLength += value.length
        return JsonAppendResult.Ok
    }

    fun appendSliceChecked(start: Int, end: Int): JsonAppendResult {
        val sliceLen = end - start
        if (currentLineLength + sliceLen > MAX_CODE_PREVIEW_LINE_CHARS) {
            return JsonAppendResult.LineTooLong
        }
        if (out.length + sliceLen > MAX_JSON_PREVIEW_CHARS) {
            return JsonAppendResult.BudgetExceeded
        }
        out.append(text, start, end)
        currentLineLength += sliceLen
        return JsonAppendResult.Ok
    }

    fun appendNewlineIndent(depth: Int): JsonAppendResult {
        val spaces = depth * 2
        if (spaces > MAX_CODE_PREVIEW_LINE_CHARS) return JsonAppendResult.LineTooLong
        lines++
        if (lines > MAX_JSON_PREVIEW_LINES) return JsonAppendResult.BudgetExceeded
        if (out.length + 1 + spaces > MAX_JSON_PREVIEW_CHARS) {
            return JsonAppendResult.BudgetExceeded
        }
        out.append('\n')
        repeat(spaces) { out.append(' ') }
        currentLineLength = spaces
        return JsonAppendResult.Ok
    }

    fun readObjectKeyAndColon(): JsonAppendResult? {
        if (index >= length) {
            return if (truncatedPrefix) JsonAppendResult.BudgetExceeded else null
        }
        val keyEnd = scanJsonString(text, index, allowTruncatedEof = truncatedPrefix)
        if (keyEnd == JSON_SCAN_TRUNCATED) return JsonAppendResult.BudgetExceeded
        if (keyEnd < 0) return null
        val keyAppend = appendSliceChecked(index, keyEnd)
        if (keyAppend != JsonAppendResult.Ok) return keyAppend
        index = skipJsonWhitespace(text, keyEnd)
        if (index >= length) {
            return if (truncatedPrefix) JsonAppendResult.BudgetExceeded else null
        }
        if (text[index] != ':') return null
        index = skipJsonWhitespace(text, index + 1)
        return appendChecked(": ")
    }

    fun handleAppendFailure(result: JsonAppendResult): String? =
        when (result) {
            JsonAppendResult.Ok -> error("Expected non-Ok append result")
            JsonAppendResult.BudgetExceeded -> finishTruncatedPrefix()
            JsonAppendResult.LineTooLong -> null
        }

    while (true) {
        if (expect == JsonExpect.Value) {
            if (index >= length) return finishTruncatedPrefix()
            when (text[index]) {
                '{' -> {
                    if (stack.size >= MAX_JSON_PREVIEW_DEPTH) return null
                    index = skipJsonWhitespace(text, index + 1)
                    if (index >= length) return finishTruncatedPrefix()
                    if (text[index] == '}') {
                        index++
                        val appended = appendChecked("{}")
                        if (appended != JsonAppendResult.Ok) return handleAppendFailure(appended)
                        markCompleteValue()
                        expect = JsonExpect.AfterValue
                    } else {
                        stack.addLast(JsonContainer.Object)
                        val open = appendChecked("{")
                        if (open != JsonAppendResult.Ok) return handleAppendFailure(open)
                        val indent = appendNewlineIndent(stack.size)
                        if (indent != JsonAppendResult.Ok) return handleAppendFailure(indent)
                        val keyResult = readObjectKeyAndColon() ?: return null
                        if (keyResult != JsonAppendResult.Ok) return handleAppendFailure(keyResult)
                    }
                }
                '[' -> {
                    if (stack.size >= MAX_JSON_PREVIEW_DEPTH) return null
                    index = skipJsonWhitespace(text, index + 1)
                    if (index >= length) return finishTruncatedPrefix()
                    if (text[index] == ']') {
                        index++
                        val appended = appendChecked("[]")
                        if (appended != JsonAppendResult.Ok) return handleAppendFailure(appended)
                        markCompleteValue()
                        expect = JsonExpect.AfterValue
                    } else {
                        stack.addLast(JsonContainer.Array)
                        val open = appendChecked("[")
                        if (open != JsonAppendResult.Ok) return handleAppendFailure(open)
                        val indent = appendNewlineIndent(stack.size)
                        if (indent != JsonAppendResult.Ok) return handleAppendFailure(indent)
                    }
                }
                '"' -> {
                    val end = scanJsonString(text, index, allowTruncatedEof = truncatedPrefix)
                    if (end == JSON_SCAN_TRUNCATED) return finishTruncatedPrefix()
                    if (end < 0) return null
                    val appended = appendSliceChecked(index, end)
                    if (appended != JsonAppendResult.Ok) return handleAppendFailure(appended)
                    index = end
                    markCompleteValue()
                    expect = JsonExpect.AfterValue
                }
                '-',
                in '0'..'9' -> {
                    val end = scanJsonNumber(text, index, allowTruncatedEof = truncatedPrefix)
                    if (end == JSON_SCAN_TRUNCATED) return finishTruncatedPrefix()
                    if (end < 0) return null
                    val appended = appendSliceChecked(index, end)
                    if (appended != JsonAppendResult.Ok) return handleAppendFailure(appended)
                    index = end
                    markCompleteValue()
                    expect = JsonExpect.AfterValue
                }
                't' -> {
                    if (text.startsWith("true", index)) {
                        val appended = appendChecked("true")
                        if (appended != JsonAppendResult.Ok) return handleAppendFailure(appended)
                        index += 4
                        markCompleteValue()
                        expect = JsonExpect.AfterValue
                    } else if (truncatedPrefix && isTruncatedLiteralPrefix(text, index, "true")) {
                        return finishTruncatedPrefix()
                    } else {
                        return null
                    }
                }
                'f' -> {
                    if (text.startsWith("false", index)) {
                        val appended = appendChecked("false")
                        if (appended != JsonAppendResult.Ok) return handleAppendFailure(appended)
                        index += 5
                        markCompleteValue()
                        expect = JsonExpect.AfterValue
                    } else if (truncatedPrefix && isTruncatedLiteralPrefix(text, index, "false")) {
                        return finishTruncatedPrefix()
                    } else {
                        return null
                    }
                }
                'n' -> {
                    if (text.startsWith("null", index)) {
                        val appended = appendChecked("null")
                        if (appended != JsonAppendResult.Ok) return handleAppendFailure(appended)
                        index += 4
                        markCompleteValue()
                        expect = JsonExpect.AfterValue
                    } else if (truncatedPrefix && isTruncatedLiteralPrefix(text, index, "null")) {
                        return finishTruncatedPrefix()
                    } else {
                        return null
                    }
                }
                else -> return null
            }
        } else {
            index = skipJsonWhitespace(text, index)
            if (stack.isEmpty()) {
                return if (index == length) out.toString() else null
            }
            if (index >= length) return finishTruncatedPrefix()
            when (stack.last()) {
                JsonContainer.Object ->
                    when (text[index]) {
                        ',' -> {
                            index = skipJsonWhitespace(text, index + 1)
                            val comma = appendChecked(",")
                            if (comma != JsonAppendResult.Ok) return handleAppendFailure(comma)
                            val indent = appendNewlineIndent(stack.size)
                            if (indent != JsonAppendResult.Ok) return handleAppendFailure(indent)
                            val keyResult = readObjectKeyAndColon() ?: return null
                            if (keyResult != JsonAppendResult.Ok) {
                                return handleAppendFailure(keyResult)
                            }
                            expect = JsonExpect.Value
                        }
                        '}' -> {
                            index++
                            stack.removeLast()
                            val indent = appendNewlineIndent(stack.size)
                            if (indent != JsonAppendResult.Ok) return handleAppendFailure(indent)
                            val close = appendChecked("}")
                            if (close != JsonAppendResult.Ok) return handleAppendFailure(close)
                            markCompleteValue()
                        }
                        else -> return null
                    }
                JsonContainer.Array ->
                    when (text[index]) {
                        ',' -> {
                            index = skipJsonWhitespace(text, index + 1)
                            val comma = appendChecked(",")
                            if (comma != JsonAppendResult.Ok) return handleAppendFailure(comma)
                            val indent = appendNewlineIndent(stack.size)
                            if (indent != JsonAppendResult.Ok) return handleAppendFailure(indent)
                            expect = JsonExpect.Value
                        }
                        ']' -> {
                            index++
                            stack.removeLast()
                            val indent = appendNewlineIndent(stack.size)
                            if (indent != JsonAppendResult.Ok) return handleAppendFailure(indent)
                            val close = appendChecked("]")
                            if (close != JsonAppendResult.Ok) return handleAppendFailure(close)
                            markCompleteValue()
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

internal fun scanJsonString(text: String, start: Int, allowTruncatedEof: Boolean): Int {
    if (start >= text.length || text[start] != '"') return JSON_SCAN_INVALID
    var index = start + 1
    while (index < text.length) {
        val ch = text[index]
        when {
            ch == '"' -> return index + 1
            ch == '\\' -> {
                if (index + 1 >= text.length) {
                    return if (allowTruncatedEof) JSON_SCAN_TRUNCATED else JSON_SCAN_INVALID
                }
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
                        val remaining = text.length - (index + 2)
                        val checkLen = minOf(4, remaining)
                        for (offset in 0 until checkLen) {
                            if (!text[index + 2 + offset].isJsonHexDigit()) {
                                return JSON_SCAN_INVALID
                            }
                        }
                        if (remaining < 4) {
                            return if (allowTruncatedEof) JSON_SCAN_TRUNCATED else JSON_SCAN_INVALID
                        }
                        index += 6
                    }
                    else -> return JSON_SCAN_INVALID
                }
            }
            ch.code < 0x20 -> return JSON_SCAN_INVALID
            else -> index++
        }
    }
    return if (allowTruncatedEof) JSON_SCAN_TRUNCATED else JSON_SCAN_INVALID
}

private fun scanJsonNumber(text: String, start: Int, allowTruncatedEof: Boolean): Int {
    var index = start
    if (index < text.length && text[index] == '-') index++
    if (index >= text.length) {
        return if (allowTruncatedEof) JSON_SCAN_TRUNCATED else JSON_SCAN_INVALID
    }
    when (text[index]) {
        '0' -> index++
        in '1'..'9' -> {
            index++
            while (index < text.length && text[index] in '0'..'9') index++
        }
        else -> return JSON_SCAN_INVALID
    }
    if (index < text.length && text[index] == '.') {
        index++
        val fractionStart = index
        while (index < text.length && text[index] in '0'..'9') index++
        if (index == fractionStart) {
            return if (allowTruncatedEof && index == text.length) {
                JSON_SCAN_TRUNCATED
            } else {
                JSON_SCAN_INVALID
            }
        }
    }
    if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
        index++
        if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
        val exponentStart = index
        while (index < text.length && text[index] in '0'..'9') index++
        if (index == exponentStart) {
            return if (allowTruncatedEof && index == text.length) {
                JSON_SCAN_TRUNCATED
            } else {
                JSON_SCAN_INVALID
            }
        }
    }
    if (allowTruncatedEof && index == text.length) return JSON_SCAN_TRUNCATED
    return index
}

private fun isTruncatedLiteralPrefix(text: String, index: Int, literal: String): Boolean {
    val remaining = text.length - index
    return remaining in 1 until literal.length && literal.regionMatches(0, text, index, remaining)
}

private fun Char.isJsonHexDigit(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
