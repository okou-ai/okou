package ai.okou.android.chat

import androidx.compose.ui.text.AnnotatedString
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

@Serializable data class ComposerFeedbackRange(val start: Int, val end: Int)

@Serializable
enum class ComposerFeedbackMailStatus {
    @SerialName("draft") DRAFT,
    @SerialName("sent") SENT,
}

@Serializable
sealed interface ComposerFeedbackSource {
    @Serializable
    @SerialName("mail")
    data class Mail(
        val id: String,
        val status: ComposerFeedbackMailStatus,
        val sentId: String? = null,
    ) : ComposerFeedbackSource

    @Serializable
    @SerialName("artifact")
    data class Artifact(
        val fileId: String,
        val filenameSnapshot: String,
        val artifactId: String? = null,
    ) : ComposerFeedbackSource
}

@Serializable
data class ComposerFeedbackBlock(
    val id: String,
    val quote: String,
    val noteText: String = "",
    val noteMentions: List<ComposerInlineMention> = emptyList(),
    val eventId: String? = null,
    val range: ComposerFeedbackRange? = null,
    val source: ComposerFeedbackSource? = null,
)

@Serializable
data class ComposerTextGap(
    val id: String,
    val text: String = "",
    val mentions: List<ComposerInlineMention> = emptyList(),
)

internal val ComposerTextGap.inlineContent: ComposerInlineContent
    get() = ComposerInlineContent(text, mentions)

internal val ComposerFeedbackBlock.note: ComposerInlineContent
    get() = ComposerInlineContent(noteText, noteMentions)

internal data class ComposerFeedbackSelection(
    val quote: String,
    val eventId: String? = null,
    val range: ComposerFeedbackRange? = null,
    val source: ComposerFeedbackSource? = null,
)

internal data class ComposerBlockFocusRequest(
    val targetKey: String,
    val blockId: String?,
    val token: Long,
)

internal data class ComposerEditorBlock(
    val id: String,
    val isFeedback: Boolean,
    val quote: String? = null,
    val source: ComposerFeedbackSource? = null,
    val text: String = "",
    val mentions: List<ComposerInlineMention> = emptyList(),
) {
    val hasContent: Boolean
        get() = text.isNotEmpty() || mentions.isNotEmpty()
}

internal fun newComposerBlockId(): String = UUID.randomUUID().toString()

internal fun String.trimWebWhitespace(): String {
    var start = 0
    var end = length
    while (start < end && this[start].isWebWhitespace()) start++
    while (end > start && this[end - 1].isWebWhitespace()) end--
    return if (start == 0 && end == length) this else substring(start, end)
}

internal fun String.trimStartWebWhitespace(): String {
    var start = 0
    while (start < length && this[start].isWebWhitespace()) start++
    return if (start == 0) this else substring(start)
}

internal fun String.trimEndWebWhitespace(): String {
    var end = length
    while (end > 0 && this[end - 1].isWebWhitespace()) end--
    return if (end == length) this else substring(0, end)
}

internal fun selectionRawText(texts: List<AnnotatedString>): String =
    texts.joinToString("\n") { it.text }.replace("\u2060", "")

internal fun normalizeSelectionQuote(
    selectedTexts: List<AnnotatedString>,
    selectableTexts: List<AnnotatedString>,
    eventId: String? = null,
    source: ComposerFeedbackSource? = null,
): ComposerFeedbackSelection? {
    val rawSelected = selectionRawText(selectedTexts)
    val quote = rawSelected.trimWebWhitespace()
    if (quote.isEmpty()) return null
    val normalizedEventId = eventId?.takeIf { it.isNotBlank() }
    val resolvedRange =
        if (normalizedEventId != null && source == null) {
            val visibleText = selectionRawText(selectableTexts)
            val first = visibleText.indexOf(quote)
            val last = if (first >= 0) visibleText.lastIndexOf(quote) else -1
            if (first >= 0 && first == last) {
                ComposerFeedbackRange(first, first + quote.length)
            } else null
        } else null
    // Backend schema requires eventId and range to be paired; omit both when range is ambiguous.
    return ComposerFeedbackSelection(
        quote = quote,
        eventId = normalizedEventId.takeIf { resolvedRange != null },
        range = resolvedRange,
        source = source,
    )
}

private val feedbackPartAllowedKeys = setOf("type", "quote", "note", "eventId", "range", "source")
private val feedbackRangeKeys = setOf("start", "end")
private val mailSourceKeys = setOf("type", "id", "status", "sentId")
private val artifactSourceKeys = setOf("type", "fileId", "filenameSnapshot", "artifactId")

internal fun parseFeedbackPart(part: JsonObject): ComposerFeedbackBlock? {
    if (part.stringField("type") != "feedback") return null
    if (!part.keys.all { it in feedbackPartAllowedKeys }) return null
    val quote = part.stringField("quote")?.takeIf { it.isNotEmpty() } ?: return null
    val noteArray = part["note"] as? JsonArray ?: return null
    val mentions = mutableListOf<ComposerInlineMention>()
    val noteText = buildString {
        for (item in noteArray) {
            val obj = item as? JsonObject ?: return null
            if (!appendDraftInline(obj, mentions)) return null
        }
    }
    val hasEventId = "eventId" in part
    val hasRange = "range" in part
    if (hasEventId != hasRange) return null
    var eventId: String? = null
    var range: ComposerFeedbackRange? = null
    if (hasEventId) {
        eventId = part.stringField("eventId")?.takeIf { it.isNotEmpty() } ?: return null
        val rangeObj = part["range"] as? JsonObject ?: return null
        if (rangeObj.keys != feedbackRangeKeys) return null
        val start =
            (rangeObj["start"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return null
        val end =
            (rangeObj["end"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return null
        if (start < 0 || end <= start) return null
        range = ComposerFeedbackRange(start, end)
    }
    val source =
        if ("source" in part) {
            val sourceObj = part["source"] as? JsonObject ?: return null
            parseFeedbackSource(sourceObj) ?: return null
        } else null
    return ComposerFeedbackBlock(
        id = newComposerBlockId(),
        quote = quote,
        noteText = noteText,
        noteMentions = mentions,
        eventId = eventId,
        range = range,
        source = source,
    )
}

private fun parseFeedbackSource(obj: JsonObject): ComposerFeedbackSource? =
    when (obj.stringField("type")) {
        "mail" -> {
            if (!obj.keys.all { it in mailSourceKeys }) return null
            val id = obj.stringField("id")?.takeIf { it.isNotEmpty() } ?: return null
            val status =
                when (obj.stringField("status")) {
                    "draft" -> ComposerFeedbackMailStatus.DRAFT
                    "sent" -> ComposerFeedbackMailStatus.SENT
                    else -> return null
                }
            val sentId =
                if ("sentId" in obj) {
                    obj.stringField("sentId")?.takeIf { it.isNotEmpty() } ?: return null
                } else null
            ComposerFeedbackSource.Mail(id = id, status = status, sentId = sentId)
        }
        "artifact" -> {
            if (!obj.keys.all { it in artifactSourceKeys }) return null
            val fileId = obj.stringField("fileId")?.takeIf { it.isNotEmpty() } ?: return null
            val filename =
                obj.stringField("filenameSnapshot")?.takeIf { it.isNotEmpty() } ?: return null
            val artifactId =
                if ("artifactId" in obj) {
                    obj.stringField("artifactId")?.takeIf { it.isNotEmpty() } ?: return null
                } else null
            ComposerFeedbackSource.Artifact(
                fileId = fileId,
                filenameSnapshot = filename,
                artifactId = artifactId,
            )
        }
        else -> null
    }

internal fun ComposerFeedbackSource.toJsonObject(): JsonObject = buildJsonObject {
    when (val source = this@toJsonObject) {
        is ComposerFeedbackSource.Mail -> {
            put("type", "mail")
            put("id", source.id)
            put(
                "status",
                when (source.status) {
                    ComposerFeedbackMailStatus.DRAFT -> "draft"
                    ComposerFeedbackMailStatus.SENT -> "sent"
                },
            )
            source.sentId?.takeIf { it.isNotEmpty() }?.let { put("sentId", it) }
        }
        is ComposerFeedbackSource.Artifact -> {
            put("type", "artifact")
            put("fileId", source.fileId)
            put("filenameSnapshot", source.filenameSnapshot)
            source.artifactId?.takeIf { it.isNotEmpty() }?.let { put("artifactId", it) }
        }
    }
}

internal fun ComposerFeedbackBlock.toDraftPart(trimForSend: Boolean): JsonObject = buildJsonObject {
    put("type", "feedback")
    put("quote", quote)
    put("note", JsonArray(note.parts(trimEdges = trimForSend)))
    if (!eventId.isNullOrEmpty() && range != null && range.start >= 0 && range.end > range.start) {
        put("eventId", eventId)
        put(
            "range",
            buildJsonObject {
                put("start", range.start)
                put("end", range.end)
            },
        )
    }
    source?.let { put("source", it.toJsonObject()) }
}

internal val EditableComposerDraft.hasFeedback: Boolean
    get() = feedbackBlocks.isNotEmpty()

internal fun EditableComposerDraft.normalizedTextGaps(): List<ComposerTextGap> {
    if (feedbackBlocks.isEmpty()) return emptyList()
    val required = feedbackBlocks.size + 1
    if (textGaps.size == required) return textGaps
    return List(required) { index ->
        textGaps.getOrNull(index)
            ?: if (index == 0) ComposerTextGap(newComposerBlockId(), text, mentions)
            else ComposerTextGap(newComposerBlockId())
    }
}

internal fun EditableComposerDraft.editorBlocks(): List<ComposerEditorBlock> {
    if (feedbackBlocks.isEmpty()) return emptyList()
    val gaps = normalizedTextGaps()
    return buildList(feedbackBlocks.size * 2 + 1) {
        for (index in feedbackBlocks.indices) {
            val gap = gaps[index]
            add(
                ComposerEditorBlock(
                    id = gap.id,
                    isFeedback = false,
                    text = gap.text,
                    mentions = gap.mentions,
                ),
            )
            val block = feedbackBlocks[index]
            add(
                ComposerEditorBlock(
                    id = block.id,
                    isFeedback = true,
                    quote = block.quote,
                    source = block.source,
                    text = block.noteText,
                    mentions = block.noteMentions,
                ),
            )
        }
        val trailing = gaps[feedbackBlocks.size]
        add(
            ComposerEditorBlock(
                id = trailing.id,
                isFeedback = false,
                text = trailing.text,
                mentions = trailing.mentions,
            ),
        )
    }
}

internal fun EditableComposerDraft.blockContent(
    blockId: String,
): ComposerInlineContent? =
    feedbackBlocks.firstOrNull { it.id == blockId }?.note
        ?: normalizedTextGaps().firstOrNull { it.id == blockId }?.inlineContent

internal fun EditableComposerDraft.withAppendedFeedback(
    selection: ComposerFeedbackSelection,
    blockId: String = newComposerBlockId(),
): Pair<EditableComposerDraft, String> {
    val block =
        ComposerFeedbackBlock(
            id = blockId,
            quote = selection.quote,
            eventId = selection.eventId,
            range = selection.range,
            source = selection.source,
        )
    val updated =
        if (feedbackBlocks.isEmpty()) {
            copy(
                text = "",
                mentions = emptyList(),
                structuredParts = null,
                feedbackBlocks = listOf(block),
                textGaps =
                    listOf(
                        ComposerTextGap(
                            id = newComposerBlockId(),
                            text = text,
                            mentions = normalizeMentions(text, mentions),
                        ),
                        ComposerTextGap(id = newComposerBlockId()),
                    ),
                dirty = true,
                revision = revision + 1,
            )
        } else {
            val gaps = normalizedTextGaps()
            copy(
                feedbackBlocks = feedbackBlocks + block,
                textGaps = gaps + ComposerTextGap(id = newComposerBlockId()),
                dirty = true,
                revision = revision + 1,
            )
        }
    return updated to block.id
}

internal fun EditableComposerDraft.withEditedBlock(
    blockId: String,
    text: String,
    mentions: List<ComposerInlineMention>,
): EditableComposerDraft? {
    if (feedbackBlocks.isEmpty()) return null
    val edited = ComposerInlineContent(text, normalizeMentions(text, mentions))
    val feedbackIndex = feedbackBlocks.indexOfFirst { it.id == blockId }
    if (feedbackIndex >= 0) {
        val current = feedbackBlocks[feedbackIndex]
        if (current.note == edited) return null
        val updatedBlocks = feedbackBlocks.toMutableList()
        updatedBlocks[feedbackIndex] =
            current.copy(noteText = edited.text, noteMentions = edited.mentions)
        return copy(
            feedbackBlocks = updatedBlocks,
            textGaps = normalizedTextGaps(),
            dirty = true,
            revision = revision + 1,
        )
    }
    val gaps = normalizedTextGaps()
    val gapIndex = gaps.indexOfFirst { it.id == blockId }
    if (gapIndex < 0) return null
    val current = gaps[gapIndex]
    if (current.inlineContent == edited) return null
    val updatedGaps = gaps.toMutableList()
    updatedGaps[gapIndex] = current.copy(text = edited.text, mentions = edited.mentions)
    return copy(
        textGaps = updatedGaps,
        dirty = true,
        revision = revision + 1,
    )
}

internal fun EditableComposerDraft.withRemovedFeedback(
    blockId: String,
    focusedBlockId: String?,
): Pair<EditableComposerDraft, String?>? {
    val index = feedbackBlocks.indexOfFirst { it.id == blockId }
    if (index < 0) return null
    val gaps = normalizedTextGaps()
    val before = gaps[index]
    val after = gaps[index + 1]
    val merged = before.join(after, "\n")
    val remainingBlocks = feedbackBlocks.toMutableList().apply { removeAt(index) }
    if (remainingBlocks.isEmpty()) {
        val plain =
            copy(
                text = merged.text,
                mentions = merged.mentions,
                feedbackBlocks = emptyList(),
                textGaps = emptyList(),
                dirty = true,
                revision = revision + 1,
            )
        return plain to null
    }
    val updatedGaps =
        gaps.toMutableList().apply {
            this[index] = merged
            removeAt(index + 1)
        }
    val nextFocus =
        when (focusedBlockId) {
            blockId,
            before.id,
            after.id,
            null ->
                if (merged.text.isNotEmpty() || merged.mentions.isNotEmpty()) merged.id
                else remainingBlocks.getOrNull(index)?.id ?: remainingBlocks[index - 1].id
            else -> focusedBlockId
        }
    val updated =
        copy(
            feedbackBlocks = remainingBlocks,
            textGaps = updatedGaps,
            dirty = true,
            revision = revision + 1,
        )
    return updated to nextFocus
}

private fun ComposerTextGap.join(other: ComposerTextGap, separator: String): ComposerTextGap {
    val joined = inlineContent.append(other.inlineContent, separator)
    return copy(text = joined.text, mentions = joined.mentions)
}

internal fun EditableComposerDraft.withAppendedShareText(
    sharedText: String,
    mergedAttachments: List<DraftChatAttachment>,
): EditableComposerDraft {
    if (!hasFeedback) {
        val mergedText =
            when {
                sharedText.isEmpty() -> text
                !inlineContent.hasContent -> sharedText
                else -> "$text\n\n$sharedText"
            }
        return copy(
            text = mergedText,
            dirty = true,
            revision = revision + 1,
            attachments = mergedAttachments,
            structuredParts = structuredParts?.replaceDraftText(mergedText),
        )
    }
    val gaps = normalizedTextGaps().toMutableList()
    if (sharedText.isNotEmpty()) {
        val last = gaps.last()
        val merged =
            if (!last.inlineContent.hasContent) sharedText else "${last.text}\n\n$sharedText"
        gaps[gaps.lastIndex] = last.copy(text = merged)
    }
    return copy(
        dirty = true,
        revision = revision + 1,
        attachments = mergedAttachments,
        textGaps = gaps,
    )
}

internal fun EditableComposerDraft.cleared(): EditableComposerDraft =
    copy(
        text = "",
        attachments = emptyList(),
        structuredParts = null,
        mentions = emptyList(),
        feedbackBlocks = emptyList(),
        textGaps = emptyList(),
        dirty = true,
        revision = revision + 1,
    )

internal fun EditableComposerDraft.sameContentAs(remote: EditableDraftContent): Boolean {
    if (
        inlineContent != remote.inlineContent ||
            attachments.map { it.reference } != remote.attachments ||
            structuredParts != remote.structuredParts
    )
        return false
    if (feedbackBlocks.size != remote.feedbackBlocks.size) return false
    for (index in feedbackBlocks.indices) {
        val localBlock = feedbackBlocks[index]
        val remoteBlock = remote.feedbackBlocks[index]
        if (
            localBlock.quote != remoteBlock.quote ||
                localBlock.note != remoteBlock.note ||
                localBlock.eventId != remoteBlock.eventId ||
                localBlock.range != remoteBlock.range ||
                localBlock.source != remoteBlock.source
        )
            return false
    }
    val localGaps = normalizedTextGaps()
    val remoteGaps =
        if (remote.feedbackBlocks.isEmpty()) emptyList()
        else if (remote.textGaps.size == remote.feedbackBlocks.size + 1) remote.textGaps
        else emptyList()
    if (localGaps.size != remoteGaps.size) return false
    for (index in localGaps.indices) {
        if (localGaps[index].inlineContent != remoteGaps[index].inlineContent) return false
    }
    return true
}

internal fun EditableComposerDraft.sendPromptText(
    voicePrompt: String,
    attachmentOnlyPrompt: String,
    hasVoice: Boolean,
): String {
    if (!hasFeedback) {
        return if (inlineContent.hasContent) composerPromptText(text, mentions)
        else if (hasVoice) voicePrompt else attachmentOnlyPrompt
    }
    val gaps = normalizedTextGaps()
    val segments = buildList {
        fun addInline(content: ComposerInlineContent) {
            if (content.hasContent)
                add(composerPromptText(content.text, content.mentions).trimWebWhitespace())
        }
        for ((index, gap) in gaps.withIndex()) {
            addInline(gap.inlineContent)
            feedbackBlocks.getOrNull(index)?.let {
                add(it.quote)
                addInline(it.note)
            }
        }
    }
    return segments
        .filter { it.isNotEmpty() }
        .joinToString("\n")
        .ifEmpty {
            feedbackBlocks.first().quote
        }
}

internal fun EditableComposerDraft.mergeRejectedWith(
    currentDraft: EditableComposerDraft,
): EditableComposerDraft {
    if (!currentDraft.hasContent) return this
    if (!hasFeedback && !currentDraft.hasFeedback) {
        val separator = if (text.isNotEmpty() && currentDraft.text.isNotEmpty()) "\n\n" else ""
        val joined = inlineContent.append(currentDraft.inlineContent, separator)
        return copy(
            text = joined.text,
            attachments = (attachments + currentDraft.attachments).distinctBy { it.key },
            structuredParts =
                if (structuredParts == null && currentDraft.structuredParts == null) null
                else
                    buildList {
                        addAll(
                            structuredParts
                                ?: listOfNotNull(
                                    text.takeIf { it.isNotEmpty() }?.let(::textDraftPart),
                                ),
                        )
                        if (separator.isNotEmpty()) add(textDraftPart(separator))
                        addAll(
                            currentDraft.structuredParts
                                ?: listOfNotNull(
                                    currentDraft.text
                                        .takeIf { it.isNotEmpty() }
                                        ?.let(::textDraftPart),
                                ),
                        )
                    },
            mentions = joined.mentions,
        )
    }
    val leftGaps =
        if (hasFeedback) normalizedTextGaps()
        else listOf(ComposerTextGap(newComposerBlockId(), text, mentions))
    val rightGaps =
        if (currentDraft.hasFeedback) currentDraft.normalizedTextGaps()
        else listOf(ComposerTextGap(newComposerBlockId(), currentDraft.text, currentDraft.mentions))
    val joinedBoundary =
        if (leftGaps.last().text.isEmpty()) rightGaps.first()
        else leftGaps.last().join(rightGaps.first(), "\n\n")
    return copy(
        text = "",
        mentions = emptyList(),
        structuredParts = null,
        attachments = (attachments + currentDraft.attachments).distinctBy { it.key },
        feedbackBlocks = feedbackBlocks + currentDraft.feedbackBlocks,
        textGaps = leftGaps.dropLast(1) + joinedBoundary + rightGaps.drop(1),
    )
}

internal fun List<JsonObject>.startsWithInlineBodyText(): Boolean {
    val firstBody =
        firstOrNull {
            val type = it.stringField("type")
            type == "text" || type == "feedback" || it.mentionTarget() != null
        } ?: return false
    return firstBody.stringField("type") == "text" || firstBody.mentionTarget() != null
}
