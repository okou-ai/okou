package ai.okou.android.chat

import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl

internal const val ChatOptionsMaxUrlBytes = ActionPayloadMaxUrlBytes
internal const val ChatOptionsMinOptions = 1
internal const val ChatOptionsMaxOptions = 6
internal const val ChatOptionsMinActions = 1
internal const val ChatOptionsMaxActions = 2
internal const val ChatOptionsMaxTitleLength = 128
internal const val ChatOptionsMaxNoteLength = 512
internal const val ChatOptionsMaxOptionIdLength = 64
internal const val ChatOptionsMaxOptionLabelLength = 128
internal const val ChatOptionsMaxOptionDescriptionLength = 512
internal const val ChatOptionsMaxPreviewLength = 4000
internal const val ChatOptionsMaxActionLabelLength = 128
internal const val ChatOptionsMaxPrefillTextLength = 512

private const val PrefillOptionPlaceholder = "{{option}}"

private val selectionJsonFence = Regex("```json\\n([^\\n]+)\\n```")

private val allowedPayloadKeys = setOf("v", "title", "note", "options", "actions")
private val allowedOptionKeys = setOf("id", "label", "description", "preview")
private val allowedConfirmKeys = setOf("type", "label")
private val allowedPrefillKeys = setOf("type", "label", "text")
private val allowedSelectionKeys = setOf("requestId", "optionId", "optionLabel")

internal data class OptionsActionRequest(
    val requestId: String,
    val threadId: String,
    val payload: ChatOptionsPayload,
    val encodedPayload: String? = null,
) {
    val resourceKey: String
        get() =
            if (encodedPayload == null) requestId
            else "$OptionsPath$requestId?payload=$encodedPayload&threadId=$threadId"

    override fun toString() = "OptionsActionRequest"
}

internal data class ChatOptionsPayload(
    val title: String,
    val note: String?,
    val options: List<ChatOptionsOption>,
    val actions: List<ChatOptionsAction>,
) {
    val confirmAction: ChatOptionsAction.Confirm
        get() = actions.filterIsInstance<ChatOptionsAction.Confirm>().first()

    val prefillAction: ChatOptionsAction.Prefill?
        get() = actions.filterIsInstance<ChatOptionsAction.Prefill>().firstOrNull()

    fun selectedOption(id: String?): ChatOptionsOption =
        options.firstOrNull { it.id == id } ?: options.first()
}

internal data class ChatOptionsOption(
    val id: String,
    val label: String,
    val description: String?,
    val preview: String,
)

internal sealed interface ChatOptionsAction {
    val label: String

    data class Confirm(override val label: String) : ChatOptionsAction

    data class Prefill(override val label: String, val text: String) : ChatOptionsAction
}

internal data class ChatOptionsSelection(
    val requestId: String,
    val optionId: String,
    val optionLabel: String,
)

internal fun parseOptionsRequest(
    raw: String,
    url: HttpUrl,
    threadId: String,
): OptionsActionRequest? {
    val envelope =
        parsePayloadActionUrl(raw, url, OptionsPath, threadId, maxUrlBytes = ChatOptionsMaxUrlBytes)
            ?: return null
    val payload = parseChatOptionsPayload(envelope.json) ?: return null
    return OptionsActionRequest(
        requestId = envelope.requestId,
        threadId = envelope.threadId,
        payload = payload,
        encodedPayload = envelope.encodedPayload,
    )
}

/** Match the Web receipt for this occurrence without accepting IDs from model output. */
internal fun parseOptionsFence(
    json: String,
    threadId: String,
    messageKey: String,
    index: Int,
): OptionsActionRequest? {
    if (!isStrictUuid(threadId)) return null
    val payload = parseOptionsFencePayload(json) ?: return null
    val thread = threadId.lowercase(Locale.ROOT)
    val key =
        "chat-options\u0000$thread\u0000$messageKey\u0000$index\u0000${json.trimJsWhitespace()}"
    return OptionsActionRequest(
        UUID.nameUUIDFromBytes(key.toByteArray()).toString(),
        thread,
        payload,
    )
}

internal fun parseOptionsFencePayload(json: String): ChatOptionsPayload? {
    if (json.length > 64 * 1024) return null
    val spec = parseStrictJsonObject(json) ?: return null
    if ("v" in spec) return null
    return parseChatOptionsPayload(JsonObject(spec + ("v" to JsonPrimitive(1))))
}

internal fun formatChatOptionsSelectionMessage(
    requestId: String,
    title: String,
    optionId: String,
    optionLabel: String,
): String {
    val normalizedTitle = normalizeInlineLabel(title)
    val normalizedOptionLabel = normalizeInlineLabel(optionLabel)
    val payload = buildJsonObject {
        put("requestId", requestId)
        put("optionId", optionId)
        put("optionLabel", optionLabel)
    }
        .toString()
    return "Selected \"$normalizedOptionLabel\" for \"$normalizedTitle\".\n\n```json\n$payload\n```"
}

internal fun parseChatOptionsSelectionMessage(
    text: String,
    expectedRequestId: String,
): ChatOptionsSelection? {
    val match = selectionJsonFence.find(text) ?: return null
    val root = parseStrictJsonObject(match.groupValues[1]) ?: return null
    if (root.keys != allowedSelectionKeys) return null
    val requestId = root.exactString("requestId") ?: return null
    if (!isStrictUuid(requestId) || !requestId.equals(expectedRequestId, ignoreCase = true)) {
        return null
    }
    val optionId = root.boundedNonblank("optionId", ChatOptionsMaxOptionIdLength) ?: return null
    val optionLabel =
        root.boundedNonblank("optionLabel", ChatOptionsMaxOptionLabelLength) ?: return null
    return ChatOptionsSelection(
        requestId = requestId.lowercase(Locale.ROOT),
        optionId = optionId,
        optionLabel = optionLabel,
    )
}

internal fun resolveChatOptionsPrefillText(template: String, optionLabel: String): String =
    template.replace(PrefillOptionPlaceholder, optionLabel)

private fun parseChatOptionsPayload(root: JsonObject): ChatOptionsPayload? {
    if (!root.keys.all { it in allowedPayloadKeys }) return null
    if (root["v"].strictJsonNumberOrNull() != 1.0) return null

    val title = root.boundedNonblank("title", ChatOptionsMaxTitleLength) ?: return null
    val note =
        if ("note" in root) {
            val raw = root.exactString("note") ?: return null
            if (raw.length > ChatOptionsMaxNoteLength) return null
            raw.trimJsWhitespace().takeIf { it.isNotEmpty() }
        } else {
            null
        }

    val rawOptions = root["options"] as? JsonArray ?: return null
    if (rawOptions.size !in ChatOptionsMinOptions..ChatOptionsMaxOptions) return null
    val seenOptionIds = HashSet<String>(rawOptions.size)
    val options = rawOptions.map { element ->
        val option = parseChatOptionsOption(element) ?: return null
        if (!seenOptionIds.add(option.id)) return null
        option
    }

    val rawActions = root["actions"] as? JsonArray ?: return null
    if (rawActions.size !in ChatOptionsMinActions..ChatOptionsMaxActions) return null
    val seenActionTypes = HashSet<String>(rawActions.size)
    val actions = rawActions.map { element ->
        val action = parseChatOptionsAction(element) ?: return null
        val type =
            when (action) {
                is ChatOptionsAction.Confirm -> "confirm"
                is ChatOptionsAction.Prefill -> "prefill"
            }
        if (!seenActionTypes.add(type)) return null
        action
    }
    if ("confirm" !in seenActionTypes) return null

    return ChatOptionsPayload(
        title = title,
        note = note,
        options = options,
        actions = actions,
    )
}

private fun parseChatOptionsOption(element: JsonElement): ChatOptionsOption? {
    val obj = element as? JsonObject ?: return null
    if (!obj.keys.all { it in allowedOptionKeys }) return null
    val id = obj.boundedNonblank("id", ChatOptionsMaxOptionIdLength) ?: return null
    val label = obj.boundedNonblank("label", ChatOptionsMaxOptionLabelLength) ?: return null
    val description =
        if ("description" in obj) {
            val raw = obj.exactString("description") ?: return null
            if (raw.length > ChatOptionsMaxOptionDescriptionLength) return null
            raw.trimJsWhitespace().takeIf { it.isNotEmpty() }
        } else {
            null
        }
    val preview = obj.exactString("preview") ?: return null
    if (preview.length > ChatOptionsMaxPreviewLength || preview.trimJsWhitespace().isEmpty()) {
        return null
    }
    return ChatOptionsOption(
        id = id,
        label = label,
        description = description,
        preview = preview,
    )
}

private fun parseChatOptionsAction(element: JsonElement): ChatOptionsAction? {
    val obj = element as? JsonObject ?: return null
    return when (obj.exactString("type")) {
        "confirm" -> {
            if (obj.keys != allowedConfirmKeys) return null
            val label = obj.boundedNonblank("label", ChatOptionsMaxActionLabelLength) ?: return null
            ChatOptionsAction.Confirm(label)
        }
        "prefill" -> {
            if (obj.keys != allowedPrefillKeys) return null
            val label = obj.boundedNonblank("label", ChatOptionsMaxActionLabelLength) ?: return null
            val text = obj.exactString("text") ?: return null
            if (
                text.length > ChatOptionsMaxPrefillTextLength || text.trimJsWhitespace().isEmpty()
            ) {
                return null
            }
            ChatOptionsAction.Prefill(label, text)
        }
        else -> null
    }
}

private fun JsonObject.exactString(key: String): String? {
    val primitive = get(key) as? JsonPrimitive ?: return null
    return primitive.content.takeIf { primitive.isString }
}

private fun JsonObject.boundedNonblank(key: String, maxLength: Int): String? {
    val trimmed = exactString(key)?.trimJsWhitespace() ?: return null
    return trimmed.takeIf { it.isNotEmpty() && it.length <= maxLength }
}

private fun normalizeInlineLabel(value: String): String =
    jsWhitespaceRuns.replace(value, " ").trimJsWhitespace()
