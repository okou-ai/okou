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
    val directories = children(resolve(relative), limit, directoriesOnly = true)
    return directoryListing(
        path,
        directories.entries.map { it.name to "$path/" + it.name },
        directories.truncated,
    )
}

// Depth is absolute (including the mount). Only the path relative to the search
// origin goes on the wire, and only home searches match the mount's display name.
private class SearchPath(
    private val homeFolder: PhoneFolder?,
    val depth: Int,
    val value: String = homeFolder?.mount.orEmpty(),
) {
    private val maxChildNameLength: Int
        get() = MaxWorkspaceFilePathLength - value.length - if (value.isEmpty()) 0 else 1

    val canDescend: Boolean
        get() = depth < MaxPhonePathDepth && maxChildNameLength > 0

    fun child(name: String): SearchPath? {
        if (name.length > maxChildNameLength) return null
        return SearchPath(homeFolder, depth + 1, if (value.isEmpty()) name else "$value/$name")
    }

    fun match(needle: String, directory: Boolean): Hit? {
        val label =
            if (homeFolder == null || needle.isEmpty()) value
            else value.replaceRange(0, homeFolder.mount.length, homeFolder.name)
        return score(label, needle)?.let { Hit(this, directory, it) }
    }
}

private class Hit(val path: SearchPath, val directory: Boolean, val score: Int)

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

internal class SearchRoot(val tree: DocumentTree, val folder: PhoneFolder? = null)

private class SearchDirectory(
    val tree: DocumentTree,
    val path: SearchPath,
    val document: PhoneDocument? = null,
)

internal fun searchFolders(
    roots: List<SearchRoot>,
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
    for (root in roots.take(budget)) {
        val path = SearchPath(root.folder, 1 + relative.size)
        if (root.folder != null) {
            budget--
            path.match(needle, directory = true)?.let(hits::add)
        }
        pending.add(SearchDirectory(root.tree, path))
    }
    while (pending.isNotEmpty()) {
        check()
        if (folders-- == 0 || budget == 0) {
            truncated = true
            break
        }
        val dir = pending.removeFirst()
        val parent = dir.document ?: dir.tree.resolve(relative)
        val available = childLimit(dir.path.depth, budget)
        val children = dir.tree.children(parent, available)
        if (children.truncated) truncated = true
        budget -= children.scanned
        for (row in children.entries) {
            if (
                !validFileName(row.name) ||
                    row.name.startsWith('.') ||
                    row.directory && row.name in skippedDirectories
            )
                continue
            val path = dir.path.child(row.name)
            if (path == null) {
                truncated = true
                continue
            }
            if (row.directory) {
                if (path.canDescend) pending.add(SearchDirectory(dir.tree, path, row))
                else truncated = true
            }
            path.match(needle, row.directory)?.let(hits::add)
        }
    }
    val order =
        if (needle.isEmpty()) compareBy<Hit> { it.path.depth }.thenBy { it.path.value }
        else
            compareByDescending<Hit> { it.score }
                .thenBy { it.path.value.length }
                .thenBy { it.path.value }
    return buildJsonObject {
        putJsonArray("items") {
            hits.sortedWith(order).take(limit).forEach {
                add(
                    buildJsonObject {
                        put("path", it.path.value)
                        put("kind", if (it.directory) "directory" else "file")
                    },
                )
            }
        }
        put("truncated", truncated)
    }
}
