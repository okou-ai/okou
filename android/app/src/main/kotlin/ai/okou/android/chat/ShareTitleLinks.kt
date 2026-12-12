package ai.okou.android.chat

import ai.okou.android.api.generated.ApiHeaders
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Follow artifact-text-references.ts in the publisher. A title starts after a space in
// "[Project: ...]" and workspace labels are outside the title. Chat linkification uses
// different prose boundaries and would split some external paths into local references.
private val prefix = Regex("""[Hh][Tt][Tt][Pp][Ss]?://|/(?:artifacts|api)/""")
private val continuation = Regex("""[\p{L}\p{N}._~%+-]*'?(?:/(?!>)|[?#&])""")
private val afterCloser = Regex("""[\p{L}\p{N}/?#&=_%+-]""")
private val labelTail = Regex("""[^\[\]\r\n]*\]\(""")

internal fun String.hasSnapshotLink(): Boolean {
    var cursor = 0
    var labelEnd = 0
    while (cursor < length) {
        val hit = prefix.find(this, cursor) ?: break
        val start = hit.range.first
        val afterPrefix = hit.range.last + 1
        val local = this[start] == '/'
        val before = getOrNull(start - 1) ?: ' '
        val bare = start >= labelEnd && before !in "('\"`<"
        var parentheses = 0
        var brackets = 0
        var labelStart = -1
        cursor = afterPrefix
        while (cursor < length) {
            val char = this[cursor]
            when {
                !local && char == '\\' && cursor + 1 < length && this[cursor + 1] in "\\()[]'" ->
                    cursor++
                char == '[' -> {
                    if (bare && brackets == 0 && parentheses == 0) labelStart = cursor
                    brackets++
                }
                char == ']' && brackets > 0 -> {
                    brackets--
                    if (brackets == 0 && labelStart >= 0) {
                        if (hasLinkDestination(cursor + 1)) {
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
                endsLink(cursor, local, before, parentheses) -> {
                    // Whitespace may be inside an adjacent [multiword label](target).
                    if (labelStart >= 0 && labelTail.matchesAt(this, cursor)) {
                        labelEnd = cursor
                        cursor = labelStart
                    }
                    break
                }
            }
            cursor++
        }
        if (cursor > afterPrefix && substring(start, cursor).isSnapshotLink()) return true
    }
    return false
}

private fun String.endsLink(index: Int, local: Boolean, before: Char, parentheses: Int): Boolean =
    when (val char = this[index]) {
        '\'' ->
            local || before == '\'' && parentheses == 0 && !continuation.matchesAt(this, index + 1)
        ')' -> local || before == '(' || !continuesAfterCloser(index)
        ']' -> local || before == '[' || !continuesAfterCloser(index)
        '<',
        '>',
        '"',
        '`' -> true
        else -> char.isWebWhitespace()
    }

// The publisher tests charAt(index + 1), a single UTF-16 code unit (#55923).
private fun String.continuesAfterCloser(index: Int): Boolean =
    index + 1 < length && afterCloser.matches(this[index + 1].toString())

// Distinguish an adjacent Markdown link from a path like files[1](v2)-draft/.
// Limit lookahead to one destination so nested input cannot rescan the same suffix.
private fun String.hasLinkDestination(index: Int): Boolean {
    if (getOrNull(index) != '(') return false
    val target = index + 1
    if (target == length || this[target] in "/<" || prefix.matchesAt(this, target)) return true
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
