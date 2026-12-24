package ai.okou.android.chat

import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant3Template as GenerationTemplate
import ai.okou.android.remotedevices.ChromeProfile
import ai.okou.android.remotedevices.isComputerLabel
import java.net.URI
import java.net.URISyntaxException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
sealed interface ComposerMentionTarget {
    val title: String

    /** References offered by the @ picker. */
    @Serializable sealed interface Suggestion : ComposerMentionTarget

    @Serializable
    @SerialName("chat_thread")
    data class Chat(val threadId: String, val titleSnapshot: String) : Suggestion {
        override val title: String
            get() = titleSnapshot
    }

    @Serializable
    @SerialName("remote_device")
    data class Computer(
        val deviceId: String,
        val nameSnapshot: String,
        val chromeProfiles: List<ChromeProfile> = emptyList(),
    ) : Suggestion {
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
    data class Artifact(val artifactId: String, val titleSnapshot: String) : Suggestion {
        override val title: String
            get() = titleSnapshot
    }

    @Serializable
    @SerialName("workspace_file")
    data class WorkspaceFile(val workspaceId: String, val path: String, val entryKind: String) :
        Suggestion {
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
    }
}

// Web omits retired video selections when restoring an editable document.
internal val ComposerMentionTarget.retired: Boolean
    get() = this is ComposerMentionTarget.Template && (kind == "video" || kind == "intro-video")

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

private fun String.hasValidMentionLength(maxCodePoints: Int) =
    isNotEmpty() && hasAtMostCodePoints(maxCodePoints)

internal fun ComposerMentionTarget.isValidMention(): Boolean =
    when (this) {
        is ComposerMentionTarget.Chat -> isStrictUuid(threadId) && titleSnapshot.isNotEmpty()
        is ComposerMentionTarget.Computer ->
            isStrictUuid(deviceId) &&
                nameSnapshot.hasValidMentionLength(120) &&
                nameSnapshot.isComputerLabel() &&
                chromeProfiles.size <= 32 &&
                chromeProfiles.all { it.valid }
        is ComposerMentionTarget.Project ->
            isStrictUuid(projectId) && nameSnapshot.hasValidMentionLength(120)
        is ComposerMentionTarget.Artifact -> isStrictUuid(artifactId) && titleSnapshot.isNotEmpty()
        is ComposerMentionTarget.WorkspaceFile ->
            isStrictUuid(workspaceId) &&
                path.hasValidMentionLength(4096) &&
                (entryKind == "file" || entryKind == "directory")
        is ComposerMentionTarget.WorkspaceSkill ->
            isStrictUuid(workspaceId) &&
                path.hasValidMentionLength(2048) &&
                name.hasValidMentionLength(120) &&
                name == name.trimWebWhitespace() &&
                (scope == "workspace" || scope == "personal")
        is ComposerMentionTarget.Template ->
            titleSnapshot.isNotEmpty() && template.isValidTemplate()
    }

private val avatarVoiceId = Regex("[A-Za-z0-9._:-]{1,200}")

// Preview and external source URLs are optional. Validate them without opening the link.
internal fun JsonObject.hasValidDraftUrl(key: String): Boolean {
    val value = stringField(key)?.trimWebWhitespace() ?: return key !in this
    return when (value.substringBefore(':').lowercase()) {
        "http",
        "https" -> value.toHttpUrlOrNull() != null
        else ->
            try {
                URI(value).isAbsolute
            } catch (_: URISyntaxException) {
                false
            }
    }
}

private fun JsonObject.hasValidAvatarOptions(): Boolean =
    stringField("titleSnapshot")?.isBlankWebDraft() != true &&
        stringField("voiceId")?.trimWebWhitespace()?.matches(avatarVoiceId) != false &&
        hasValidDraftUrl("previewUrl")

// Use the generated template union to check required fields, enums and unknown keys.
// Keep the selection in the journal exactly as supplied, including presentation settings.
private fun JsonObject.isValidTemplate(): Boolean {
    val parsed = Json.decodeFromJsonElement<GenerationTemplate>(this)
    if (Json.encodeToJsonElement(parsed) != this) return false
    if (stringField("type") == "intro-video") return true
    val selection = get("selection") as? JsonObject ?: return false
    return when (stringField("type")) {
        "custom" -> isStrictUuid(selection.stringField("userTemplateId"))
        "video" ->
            !selection.stringField("stylePresetId").isNullOrEmpty() &&
                selection.hasValidAvatarOptions() &&
                (selection["avatarOptions"] as? JsonObject)?.hasValidAvatarOptions() != false
        else ->
            selection.values.all {
                it is JsonPrimitive && it.isString && it.content.isNotEmpty()
            } && selection.hasValidDraftUrl("previewUrl")
    }
}

// The serial names and fields of bound references match their message parts. Decode strictly
// so a newer field (including a forwarded chat's runId) cannot disappear on the next save.
internal fun JsonObject.mentionTarget(): ComposerMentionTarget? =
    try {
        val target = Json.decodeFromJsonElement<ComposerMentionTarget>(this)
        // The contract omits an unscoped selection. An explicit empty list is malformed.
        if (
            target is ComposerMentionTarget.Computer &&
                target.chromeProfiles.isEmpty() &&
                "chromeProfiles" in this
        )
            null
        else target.takeIf(ComposerMentionTarget::isValidMention)
    } catch (_: IllegalArgumentException) {
        null
    }

internal fun ComposerMentionTarget.messagePart() =
    Json.encodeToJsonElement<ComposerMentionTarget>(this).jsonObject

internal data class ComposerTextChange(val start: Int, val removed: String, val inserted: String)

/** The editor's visible text and its resource bindings form one value, including in quote notes. */
internal data class ComposerInlineContent(
    val text: String = "",
    val mentions: List<ComposerInlineMention> = emptyList(),
    val structuredParts: List<JsonObject>? = null,
) {
    val hasContent: Boolean
        get() = mentions.isNotEmpty() || !text.isBlankWebDraft()

    fun normalized(): ComposerInlineContent {
        if (mentions.isEmpty()) return this
        return copy(mentions = normalizeMentions(text, mentions))
    }

    fun replaceRange(start: Int, end: Int, replacement: String) =
        afterChanges(
            text.replaceRange(start, end, replacement),
            listOf(ComposerTextChange(start, text.substring(start, end), replacement)),
        )

    // Native input already supplies the final text. Replay only the affected ranges on bindings.
    fun afterChanges(edited: String, changes: List<ComposerTextChange>): ComposerInlineContent {
        var spans = mentions
        var layout = structuredParts
        for (change in changes) {
            val (start, removed, inserted) = change
            if (spans.isNotEmpty())
                spans = spans.afterTextEdit(start, start + removed.length, inserted.length)
            layout = layout?.replaceDraftRange(change)
        }
        return ComposerInlineContent(edited, spans, layout)
    }

    fun startsWithCommand(command: String): Boolean {
        val existing = text.trimStart()
        if (!existing.startsWith(command)) return false
        val end = text.length - existing.length + command.length
        // A label cannot supply the leading whitespace or the separator after the command.
        return (end == text.length || text[end].isWhitespace()) && mentions.none { it.start <= end }
    }

    fun plainLineStart(prompt: String): Int? {
        var start = text.indexOf(prompt)
        while (start in text.indices) {
            val end = start + prompt.length
            if (
                (start == 0 || text[start - 1] == '\n') &&
                    (end == text.length || text[end] == '\n') &&
                    !mentions.overlaps(start, end)
            )
                return start
            start = text.indexOf(prompt, start + 1)
        }
        return null
    }

    fun append(other: ComposerInlineContent, separator: String): ComposerInlineContent {
        if (text.isEmpty() && structuredParts == null) return other
        if (other.text.isEmpty() && other.structuredParts == null) return this
        val gap = if (text.isEmpty() || other.text.isEmpty()) "" else separator
        val offset = text.length + gap.length
        return ComposerInlineContent(
            text + gap + other.text,
            mentions + other.mentions.map { it.shiftedBy(offset) },
            joinHandoff(other, gap),
        )
    }

    fun parts(trimEdges: Boolean = false): List<JsonObject> {
        val spans = normalizeMentions(text, mentions)
        if (spans.isEmpty()) {
            val plain = if (trimEdges) text.trimWebWhitespace() else text
            return structuredParts?.replaceDraftText(plain)
                ?: if (plain.isEmpty()) emptyList() else listOf(textDraftPart(plain))
        }
        return buildList {
            var cursor = 0
            var index = 0
            fun plainUntil(end: Int) {
                if (cursor >= end) return
                var part = text.substring(cursor, end)
                if (trimEdges && cursor == 0) part = part.trimStartWebWhitespace()
                if (trimEdges && end == text.length) part = part.trimEndWebWhitespace()
                if (part.isNotEmpty()) add(textDraftPart(part))
                cursor = end
            }
            fun runUntil(end: Int) {
                while (index < spans.size && spans[index].start < end) {
                    val mention = spans[index++]
                    plainUntil(mention.start)
                    add(mention.target.messagePart())
                    cursor = mention.end
                }
                plainUntil(end)
            }
            if (structuredParts == null) runUntil(text.length)
            else addHandoffParts(structuredParts, text, ::runUntil)
        }
    }
}

internal fun composerMessageParts(
    text: String,
    mentions: List<ComposerInlineMention>,
    attachments: List<ChatAttachmentReference> = emptyList(),
    structuredParts: List<JsonObject>? = null,
): List<JsonObject> {
    val inline = ComposerInlineContent(text, mentions, structuredParts)
    // A whitespace-only title is meaningful when it is bound to a resource.
    val body = if (inline.hasContent) inline else inline.copy(text = "")
    val parts = body.parts()
    if (attachments.isEmpty() && structuredParts == null) return parts
    val (clips, files) = attachments.partition { it.voice }
    return buildList {
        if (clips.isNotEmpty()) add(voicePart(clips))
        if (structuredParts != null) addAll(parts.withDraftFiles(files))
        else {
            addAll(parts)
            files.forEach { add(it.draftPart()) }
        }
    }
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
                is ComposerMentionTarget.Chat,
                is ComposerMentionTarget.Project -> {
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
