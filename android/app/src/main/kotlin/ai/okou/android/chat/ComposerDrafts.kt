package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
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
    val visualization: VisualizationSelection? = null,
    val visualizationEdit: VisualizationEdit? = null,
    // A first input can be rejected before the workspace draft has been read.
    val restoredBodyRevision: Long? = null,
)

// The body may still be saving when a choice is made or explicitly cleared.
@Serializable
data class VisualizationEdit(val revision: Long, val pendingBodyRevision: Long? = null) {
    internal fun savedThrough(saved: Long) =
        if (revision <= saved) null
        else copy(pendingBodyRevision = pendingBodyRevision?.takeIf { it > saved })
}

// A user edit (including an explicit deletion) and an accepted send can both be outstanding.
internal val EditableComposerDraft.needsSave: Boolean
    get() = dirty || resetAfterSend

// Text, references and attachments each advance the revision independently.
internal val EditableComposerDraft.pendingBodyRevision: Long?
    get() =
        when {
            !dirty -> null
            visualizationEdit?.revision == revision -> visualizationEdit.pendingBodyRevision
            else -> revision
        }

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
        inlineContent.hasContent ||
            attachments.isNotEmpty() ||
            visualization != null ||
            hasFeedback ||
            hasStructuredContent

internal fun EditableComposerDraft.messageParts(
    files: List<ChatAttachmentReference> = attachments.mapNotNull { it.reference },
    trimForSend: Boolean = false,
): List<JsonObject> {
    val parts =
        if (!hasFeedback) composerMessageParts(text, mentions, files, structuredParts)
        else {
            val (clips, uploads) = files.partition { it.voice }
            buildList {
                if (clips.isNotEmpty()) add(voicePart(clips))
                for ((index, gap) in normalizedTextGaps().withIndex()) {
                    addAll(gap.inlineContent.parts(trimEdges = trimForSend))
                    feedbackBlocks.getOrNull(index)?.let { add(it.toDraftPart(trimForSend)) }
                }
                uploads.forEach { add(it.draftPart()) }
            }
        }
    return if (visualization == null) parts else listOf(visualization.part()) + parts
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
    val visualization: VisualizationSelection? = null,
) {
    val inlineContent: ComposerInlineContent
        get() = ComposerInlineContent(text, mentions, structuredParts)

    val hasContent: Boolean
        get() =
            inlineContent.hasContent ||
                attachments.isNotEmpty() ||
                feedbackBlocks.isNotEmpty() ||
                visualization != null ||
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
    var visualization: VisualizationSelection? = null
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
            JsonPrimitive("additional_info") -> {
                if (visualization != null) return null
                visualization = part.editableVisualization() ?: return null
            }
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
            visualization = visualization,
        )
    }
    flushGap()
    return EditableDraftContent(
        text = "",
        attachments = files + voice,
        feedbackBlocks = feedbackBlocks.toList(),
        textGaps = textGaps.toList(),
        visualization = visualization,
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
    if (keys != setOf("type", "text", "remoteDeviceId")) return null
    val text = stringField("text")?.takeIf { it.startsWith('@') } ?: return null
    val target =
        ComposerMentionTarget.Computer(stringField("remoteDeviceId") ?: return null, text.drop(1))
    return target.takeIf(ComposerMentionTarget::isValidMention)?.messagePart()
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
    editableContent()
        ?.takeIf {
            it.attachments.isEmpty() && it.feedbackBlocks.isEmpty() && it.visualization == null
        }
        ?.text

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

internal data class ThreadDraftFlag(
    val overridesConfirmed: Boolean,
    val hasContent: Boolean,
)

internal fun ComposerState.listDraftFlags(selectedChatId: String?): Map<String, ThreadDraftFlag> {
    // A saved draft in the open chat can be ahead of the list, including a saved clear.
    val savedKey =
        selectedChatId?.let { "thread:$it" }?.takeIf { synchronization[it] == ComposerSync.Saved }
    return threadDraftFlags(journal?.drafts.orEmpty(), savedKey)
}

internal fun threadDraftFlags(
    localDrafts: Map<String, EditableComposerDraft>,
    selectedSavedKey: String? = null,
): Map<String, ThreadDraftFlag> {
    if (localDrafts.isEmpty()) return emptyMap()
    return buildMap {
        for ((key, draft) in localDrafts) {
            if (!key.startsWith("thread:")) continue
            put(
                key.removePrefix("thread:"),
                ThreadDraftFlag(
                    overridesConfirmed = draft.needsSave || key == selectedSavedKey,
                    hasContent = draft.hasContent,
                ),
            )
        }
    }
}

internal fun List<ConfirmedChat>.confirmedDraftIds(): Set<String> =
    mapNotNullTo(mutableSetOf()) { if (it.hasDraft == true) it.id else null }

internal fun draftThreadIdsFromFlags(
    confirmedIds: Set<String>?,
    localThreadDrafts: Map<String, ThreadDraftFlag>,
): Set<String> = buildSet {
    addAll(confirmedIds.orEmpty())
    for ((threadId, draft) in localThreadDrafts) {
        if (!draft.overridesConfirmed && confirmedIds != null) continue
        if (draft.hasContent) add(threadId) else remove(threadId)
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

internal fun draftDocument(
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
