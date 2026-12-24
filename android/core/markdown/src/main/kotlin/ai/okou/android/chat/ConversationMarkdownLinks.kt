package ai.okou.android.chat

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.CustomNode
import org.commonmark.node.Emphasis
import org.commonmark.node.Node
import org.commonmark.node.StrongEmphasis
import org.commonmark.parser.SourceLine
import org.commonmark.parser.SourceLines
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.ParsedInline
import org.commonmark.parser.beta.Position
import org.commonmark.parser.beta.Scanner

class BareConversationLink(
    val destination: String,
    terminated: Boolean,
    val raw: String,
) : CustomNode() {
    var terminated: Boolean = terminated
        private set

    fun terminate() {
        terminated = true
    }
}

private val inlineStart = Scanner.of(SourceLines.of(SourceLine.of("", null))).position()

internal class ConversationMarkdownLinks(
    private val source: String,
    private val relativePrefixes: List<String> = emptyList(),
    private val completeRelativePaths: List<String> = emptyList(),
    private val allowUrlAfterIdeograph: Boolean,
    readMarkdown: () -> Node,
) : InlineContentParserFactory {
    // Only consult the ordinary parse for ambiguous Markdown inside a bare URL.
    private val markdown by lazy(LazyThreadSafetyMode.NONE, readMarkdown)
    private val footnoteStarts by
        lazy(LazyThreadSafetyMode.NONE) {
            markdown
                .footnoteReferences()
                .mapNotNull { it.sourceSpans.firstOrNull()?.inputIndex }
                .toSet()
        }
    private val emphasisClosings by
        lazy(LazyThreadSafetyMode.NONE) {
            buildMap {
                markdown.accept(
                    object : AbstractVisitor() {
                        override fun visit(node: Emphasis) {
                            recordClosing(node, node.closingDelimiter)
                            visitChildren(node)
                        }

                        override fun visit(node: StrongEmphasis) {
                            recordClosing(node, node.closingDelimiter)
                            visitChildren(node)
                        }

                        override fun visit(node: CustomNode) {
                            if (node is Strikethrough) {
                                recordClosing(node, node.closingDelimiter)
                            }
                            visitChildren(node)
                        }

                        private fun recordClosing(node: Node, delimiter: String) {
                            val first = node.sourceSpans.firstOrNull() ?: return
                            val last = node.sourceSpans.last()
                            put(
                                last.inputIndex + last.length,
                                EmphasisClosing(first.inputIndex, delimiter),
                            )
                        }
                    },
                )
            }
        }

    override fun getTriggerCharacters(): Set<Char> = setOf('h', 'H', 'w', 'W', '/', '<')

    override fun create(): InlineContentParser {
        var htmlTag: InlineHtmlTag? = null
        return InlineContentParser { state ->
            val scanner = state.scanner()
            val start = scanner.position()
            val tag = htmlTag
            if (tag != null) {
                if (tag.isQuotedAt(scanner, start)) return@InlineContentParser ParsedInline.none()
                if (tag.isClosed) htmlTag = null
            }
            if (scanner.peek() == '<') {
                // The built-in parsers still own complete HTML and explicit autolinks.
                htmlTag = readInlineHtmlTag(scanner)
                scanner.setPosition(start)
                return@InlineContentParser ParsedInline.none()
            }
            scan(scanner, start)
        }
    }

    private fun scan(scanner: Scanner, start: Position): ParsedInline? {
        val prefix =
            readUrlPrefix(scanner, relativePrefixes, completeRelativePaths)
                ?: return ParsedInline.none()
        val prefixEnd = scanner.position()
        scanner.setPosition(start)
        // Typed user prose can put an explicit web address directly after a Han character.
        val openingEmphasis =
            if (
                allowUrlAfterIdeograph &&
                    scanner.peek().lowercaseChar() == 'h' &&
                    Character.isIdeographic(scanner.peekPreviousCodePoint())
            )
                ""
            else readLeadingEmphasis(scanner, start) ?: return ParsedInline.none()
        scanner.setPosition(prefixEnd)

        if (prefix != UrlPrefix.Complete) {
            val brackets = BareUrlBrackets()
            while (isBareUrlCharacter(scanner.peek()) && brackets.accept(scanner.peek())) {
                scanner.next()
            }
            if (scanner.position() == prefixEnd) return ParsedInline.none()
        }
        val scanned = scanner.getSource(start, scanner.position())
        val raw = scanned.content
        val end = footnoteBoundary(raw, scanned)
        val label = trimUrl(raw.substring(0, end), scanned, openingEmphasis)
        if (label.isEmpty()) return ParsedInline.none()
        val destination =
            if (prefix == UrlPrefix.Www) wwwDestination(label) ?: return ParsedInline.none()
            else label
        val terminated = end < raw.length || hasTrailingBoundary(scanner, start, scanned, raw)
        scanner.setPosition(start)
        if (!scanner.next(label)) return ParsedInline.none()
        return ParsedInline.of(
            BareConversationLink(destination, terminated, label),
            scanner.position(),
        )
    }

    private fun footnoteBoundary(raw: String, scanned: SourceLines): Int {
        var marker = raw.indexOf("[^")
        if (marker < 0) return raw.length
        val start = scanned.sourceSpans.firstOrNull()?.inputIndex ?: return raw.length
        while (marker >= 0) {
            if (start + marker in footnoteStarts) return marker
            marker = raw.indexOf("[^", marker + 2)
        }
        return raw.length
    }

    private fun trimUrl(raw: String, scanned: SourceLines, openingEmphasis: String): String {
        if (raw.last() !in TrailingSentencePunctuation && raw.last() !in "*_~") return raw
        val bracketEnd = raw.indexOfLast { it in ")]}" } + 1
        val withoutPunctuation = sentenceEnd(raw, raw.length, bracketEnd)
        val unwrappedEnd =
            directlyEnclosedUrlEnd(raw, withoutPunctuation, openingEmphasis)
                ?: enclosingEmphasisEnd(raw, scanned, withoutPunctuation, bracketEnd)
        val literalEnd = if (unwrappedEnd == withoutPunctuation) raw.length else unwrappedEnd
        return raw.substring(0, sentenceEnd(raw, literalEnd, bracketEnd))
    }

    private fun enclosingEmphasisEnd(
        raw: String,
        scanned: SourceLines,
        end: Int,
        minimum: Int,
    ): Int {
        if (end <= minimum || raw[end - 1] !in "*_~") return end
        val start = scanned.sourceSpans.firstOrNull()?.inputIndex ?: return end
        var cursor = end
        while (cursor > minimum && raw[cursor - 1] in "*_~") {
            val closing = emphasisClosings[start + cursor] ?: break
            val beforeClosing = cursor - closing.delimiter.length
            if (closing.opensAt >= start || !raw.startsWith(closing.delimiter, beforeClosing)) break
            cursor = beforeClosing
        }
        return cursor
    }

    private fun sentenceEnd(raw: String, end: Int, minimum: Int): Int {
        var cursor = end
        while (cursor > minimum && raw[cursor - 1] in TrailingSentencePunctuation) cursor--
        return cursor
    }

    private fun hasTrailingBoundary(
        scanner: Scanner,
        start: Position,
        scanned: SourceLines,
        raw: String,
    ): Boolean {
        if (isImmediateStreamingUrlBoundary(scanner.peek())) return true
        while (isStreamingUrlPunctuation(scanner.peek())) scanner.next()
        // CommonMark can consume the trailing whitespace or table separator.
        return scanner.peek().isWhitespace() ||
            (scanner.peek() == Scanner.END && hasOriginalBoundary(scanner, start, scanned, raw))
    }

    private fun hasOriginalBoundary(
        scanner: Scanner,
        start: Position,
        scanned: SourceLines,
        raw: String,
    ): Boolean {
        val offset = scanned.sourceSpans.firstOrNull()?.inputIndex ?: return false
        if (source.startsWith(raw, offset)) {
            return hasStreamingUrlBoundary(source, offset + raw.length, allowTableSeparator = true)
        }
        // GFM removes escaped pipe backslashes before parsing table cells.
        val prefix = scanner.getSource(inlineStart, start).lines.lastOrNull() ?: return false
        var original = prefix.sourceSpan?.inputIndex ?: return false
        for (character in prefix.content.toString() + raw) {
            if (character == '|' && source.startsWith("\\|", original)) original++
            if (source.getOrNull(original) != character) return false
            original++
        }
        return hasStreamingUrlBoundary(source, original, allowTableSeparator = true)
    }
}

private data class EmphasisClosing(val opensAt: Int, val delimiter: String)

private enum class UrlPrefix {
    WithBody,
    Www,
    Complete,
}

private fun readUrlPrefix(
    scanner: Scanner,
    relativePrefixes: List<String>,
    completeRelativePaths: List<String>,
): UrlPrefix? {
    if (scanner.peek() != '/') {
        val www = scanner.peek().lowercaseChar() == 'w'
        for (letter in if (www) "www." else "http") {
            if (scanner.peek().lowercaseChar() != letter) return null
            scanner.next()
        }
        if (www) return UrlPrefix.Www
        if (scanner.peek().lowercaseChar() == 's') scanner.next()
        return if (scanner.next("://")) UrlPrefix.WithBody else null
    }
    if (relativePrefixes.any { scanner.next(it) }) return UrlPrefix.WithBody
    if (completeRelativePaths.none { scanner.next(it) }) return null

    // Complete relative paths (e.g. banking access) can be standalone or include a query.
    val pathEnd = scanner.position()
    if (scanner.next('?') && isBareUrlCharacter(scanner.peek()) && scanner.peek() !in ")]}") {
        return UrlPrefix.WithBody
    }
    scanner.setPosition(pathEnd)
    val following = scanner.peek()
    return if (following.isAsciiLetter() || following in '0'..'9' || following in "_/-") null
    else UrlPrefix.Complete
}

// GFM allows underscores in earlier domain labels, but not the last two.
private val wwwDomainLabel = Regex("[A-Za-z0-9_](?:[A-Za-z0-9_-]*[A-Za-z0-9_])?")

private fun wwwDestination(label: String): String? {
    val authority = label.takeWhile { it !in "/?#" }
    val host = authority.substringBefore(':')
    if ('@' in authority) return null
    val labels = host.split('.')
    if (
        labels.size < 3 ||
            labels.takeLast(2).any { '_' in it } ||
            labels.any { !wwwDomainLabel.matches(it) }
    ) {
        return null
    }
    val destination = "https://$label"
    return destination.takeIf { it.toHttpUrlOrNull() != null }
}

/** The emphasis immediately before the URL, if the URL can start at this position. */
private fun readLeadingEmphasis(scanner: Scanner, start: Position): String? {
    val previous = scanner.peekPreviousCodePoint()
    if (!needsUrlBoundaryContext(previous)) return if (isBareUrlBoundary(previous)) "" else null

    // findPrev also tests the current character, so skip the first character of the URL.
    var atStart = true
    scanner.findPrev(
        { character ->
            if (atStart) {
                atStart = false
                false
            } else {
                !character.isLowSurrogate() && !needsUrlBoundaryContext(scanner.peekCodePoint())
            }
        },
        inlineStart,
    )
    val prefix = scanner.getSource(scanner.position(), start).content
    scanner.setPosition(start)
    val boundary = trimTrailingEmphasisDelimiters(prefix)
    return if (hasBareUrlBoundary(boundary)) prefix.substring(boundary.length) else null
}

private fun trimTrailingEmphasisDelimiters(prefix: String): String {
    var cursor = prefix.length
    while (cursor > 0) {
        when (prefix[cursor - 1]) {
            '*',
            '_' -> cursor--
            '~' -> {
                var runStart = cursor - 1
                while (runStart > 0 && prefix[runStart - 1] == '~') runStart--
                if (cursor - runStart == 2) cursor = runStart else break
            }
            else -> break
        }
    }
    return prefix.substring(0, cursor)
}

private fun directlyEnclosedUrlEnd(raw: String, end: Int, opening: String): Int? {
    val marker = opening.firstOrNull() ?: return null
    val closingStart = end - opening.length
    if (closingStart <= 0 || raw[end - 1] != marker || opening.any { it != marker }) return null
    // Matching runs around the whole token can be left for CommonMark immediately.
    return closingStart.takeIf {
        raw.startsWith(opening, it) && raw.indexOf(marker) == it && raw[it - 1] != '\\'
    }
}

private fun readInlineHtmlTag(scanner: Scanner): InlineHtmlTag? {
    scanner.next()
    if (!scanner.peek().isAsciiLetter()) return null
    do {
        scanner.next()
    } while (scanner.peek().isAsciiLetter() || scanner.peek() in '0'..'9' || scanner.peek() == '-')
    return if (scanner.peek() in " \t\r\n") InlineHtmlTag(scanner.position()) else null
}

/** Tracks a possible unfinished tag as CommonMark advances through the surrounding prose. */
private class InlineHtmlTag(private var scannedTo: Position) {
    private enum class State {
        Attributes,
        AfterEquals,
        SingleQuoted,
        DoubleQuoted,
        Closed,
    }

    private var state = State.Attributes

    val isClosed: Boolean
        get() = state == State.Closed

    fun isQuotedAt(scanner: Scanner, end: Position): Boolean {
        if (end < scannedTo) return false
        val region = scanner.getSource(scannedTo, end)
        scannedTo = end
        for (line in region.lines) {
            for (character in line.content) {
                advance(character)
                if (isClosed) return false
            }
        }
        return state == State.SingleQuoted || state == State.DoubleQuoted
    }

    private fun advance(character: Char) {
        state =
            when {
                state == State.SingleQuoted ->
                    if (character == '\'') State.Attributes else State.SingleQuoted
                state == State.DoubleQuoted ->
                    if (character == '"') State.Attributes else State.DoubleQuoted
                character == '<' || character == '>' -> State.Closed
                character == '=' -> State.AfterEquals
                character == '\'' && state == State.AfterEquals -> State.SingleQuoted
                character == '"' && state == State.AfterEquals -> State.DoubleQuoted
                character.isWhitespace() -> state
                else -> State.Attributes
            }
    }
}

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

private const val BareUrlExcludedDelimiters = "<>\"'（）【】《》「」『』“”‘’，。；：！？、"

private fun isBareUrlCharacter(value: Char): Boolean =
    value != '\u0000' &&
        value != '`' &&
        !value.isWhitespace() &&
        value !in BareUrlExcludedDelimiters

private class BareUrlBrackets {
    private var parenthesisDepth = 0
    private var squareDepth = 0
    private var braceDepth = 0

    fun accept(character: Char): Boolean {
        when (character) {
            '(' -> parenthesisDepth++
            '[' -> squareDepth++
            '{' -> braceDepth++
            ')' -> {
                if (parenthesisDepth == 0) return false
                parenthesisDepth--
            }
            ']' -> {
                if (squareDepth == 0) return false
                squareDepth--
            }
            '}' -> {
                if (braceDepth == 0) return false
                braceDepth--
            }
        }
        return true
    }
}

private const val EmbeddingDelimiters = "-./\\_*;~=&%+@#?"
private const val TrailingSentencePunctuation = ")）]}>.,，。；;:：!！?？"

private fun needsUrlBoundaryContext(codePoint: Int): Boolean =
    codePoint == '*'.code ||
        codePoint == '_'.code ||
        codePoint == '~'.code ||
        codePoint in 0xE0061..0xE007F ||
        isUrlGraphemeModifier(codePoint)

private fun isUrlGraphemeModifier(codePoint: Int): Boolean =
    when (Character.getType(codePoint).toByte()) {
        Character.NON_SPACING_MARK,
        Character.COMBINING_SPACING_MARK,
        Character.ENCLOSING_MARK,
        Character.MODIFIER_SYMBOL -> true
        else -> false
    }

val bareUrlWrappers =
    mapOf(
        '(' to ')',
        '（' to '）',
        '[' to ']',
        '{' to '}',
        '<' to '>',
        '【' to '】',
        '《' to '》',
        '「' to '」',
        '『' to '』',
        '“' to '”',
        '‘' to '’',
    )
private val streamingUrlClosingWrappers = bareUrlWrappers.values.toSet()

private fun hasBareUrlBoundary(prefix: String): Boolean {
    if (endsWithEmojiKeycapOrFlag(prefix, prefix.length)) return true
    var cursor = prefix.length
    while (cursor > 0) {
        val codePoint = Character.codePointBefore(prefix, cursor)
        cursor -= Character.charCount(codePoint)
        if (isUrlGraphemeModifier(codePoint)) continue
        return isBareUrlBoundary(codePoint)
    }
    return true
}

private fun isBareUrlBoundary(codePoint: Int): Boolean {
    if (codePoint <= 0 || Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
        return true
    }
    if (codePoint < 128 && codePoint.toChar() in EmbeddingDelimiters) return false
    return when (Character.getType(codePoint).toByte()) {
        Character.DASH_PUNCTUATION,
        Character.END_PUNCTUATION,
        Character.FINAL_QUOTE_PUNCTUATION,
        Character.INITIAL_QUOTE_PUNCTUATION,
        Character.OTHER_PUNCTUATION,
        Character.START_PUNCTUATION,
        Character.MATH_SYMBOL,
        Character.OTHER_SYMBOL -> true
        else -> false
    }
}

private fun endsWithEmojiKeycapOrFlag(source: String, end: Int): Boolean {
    if (end <= 0) return false
    val last = Character.codePointBefore(source, end)
    val lastStart = end - Character.charCount(last)
    // Keycap sequence: [#*0-9]\uFE0F?\u20E3
    if (last == 0x20E3 && lastStart > 0) {
        var prev = Character.codePointBefore(source, lastStart)
        var prevStart = lastStart - Character.charCount(prev)
        if (prev == 0xFE0F && prevStart > 0) {
            prev = Character.codePointBefore(source, prevStart)
        }
        return prev == '#'.code || prev == '*'.code || prev in '0'.code..'9'.code
    }
    // Subdivision flag: U+1F3F4 [U+E0061..U+E007A]+ U+E007F
    if (last == 0xE007F && lastStart > 0) {
        var cursor = lastStart
        var tags = 0
        while (cursor > 0) {
            val cp = Character.codePointBefore(source, cursor)
            cursor -= Character.charCount(cp)
            if (cp in 0xE0061..0xE007A) {
                tags++
            } else {
                return tags > 0 && cp == 0x1F3F4
            }
        }
    }
    return false
}

private fun isImmediateStreamingUrlBoundary(character: Char): Boolean =
    character.isWhitespace() || character in streamingUrlClosingWrappers

private fun isStreamingUrlPunctuation(character: Char): Boolean = character in ".,，。；;:：!！?？"

fun hasStreamingUrlBoundary(
    source: String,
    end: Int,
    allowTableSeparator: Boolean = false,
): Boolean {
    if (end >= source.length) return false
    if (
        isImmediateStreamingUrlBoundary(source[end]) || (allowTableSeparator && source[end] == '|')
    ) {
        return true
    }
    var cursor = end
    while (cursor < source.length && isStreamingUrlPunctuation(source[cursor])) {
        cursor++
    }
    return cursor > end &&
        cursor < source.length &&
        (source[cursor].isWhitespace() || (allowTableSeparator && source[cursor] == '|'))
}
