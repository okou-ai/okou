package ai.okou.android.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

// These parts always have a native binding. Invalid ones must never become hidden context.
private val resourceTypes = setOf("artifact", "workspace_file", "workspace_skill", "template")

/** Prefer native editors. Only handoffs with hidden parts need a separate layout. */
internal fun handoffDraftContent(
    parts: List<JsonObject>,
    files: List<ChatAttachmentReference>,
): EditableDraftContent? {
    val ordinaryFiles = files.filterNot { it.voice }
    hydrateEditableDraftParts(parts, ordinaryFiles)?.let {
        return it
    }
    if (
        parts.isEmpty() ||
            ordinaryFiles.map { it.id }.toSet() !=
                parts
                    .mapNotNull {
                        it.stringField("fileId").takeIf { _ -> it.stringField("type") == "file" }
                    }
                    .toSet()
    )
        return null
    // A handoff can keep references that the plain editor cannot represent. Ensure they can
    // still be sent through the canonical serializer before installing the draft.
    try {
        wireMessage(parts)
    } catch (_: IllegalArgumentException) {
        return null
    }
    val mentions = mutableListOf<ComposerInlineMention>()
    var cursor = 0
    val clips = mutableListOf<ChatAttachmentReference>()
    val layout = parts.mapNotNull { part ->
        when (part.stringField("type")) {
            "voice" -> {
                val ids = part.voiceClipIds() ?: return null
                if (clips.size + ids.size > MaxVoiceClips) return null
                clips.addAll(ids.map(::voiceReference))
                return@mapNotNull null
            }
            "text" -> {
                cursor += checkNotNull(part.stringField("text")).length
                return@mapNotNull part
            }
            "feedback" -> {
                // Keep opaque note parts intact, including references the editor cannot represent.
                val note = part["note"] as? JsonArray ?: return null
                val retained = note.filterNot {
                    val item = it as? JsonObject ?: return null
                    item.stringField("type") in resourceTypes &&
                        (item.mentionTarget() ?: return null).retired
                }
                return@mapNotNull JsonObject(part + ("note" to JsonArray(retained)))
            }
        }
        val target = part.mentionTarget()
        if (target == null) {
            if (part.stringField("type") in resourceTypes) return null
            return@mapNotNull part
        }
        if (target.retired) return@mapNotNull null
        val label = target.displayToken()
        mentions.add(ComposerInlineMention(cursor, cursor + label.length, target))
        cursor += label.length
        textDraftPart(label)
    }
    return EditableDraftContent(layout.draftText(), ordinaryFiles + clips, layout, mentions)
}

internal fun List<JsonObject>.draftText(): String = buildString {
    for (part in this@draftText) if (part.stringField("type") == "text")
        append(checkNotNull(part.stringField("text")))
}

internal fun List<JsonObject>.replaceDraftText(edited: String) =
    replaceDraftRange(ComposerTextChange(0, draftText(), edited))

// Compose can report the entire field as replaced. Keep unchanged text on its side of
// hidden parts, but compare only inside the edit so matching labels outside cannot move.
internal fun List<JsonObject>.replaceDraftRange(change: ComposerTextChange): List<JsonObject> {
    val (from, original, edited) = change
    if (original == edited) return this
    val prefix = original.commonPrefixWith(edited).length
    val suffix = original.drop(prefix).commonSuffixWith(edited.drop(prefix)).length
    val start = from + prefix
    val end = from + original.length - suffix
    val insertion = edited.substring(prefix, edited.length - suffix)
    val extendsSelection = prefix > 0 && prefix == original.length
    val lastText = indexOfLast { it.stringField("type") == "text" }
    var inserted = false
    var offset = 0
    return buildList {
        for ((index, part) in this@replaceDraftRange.withIndex()) {
            if (part.stringField("type") != "text") {
                add(part)
                continue
            }
            val previous = checkNotNull(part.stringField("text"))
            val runStart = offset
            offset += previous.length
            val insertHere =
                !inserted &&
                    (start < offset || extendsSelection && start == offset || index == lastText)
            val before = previous.take((start - runStart).coerceIn(0, previous.length))
            val after = previous.drop((end - runStart).coerceIn(0, previous.length))
            val updated = if (insertHere) before + insertion + after else before + after
            if (insertHere) inserted = true
            if (updated.isNotEmpty()) add(if (updated == previous) part else textDraftPart(updated))
        }
        if (!inserted && insertion.isNotEmpty()) add(0, textDraftPart(insertion))
    }
}

internal fun List<JsonObject>.withDraftFiles(
    files: List<ChatAttachmentReference>,
): List<JsonObject> {
    val remaining = files.filterNot { it.voice }.associateBy { it.id }.toMutableMap()
    return buildList {
        for (part in this@withDraftFiles) {
            if (
                part.stringField("type") != "file" ||
                    remaining.remove(part.stringField("fileId")) != null
            )
                add(part)
        }
        remaining.values.forEach { add(it.draftPart()) }
    }
}

internal fun ComposerInlineContent.joinHandoff(
    other: ComposerInlineContent,
    gap: String,
): List<JsonObject>? {
    if (structuredParts == null && other.structuredParts == null) return null
    fun ComposerInlineContent.runs() =
        structuredParts ?: listOfNotNull(text.takeIf { it.isNotEmpty() }?.let(::textDraftPart))
    return buildList {
        addAll(runs())
        if (gap.isNotEmpty()) add(textDraftPart(gap))
        addAll(other.runs())
    }
}

// A reference can span multiple visible runs separated by hidden context.
internal fun MutableList<JsonObject>.addHandoffParts(
    layout: List<JsonObject>,
    text: String,
    writeUntil: (Int) -> Unit,
) {
    var end = 0
    for (part in layout.replaceDraftText(text)) {
        if (part.stringField("type") == "text") {
            end += checkNotNull(part.stringField("text")).length
            writeUntil(end)
        } else add(part)
    }
}
