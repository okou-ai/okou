package ai.okou.android.chat

import ai.okou.android.api.generated.ComposerDraft
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Join the saved draft and independent input in wire order, optionally adding a new preset. */
internal fun EditableComposerDraft.combineHandoff(
    suggestion: ComposerDraft?,
    originalParts: List<JsonObject>?,
    separateEdits: EditableComposerDraft?,
): EditableComposerDraft? {
    val suggested =
        if (suggestion == null) emptyList()
        else
            suggestion.structuredContent()?.attachments?.map { it.restoredAttachment() }
                ?: return null
    // Only the same row restored locally and remotely shares a key. Retain repeated uploads.
    val (clips, files) =
        (suggested + attachments + separateEdits?.attachments.orEmpty())
            .distinctBy { it.key }
            .partition { it.voice }
    if (clips.size > MaxVoiceClips) return null
    val references = files.mapNotNull { it.reference }
    val destination = originalParts ?: handoffParts()
    val existing = buildList {
        addAll(destination)
        if (separateEdits != null) {
            val extra = separateEdits.handoffParts()
            val trailing = if (hasFeedback) normalizedTextGaps().last().text else text
            if (trailing.isNotEmpty() && extra.startsWithInlineBodyText())
                add(textDraftPart("\n\n"))
            addSuggestionParts(extra, destination)
        }
    }
    val parts = buildList {
        if (suggestion != null) {
            addSuggestionParts(checkNotNull(suggestion.messageParts()), existing)
            if (existing.startsWithInlineBodyText()) add(textDraftPart("\n\n"))
        }
        addAll(existing)
    }
        .filterNot { it.stringField("type") == "voice" }
        .withDraftFiles(references)
    val content = handoffDraftContent(parts, references) ?: return null
    return copy(
        text = content.text,
        dirty = true,
        revision = if (suggestion == null) revision else revision + 1,
        attachments = files + clips,
        structuredParts = content.structuredParts,
        mentions = content.mentions,
        feedbackBlocks = content.feedbackBlocks,
        textGaps = content.textGaps,
    )
}

// A message can carry one source. Keep the destination draft's source.
private fun MutableList<JsonObject>.addSuggestionParts(
    parts: List<JsonObject>,
    destination: List<JsonObject>,
) {
    val keepSource = destination.any(JsonObject::isMessageSource)
    for (part in parts) {
        if (keepSource && part.isMessageSource()) {
            add(
                buildJsonObject {
                    put("type", "additional_info")
                    put("text", "Suggested action source context: $part")
                },
            )
        } else add(part)
    }
}

private fun EditableComposerDraft.handoffParts() =
    if (structuredParts != null || mentions.isNotEmpty() || hasFeedback) messageParts()
    else listOfNotNull(text.takeIf { it.isNotEmpty() }?.let(::textDraftPart))

// The wire model checks field types but omits length, ID and URL constraints.
private fun JsonObject.validHandoffSource(): Boolean =
    when (val type = stringField("type")) {
        "chat_thread",
        "chat_fork" ->
            isStrictUuid(stringField("threadId")) &&
                isStrictUuid(stringField("runId")) &&
                !stringField("titleSnapshot").isNullOrEmpty() &&
                (type != "chat_fork" || isStrictUuid(stringField("eventId")))
        "automation" ->
            !stringField("workflowName").isNullOrEmpty() &&
                ("workflowId" !in this || isStrictUuid(stringField("workflowId"))) &&
                ("automationBrief" !in this || stringField("automationBrief") != null)
        "source" ->
            if (stringField("kind") == "mcp") {
                val id = stringField("clientId").orEmpty()
                id.length <= 2048 &&
                    !id.isBlankWebDraft() &&
                    ("clientName" !in this ||
                        stringField("clientName").orEmpty().trimWebWhitespace().length in 1..120)
            } else hasValidDraftUrl("href")
        else -> false
    }

/** Prefer native editors. Only handoffs with hidden parts need a separate layout. */
internal fun handoffDraftContent(
    parts: List<JsonObject>,
    files: List<ChatAttachmentReference>,
): EditableDraftContent? {
    val ordinaryFiles = files.filterNot { it.voice }
    hydrateEditableDraftParts(parts, ordinaryFiles)?.let {
        return it
    }
    // A read must never add, drop or rename an upload to make a handoff editable.
    if (parts.isEmpty() || parts.withDraftFiles(ordinaryFiles) != parts) return null
    // Check the wire shape of hidden context before installing the draft.
    try {
        wireMessage(parts)
    } catch (_: IllegalArgumentException) {
        return null
    }
    val mentions = mutableListOf<ComposerInlineMention>()
    val text = StringBuilder()
    val clips = mutableListOf<ChatAttachmentReference>()
    var hasSource = false
    val layout = parts.mapNotNull { part ->
        if (part.isMessageSource()) {
            if (hasSource || !part.validHandoffSource()) return null
            hasSource = true
            return@mapNotNull part
        }
        when (part.stringField("type")) {
            "voice" -> {
                val ids = part.voiceClipIds() ?: return null
                if (clips.size + ids.size > MaxVoiceClips) return null
                clips.addAll(ids.map(::voiceReference))
                return@mapNotNull null
            }
            "feedback" -> {
                val block = parseFeedbackPart(part) ?: return null
                return@mapNotNull block.toDraftPart(trimForSend = false)
            }
            "additional_info" -> {
                if (part.stringField("text").isNullOrEmpty()) return null
                return@mapNotNull part
            }
            "file" -> return@mapNotNull part
        }
        // Hidden context must never turn a malformed inline part into an opaque one.
        val start = text.length
        if (!text.appendDraftInline(part, mentions)) return null
        when {
            start == text.length -> null
            part.stringField("type") == "text" -> part
            else -> textDraftPart(text.substring(start))
        }
    }
    return EditableDraftContent(text.toString(), ordinaryFiles + clips, layout, mentions)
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

// Remove the selected occurrence while the editor still knows its row key. Once the
// attachment list is shortened, two identical uploads on either side of a part look alike.
internal fun EditableComposerDraft.withoutFilePart(key: String): EditableComposerDraft {
    val layout = structuredParts ?: return this
    val row = attachments.first { it.key == key }
    val part = row.reference?.takeUnless { it.voice }?.draftPart() ?: return this
    val copies =
        attachments.filterTo(ArrayDeque()) { !it.voice && it.reference?.draftPart() == part }
    return copy(
        structuredParts = layout.filterNot { it == part && copies.removeFirstOrNull()?.key == key },
    )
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
