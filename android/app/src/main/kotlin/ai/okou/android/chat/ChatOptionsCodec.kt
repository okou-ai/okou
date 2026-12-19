package ai.okou.android.chat

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8

internal const val ChatOptionsMaxUrlBytes = 8192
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

private const val MaxJsonDepth = 16
private const val PrefillOptionPlaceholder = "{{option}}"

private val base64UrlPattern = Regex("[A-Za-z0-9_-]+")
private val jsonNumberPattern = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
private val selectionJsonFence = Regex("```json\\n([^\\n]+)\\n```")
private val jsWhitespaceRuns =
    Regex(
        "[\\u0009-\\u000D\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+",
    )

private val allowedPayloadKeys = setOf("v", "title", "note", "options", "actions")
private val allowedOptionKeys = setOf("id", "label", "description", "preview")
private val allowedConfirmKeys = setOf("type", "label")
private val allowedPrefillKeys = setOf("type", "label", "text")
private val allowedSelectionKeys = setOf("requestId", "optionId", "optionLabel")

internal data class OptionsActionRequest(
    val requestId: String,
    val threadId: String,
    val payload: ChatOptionsPayload,
    val encodedPayload: String,
) {
    val resourceKey: String
        get() = "$OptionsPath$requestId?payload=$encodedPayload&threadId=$threadId"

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
    val requestId = url.encodedPath.removePrefix(OptionsPath)
    val claimedThread = url.queryParameter("threadId") ?: return null
    val encoded = url.queryParameter("payload") ?: return null
    if (
        !isStrictUuid(requestId) ||
            !isStrictUuid(claimedThread) ||
            !isStrictUuid(threadId) ||
            !claimedThread.equals(threadId, ignoreCase = true) ||
            url.queryParameterNames != setOf("threadId", "payload") ||
            url.querySize != 2 ||
            url.fragment != null ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty() ||
            raw.trimJs() != raw ||
            raw.any { it < ' ' || it == '\u007f' } ||
            raw.encodeUtf8().size > ChatOptionsMaxUrlBytes ||
            url.toString().encodeUtf8().size > ChatOptionsMaxUrlBytes
    ) {
        return null
    }
    val payload = decodeChatOptionsPayload(encoded) ?: return null
    return OptionsActionRequest(
        requestId = requestId.lowercase(Locale.ROOT),
        threadId = threadId.lowercase(Locale.ROOT),
        payload = payload,
        encodedPayload = encoded,
    )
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
    val json = match.groupValues[1]
    if (!hasBoundedJsonDepth(json)) return null
    val root =
        try {
            Json.parseToJsonElement(json) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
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

private fun decodeChatOptionsPayload(encoded: String): ChatOptionsPayload? {
    if (!base64UrlPattern.matches(encoded) || encoded.length % 4 == 1) return null
    val bytes = encoded.decodeBase64() ?: return null
    if (bytes.base64Url().trimEnd('=') != encoded) return null
    return try {
        val json =
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray()))
                .toString()
                .removePrefix("\uFEFF")
        if (!hasBoundedJsonDepth(json)) return null
        val root = Json.parseToJsonElement(json) as? JsonObject ?: return null
        parseChatOptionsPayload(root)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: CharacterCodingException) {
        null
    }
}

private fun parseChatOptionsPayload(root: JsonObject): ChatOptionsPayload? {
    if (!root.keys.all { it in allowedPayloadKeys }) return null
    val version = root["v"] as? JsonPrimitive ?: return null
    if (
        version.isString ||
            !jsonNumberPattern.matches(version.content) ||
            version.doubleOrNull != 1.0
    ) {
        return null
    }

    val title = root.boundedNonblank("title", ChatOptionsMaxTitleLength) ?: return null
    val note =
        if ("note" in root) {
            val raw = root.exactString("note") ?: return null
            if (raw.length > ChatOptionsMaxNoteLength) return null
            raw.trimJs().takeIf { it.isNotEmpty() }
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
            raw.trimJs().takeIf { it.isNotEmpty() }
        } else {
            null
        }
    val preview = obj.exactString("preview") ?: return null
    if (preview.length > ChatOptionsMaxPreviewLength || preview.trimJs().isEmpty()) return null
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
            if (text.length > ChatOptionsMaxPrefillTextLength || text.trimJs().isEmpty()) {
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
    val trimmed = exactString(key)?.trimJs() ?: return null
    return trimmed.takeIf { it.isNotEmpty() && it.length <= maxLength }
}

private fun normalizeInlineLabel(value: String): String =
    jsWhitespaceRuns.replace(value, " ").trimJs()

private fun String.trimJs(): String {
    var start = 0
    var end = length
    while (start < end && isJsWhitespace(this[start])) start++
    while (end > start && isJsWhitespace(this[end - 1])) end--
    return if (start == 0 && end == length) this else substring(start, end)
}

private fun isJsWhitespace(ch: Char): Boolean =
    ch in '\u0009'..'\u000D' ||
        ch == '\u0020' ||
        ch == '\u00A0' ||
        ch == '\u1680' ||
        ch in '\u2000'..'\u200A' ||
        ch == '\u2028' ||
        ch == '\u2029' ||
        ch == '\u202F' ||
        ch == '\u205F' ||
        ch == '\u3000' ||
        ch == '\uFEFF'

private fun hasBoundedJsonDepth(json: String): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (ch in json) {
        if (inString) {
            if (ch < ' ') return false
            if (escaped) {
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == '"') {
                inString = false
            }
            continue
        }
        when (ch) {
            '"' -> inString = true
            '{',
            '[' -> {
                depth++
                if (depth > MaxJsonDepth) return false
            }
            '}',
            ']' -> {
                depth--
                if (depth < 0) return false
            }
        }
    }
    return true
}
