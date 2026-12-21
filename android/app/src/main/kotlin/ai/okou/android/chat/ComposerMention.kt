package ai.okou.android.chat

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
sealed interface ComposerMentionTarget {
    val title: String

    @Serializable
    @SerialName("chat_thread")
    data class Chat(val threadId: String, val titleSnapshot: String) : ComposerMentionTarget {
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
    data class Project(val projectId: String, val nameSnapshot: String) : ComposerMentionTarget {
        override val title: String
            get() = nameSnapshot
    }
}

@Serializable
data class ComposerInlineMention(val start: Int, val end: Int, val target: ComposerMentionTarget) {
    internal fun shiftedBy(delta: Int) = copy(start = start + delta, end = end + delta)
}

internal fun ComposerMentionTarget.displayToken() =
    "@${title.replace('\r', ' ').replace('\n', ' ')}"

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

private val mentionUuid = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

internal fun ComposerMentionTarget.isValidMention(): Boolean =
    when (this) {
        is ComposerMentionTarget.Chat -> mentionUuid.matches(threadId) && titleSnapshot.isNotEmpty()
        is ComposerMentionTarget.Computer ->
            mentionUuid.matches(deviceId) && nameSnapshot.length in 1..120
        is ComposerMentionTarget.Project ->
            mentionUuid.matches(projectId) && nameSnapshot.length in 1..120
    }

internal fun JsonObject.mentionTarget(): ComposerMentionTarget? {
    val target =
        when (stringField("type")) {
            "chat_thread" -> {
                if (keys != setOf("type", "threadId", "titleSnapshot")) return null
                ComposerMentionTarget.Chat(
                    stringField("threadId") ?: return null,
                    stringField("titleSnapshot") ?: return null,
                )
            }
            "remote_device" -> {
                if (keys != setOf("type", "deviceId", "nameSnapshot")) return null
                ComposerMentionTarget.Computer(
                    stringField("deviceId") ?: return null,
                    stringField("nameSnapshot") ?: return null,
                )
            }
            "project" -> {
                if (keys != setOf("type", "projectId", "nameSnapshot")) return null
                ComposerMentionTarget.Project(
                    stringField("projectId") ?: return null,
                    stringField("nameSnapshot") ?: return null,
                )
            }
            else -> return null
        }
    return target.takeIf(ComposerMentionTarget::isValidMention)
}

internal fun ComposerMentionTarget.messagePart() = buildJsonObject {
    when (val target = this@messagePart) {
        is ComposerMentionTarget.Chat -> {
            put("type", "chat_thread")
            put("threadId", target.threadId)
            put("titleSnapshot", target.titleSnapshot)
        }
        is ComposerMentionTarget.Computer -> {
            put("type", "remote_device")
            put("deviceId", target.deviceId)
            put("nameSnapshot", target.nameSnapshot)
        }
        is ComposerMentionTarget.Project -> {
            put("type", "project")
            put("projectId", target.projectId)
            put("nameSnapshot", target.nameSnapshot)
        }
    }
}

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
    val layout =
        structuredParts?.replaceDraftText(text)
            ?: if (text.isBlankWebDraft()) emptyList() else listOf(textDraftPart(text))
    val spans = normalizeMentions(text, mentions)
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
            if (target is ComposerMentionTarget.Computer) {
                append(target.displayToken())
            } else {
                append('[')
                for (character in target.title) {
                    if (character in "\\[]") append('\\')
                    append(character)
                }
                if (target is ComposerMentionTarget.Chat) append("](/chats/${target.threadId})")
                if (target is ComposerMentionTarget.Project)
                    append("](/projects/${target.projectId})")
            }
            cursor = mention.end
        }
        append(text, cursor, text.length)
    }
}
