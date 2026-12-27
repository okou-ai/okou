package ai.okou.android.remotedevices

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Only wire paths and public document columns leave the provider. The mount ID
// is the address even when two selected folders have the same display name.
internal fun fileMetadata(
    path: String,
    readOnly: Boolean,
    document: PhoneDocument? = null,
    name: String = document?.name ?: path.substringAfterLast('/'),
) = buildJsonObject {
    put("path", path)
    put("name", name)
    put("kind", if (document?.directory == false) "file" else "directory")
    put("size", document?.size)
    put("modifiedAt", document?.modifiedAt)
    put("readOnly", readOnly)
}

internal fun fileListing(entries: List<JsonObject>, incomplete: Boolean) = buildJsonObject {
    put("entries", JsonArray(entries))
    put("incomplete", incomplete)
}

internal fun DocumentTree.listEntries(
    path: String,
    relative: List<String>,
    limit: Int,
    readOnly: Boolean,
): JsonObject =
    try {
        val budget = if (relative.size + 1 < MaxPhonePathDepth) limit else 0
        val children = entries(resolve(relative), budget)
        fileListing(
            children.entries.map { fileMetadata("$path/${it.name}", readOnly, it) },
            children.truncated,
        )
    } catch (_: IncompleteDirectory) {
        fileListing(emptyList(), true)
    }
