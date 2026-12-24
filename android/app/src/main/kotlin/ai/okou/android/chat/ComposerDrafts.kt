package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull

@Serializable
data class EditableComposerDraft(
    val text: String = "",
    val dirty: Boolean = false,
    // Local edits only. A server read or receipt changes sync, never this counter.
    val revision: Long = 0,
    val attachments: List<DraftChatAttachment> = emptyList(),
    val structuredParts: List<JsonObject>? = null,
    val mentions: List<ComposerInlineMention> = emptyList(),
    val feedbackBlocks: List<ComposerFeedbackBlock> = emptyList(),
    val textGaps: List<ComposerTextGap> = emptyList(),
    val sync: JsonObject? = null,
    val resetAfterSend: Boolean = false,
)

// A user edit (including an explicit deletion) and an accepted send can both be outstanding.
internal val EditableComposerDraft.needsSave: Boolean
    get() = dirty || resetAfterSend

internal val EditableComposerDraft.inlineContent: ComposerInlineContent
    get() = ComposerInlineContent(text, mentions, structuredParts)

// The blank editor is not a deletion. Preserve only a previously accepted reset.
internal fun EditableComposerDraft.cleared() =
    EditableComposerDraft(
        revision = revision,
        sync = sync,
        resetAfterSend = resetAfterSend,
    )

internal fun EditableComposerDraft.editedText(content: ComposerInlineContent) =
    copy(
        text = content.text,
        dirty = true,
        revision = revision + 1,
        structuredParts =
            content.structuredParts ?: structuredParts?.replaceDraftText(content.text),
        mentions = content.mentions,
    )

internal val EditableComposerDraft.hasContent: Boolean
    get() =
        inlineContent.hasContent || attachments.isNotEmpty() || hasFeedback || hasStructuredContent

internal fun EditableComposerDraft.messageParts(
    files: List<ChatAttachmentReference> = attachments.mapNotNull { it.reference },
    trimForSend: Boolean = false,
): List<JsonObject> {
    if (!hasFeedback) return composerMessageParts(text, mentions, files, structuredParts)
    val (clips, uploads) = files.partition { it.voice }
    return buildList {
        if (clips.isNotEmpty()) add(voicePart(clips))
        for ((index, gap) in normalizedTextGaps().withIndex()) {
            addAll(gap.inlineContent.parts(trimEdges = trimForSend))
            feedbackBlocks.getOrNull(index)?.let { add(it.toDraftPart(trimForSend)) }
        }
        uploads.forEach { add(it.draftPart()) }
    }
}

internal fun EditableComposerDraft.sendMessageParts(
    files: List<ChatAttachmentReference> = attachments.mapNotNull { it.reference },
) = messageParts(files, trimForSend = true)

internal val EditableComposerDraft.hasStructuredContent: Boolean
    get() =
        structuredParts.orEmpty().any {
            val type = it.stringField("type")
            type != "text" && type != "file"
        }

internal data class EditableDraftContent(
    val text: String,
    val attachments: List<ChatAttachmentReference>,
    val structuredParts: List<JsonObject>? = null,
    val mentions: List<ComposerInlineMention> = emptyList(),
    val feedbackBlocks: List<ComposerFeedbackBlock> = emptyList(),
    val textGaps: List<ComposerTextGap> = emptyList(),
) {
    val inlineContent: ComposerInlineContent
        get() = ComposerInlineContent(text, mentions, structuredParts)

    val hasContent: Boolean
        get() =
            inlineContent.hasContent ||
                attachments.isNotEmpty() ||
                feedbackBlocks.isNotEmpty() ||
                structuredParts != null
}

enum class ComposerSync {
    Idle,
    Loading,
    Saving,
    Saved,
    Failed,
    NetworkFailed,
    Unsupported,
}

internal enum class ComposerPrefillResult {
    Ready,
    Unavailable,
    NetworkFailed,
}

/** The latest read determines whether sync is enabled. Local edits keep their original base. */
internal fun ComposerDraft.syncForEdit(localBase: EditableComposerDraft?): JsonObject? {
    val remote = this["sync"] as? JsonObject ?: return null
    return localBase?.sync ?: remote
}

/** Leave unsupported structured parts untouched on the server. */
internal fun ComposerDraft.editableContent(): EditableDraftContent? {
    val files = attachmentReferences() ?: return null
    val parts = messageParts() ?: return null
    return hydrateEditableDraftParts(parts, files)
}

/** A quote note has exactly the same inline content as the text on either side of it. */
internal fun StringBuilder.appendDraftInline(
    part: JsonObject,
    mentions: MutableList<ComposerInlineMention>,
): Boolean {
    if (part.stringField("type") == "text") {
        if (part.size != 2) return false
        append(part.stringField("text")?.takeIf { it.isNotEmpty() } ?: return false)
        return true
    }
    val target = part.mentionTarget() ?: return false
    if (target.retired) return true
    val start = length
    append(target.displayToken())
    mentions.add(ComposerInlineMention(start, length, target))
    return true
}

internal fun hydrateEditableDraftParts(
    parts: List<JsonObject>,
    files: List<ChatAttachmentReference>,
): EditableDraftContent? {
    var fileIndex = 0
    val voice = mutableListOf<ChatAttachmentReference>()
    val feedbackBlocks = mutableListOf<ComposerFeedbackBlock>()
    val textGaps = mutableListOf<ComposerTextGap>()
    var currentMentions = mutableListOf<ComposerInlineMention>()
    var currentText = StringBuilder()

    fun flushGap() {
        textGaps.add(
            ComposerTextGap(
                id = newComposerBlockId(),
                text = currentText.toString(),
                mentions = currentMentions.toList(),
            ),
        )
        currentText = StringBuilder()
        currentMentions = mutableListOf()
    }

    for (part in parts) {
        when (part["type"]) {
            JsonPrimitive("voice") -> {
                val clips = part.voiceClipIds() ?: return null
                if (voice.size + clips.size > MaxVoiceClips) return null
                voice.addAll(clips.map(::voiceReference))
            }
            JsonPrimitive("file") -> {
                val file = files.getOrNull(fileIndex++) ?: return null
                if (part != file.draftPart()) return null
            }
            JsonPrimitive("feedback") -> {
                val block = parseFeedbackPart(part) ?: return null
                flushGap()
                feedbackBlocks.add(block)
            }
            else -> if (!currentText.appendDraftInline(part, currentMentions)) return null
        }
    }
    if (fileIndex != files.size) return null
    if (feedbackBlocks.isEmpty()) {
        return EditableDraftContent(
            text = currentText.toString(),
            attachments = files + voice,
            mentions = currentMentions.toList(),
        )
    }
    flushGap()
    return EditableDraftContent(
        text = "",
        attachments = files + voice,
        feedbackBlocks = feedbackBlocks.toList(),
        textGaps = textGaps.toList(),
    )
}

internal fun ComposerDraft.attachmentReferences(): List<ChatAttachmentReference>? {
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

internal fun ComposerDraft.messageParts(): List<JsonObject>? {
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

internal fun ComposerDraft.structuredContent(): EditableDraftContent? {
    val parts = messageParts() ?: return null
    val files = attachmentReferences() ?: return null
    return handoffDraftContent(parts, files)
}

/** Each occurrence of a recording owns a separate row, even when file IDs repeat. */
internal fun EditableDraftContent.restoreAttachments(
    local: List<DraftChatAttachment>,
): List<DraftChatAttachment> {
    val available = local.groupBy { it.reference }.mapValues { (_, files) -> ArrayDeque(files) }
    return attachments.map { reference ->
        available[reference]?.removeFirstOrNull() ?: reference.restoredAttachment()
    }
}

internal fun wireMessage(parts: List<JsonObject>): SendRequestVariant1UserMessage =
    Json.decodeFromJsonElement(
        buildJsonObject {
            put("version", JsonPrimitive(1))
            put("parts", JsonArray(parts))
        },
    )

internal fun textDraftPart(text: String) = buildJsonObject {
    put("type", JsonPrimitive("text"))
    put("text", JsonPrimitive(text))
}

internal fun ComposerDraft.plainText() =
    editableContent()?.takeIf { it.attachments.isEmpty() && it.feedbackBlocks.isEmpty() }?.text

internal fun JsonObject.stringField(key: String) =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.isMessageSource(): Boolean =
    when (stringField("type")) {
        "source",
        "chat_fork",
        "automation" -> true
        "chat_thread" -> stringField("runId") != null
        else -> false
    }

internal fun String.isBlankWebDraft() = all(Char::isWebWhitespace)

// Compare reads when they start and writes when they are confirmed.
internal class SavedDraftMarker(
    val hasContent: Boolean,
    val order: Long = nextOrder(),
    val readOnly: Boolean = false,
) {
    companion object {
        private val sequence = AtomicLong()

        fun nextOrder(): Long = sequence.incrementAndGet()

        fun currentOrder(): Long = sequence.get()
    }
}

internal data class ThreadDraftFlags(
    // Per thread, true shows a draft, false hides it, and absence follows the latest confirmation.
    val overrides: Map<String, Boolean> = emptyMap(),
    val saved: Map<String, SavedDraftMarker> = emptyMap(),
)

private fun String.draftThreadId(): String? =
    if (startsWith("thread:")) removePrefix("thread:") else null

internal fun ComposerState.listDraftFlags(): ThreadDraftFlags {
    if (journal != null) return draftFlags

    // The editor accepts input before local restore. The last edit wins, but a queued
    // quote remains content even if the plain text is cleared.
    val overrides = mutableMapOf<String, Boolean>()
    for (action in openingActions.asReversed()) {
        when (action) {
            is OpeningComposerAction.Edit -> {
                val id = action.target.key.draftThreadId() ?: continue
                overrides.putIfAbsent(id, action.content.hasContent)
            }
            is OpeningComposerAction.AddFeedback -> {
                val id = action.target.key.draftThreadId() ?: continue
                overrides[id] = true
            }
            is OpeningComposerAction.BeginNew -> Unit
        }
    }
    return ThreadDraftFlags(overrides)
}

internal fun threadDraftFlags(
    localDrafts: Map<String, EditableComposerDraft>,
    savedMarkers: Map<String, SavedDraftMarker> = emptyMap(),
    isSubmitting: (String) -> Boolean = { false },
): ThreadDraftFlags {
    val overrides = mutableMapOf<String, Boolean>()
    for ((key, draft) in localDrafts) {
        if (!draft.needsSave && !isSubmitting(key)) continue
        val id = key.draftThreadId() ?: continue
        overrides[id] =
            when {
                draft.hasContent -> true
                // An empty editor cannot clear a separate, read-only draft.
                savedMarkers[id]?.readOnly == true -> continue
                else -> false
            }
    }
    return ThreadDraftFlags(overrides, savedMarkers)
}

internal fun List<ConfirmedChat>.confirmedDraftIds(): Set<String> =
    mapNotNullTo(mutableSetOf()) { if (it.hasDraft == true) it.id else null }

internal fun draftThreadIdsFromFlags(
    confirmedIds: Set<String>,
    flags: ThreadDraftFlags,
    listReadOrder: Long = 0,
): Set<String> = buildSet {
    addAll(confirmedIds)
    for ((id, saved) in flags.saved) {
        if (saved.order <= listReadOrder) continue
        if (saved.hasContent) add(id) else remove(id)
    }
    // Edits and submitted drafts take precedence over both sources of confirmed state.
    for ((id, hasContent) in flags.overrides) {
        if (hasContent) add(id) else remove(id)
    }
}

internal fun plainDraftDocument(
    text: String,
    attachments: List<ChatAttachmentReference> = emptyList(),
    structuredParts: List<JsonObject>? = null,
    mentions: List<ComposerInlineMention> = emptyList(),
): JsonObject =
    draftDocument(composerMessageParts(text, mentions, attachments, structuredParts), attachments)

internal fun EditableComposerDraft.draftDocument(
    files: List<ChatAttachmentReference> = attachments.mapNotNull { it.reference },
): JsonObject = draftDocument(messageParts(files), files)

private fun draftDocument(
    parts: List<JsonObject>,
    attachments: List<ChatAttachmentReference>,
): JsonObject = buildJsonObject {
    val files = attachments.filterNot { it.voice }
    put(
        "draftUserMessage",
        if (parts.isEmpty()) JsonNull
        else
            buildJsonObject {
                put("version", JsonPrimitive(1))
                put("parts", JsonArray(parts))
            },
    )
    put(
        "draftAttachments",
        if (files.isEmpty()) JsonNull
        else
            JsonArray(
                files.map {
                    buildJsonObject {
                        put("id", JsonPrimitive(it.id))
                        put("url", JsonPrimitive(checkNotNull(it.url)))
                        put("filename", JsonPrimitive(it.filename))
                        put("contentType", JsonPrimitive(it.contentType))
                        put("size", JsonPrimitive(checkNotNull(it.size)))
                    }
                },
            ),
    )
}

internal suspend fun ApiClient.saveComposerDraft(
    target: ServerDraftTarget,
    text: String,
    attachments: List<ChatAttachmentReference> = emptyList(),
) = saveComposerDocument(target, plainDraftDocument(text, attachments))

internal fun ChatAttachmentReference.draftPart() = buildJsonObject {
    put("type", JsonPrimitive("file"))
    put("fileId", JsonPrimitive(id))
    put("filenameSnapshot", JsonPrimitive(filename))
    put("contentType", JsonPrimitive(contentType))
}

internal fun ComposerJournal.compatibleDraftKey(target: ComposerTarget): String? =
    listOf(target.key, "draft:${target.key}").singleOrNull { it in legacyDrafts }

internal fun ComposerJournal.withServerDrafts(): ComposerJournal {
    if (format >= 3) {
        val retiredDrafts = drafts.filterKeys {
            it != ServerDraftTarget().key &&
                !it.startsWith("thread:") &&
                !it.startsWith(SuggestionDraftPrefix)
        }
        val incompatibleRetained =
            legacyDrafts.keys.filter {
                val owner = it.removePrefix("draft:")
                !owner.startsWith("thread:") && !owner.startsWith("new:")
            }
        if (retiredDrafts.isEmpty() && incompatibleRetained.isEmpty()) return this
        val candidates =
            retiredDrafts.entries
                .filter { it.key.startsWith("new:") && it.value.text.isNotEmpty() }
                .associate { (key, draft) -> "draft:$key" to draft.text }
        return copy(
            drafts = drafts - retiredDrafts.keys,
            legacyDrafts = (legacyDrafts - incompatibleRetained.toSet()) + candidates,
        )
    }
    val retained =
        entries
            .filter { (key, entry) ->
                (key.startsWith("thread:") || key.startsWith("new:")) && entry.text.isNotEmpty()
            }
            .mapValues { it.value.text }
    return copy(
        format = 3,
        entries = entries.mapValues { it.value.copy(text = "") },
        legacyDrafts = retained,
    )
}
