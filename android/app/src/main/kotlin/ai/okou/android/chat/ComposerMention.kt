package ai.okou.android.chat

import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant3Template as GenerationTemplate
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

@Serializable
sealed interface ComposerMentionTarget {
    val title: String

    /** Only these references are offered by the local @ picker. */
    @Serializable sealed interface Suggestion : ComposerMentionTarget

    @Serializable
    @SerialName("chat_thread")
    data class Chat(val threadId: String, val titleSnapshot: String) : Suggestion {
        override val title: String
            get() = titleSnapshot
    }

    @Serializable
    @SerialName("remote_device")
    data class Computer(val deviceId: String, val nameSnapshot: String) : ComposerMentionTarget {
        override val title: String
            get() = nameSnapshot
    }

    @Serializable
    @SerialName("project")
    data class Project(val projectId: String, val nameSnapshot: String) : Suggestion {
        override val title: String
            get() = nameSnapshot
    }

    @Serializable
    @SerialName("artifact")
    data class Artifact(val artifactId: String, val titleSnapshot: String) : ComposerMentionTarget {
        override val title: String
            get() = titleSnapshot
    }

    @Serializable
    @SerialName("workspace_file")
    data class WorkspaceFile(val workspaceId: String, val path: String, val entryKind: String) :
        ComposerMentionTarget {
        override val title: String
            get() = path
    }

    @Serializable
    @SerialName("workspace_skill")
    data class WorkspaceSkill(
        val workspaceId: String,
        val name: String,
        val path: String,
        val scope: String,
    ) : ComposerMentionTarget {
        override val title: String
            get() = name
    }

    @Serializable
    @SerialName("template")
    data class Template(val titleSnapshot: String, val template: JsonObject) :
        ComposerMentionTarget {
        override val title: String
            get() = titleSnapshot

        val kind: String
            get() = checkNotNull(template.stringField("type"))

        val retired: Boolean
            get() = kind == "video" || kind == "intro-video"
    }
}

@Serializable
data class ComposerInlineMention(val start: Int, val end: Int, val target: ComposerMentionTarget) {
    internal fun shiftedBy(delta: Int) = copy(start = start + delta, end = end + delta)
}

internal fun List<ComposerInlineMention>.overlaps(start: Int, end: Int): Boolean = any {
    it.start < end && it.end > start
}

internal fun ComposerMentionTarget.displayToken(): String {
    val label = title.replace('\r', ' ').replace('\n', ' ')
    return when (this) {
        is ComposerMentionTarget.Artifact,
        is ComposerMentionTarget.Template -> label
        is ComposerMentionTarget.WorkspaceSkill -> "/$label"
        else -> "@$label"
    }
}

internal fun normalizeMentions(
    text: String,
    mentions: List<ComposerInlineMention>,
): List<ComposerInlineMention> {
    if (mentions.isEmpty()) return mentions
    return buildList {
        for (mention in mentions.sortedBy { it.start }) {
            if (mention.start < (lastOrNull()?.end ?: 0) || mention.end > text.length) continue
            val token = mention.target.displayToken()
            if (
                mention.end - mention.start == token.length && text.startsWith(token, mention.start)
            )
                add(mention)
        }
    }
}

internal fun List<ComposerInlineMention>.afterTextEdit(
    start: Int,
    end: Int,
    insertedLength: Int,
): List<ComposerInlineMention> = mapNotNull { mention ->
    when {
        mention.end <= start -> mention
        mention.start >= end -> mention.shiftedBy(insertedLength - (end - start))
        else -> null
    }
}

internal fun ComposerMentionTarget.isValidMention(): Boolean =
    when (this) {
        is ComposerMentionTarget.Chat -> isChatId(threadId) && titleSnapshot.isNotEmpty()
        is ComposerMentionTarget.Computer -> isUuidHex(deviceId) && nameSnapshot.length in 1..120
        is ComposerMentionTarget.Project -> isUuidHex(projectId) && nameSnapshot.length in 1..120
        is ComposerMentionTarget.Artifact -> isStrictUuid(artifactId) && titleSnapshot.isNotEmpty()
        is ComposerMentionTarget.WorkspaceFile ->
            isStrictUuid(workspaceId) &&
                path.length in 1..4096 &&
                (entryKind == "file" || entryKind == "directory")
        is ComposerMentionTarget.WorkspaceSkill ->
            isStrictUuid(workspaceId) &&
                path.length in 1..2048 &&
                name.length in 1..120 &&
                name == name.trimWebWhitespace() &&
                (scope == "workspace" || scope == "personal")
        is ComposerMentionTarget.Template ->
            titleSnapshot.isNotEmpty() && template.isValidTemplate()
    }

// Use the generated template union to check required fields, enums and unknown keys.
// Keep the selection in the journal exactly as supplied, including presentation settings.
private fun JsonObject.isValidTemplate(): Boolean {
    val parsed = Json.decodeFromJsonElement<GenerationTemplate>(this)
    if (Json.encodeToJsonElement(parsed) != this) return false
    if (stringField("type") == "intro-video") return true
    val selection = get("selection") as? JsonObject ?: return false
    return when (stringField("type")) {
        "custom" -> isStrictUuid(selection.stringField("userTemplateId"))
        "video" -> !selection.stringField("stylePresetId").isNullOrEmpty()
        else ->
            selection.values.all { it is JsonPrimitive && it.isString && it.content.isNotEmpty() }
    }
}

// The serial names and fields of bound references match their message parts. Decode strictly
// so a newer field (including a forwarded chat's runId) cannot disappear on the next save.
internal fun JsonObject.mentionTarget(): ComposerMentionTarget? =
    try {
        Json.decodeFromJsonElement<ComposerMentionTarget>(this)
            .takeIf(ComposerMentionTarget::isValidMention)
    } catch (_: IllegalArgumentException) {
        null
    }

internal fun ComposerMentionTarget.messagePart() =
    Json.encodeToJsonElement<ComposerMentionTarget>(this).jsonObject

internal fun composerMessageParts(
    text: String,
    mentions: List<ComposerInlineMention>,
    attachments: List<ChatAttachmentReference> = emptyList(),
    structuredParts: List<JsonObject>? = null,
): List<JsonObject> {
    if (attachments.any { it.voice }) {
        val (clips, files) = attachments.partition { it.voice }
        return listOf(voicePart(clips)) +
            composerMessageParts(text, mentions, files, structuredParts)
    }
    if (structuredParts == null && mentions.isEmpty())
        return buildList {
            if (!text.isBlankWebDraft()) add(textDraftPart(text))
            attachments.forEach { add(it.draftPart()) }
        }
    val spans = normalizeMentions(text, mentions)
    // Only the binding tells a whitespace-only title apart from an empty edit.
    val body = if (spans.isEmpty() && text.isBlankWebDraft()) "" else text
    val layout =
        structuredParts?.replaceDraftText(body)
            ?: if (body.isEmpty()) emptyList() else listOf(textDraftPart(body))
    if (spans.isEmpty()) return layout.withDraftFiles(attachments)
    // A handoff may keep opaque parts between editable runs. Use offsets in the visible
    // text stream so binding a new reference preserves the existing parts in their order.
    val bound = buildList {
        var offset = 0
        var index = 0
        var consumedThrough = 0
        for (part in layout) {
            if (part.stringField("type") != "text") {
                add(part)
                continue
            }
            val run = checkNotNull(part.stringField("text"))
            val end = offset + run.length
            var cursor = maxOf(offset, consumedThrough)
            while (index < spans.size && spans[index].start < end) {
                val mention = spans[index++]
                if (cursor < mention.start)
                    add(textDraftPart(text.substring(cursor, mention.start)))
                add(mention.target.messagePart())
                cursor = mention.end
                consumedThrough = cursor
            }
            if (cursor < end) add(textDraftPart(text.substring(cursor, end)))
            offset = end
        }
    }
    return bound.withDraftFiles(attachments)
}

internal fun inlineTextAndMentionParts(
    text: String,
    mentions: List<ComposerInlineMention>,
    trimEdges: Boolean,
): List<JsonObject> {
    if (text.isEmpty() && mentions.isEmpty()) return emptyList()
    val spans = normalizeMentions(text, mentions)
    val parts =
        if (spans.isEmpty()) {
            val resolved = if (trimEdges) text.trimWebWhitespace() else text
            if (resolved.isEmpty()) emptyList() else listOf(textDraftPart(resolved))
        } else {
            buildList {
                var cursor = 0
                for (mention in spans) {
                    if (cursor < mention.start) {
                        add(textDraftPart(text.substring(cursor, mention.start)))
                    }
                    add(mention.target.messagePart())
                    cursor = mention.end
                }
                if (cursor < text.length) {
                    add(textDraftPart(text.substring(cursor, text.length)))
                }
            }
        }
    if (!trimEdges || parts.isEmpty() || spans.isEmpty()) return parts
    val mutable = parts.toMutableList()
    if (mutable.first().stringField("type") == "text") {
        val trimmed = checkNotNull(mutable.first().stringField("text")).trimStartWebWhitespace()
        if (trimmed.isEmpty()) mutable.removeAt(0) else mutable[0] = textDraftPart(trimmed)
    }
    if (mutable.isNotEmpty() && mutable.last().stringField("type") == "text") {
        val trimmed = checkNotNull(mutable.last().stringField("text")).trimEndWebWhitespace()
        if (trimmed.isEmpty()) mutable.removeAt(mutable.lastIndex)
        else mutable[mutable.lastIndex] = textDraftPart(trimmed)
    }
    return mutable
}

internal fun composerPromptText(text: String, mentions: List<ComposerInlineMention>): String {
    if (mentions.isEmpty()) return text
    return buildString {
        var cursor = 0
        for (mention in normalizeMentions(text, mentions)) {
            append(text, cursor, mention.start)
            val target = mention.target
            when (target) {
                is ComposerMentionTarget.Template ->
                    append("Select ${target.titleSnapshot} ${target.kind} template")
                is ComposerMentionTarget.Artifact -> append(target.titleSnapshot)
                is ComposerMentionTarget.WorkspaceFile -> append("@${target.path}")
                is ComposerMentionTarget.WorkspaceSkill -> append("/${target.name}")
                is ComposerMentionTarget.Computer -> append(target.displayToken())
                is ComposerMentionTarget.Suggestion -> {
                    append('[')
                    for (character in target.title) {
                        if (character in "\\[]") append('\\')
                        append(character)
                    }
                    if (target is ComposerMentionTarget.Chat) append("](/chats/${target.threadId})")
                    if (target is ComposerMentionTarget.Project)
                        append("](/projects/${target.projectId})")
                }
            }
            cursor = mention.end
        }
        append(text, cursor, text.length)
    }
}
