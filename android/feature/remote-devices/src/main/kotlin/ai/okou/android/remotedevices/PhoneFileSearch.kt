package ai.okou.android.remotedevices

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

// The opaque mount is the first path component, even when searching from home.
internal const val MaxPhonePathDepth = 32
private const val MaxEntries = 4096
private const val MaxDirectories = 128
private val skippedDirectories = setOf("node_modules", "dist", "build", "target")

// Still resolve the parent and probe for truncation at the last addressable level.
private fun childLimit(depth: Int, budget: Int) = if (depth < MaxPhonePathDepth) budget else 0

internal fun directoryListing(
    path: String,
    children: List<Pair<String, String>>,
    truncated: Boolean,
) = buildJsonObject {
    put("path", path)
    put("homePath", "/")
    put(
        "parentPath",
        if (path == "/") JsonNull else JsonPrimitive(path.substringBeforeLast('/').ifEmpty { "/" }),
    )
    putJsonArray("directories") {
        children
            .sortedBy { it.first.lowercase() }
            .forEach { (name, child) ->
                add(
                    buildJsonObject {
                        put("name", name)
                        put("path", child)
                    },
                )
            }
    }
    put("truncated", truncated)
}

internal fun DocumentTree.listFolders(
    path: String,
    relative: List<String>,
): JsonObject {
    val limit = childLimit(1 + relative.size, MaxEntries)
    val directories =
        children(resolve(relative), limit + 1) { name, directory ->
            directory && validFileName(name) && !name.startsWith('.')
        }
    return directoryListing(
        path,
        directories.take(limit).map { it.name to "$path/" + it.name },
        directories.size > limit,
    )
}

private data class Hit(val path: String, val directory: Boolean, val score: Int)

// The desktop index and its native matcher are excluded from Android. Prefer literal
// basename and path matches over subsequences in the bounded provider result.
private fun score(path: String, needle: String): Int? {
    if (needle.isEmpty()) return 0
    val lower = path.lowercase()
    val name = lower.substringAfterLast('/')
    return when {
        name == needle -> 10000
        name.startsWith(needle) -> 8000 - name.length
        lower.startsWith(needle) -> 7000 - lower.length
        needle in name -> 6000 - name.indexOf(needle) * 10 - name.length
        needle in lower -> 4000 - lower.indexOf(needle) * 2 - lower.length
        else -> {
            var i = 0
            for (c in lower) {
                if (c == needle[i] && ++i == needle.length) return -lower.length
            }
            null
        }
    }
}

internal data class SearchDirectory(
    val tree: DocumentTree,
    val root: PhoneFolder? = null,
    val prefix: String = "",
    val document: PhoneDocument? = null,
)

internal fun searchFolders(
    roots: List<SearchDirectory>,
    relative: List<String>,
    request: JsonObject,
    check: () -> Unit,
): JsonObject {
    val pending = ArrayDeque<SearchDirectory>()
    val needle = request.getValue("q").jsonPrimitive.content.trim().lowercase()
    val limit = request.getValue("limit").jsonPrimitive.int
    val hits = mutableListOf<Hit>()
    var budget = MaxEntries
    var folders = MaxDirectories
    var truncated = roots.size > budget
    // A home search has one shared traversal budget. Its relative paths must resolve
    // through the same opaque mounts as a home listing, even for identically named trees.
    for (dir in roots.take(budget)) {
        dir.root?.let { folder ->
            budget--
            score(folder.name, needle)?.let { hits.add(Hit(folder.mount, true, it)) }
        }
        pending.add(dir)
    }
    while (pending.isNotEmpty()) {
        check()
        if (folders-- == 0 || budget == 0) {
            truncated = true
            break
        }
        val dir = pending.removeFirst()
        val parent = dir.document ?: dir.tree.resolve(relative)
        val depth = 1 + relative.size + dir.prefix.count { it == '/' }
        val available = childLimit(depth, budget)
        val rows = dir.tree.children(parent, available + 1)
        if (rows.size > available) truncated = true
        for (row in rows.take(available)) {
            budget--
            if (
                !validFileName(row.name) ||
                    row.name.startsWith('.') ||
                    row.directory && row.name in skippedDirectories
            )
                continue
            val path = dir.prefix + row.name
            if (row.directory) {
                if (depth + 1 < MaxPhonePathDepth)
                    pending.add(dir.copy(prefix = "$path/", document = row))
                else truncated = true
            }
            val label = dir.root?.let { "${it.name}/$path" } ?: path
            score(label, needle)?.let { rank ->
                val result = dir.root?.let { "${it.mount}/$path" } ?: path
                hits.add(Hit(result, row.directory, rank))
            }
        }
    }
    val order =
        if (needle.isEmpty()) compareBy<Hit> { v -> v.path.count { it == '/' } }.thenBy { it.path }
        else compareByDescending<Hit> { it.score }.thenBy { it.path.length }.thenBy { it.path }
    return buildJsonObject {
        putJsonArray("items") {
            hits.sortedWith(order).take(limit).forEach {
                add(
                    buildJsonObject {
                        put("path", it.path)
                        put("kind", if (it.directory) "directory" else "file")
                    },
                )
            }
        }
        put("truncated", truncated)
    }
}
