package ai.okou.android.remotedevices

import java.io.IOException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

// The opaque mount is the first path component, even when searching from home.
internal const val MaxPhonePathDepth = 32
private const val MaxEntries = 4096
private const val MaxDirectories = 128
private const val MaxRuleBytes = 64 * 1024

// Still resolve the parent and probe for truncation at the last addressable level.
private fun childLimit(depth: Int, budget: Int) = if (depth < MaxPhonePathDepth) budget else 0

internal fun directoryListing(
    path: String,
    children: List<Pair<String, String>>,
    truncated: Boolean,
) = buildJsonObject {
    put("path", path)
    put("homePath", "/")
    putJsonArray("directories") {
        for ((name, child) in children) {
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

// Directory handles stay local to one transfer. Only names, child handles and
// bounded rule text cross the bridge. Rust decides which children to visit.
internal class PhoneFileSearch(
    val revision: Long,
    roots: List<PhoneFolder>,
    private val parts: List<String>,
    treeFor: (PhoneFolder) -> DocumentTree,
    private val read: (DocumentTree, PhoneDocument, Int) -> ByteArray,
) {
    private class Directory(
        val tree: DocumentTree,
        val document: PhoneDocument?,
        val depth: Int,
        val length: Int,
    )

    private val home = parts.isEmpty()
    private val mounts = roots.take(MaxEntries)
    private var remaining = MaxEntries - if (home) mounts.size else 0
    private var directories = MaxDirectories
    private var ruleBytes = MaxRuleBytes
    private val handles =
        mounts.mapTo(mutableListOf()) {
            Directory(treeFor(it), null, maxOf(1, parts.size), if (home) it.mount.length else 0)
        }

    val scope = buildJsonObject {
        put("revision", revision)
        put("truncated", mounts.size < roots.size)
        if (home)
            putJsonArray("mounts") {
                for (folder in mounts) add(
                    buildJsonObject {
                        put("mount", folder.mount)
                        put("name", folder.name)
                    },
                )
            }
    }

    fun directory(id: Int): JsonObject? {
        if (remaining == 0 || directories-- == 0) return null
        val dir = handles[id]
        var truncated = false
        val rules = mutableListOf<JsonObject>()
        fun rule(file: PhoneDocument?, distance: Int) {
            if (file == null || ruleBytes == 0) {
                truncated = true
                return
            }
            try {
                val data = read(dir.tree, file, ruleBytes + 1)
                if (data.size > ruleBytes) {
                    ruleBytes = 0
                    truncated = true
                    return
                }
                ruleBytes -= data.size
                val text = data.decodeToString(throwOnInvalidSequence = true)
                rules.add(
                    buildJsonObject {
                        put("distance", distance)
                        put("git", file.name == ".gitignore")
                        put("text", text)
                    },
                )
            } catch (_: IOException) {
                // A provider may list an ignore file but refuse its contents.
                truncated = true
            }
        }

        val children =
            try {
                val parent = dir.document ?: dir.tree.resolve(parts.drop(1), ::rule)
                dir.tree.children(parent, childLimit(dir.depth, remaining))
            } catch (error: IOException) {
                // A mount is a child when searching home. Keep other branches if
                // a provider is still loading one of them. Denials always propagate.
                if (!home && dir.document == null) throw error
                PhoneChildren(emptyList(), 0, truncated = true)
            }
        remaining -= children.scanned
        val entries = buildJsonArray {
            for (row in children.entries) {
                if (!validFileName(row.name)) continue
                if (!row.directory && isIgnoreFile(row.name)) rule(row, 0)
                val length = dir.length + (if (dir.length > 0) 1 else 0) + row.name.length
                if (
                    length > MaxWorkspaceFilePathLength ||
                        row.directory &&
                            (dir.depth + 1 >= MaxPhonePathDepth ||
                                length + 2 > MaxWorkspaceFilePathLength)
                ) {
                    truncated = true
                    continue
                }
                add(
                    buildJsonObject {
                        put("name", row.name)
                        if (row.directory) {
                            put("directory", handles.size)
                            handles.add(Directory(dir.tree, row, dir.depth + 1, length))
                        }
                    },
                )
            }
        }
        return buildJsonObject {
            put("entries", entries)
            putJsonArray("rules") { rules.forEach { add(it) } }
            put("truncated", truncated || children.truncated)
        }
    }
}
