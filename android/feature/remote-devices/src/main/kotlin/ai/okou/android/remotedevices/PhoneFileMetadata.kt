package ai.okou.android.remotedevices

import android.database.Cursor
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
    val fileReadOnly = document?.directory == false && !document.supportsWrite
    put("readOnly", readOnly || fileReadOnly)
}

internal fun fileListing(
    entries: List<JsonObject>,
    incomplete: Boolean,
    more: Boolean = false,
    stamp: String? = null,
    directory: String? = null,
    discard: Boolean = false,
) = buildJsonObject {
    put("entries", JsonArray(entries))
    put("incomplete", incomplete)
    if (more) put("more", true)
    if (stamp != null) put("stamp", stamp)
    if (directory != null) put("directory", directory)
    if (discard) put("discard", true)
}

// A provider cursor belongs to one cancellable transfer, never to a wire cursor.
internal class PhoneEntryBatches(private val cursor: Cursor?, val next: () -> JsonObject) :
    AutoCloseable {
    override fun close() {
        cursor?.close()
    }
}
