package ai.okou.android.chat

import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.node.Block
import org.commonmark.node.BlockQuote
import org.commonmark.node.CustomBlock
import org.commonmark.node.CustomNode
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.parser.InlineParser
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.InlineParserState
import org.commonmark.parser.beta.ParsedInline
import org.commonmark.parser.beta.Position
import org.commonmark.parser.block.AbstractBlockParser
import org.commonmark.parser.block.BlockContinue
import org.commonmark.parser.block.BlockParserFactory
import org.commonmark.parser.block.BlockStart
import org.commonmark.parser.block.MatchedBlockParser
import org.commonmark.parser.block.ParserState

const val ConversationMathAnnotation = "conversation-math"
internal const val MaxMathSourceLength = 10_000

data class MathFormula(val raw: String, val source: String?)

class MarkdownMathInline(var formula: MathFormula) : CustomNode()

class MarkdownMathBlock(val formula: MathFormula) : CustomBlock()

fun renderableMathSource(source: String): String? =
    source.trim().takeIf { it.isNotEmpty() && it.length <= MaxMathSourceLength && '\u0000' !in it }

fun String.mayContainMarkdownMath(): Boolean = "$$" in this || "\\(" in this || "\\[" in this

fun FencedCodeBlock.isMathFence(): Boolean =
    info.orEmpty().takeWhile { !it.isWhitespace() }.equals("math", ignoreCase = true)

internal object MarkdownMathInlineParserFactory : InlineContentParserFactory {
    override fun getTriggerCharacters(): Set<Char> = setOf('\\')

    override fun create(): InlineContentParser =
        object : InlineContentParser {
            private var endOfUnclosedLine: Position? = null

            override fun tryParse(state: InlineParserState): ParsedInline? {
                val scanner = state.scanner()
                val start = scanner.position()
                if (!scanner.next("\\(")) return ParsedInline.none()
                val innerStart = scanner.position()
                if (endOfUnclosedLine?.let { innerStart <= it } != true) {
                    while (scanner.hasNext() && scanner.peek() != '\n') {
                        val end = scanner.position()
                        if (scanner.next("\\)")) {
                            val raw = scanner.getSource(start, scanner.position()).content
                            val body = scanner.getSource(innerStart, end).content
                            return ParsedInline.of(
                                MarkdownMathInline(MathFormula(raw, renderableMathSource(body))),
                                scanner.position(),
                            )
                        }
                        // A pair of backslashes inside the formula cannot start its closer.
                        if (!scanner.next("\\\\")) scanner.next()
                    }
                    endOfUnclosedLine = scanner.position()
                }
                return ParsedInline.none()
            }
        }
}

private enum class DisplayMathDelimiter(val open: String, val close: String) {
    Brackets("\\[", "\\]"),
    Dollars("$$", "$$"),
}

private fun String.displayMathDelimiter(offset: Int): DisplayMathDelimiter? =
    DisplayMathDelimiter.entries.firstOrNull { startsWith(it.open, offset) }

private fun String.isHorizontalSpace(): Boolean = all { it == ' ' || it == '\t' }

private fun String.isEscaped(offset: Int): Boolean {
    var slash = offset
    while (slash > 0 && this[slash - 1] == '\\') slash--
    return (offset - slash) % 2 != 0
}

private fun String.isDisplayCloser(close: String, offset: Int): Boolean =
    startsWith(close, offset) && substring(offset + close.length).isHorizontalSpace()

internal class MarkdownMathBlockParserFactory(
    private val source: String,
    private val boundaries: DisclosureBoundaries?,
) : BlockParserFactory {
    override fun tryStart(state: ParserState, matchedBlockParser: MatchedBlockParser): BlockStart? {
        if (state.indent >= 4) return BlockStart.none()
        val line = state.line.content.toString()
        val start = state.nextNonSpaceIndex
        val delimiter = line.displayMathDelimiter(start) ?: return BlockStart.none()
        val first = state.line.sourceSpan ?: return BlockStart.none()
        val text = line.substring(start)
        val raw = boundaries?.blockContent(first.inputIndex + start, text) ?: text
        val innerStart = delimiter.open.length
        val closing = raw.trimEnd(' ', '\t').length - delimiter.close.length
        if (
            closing >= innerStart &&
                raw.startsWith(delimiter.close, closing) &&
                !raw.isEscaped(closing)
        ) {
            return mathBlock(
                MathFormula(raw, renderableMathSource(raw.substring(innerStart, closing))),
                first.lineIndex,
                start,
            )
        }
        if (raw.length != text.length || !raw.substring(innerStart).isHorizontalSpace())
            return BlockStart.none()

        val containers =
            generateSequence<Node>(matchedBlockParser.matchedBlockParser.block) { it.parent }
                .filter { it is BlockQuote || it is ListItem || it is FootnoteDefinition }
                .toList()
                .asReversed()
        val continued = StringBuilder(raw)
        var index = first.lineIndex
        source.scanBlockLines(first, boundaries) { next ->
            index++
            val content = mathContainerContent(next, containers) ?: return BlockStart.none()
            val offset = content.index
            val nonSpace = content.skipIndent()
            val indented = nonSpace.column - content.column >= 4
            if (!indented && next.isDisplayCloser(delimiter.close, nonSpace.index)) {
                val formula =
                    if (continued.length > raw.length) {
                        renderableMathSource(continued.substring(raw.length + 1))
                    } else null
                continued.append('\n').append(next, offset, next.length)
                return mathBlock(
                    MathFormula(continued.toString(), formula),
                    index,
                    start,
                )
            }
            // A later fenced example or new standalone opener owns its own delimiters.
            if (!indented && next.startsNewMathOrCodeBlock(nonSpace.index)) return BlockStart.none()
            continued.append('\n').append(next, offset, next.length)
        }
        return BlockStart.none()
    }

    private fun mathBlock(formula: MathFormula, lastLine: Int, start: Int): BlockStart =
        BlockStart.of(
                object : AbstractBlockParser() {
                    private val node = MarkdownMathBlock(formula)

                    override fun getBlock(): Block = node

                    override fun parseInlines(inlineParser: InlineParser) {
                        boundaries?.parseSuffix(node, inlineParser)
                    }

                    override fun tryContinue(state: ParserState): BlockContinue? =
                        if ((state.line.sourceSpan?.lineIndex ?: Int.MAX_VALUE) <= lastLine)
                            BlockContinue.atIndex(state.index)
                        else BlockContinue.none()
                },
            )
            .atIndex(start)
}

private fun String.startsNewMathOrCodeBlock(index: Int): Boolean =
    displayMathDelimiter(index) != null || startsWith("```", index) || startsWith("~~~", index)

// Match the container prefixes before looking for a closer on a continuation line.
// A closing delimiter in a sibling cannot claim this block.
private fun mathContainerContent(line: String, containers: List<Node>): MathLinePosition? {
    var cursor = MathLinePosition(line, 0, 0)
    for (container in containers) {
        val nonSpace = cursor.skipIndent()
        cursor =
            when (container) {
                is BlockQuote -> {
                    if (
                        nonSpace.column - cursor.column >= 4 ||
                            line.getOrNull(nonSpace.index) != '>'
                    )
                        return null
                    val after = nonSpace.advanceTo(nonSpace.column + 1)
                    if (line.getOrNull(after.index)?.let { it == ' ' || it == '\t' } == true)
                        after.advanceTo(after.column + 1)
                    else after
                }
                is ListItem,
                is FootnoteDefinition -> {
                    val indent =
                        if (container is ListItem) container.contentIndent ?: return null
                        else FootnoteIndent
                    if (nonSpace.index == line.length) nonSpace
                    else if (nonSpace.column - cursor.column >= indent)
                        cursor.advanceTo(cursor.column + indent)
                    else return null
                }
                else -> error("Unexpected Markdown container")
            }
    }
    return cursor
}

private data class MathLinePosition(val line: String, val index: Int, val column: Int) {
    fun skipIndent(): MathLinePosition {
        var cursor = this
        while (line.getOrNull(cursor.index)?.let { it == ' ' || it == '\t' } == true) {
            cursor = cursor.advanceTo(cursor.nextColumn())
        }
        return cursor
    }

    fun advanceTo(target: Int): MathLinePosition {
        var cursor = this
        while (cursor.column < target && cursor.index < line.length) {
            val next = cursor.nextColumn()
            if (next > target) return cursor.copy(column = target)
            cursor = cursor.copy(index = cursor.index + 1, column = next)
        }
        return cursor
    }

    private fun nextColumn(): Int = if (line[index] == '\t') column + 4 - column % 4 else column + 1
}

internal fun restoreMathTableSource(document: Node, source: String) {
    fun visit(node: Node, escapes: List<Int>) {
        if (node is MarkdownMathInline && escapes.isNotEmpty()) {
            val span = node.sourceSpans.singleOrNull() ?: return
            val start = escapes.originalMarkdownIndex(span.inputIndex)
            val end = escapes.originalMarkdownIndex(span.inputIndex + span.length)
            // Typesetting receives the Markdown-decoded cell. Copy and Find keep its table escapes.
            node.formula = node.formula.copy(raw = source.substring(start, end))
            return
        }
        val childEscapes = if (node is TableCell) node.tablePipeEscapes(source) else escapes
        for (child in generateSequence(node.firstChild) { it.next }) visit(child, childEscapes)
    }
    visit(document, emptyList())
}

sealed interface QuotedMathPart {
    data class Text(val value: String) : QuotedMathPart

    data class Formula(val formula: MathFormula, val displayMode: Boolean) : QuotedMathPart
}

/** Feedback quotes are plain text with optional math, as on Web. */
fun splitQuotedMath(text: String): List<QuotedMathPart> = buildList {
    var textOffset = 0
    var cursor = 0
    var atLineStart = true
    var unclosedInlineEnd = -1

    while (cursor < text.length) {
        if (atLineStart) {
            val lineEnd = text.lineEnd(cursor)
            val display = matchQuotedDisplayMath(text, cursor, lineEnd)
            if (display != null) {
                if (display.source != null) {
                    val before =
                        text.substring(textOffset, cursor).removeSuffix("\n").removeSuffix("\r")
                    if (before.isNotEmpty()) add(QuotedMathPart.Text(before))
                    add(
                        QuotedMathPart.Formula(
                            MathFormula(text.substring(cursor, display.end), display.source),
                            displayMode = true,
                        ),
                    )
                    textOffset = text.nextLineStart(display.end)
                }
                cursor = text.nextLineStart(display.end)
                atLineStart = true
                continue
            }
            atLineStart = false
        }

        val ch = text[cursor]
        if (ch == '\r' || ch == '\n') {
            cursor = text.nextLineStart(cursor)
            atLineStart = true
            continue
        }
        if (ch == '\\' && text.startsWith("\\(", cursor) && !text.isEscaped(cursor)) {
            if (cursor >= unclosedInlineEnd) {
                val close = findInlineMathCloser(text, cursor + 2)
                if (close >= 0) {
                    val end = close + 2
                    val source = renderableMathSource(text.substring(cursor + 2, close))
                    if (source != null) {
                        if (cursor > textOffset) {
                            add(QuotedMathPart.Text(text.substring(textOffset, cursor)))
                        }
                        add(
                            QuotedMathPart.Formula(
                                MathFormula(text.substring(cursor, end), source),
                                displayMode = false,
                            ),
                        )
                        textOffset = end
                    }
                    cursor = end
                    continue
                }
                unclosedInlineEnd = text.lineEnd(cursor + 2)
            }
            cursor += 2
            continue
        }
        cursor++
    }
    if (textOffset < text.length) add(QuotedMathPart.Text(text.substring(textOffset)))
}

private data class QuotedDisplayMatch(val end: Int, val source: String?)

private fun matchQuotedDisplayMath(
    text: String,
    lineStart: Int,
    lineEnd: Int,
): QuotedDisplayMatch? {
    val start = text.skipUpToThreeSpaces(lineStart, lineEnd) ?: return null
    val delimiter = text.displayMathDelimiter(start) ?: return null
    val innerStart = start + delimiter.open.length
    val trimmedEnd = text.trimEndHorizontalSpace(innerStart, lineEnd)
    val closing = trimmedEnd - delimiter.close.length
    if (
        closing >= innerStart &&
            text.startsWith(delimiter.close, closing) &&
            !text.isEscaped(closing)
    ) {
        return QuotedDisplayMatch(
            lineEnd,
            renderableMathSource(text.substring(innerStart, closing)),
        )
    }
    if (!text.isHorizontalSpace(innerStart, lineEnd)) return null

    val bodyStart = text.nextLineStart(lineEnd)
    var pos = bodyStart
    while (pos < text.length) {
        val nextEnd = text.lineEnd(pos)
        val nonSpace = text.skipUpToThreeSpaces(pos, nextEnd)
        if (nonSpace != null) {
            if (text.isDisplayCloser(delimiter.close, nonSpace, nextEnd)) {
                val body = text.substring(bodyStart, pos).removeSuffix("\n").removeSuffix("\r")
                return QuotedDisplayMatch(nextEnd, renderableMathSource(body))
            }
            if (text.displayMathDelimiter(nonSpace) != null) return null
        }
        pos = text.nextLineStart(nextEnd)
    }
    return null
}

private fun findInlineMathCloser(text: String, from: Int): Int {
    var index = from
    while (index < text.length) {
        when (text[index]) {
            '\r',
            '\n' -> return -1
            '\\' ->
                when (text.getOrNull(index + 1)) {
                    ')' -> return index
                    '\\' -> index += 2
                    else -> index++
                }
            else -> index++
        }
    }
    return -1
}

private fun String.lineEnd(from: Int): Int {
    var index = from
    while (index < length && this[index] != '\r' && this[index] != '\n') index++
    return index
}

private fun String.nextLineStart(index: Int): Int =
    when {
        index >= length -> length
        this[index] == '\r' && getOrNull(index + 1) == '\n' -> index + 2
        this[index] == '\r' || this[index] == '\n' -> index + 1
        else -> index
    }

private fun String.skipUpToThreeSpaces(from: Int, end: Int): Int? {
    var index = from
    while (index < end && index - from < 3 && this[index] == ' ') index++
    return index.takeIf { it < end && this[it] != ' ' && this[it] != '\t' }
}

private fun String.trimEndHorizontalSpace(from: Int, end: Int): Int {
    var index = end
    while (index > from && (this[index - 1] == ' ' || this[index - 1] == '\t')) index--
    return index
}

private fun String.isHorizontalSpace(from: Int, end: Int): Boolean {
    for (index in from until end) {
        if (this[index] != ' ' && this[index] != '\t') return false
    }
    return true
}

private fun String.isDisplayCloser(close: String, offset: Int, lineEnd: Int): Boolean =
    offset + close.length <= lineEnd &&
        startsWith(close, offset) &&
        isHorizontalSpace(offset + close.length, lineEnd)
