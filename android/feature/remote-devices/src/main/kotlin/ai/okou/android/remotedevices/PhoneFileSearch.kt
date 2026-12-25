package ai.okou.android.remotedevices

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

private const val MaxEntries = 4096
private const val MaxDirectories = 128
private val skippedDirectories = setOf("node_modules", "dist", "build", "target")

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
): kotlinx.serialization.json.JsonObject {
    val rows = children(resolve(relative), MaxEntries + 1)
    val directories =
        rows.take(MaxEntries).filter {
            it.directory && validFileName(it.name) && !it.name.startsWith('.')
        }
    return directoryListing(
        path,
        directories.map { it.name to "$path/" + it.name },
        rows.size > MaxEntries,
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

internal fun DocumentTree.search(
    relative: List<String>,
    query: String,
    limit: Int,
    check: () -> Unit,
): kotlinx.serialization.json.JsonObject {
    val pending = ArrayDeque<Pair<String, PhoneDocument>>()
    pending.add("" to resolve(relative))
    val needle = query.trim().lowercase()
    val hits = mutableListOf<Hit>()
    var budget = MaxEntries
    var folders = MaxDirectories
    var truncated = false
    while (pending.isNotEmpty()) {
        check()
        if (folders-- == 0 || budget == 0) {
            truncated = true
            break
        }
        val (prefix, parent) = pending.removeFirst()
        val rows = children(parent, budget + 1)
        if (rows.size > budget) truncated = true
        for (row in rows.take(budget)) {
            budget--
            if (
                !validFileName(row.name) ||
                    row.name.startsWith('.') ||
                    row.directory && row.name in skippedDirectories
            )
                continue
            val path = prefix + row.name
            if (row.directory) {
                if (relative.size + path.count { it == '/' } < 30) pending.add("$path/" to row)
                else truncated = true
            }
            score(path, needle)?.let { hits.add(Hit(path, row.directory, it)) }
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
