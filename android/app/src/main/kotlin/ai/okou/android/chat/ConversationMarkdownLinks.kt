package ai.okou.android.chat

import ai.okou.android.artifacts.hasFileExtension
import org.commonmark.node.CustomNode
import org.commonmark.parser.SourceLine
import org.commonmark.parser.SourceLines
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.ParsedInline
import org.commonmark.parser.beta.Position
import org.commonmark.parser.beta.Scanner

internal class BareConversationLink(val destination: String, val terminated: Boolean) : CustomNode()

private val inlineStart = Scanner.of(SourceLines.of(SourceLine.of("", null))).position()
private val emphasisInUrl = Regex("(\\*{1,2}|_{1,2})(?=\\S)(.+?)(?:\\1|$)")

internal class ConversationMarkdownLinks(private val source: String) : InlineContentParserFactory {
    override fun getTriggerCharacters(): Set<Char> = setOf('h', 'H', '/', '<')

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
        val prefix = readUrlPrefix(scanner) ?: return ParsedInline.none()
        val prefixEnd = scanner.position()
        scanner.setPosition(start)
        if (!hasLeadingBoundary(scanner, start)) return ParsedInline.none()
        scanner.setPosition(prefixEnd)

        if (prefix == UrlPrefix.WithBody) {
            val brackets = BareUrlBrackets()
            while (isBareUrlCharacter(scanner.peek()) && brackets.accept(scanner.peek())) {
                scanner.next()
            }
            if (scanner.position() == prefixEnd) return ParsedInline.none()
        }
        val scanned = scanner.getSource(start, scanner.position())
        val raw = scanned.content
        val destination = linkBeforeAdjacentEmphasis(raw) ?: trimBareUrlDestination(raw)
        if (destination.isEmpty()) return ParsedInline.none()
        val terminated = hasTrailingBoundary(scanner, start, scanned, raw)
        scanner.setPosition(start)
        if (!scanner.next(destination)) return ParsedInline.none()
        return ParsedInline.of(BareConversationLink(destination, terminated), scanner.position())
    }

    private fun hasTrailingBoundary(
        scanner: Scanner,
        start: Position,
        scanned: SourceLines,
        raw: String,
    ): Boolean {
        if (isImmediateStreamingUrlBoundary(scanner.peek())) return true
        while (isStreamingUrlPunctuation(scanner.peek())) scanner.next()
        // CommonMark can trim whitespace at the end of a paragraph or table cell.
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
            return hasStreamingUrlBoundary(source, offset + raw.length)
        }
        // GFM removes escaped pipe backslashes before parsing table cells.
        val prefix = scanner.getSource(inlineStart, start).lines.lastOrNull() ?: return false
        var original = prefix.sourceSpan?.inputIndex ?: return false
        for (character in prefix.content.toString() + raw) {
            if (character == '|' && source.startsWith("\\|", original)) original++
            if (source.getOrNull(original) != character) return false
            original++
        }
        return hasStreamingUrlBoundary(source, original)
    }
}

private enum class UrlPrefix {
    WithBody,
    Complete,
}

private fun readUrlPrefix(scanner: Scanner): UrlPrefix? {
    if (scanner.peek() != '/') {
        for (letter in "http") {
            if (scanner.peek().lowercaseChar() != letter) return null
            scanner.next()
        }
        if (scanner.peek().lowercaseChar() == 's') scanner.next()
        return if (scanner.next("://")) UrlPrefix.WithBody else null
    }
    if (TrustedPlatformUrls.relativePrefixes.any { scanner.next(it) }) return UrlPrefix.WithBody
    if (!scanner.next(BankingAccessPath)) return null

    // Banking access can be a complete path or include a query.
    val pathEnd = scanner.position()
    if (scanner.next('?') && isBareUrlCharacter(scanner.peek()) && scanner.peek() !in "]}") {
        return UrlPrefix.WithBody
    }
    scanner.setPosition(pathEnd)
    val following = scanner.peek()
    return if (following.isAsciiLetter() || following in '0'..'9' || following in "_/-") null
    else UrlPrefix.Complete
}

private fun hasLeadingBoundary(scanner: Scanner, start: Position): Boolean {
    val previous = scanner.peekPreviousCodePoint()
    if (!needsUrlBoundaryContext(previous)) return isBareUrlBoundary(previous)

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
    val prefix = scanner.getSource(scanner.position(), start).content.trimEnd('*', '_')
    scanner.setPosition(start)
    return hasBareUrlBoundary(prefix)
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

private fun linkBeforeAdjacentEmphasis(url: String): String? {
    // Query and fragment values own their delimiters. For simple hosts and file paths,
    // leave adjacent emphasis for CommonMark to parse.
    if ('?' in url || '#' in url) return null
    for (match in emphasisInUrl.findAll(url)) {
        val prefix = url.substring(0, match.range.first)
        val suffix = url.substring(match.range.last + 1)
        if (suffix.startsWith('.') && "a$suffix".hasFileExtension()) {
            continue
        }
        val hostOnly = "://" in prefix && '/' !in prefix.substringAfter("://")
        if (hostOnly || prefix.trimEnd { it in TrailingSentencePunctuation }.hasFileExtension()) {
            return prefix.trimEnd { it in TrailingSentencePunctuation }
        }
    }
    return null
}
