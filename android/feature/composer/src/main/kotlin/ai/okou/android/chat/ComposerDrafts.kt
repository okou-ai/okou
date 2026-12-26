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
)

// A user edit (including an explicit deletion) and an accepted send can both be outstanding.
val EditableComposerDraft.needsSave: Boolean
    get() = dirty || resetAfterSend

val EditableComposerDraft.inlineContent: ComposerInlineContent
    get() = ComposerInlineContent(text, mentions, structuredParts)

// The blank editor is not a deletion. Preserve only a previously accepted reset.
fun EditableComposerDraft.cleared() =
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

val EditableComposerDraft.hasContent: Boolean
    get() =
        inlineContent.hasContent || attachments.isNotEmpty() || hasFeedback || hasStructuredContent

internal fun EditableComposerDraft.hasComputerMention(deviceId: String): Boolean {
    if (hasFeedback) {
        return normalizedTextGaps().any { it.inlineContent.hasComputerMention(deviceId) } ||
            feedbackBlocks.any { it.note.hasComputerMention(deviceId) }
    }
    return inlineContent.hasComputerMention(deviceId)
}

private fun ComposerInlineContent.hasComputerMention(deviceId: String): Boolean =
    normalized().mentions.any {
        val target = it.target as? ComposerMentionTarget.Computer
        target != null && target.deviceId.equals(deviceId, ignoreCase = true)
    }

fun EditableComposerDraft.messageParts(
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

fun EditableComposerDraft.sendMessageParts(
    files: List<ChatAttachmentReference> = attachments.mapNotNull { it.reference },
) = messageParts(files, trimForSend = true)

internal val EditableComposerDraft.hasStructuredContent: Boolean
    get() =
        structuredParts.orEmpty().any {
            val type = it.stringField("type")
            type != "text" && type != "file"
        }

data class EditableDraftContent(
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

enum class ComposerPrefillResult {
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
fun ComposerDraft.editableContent(): EditableDraftContent? {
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

internal fun ComposerDraft.structuredContent(): EditableDraftContent? {
    val parts = messageParts() ?: return null
    val files = attachmentReferences() ?: return null
    return handoffDraftContent(parts, files)
}

/** Each occurrence of a recording owns a separate row, even when file IDs repeat. */
fun EditableDraftContent.restoreAttachments(
    local: List<DraftChatAttachment>,
): List<DraftChatAttachment> {
    val available = local.groupBy { it.reference }.mapValues { (_, files) -> ArrayDeque(files) }
    return attachments.map { reference ->
        available[reference]?.removeFirstOrNull() ?: reference.restoredAttachment()
    }
}

fun wireMessage(parts: List<JsonObject>): SendRequestVariant1UserMessage =
    Json.decodeFromJsonElement(
        buildJsonObject {
            put("version", JsonPrimitive(1))
            put("parts", JsonArray(parts))
        },
    )

fun textDraftPart(text: String) = buildJsonObject {
    put("type", JsonPrimitive("text"))
    put("text", JsonPrimitive(text))
}

fun ComposerDraft.plainText() =
    editableContent()?.takeIf { it.attachments.isEmpty() && it.feedbackBlocks.isEmpty() }?.text

internal fun JsonObject.isMessageSource(): Boolean =
    when (stringField("type")) {
        "source",
        "chat_fork",
        "automation" -> true
        "chat_thread" -> stringField("runId") != null
        else -> false
    }

// Compare reads when they start and writes when they are confirmed.
class SavedDraftMarker(
    override val hasContent: Boolean,
    override val order: Long = ChatDraftOrder.next(),
    val readOnly: Boolean = false,
) : OrderedDraftMarker

data class ThreadDraftFlags(
    // Per thread, true shows a draft, false hides it, and absence follows the latest confirmation.
    val overrides: Map<String, Boolean> = emptyMap(),
    val saved: Map<String, SavedDraftMarker> = emptyMap(),
)

private fun String.draftThreadId(): String? =
    if (startsWith("thread:")) removePrefix("thread:") else null

fun ComposerState.listDraftFlags(): ThreadDraftFlags {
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

fun threadDraftFlags(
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

fun draftThreadIdsFromFlags(
    confirmedIds: Set<String>,
    flags: ThreadDraftFlags,
    listReadOrder: Long = 0,
): Set<String> =
    resolveDraftThreadIds(
        confirmedIds = confirmedIds,
        confirmedDrafts = flags.saved,
        localOverrides = flags.overrides,
        listReadOrder = listReadOrder,
    )

fun plainDraftDocument(
    text: String,
    attachments: List<ChatAttachmentReference> = emptyList(),
    structuredParts: List<JsonObject>? = null,
    mentions: List<ComposerInlineMention> = emptyList(),
): JsonObject =
    draftDocument(composerMessageParts(text, mentions, attachments, structuredParts), attachments)

fun EditableComposerDraft.draftDocument(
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

suspend fun ApiClient.saveComposerDraft(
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
