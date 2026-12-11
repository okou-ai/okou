package ai.okou.android.chat

import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.node.Block
import org.commonmark.node.BlockQuote
import org.commonmark.node.CustomBlock
import org.commonmark.node.CustomNode
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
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

internal const val ConversationMathAnnotation = "conversation-math"
internal const val MaxMathSourceLength = 10_000

internal data class MathFormula(val raw: String, val source: String?)

internal class MarkdownMathInline(var formula: MathFormula) : CustomNode()

internal class MarkdownMathBlock(val formula: MathFormula) : CustomBlock()

internal fun renderableMathSource(source: String): String? =
    source.trim().takeIf { it.isNotEmpty() && it.length <= MaxMathSourceLength && '\u0000' !in it }

internal fun String.mayContainMarkdownMath(): Boolean =
    "$$" in this || "\\(" in this || "\\[" in this

internal fun FencedCodeBlock.isMathFence(): Boolean =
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

internal class MarkdownMathBlockParserFactory(source: String) : BlockParserFactory {
    private val lines by lazy(LazyThreadSafetyMode.NONE) { source.lines() }

    override fun tryStart(state: ParserState, matchedBlockParser: MatchedBlockParser): BlockStart? {
        if (state.indent >= 4) return BlockStart.none()
        val line = state.line.content.toString()
        val start = state.nextNonSpaceIndex
        val delimiter = line.displayMathDelimiter(start) ?: return BlockStart.none()
        val first = state.line.sourceSpan?.lineIndex ?: return BlockStart.none()
        val innerStart = start + delimiter.open.length
        val closing = line.trimEnd(' ', '\t').length - delimiter.close.length
        val raw = line.substring(start)
        if (
            closing >= innerStart &&
                line.startsWith(delimiter.close, closing) &&
                !line.isEscaped(closing)
        ) {
            return mathBlock(
                MathFormula(raw, renderableMathSource(line.substring(innerStart, closing))),
                first,
                start,
            )
        }
        if (!line.substring(innerStart).isHorizontalSpace()) {
            return if (line.indexOf(delimiter.close, innerStart) < 0)
                mathBlock(MathFormula(raw, null), first, start)
            else BlockStart.none()
        }

        val containers =
            generateSequence<Node>(matchedBlockParser.matchedBlockParser.block) { it.parent }
                .filter { it is BlockQuote || it is ListItem }
                .toList()
                .asReversed()
        val continued = StringBuilder(raw)
        for (index in first + 1 until lines.size) {
            val next = lines[index]
            val content = mathContainerContent(next, containers) ?: break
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
            if (!indented && next.startsNewMathOrCodeBlock(nonSpace.index)) break
            continued.append('\n').append(next, offset, next.length)
        }
        return mathBlock(MathFormula(raw, null), first, start)
    }

    private fun mathBlock(formula: MathFormula, lastLine: Int, start: Int): BlockStart =
        BlockStart.of(
                object : AbstractBlockParser() {
                    private val node = MarkdownMathBlock(formula)

                    override fun getBlock(): Block = node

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

// CommonMark matches the container before it lets a leaf continue. Mirror the two
// container prefixes here so a closing delimiter in a sibling cannot claim this block.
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
                is ListItem -> {
                    val indent = container.contentIndent ?: return null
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

internal sealed interface QuotedMathPart {
    data class Text(val value: String) : QuotedMathPart

    data class Formula(val formula: MathFormula, val displayMode: Boolean) : QuotedMathPart
}

private val quotedMathStart = Regex("""^ {0,3}(?:\\\[|\$\$)|\\\(""", RegexOption.MULTILINE)
private val quotedBracketMath =
    Regex(
        """ {0,3}\\\[(?:([^\r\n]*?)\\\][ \t]*|[ \t]*\r?\n([\s\S]*?)^ {0,3}\\\][ \t]*)(?=\r?$)""",
        RegexOption.MULTILINE,
    )
private val quotedDollarMath =
    Regex(
        """ {0,3}\$\$(?:([^\r\n]*?)\$\$[ \t]*|[ \t]*\r?\n([\s\S]*?)^ {0,3}\$\$[ \t]*)(?=\r?$)""",
        RegexOption.MULTILINE,
    )
private val quotedInlineMath = Regex("""\\\(([^\r\n]*?)\\\)""")

/** Feedback quotes are plain text with optional math, as on Web. */
internal fun splitQuotedMath(text: String): List<QuotedMathPart> = buildList {
    var offset = 0
    for (start in quotedMathStart.findAll(text)) {
        val index = start.range.first
        if (index < offset || text.isEscaped(index)) continue
        val syntax =
            when (start.value.trimStart()) {
                "\\[" -> quotedBracketMath
                "$$" -> quotedDollarMath
                else -> quotedInlineMath
            }
        val match = syntax.matchAt(text, index) ?: continue
        val source =
            renderableMathSource(match.groups[1]?.value ?: match.groups[2]?.value.orEmpty())
                ?: continue
        val display = syntax != quotedInlineMath
        val before =
            text.substring(offset, index).let {
                if (display) it.removeSuffix("\n").removeSuffix("\r") else it
            }
        if (before.isNotEmpty()) add(QuotedMathPart.Text(before))
        add(QuotedMathPart.Formula(MathFormula(match.value, source), display))
        offset = match.range.last + 1
        if (display && text.getOrNull(offset) == '\r') offset++
        if (display && text.getOrNull(offset) == '\n') offset++
    }
    if (offset < text.length) add(QuotedMathPart.Text(text.substring(offset)))
}
