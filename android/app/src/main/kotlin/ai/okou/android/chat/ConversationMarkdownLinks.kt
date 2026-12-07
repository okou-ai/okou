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
        var htmlTag: Position? = null
        return InlineContentParser { state ->
            val scanner = state.scanner()
            val start = scanner.position()
            val tag = htmlTag
            if (tag != null) {
                val prefix = scanner.getSource(tag, start).content
                if (HtmlAttributeCursor(prefix, 0).contains(prefix.length)) {
                    return@InlineContentParser ParsedInline.none()
                }
                if ('>' in prefix) htmlTag = null
            }
            if (scanner.peek() == '<') {
                // The built-in parsers still own complete HTML and explicit autolinks.
                htmlTag = start
                return@InlineContentParser ParsedInline.none()
            }
            scan(scanner, start)
        }
    }

    private fun scan(scanner: Scanner, start: Position): ParsedInline? {
        if (scanner.peek() != '/') {
            for (letter in "http") {
                if (scanner.peek().lowercaseChar() != letter) return ParsedInline.none()
                scanner.next()
            }
            if (scanner.peek().lowercaseChar() == 's') scanner.next()
            if (!scanner.next("://")) return ParsedInline.none()
            scanner.setPosition(start)
        }
        val previous = scanner.peekPreviousCodePoint()
        val boundaryPrefix =
            if (needsUrlBoundaryContext(previous)) {
                if (scanner.findPrev('\n', inlineStart) >= 0) scanner.next()
                val prefix = scanner.getSource(scanner.position(), start).content
                scanner.setPosition(start)
                prefix.trimEnd('*', '_')
            } else if (previous > 0) String(Character.toChars(previous)) else ""
        if (
            !BareUrlSource(boundaryPrefix)
                .hasTokenBoundary(boundaryPrefix.length, checkHtml = false)
        ) {
            return ParsedInline.none()
        }
        val brackets = BareUrlBrackets()
        while (isBareUrlCharacter(scanner.peek()) && brackets.accept(scanner.peek())) {
            scanner.next()
        }
        val scanned = scanner.getSource(start, scanner.position())
        val raw = scanned.content
        val token = BareUrlSource(raw).tokenAtStart() ?: return ParsedInline.none()
        val destination = linkBeforeAdjacentEmphasis(token.raw) ?: token.destination()
        if (destination.isEmpty()) return ParsedInline.none()
        val tokenEnd = token.end
        val terminated =
            hasStreamingUrlBoundary(raw + scanner.peek(), tokenEnd) ||
                hasOriginalBoundary(scanner, start, scanned, raw, tokenEnd)
        scanner.setPosition(start)
        if (!scanner.next(destination)) return ParsedInline.none()
        return ParsedInline.of(BareConversationLink(destination, terminated), scanner.position())
    }

    private fun hasOriginalBoundary(
        scanner: Scanner,
        start: Position,
        scanned: SourceLines,
        raw: String,
        tokenEnd: Int,
    ): Boolean {
        val offset = scanned.sourceSpans.firstOrNull()?.inputIndex ?: return false
        if (source.regionMatches(offset, raw, 0, tokenEnd)) {
            return hasStreamingUrlBoundary(source, offset + tokenEnd)
        }
        // GFM removes escaped pipe backslashes before parsing table cells.
        val prefix = scanner.getSource(inlineStart, start).lines.lastOrNull() ?: return false
        var original = prefix.sourceSpan?.inputIndex ?: return false
        for (character in prefix.content.toString() + raw.substring(0, tokenEnd)) {
            if (character == '|' && source.startsWith("\\|", original)) original++
            if (source.getOrNull(original) != character) return false
            original++
        }
        return hasStreamingUrlBoundary(source, original)
    }
}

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
