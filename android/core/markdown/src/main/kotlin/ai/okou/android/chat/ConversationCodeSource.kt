package ai.okou.android.chat

import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node

const val ConversationCodePreviewLines = 12

data class ConversationCodeTarget(
    val messageId: String,
    val bodyIndex: Int,
    val path: String,
)

data class ConversationCodeSource(
    val language: String?,
    val text: String,
    val closed: Boolean = false,
) {
    val isMermaid: Boolean
        get() = language.isMermaidLanguage()

    val lineCount: Int
    val preview: String

    init {
        var ends = 0
        var previewEnd = text.length
        for ((index, char) in text.withIndex()) {
            if (char == '\n' || char == '\r' && text.getOrNull(index + 1) != '\n') {
                ends++
                if (ends == ConversationCodePreviewLines) previewEnd = index + 1
            }
        }
        lineCount =
            ends + if (text.isNotEmpty() && text.last() != '\r' && text.last() != '\n') 1 else 0
        preview = text.substring(0, previewEnd)
    }
}

private val codeLineEnding = Regex("\r\n|\r|\n")

fun String.markdownLineEndings(): List<String> =
    codeLineEnding.findAll(this).map { it.value }.toList() + ""

internal fun FencedCodeBlock.codeLanguage() =
    info.orEmpty().takeWhile { !it.isWhitespace() }.takeIf(String::isNotEmpty)

internal fun String?.isMermaidLanguage() = equals("mermaid", ignoreCase = true)

fun Node.conversationCodeSource(lineEndings: List<String>): ConversationCodeSource? {
    val literal =
        when (this) {
            is FencedCodeBlock -> literal
            is IndentedCodeBlock -> literal
            else -> return null
        }
    val fence = this as? FencedCodeBlock
    val language = fence?.codeLanguage()
    if (literal.isEmpty() || language.equals("math", ignoreCase = true)) return null
    // CommonMark removes container indentation and normalizes the line endings, even adding
    // one at EOF. Recover the actual separators without re-parsing the Markdown containers.
    val firstLine = sourceSpans.first().lineIndex + if (fence == null) 0 else 1
    val source =
        buildString(literal.length) {
            var start = 0
            var line = firstLine
            for ((index, char) in literal.withIndex()) {
                if (char == '\n') {
                    append(literal, start, index)
                    append(lineEndings[line++])
                    start = index + 1
                }
            }
            append(literal, start, literal.length)
        }
    return ConversationCodeSource(language, source, closed = fence?.closingFenceLength != null)
}

fun codeTabWidth(column: Int): Int = 4 - column % 4

fun codeDisplayText(source: String): String {
    val normalized = source.replace("\r\n", "\n").replace('\r', '\n').removeSuffix("\n")
    if ('\t' !in normalized) return normalized
    return buildString(normalized.length) {
        var column = 0
        for (char in normalized) {
            when (char) {
                '\n' -> {
                    append(char)
                    column = 0
                }
                '\t' -> {
                    val spaces = codeTabWidth(column)
                    repeat(spaces) { append(' ') }
                    column += spaces
                }
                else -> {
                    append(char)
                    if (!char.isLowSurrogate()) column++
                }
            }
        }
    }
}

fun Node.markdownBlockAt(path: String): Node? =
    path.split('/').fold<String, Node?>(this) { parent, index ->
        index.toIntOrNull()?.let {
            val children =
                if (parent is ListItem) parent.listItemContentBlocks()
                else parent?.let { node -> generateSequence(node.firstChild) { it.next } }
            children?.elementAtOrNull(it)
        }
    }

fun conversationMarkdownCode(source: String, path: String): ConversationCodeSource? =
    parseCodeMarkdownDocument(source)
        .markdownBlockAt(path)
        ?.conversationCodeSource(source.markdownLineEndings())
