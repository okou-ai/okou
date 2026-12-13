package ai.okou.android.chat

import ai.okou.android.api.generated.ApiHeaders
import java.util.BitSet
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Follow artifact-text-references.ts in the publisher. A title starts after a space in
// "[Project: ...]" and workspace labels are outside the title. Chat linkification uses
// different prose boundaries and would split some external paths into local references.
private val prefix = Regex("""[Hh][Tt][Tt][Pp][Ss]?://|/(?:artifacts|api)/""")
// Only the publisher's Markdown destination check uses Unicode case folding.
private val explicitDestination = Regex("""[/<]|https?://""", RegexOption.IGNORE_CASE)
private val labelTail = Regex("""[^\[\]\r\n]*\]\(""")

private class UrlBoundaries(categories: String) {
    val continuation = Regex("""[$categories._~%+-]*'?(?:/(?!>)|[?#&])""")
    val afterCloser = Regex("""[$categories/?#&=_%+-]""")
}

private val deviceBoundaries = UrlBoundaries("""\p{L}\p{N}""")
private val possibleBoundaries = UrlBoundaries("""\p{L}\p{N}\p{Cn}""")
private val unassignedCodePoint = Regex("""\p{Cn}""")

// The publisher can read past the closing ']' into adjacent prose, including
// across removed files. A new reference or line ends this context.
private fun List<HistoryBlock>.titleContext(index: Int, title: String): String {
    val text = StringBuilder(title).append(']')
    var mayHaveLabel = '[' in title
    for (i in index + 1 until size) {
        val next = this[i]
        if (next.kind == HistoryBlockKind.Attachment) continue
        if (next.kind != HistoryBlockKind.Text) break
        // Only a Markdown label can require looking past whitespace.
        val end =
            next.text.indexOfFirst {
                if (it == '[') mayHaveLabel = true
                it == '\n' || it == '\r' || !mayHaveLabel && it.isWebWhitespace()
            }
        if (end >= 0) {
            text.append(next.text, 0, end)
            break
        }
        text.append(next.text)
    }
    return text.toString()
}

internal fun List<HistoryBlock>.hasSnapshotLinkInTitle(index: Int, title: String): Boolean {
    // Find starts only in the title. A standalone link in the prose needs no warning.
    val first = prefix.find(title) ?: return false
    val text = titleContext(index, title)

    val hasUnknown = unassignedCodePoint.containsMatchIn(text)

    fun warns(singleUnit: Boolean): Boolean {
        val starts = if (hasUnknown) BitSet() else null
        if (
            hasSnapshotLink(title, text, first, deviceBoundaries, singleUnit, recordStarts = starts)
        ) {
            return true
        }
        if (starts == null) return false

        // A newer publisher may classify an unassigned code point as a letter or digit.
        if (hasSnapshotLink(title, text, first, possibleBoundaries, singleUnit)) return true
        // A new symbol can end one URL while a new letter continues the next. Keep
        // those starts separate in one pass instead of rescanning each suffix.
        return starts.cardinality() > 1 &&
            hasSnapshotLink(title, text, first, possibleBoundaries, singleUnit, stopAt = starts)
    }

    if (warns(singleUnit = false)) return true
    // Remove once pre-#55959 APIs are out of service and rollback scope (#55973).
    return text.indices.any { it > 0 && text[it].isHighSurrogate() && text[it - 1] in ")]" } &&
        warns(singleUnit = true)
}

private fun hasSnapshotLink(
    title: String,
    text: String,
    first: MatchResult,
    boundaries: UrlBoundaries,
    singleUnit: Boolean,
    recordStarts: BitSet? = null,
    stopAt: BitSet? = null,
): Boolean {
    var hit = first
    var labelEnd = 0
    while (true) {
        val start = hit.range.first
        val afterPrefix = hit.range.last + 1
        val local = text[start] == '/'
        if (!local) recordStarts?.set(start)
        val before = text.getOrNull(start - 1) ?: ' '
        val bare = start >= labelEnd && before !in "('\"`<"
        var parentheses = 0
        var brackets = 0
        var labelStart = -1
        var cursor = afterPrefix
        while (cursor < text.length && stopAt?.get(cursor) != true) {
            val char = text[cursor]
            when {
                !local &&
                    char == '\\' &&
                    cursor + 1 < text.length &&
                    text[cursor + 1] in "\\()[]'" -> cursor++
                char == '[' -> {
                    if (bare && brackets == 0 && parentheses == 0) labelStart = cursor
                    brackets++
                }
                char == ']' && brackets > 0 -> {
                    brackets--
                    if (brackets == 0 && labelStart >= 0) {
                        if (text.hasLinkDestination(cursor + 1, boundaries.continuation)) {
                            // Rescan for links inside this label, but don't nest labels.
                            labelEnd = cursor + 1
                            cursor = labelStart
                            break
                        }
                        labelStart = -1
                    }
                }
                !local && char == '(' -> parentheses++
                !local && char == ')' && parentheses > 0 -> parentheses--
                text.endsLink(cursor, local, before, parentheses, boundaries, singleUnit) -> {
                    // Whitespace may be inside an adjacent [multiword label](target).
                    if (labelStart >= 0 && labelTail.matchesAt(text, cursor)) {
                        labelEnd = cursor
                        cursor = labelStart
                    }
                    break
                }
            }
            cursor++
        }
        if (cursor > afterPrefix && text.substring(start, cursor).isSnapshotLink()) return true
        if (cursor >= title.length) return false
        hit = prefix.find(title, cursor) ?: return false
    }
}

private fun String.endsLink(
    index: Int,
    local: Boolean,
    before: Char,
    parentheses: Int,
    boundaries: UrlBoundaries,
    singleUnit: Boolean,
): Boolean {
    fun continuesAfterCloser() =
        index + 1 < length &&
            !(singleUnit && this[index + 1].isHighSurrogate()) &&
            boundaries.afterCloser.matchesAt(this, index + 1)

    return when (val char = this[index]) {
        '\'' ->
            local ||
                before == '\'' &&
                    parentheses == 0 &&
                    !boundaries.continuation.matchesAt(this, index + 1)
        ')' -> local || before == '(' || !continuesAfterCloser()
        ']' -> local || before == '[' || !continuesAfterCloser()
        '<',
        '>',
        '"',
        '`' -> true
        else -> char.isWebWhitespace()
    }
}

// Distinguish an adjacent Markdown link from a path like files[1](v2)-draft/.
// Limit lookahead to one destination so nested input cannot rescan the same suffix.
private fun String.hasLinkDestination(index: Int, continuation: Regex): Boolean {
    if (getOrNull(index) != '(') return false
    val target = index + 1
    if (explicitDestination.matchesAt(this, target)) return true
    var depth = 1
    for (i in target until length) {
        when (this[i]) {
            '(' -> depth++
            ')' -> if (--depth == 0) return !continuation.matchesAt(this, i + 1)
            '[' -> break
            else -> if (this[i].isWebWhitespace()) break
        }
    }
    return true
}

private const val StorageHostSuffix = ".r2.cloudflarestorage.com"

// The publisher normalizes extra slashes and empty user info before checking the host.
private val zeroPortAuthority = Regex("""^([^:]+:[/\\]+(?::?@)?[^:/\\?#@]+):0+(?:[/\\?#]|$)""")

// The publisher resolves hostless artifacts and app URLs. Keep the conservative
// upload-path and storage-host warnings without trying to resolve a file on device.
private fun String.isSnapshotLink(): Boolean {
    if (startsWith('/')) return startsWith("/artifacts/")
    val link = trimEnd('.', ',', ';', '!')
    val url = link.toHttpUrlOrNull()
    if (url == null) {
        // OkHttp rejects port zero. Only storage references depend on the host alone.
        val (origin) = zeroPortAuthority.find(link)?.destructured ?: return false
        return origin.toHttpUrlOrNull()?.host?.endsWith(StorageHostSuffix) == true
    }
    return url.encodedPath == ApiHeaders.CHAT_UPLOADED_FILE_PATH ||
        url.host.endsWith(StorageHostSuffix) ||
        url.encodedPath.startsWith("/artifacts/") &&
            TrustedPlatformUrls.isTrustedAppOrigin(link, url)
}
