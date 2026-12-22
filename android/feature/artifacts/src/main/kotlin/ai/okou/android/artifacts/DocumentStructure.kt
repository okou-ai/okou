package ai.okou.android.artifacts

import ai.okou.android.chat.codeDisplayText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

private const val MaxStructureNodes = 4_000
internal const val MaxStructureDepth = 64
internal const val StructurePageSize = 48

/** Keep the matching value in a bounded window without splitting UTF-16 surrogate pairs. */
internal fun structurePreviewRange(text: CharSequence, match: Int?): IntRange {
    val limit = 256
    if (text.length <= limit) return text.indices
    val start = ((match ?: 0) - limit / 2).coerceIn(0, text.length - limit)
    val end = start + limit
    val first = if (text[start].isLowSurrogate()) start + 1 else start
    return first until if (text[end - 1].isHighSurrogate()) end - 1 else end
}

/** Identical names and values may occur in distinct sibling nodes. */
internal class DocumentNode(
    val parent: DocumentNode?,
    val label: String,
    var value: String?,
    val sourceOffset: Int,
    private val segment: String,
    val copy: () -> String,
) {
    val depth: Int = (parent?.depth ?: -1) + 1
    var childCount = 0
    val isBranch
        get() = childCount > 0

    val path: String
        get() = parent?.path.orEmpty() + segment

    var searchStart = 0
    var searchEnd = 0
}

internal class DocumentStructure(val nodes: List<DocumentNode>) {
    val searchText = buildString {
        for (node in nodes) {
            if (isNotEmpty()) append('\n')
            node.searchStart = length
            append(node.label)
            node.value?.let { append(": ").append(it) }
            node.searchEnd = length
        }
    }

    fun at(offset: Int): DocumentNode =
        nodes[
            nodes
                .binarySearch { it.searchStart.compareTo(offset) }
                .let { if (it < 0) -it - 2 else it }]

    fun visible(expanded: Set<DocumentNode>): List<DocumentNode> {
        var hiddenBelow = Int.MAX_VALUE
        return nodes.filter { node ->
            if (node.depth > hiddenBelow) false
            else {
                hiddenBelow = if (node in expanded) Int.MAX_VALUE else node.depth
                true
            }
        }
    }
}

/** Built with the document on the background dispatcher, before the code card is displayed. */
internal fun documentStructure(language: String, source: String): DocumentStructure? {
    if (language !in listOf("json", "yaml", "yml", "xml", "toml")) return null
    val builder = StructureBuilder(source.replace("\r\n", "\n").replace('\r', '\n'))
    try {
        when (language) {
            "json" -> builder.formattedJson()
            "yaml",
            "yml" -> builder.yaml()
            "xml" -> builder.xml()
            "toml" -> builder.toml()
        }
    } catch (_: Exception) {
        // Malformed, unsupported or over-budget input still has its original code preview.
        return null
    }
    return builder.nodes.takeIf { it.isNotEmpty() }?.let(::DocumentStructure)
}

internal class StructureBuilder(val source: String) {
    val nodes = mutableListOf<DocumentNode>()
    private val lines = buildList {
        add(0)
        source.forEachIndexed { i, c -> if (c == '\n') add(i + 1) }
    }
    private val displayedLines: List<Int>? =
        if ('\t' !in source) null
        else
            buildList {
                add(0)
                codeDisplayText(source).forEachIndexed { i, c -> if (c == '\n') add(i + 1) }
            }

    fun offset(line: Int, column: Int): Int = source.offsetByCodePoints(lines[line], column)

    private fun displayOffset(position: Int): Int {
        val displayed = displayedLines ?: return position
        val line = lines.binarySearch(position).let { if (it < 0) -it - 2 else it }
        return displayed[line] + codeDisplayText(source.substring(lines[line], position)).length
    }

    fun add(
        parent: DocumentNode?,
        label: String,
        segment: String,
        start: Int,
        value: String? = null,
        copy: () -> String,
    ): DocumentNode {
        require(nodes.size < MaxStructureNodes)
        val node = DocumentNode(parent, label, value, displayOffset(start), segment, copy)
        require(node.depth < MaxStructureDepth)
        if (parent != null) parent.childCount++
        nodes += node
        return node
    }
}

private val identifier = Regex("[A-Za-z_][A-Za-z_0-9]*")

internal fun keySegment(key: String): String =
    if (identifier.matches(key)) ".$key" else "[${JsonPrimitive(key)}]"

// The formatter already validated each literal and emits one key/value or delimiter per line.
// Keep slices into that text so duplicate names, escape spelling and numeric precision survive
// copy.
private fun StructureBuilder.formattedJson() {
    if (source == "{}" || source == "[]" || source.first() !in "{[") return
    var position = 2
    fun children(parent: DocumentNode?, array: Boolean) {
        var index = 0
        while (position < source.length) {
            val lineEnd = source.indexOf('\n', position).let { if (it < 0) source.length else it }
            val end = if (source[lineEnd - 1] == ',') lineEnd - 1 else lineEnd
            while (source[position] == ' ') position++
            if (source[position] == '}' || source[position] == ']') {
                position = lineEnd + 1
                return
            }
            val start = position
            val key =
                if (array) "[${index++}]"
                else {
                    val afterKey = scanJsonString(source, position, allowTruncatedEof = false)
                    position = afterKey + 2
                    Json.decodeFromString<String>(source.substring(start, afterKey))
                }
            val segment = if (array) key else keySegment(key)
            val from = position
            val branch = end == from + 1 && source[from] in "{["
            var until = end
            val node =
                add(
                    parent,
                    key.ifEmpty { "\"\"" },
                    (if (parent == null) "$" else "") + segment,
                    start,
                    if (branch) null else source.substring(from, end),
                ) {
                    source.substring(from, until)
                }
            position = lineEnd + 1
            if (branch) {
                children(node, source[from] == '[')
                until = source.lastIndexOfAny(charArrayOf('}', ']'), position - 1) + 1
            }
        }
    }
    children(null, source.first() == '[')
}
