package ai.okou.android.artifacts

import java.nio.charset.CharacterCodingException

/** All offsets point into the selectable display text, including after tab expansion. */
internal class UnifiedDiff(val changes: List<DiffChange>, val bands: List<DiffBand>)

internal class DiffFile(val path: String, val start: Int, val added: Int, val removed: Int)

internal class DiffChange(val file: DiffFile, val offset: Int, val heading: String?)

internal enum class DiffLine {
    File,
    Hunk,
    Added,
    Removed,
}

internal class DiffBand(val start: Int, val last: Int, val kind: DiffLine)

private val hunkHeader = Regex("""@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@(?: .*)?""")
private val patchEnvelope = Regex("""From [0-9a-f]+ Mon Sep 17 00:00:00 2001""")
private val gitPathEscape = Regex("""\\["\\]|(?:\\[23][0-7]{2})++""")

// Git quotes non-ASCII bytes in octal. Keep control characters and non-UTF-8 bytes escaped.
private fun String.gitPath(): String {
    if (!startsWith('"') || !endsWith('"')) return this
    return gitPathEscape.replace(removeSurrounding("\"")) { match ->
        val raw = match.value
        if (raw.length == 2) return@replace raw.drop(1)
        val bytes =
            ByteArray(raw.length / 4) { i ->
                raw.substring(i * 4 + 1, i * 4 + 4).toInt(8).toByte()
            }
        try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            raw
        }
    }
}

// Without file markers or rename/copy headers Git repeats the same path, even with spaces.
private fun gitHeaderPath(paths: String): String {
    val split = paths.length / 2
    if (paths.getOrNull(split) != ' ') return ""
    val old = paths.take(split).gitPath()
    val new = paths.drop(split + 1).gitPath()
    return when {
        old == new -> new
        old.startsWith("a/") && new == "b/" + old.drop(2) -> new.drop(2)
        else -> ""
    }
}

private class FileSection(val start: Int, var path: String = "") {
    var added = 0
    var removed = 0
    var metadataOnly = false
    var paired = false
    val hunks = mutableListOf<Pair<Int, String>>()

    fun appendTo(changes: MutableList<DiffChange>): Boolean {
        if (path.isBlank() || (hunks.isEmpty() && (!metadataOnly || paired))) return false
        val file = DiffFile(path, start, added, removed)
        if (hunks.isEmpty()) changes.add(DiffChange(file, start, null))
        for ((offset, heading) in hunks) changes.add(DiffChange(file, offset, heading))
        return true
    }
}

/**
 * Read only complete two-sided unified hunks. A source line starting with --- or +++ inside the
 * declared ranges is an edit, even if the next line would also look like a file marker.
 */
internal fun indexUnifiedDiff(source: String, displayText: String): UnifiedDiff? {
    val changes = mutableListOf<DiffChange>()
    val bands = mutableListOf<DiffBand>()
    // Only the original headers preserve the tab between a filename and a timestamp.
    val lines = source.lines()
    var offset = 0
    var section: FileSection? = null
    var oldLeft = 0
    var newLeft = 0
    var previousPath: String? = null
    for ((i, line) in lines.withIndex()) {
        val start = offset
        val end = displayText.indexOf('\n', start).let { if (it < 0) displayText.length else it }
        offset = end + 1
        fun mark(kind: DiffLine) {
            val previous = bands.lastOrNull()
            // Adjacent edits have just one LF after the inclusive last offset. Headers
            // keep their own bounds so a jump can mark exactly one of them.
            if (
                (kind == DiffLine.Added || kind == DiffLine.Removed) &&
                    previous?.kind == kind &&
                    start == previous.last + 2
            ) {
                bands[bands.lastIndex] = DiffBand(previous.start, end - 1, kind)
            } else {
                bands.add(DiffBand(start, end - 1, kind))
            }
        }

        val file = section
        when {
            line.startsWith("\\ ") && file?.hunks?.isNotEmpty() == true -> continue
            oldLeft > 0 || newLeft > 0 -> {
                if (file == null) return null
                when (line.firstOrNull()) {
                    '-' -> {
                        oldLeft--
                        file.removed++
                        mark(DiffLine.Removed)
                    }
                    '+' -> {
                        newLeft--
                        file.added++
                        mark(DiffLine.Added)
                    }
                    ' ',
                    null -> {
                        // Git can omit the space on empty context lines (diff.suppressBlankEmpty).
                        // The empty suffix after the final newline is not another line.
                        if (line.isEmpty() && i == lines.lastIndex) return null
                        oldLeft--
                        newLeft--
                    }
                    else -> return null
                }
                if (oldLeft < 0 || newLeft < 0) return null
            }
            line.startsWith("diff --git ") -> {
                if (file != null && !file.appendTo(changes)) return null
                section = FileSection(start, gitHeaderPath(line.removePrefix("diff --git ")))
                mark(DiffLine.File)
            }
            line.startsWith("diff --cc ") || line.startsWith("diff --combined ") -> return null
            line.startsWith("--- ") && lines.getOrNull(i + 1)?.startsWith("+++ ") == true -> {
                if (file == null || file.paired) {
                    if (file != null && !file.appendTo(changes)) return null
                    section = FileSection(start)
                }
                previousPath = line.drop(4).substringBefore('\t')
                mark(DiffLine.File)
            }
            previousPath != null -> {
                if (file == null) return null
                val path = line.drop(4).substringBefore('\t')
                if (previousPath.isBlank() || path.isBlank()) return null
                if (file.path.isEmpty()) {
                    val old = previousPath.gitPath()
                    val new = path.gitPath()
                    file.path =
                        when {
                            new == "/dev/null" -> old.removePrefix("a/")
                            old.startsWith("a/") || old == "/dev/null" -> new.removePrefix("b/")
                            else -> new
                        }
                }
                previousPath = null
                file.paired = true
                mark(DiffLine.File)
            }
            line.startsWith("@@") -> {
                if (file == null || !file.paired) return null
                val groups = hunkHeader.matchEntire(line)?.groupValues ?: return null
                oldLeft = groups[2].ifEmpty { "1" }.toIntOrNull() ?: return null
                newLeft = groups[4].ifEmpty { "1" }.toIntOrNull() ?: return null
                if (oldLeft == 0 && newLeft == 0) return null
                file.hunks.add(start to line)
                mark(DiffLine.Hunk)
            }
            file == null -> continue
            patchEnvelope.matches(line) -> {
                // Each message in git format-patch --stdout has its own preamble and diffstat.
                if (!file.appendTo(changes)) return null
                section = null
            }
            line == "-- " -> continue
            line.startsWith('+') || line.startsWith('-') -> return null
            !file.paired -> {
                when {
                    line.startsWith("rename to ") || line.startsWith("copy to ") -> {
                        file.path = line.substringAfter(" to ").gitPath()
                        file.metadataOnly = true
                    }
                    line.startsWith("new mode ") ||
                        line.startsWith("new file mode ") ||
                        line.startsWith("deleted file mode ") ||
                        line.startsWith("Binary files ") -> file.metadataOnly = true
                    line == "GIT binary patch" -> return null
                }
            }
            line.startsWith(' ') -> return null
        }
    }
    if (oldLeft != 0 || newLeft != 0 || section?.appendTo(changes) != true) return null
    return UnifiedDiff(changes, bands)
}
