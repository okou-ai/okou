package ai.okou.android.chat

import ai.okou.android.api.generated.ComposerDraft
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull

fun ComposerDraft.attachmentReferences(): List<ChatAttachmentReference>? {
    val rawAttachments = this["draftAttachments"] ?: return null
    return if (rawAttachments == JsonNull) emptyList()
    else {
        val list = rawAttachments as? JsonArray ?: return null
        list.map {
            val fields = it as? JsonObject ?: return null
            // A save replaces the entire attachment row. Only accept the fields we write.
            if (fields.size != 5) return null
            val id = fields.stringField("id") ?: return null
            val filename = fields.stringField("filename") ?: return null
            val type = fields.stringField("contentType") ?: return null
            // The corresponding file part requires all three fields to be nonempty.
            if (id.isEmpty() || filename.isEmpty() || type.isEmpty()) return null
            val url = fields.stringField("url") ?: return null
            val size =
                (fields["size"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                    ?: return null
            ChatAttachmentReference(id, filename, type, size, url)
        }
    }
}

fun ComposerDraft.messageParts(): List<JsonObject>? {
    val document = this["draftUserMessage"] ?: return null
    if (document == JsonNull) return emptyList()
    val message = document as? JsonObject ?: return null
    if (message.keys != setOf("version", "parts") || message["version"] != JsonPrimitive(1))
        return null
    val parts = message["parts"] as? JsonArray ?: return null
    if (parts.isEmpty()) return null
    return parts.map {
        val part = it as? JsonObject ?: return null
        if (part.stringField("type") == "feedback" && part["note"] is JsonArray) {
            val note =
                (part.getValue("note") as JsonArray).map { item ->
                    (item as? JsonObject)?.restoreComputerMention() ?: return null
                }
            JsonObject(part + ("note" to JsonArray(note)))
        } else part.restoreComputerMention() ?: return null
    }
}

// Only the draft read API projects a computer onto a text span. Draft writes and sends
// both use the original structured message, including mentions inside quoted notes.
private fun JsonObject.restoreComputerMention(): JsonObject? {
    if (stringField("type") != "text" || "remoteDeviceId" !in this) return this
    if (size != (if ("chromeProfiles" in this) 4 else 3)) return null
    val text = stringField("text")?.takeIf { it.startsWith('@') } ?: return null
    return buildJsonObject {
        put("type", JsonPrimitive("remote_device"))
        put("deviceId", this@restoreComputerMention.getValue("remoteDeviceId"))
        put("nameSnapshot", JsonPrimitive(text.drop(1)))
        this@restoreComputerMention["chromeProfiles"]?.let { put("chromeProfiles", it) }
    }
}

fun ChatAttachmentReference.draftPart(): JsonObject = buildJsonObject {
    put("type", JsonPrimitive("file"))
    put("fileId", JsonPrimitive(id))
    put("filenameSnapshot", JsonPrimitive(filename))
    put("contentType", JsonPrimitive(contentType))
}

fun List<JsonObject>.withDraftFiles(files: List<ChatAttachmentReference>): List<JsonObject> {
    val uploads = files.filterNot { it.voice }.map { it.draftPart() }
    val positions =
        uploads.indices.groupBy { uploads[it] }.mapValues { (_, rows) -> ArrayDeque(rows) }
    val matched = BooleanArray(uploads.size)
    return buildList {
        for (part in this@withDraftFiles) {
            if (part.stringField("type") == "file") {
                val row = positions[part]?.removeFirstOrNull() ?: continue
                matched[row] = true
            }
            add(part)
        }
        uploads.forEachIndexed { index, part -> if (!matched[index]) add(part) }
    }
}
