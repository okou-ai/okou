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
import okhttp3.HttpUrl
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8

internal const val ElicitationMaxTextLength = 2000

private val base64Url = Regex("[A-Za-z0-9_-]+")
private val reservedProperties = setOf("__proto__", "constructor", "prototype")
private val jsonNumber = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
internal val elicitationWhitespace =
    Regex(
        "[\\u0009-\\u000D\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+",
    )

internal data class ElicitationActionRequest(
    val requestId: String,
    val threadId: String,
    val payload: McpElicitationPayload,
    val encodedPayload: String,
) {
    val resourceKey: String
        get() =
            if (payload.requiresMemberConfirmation) {
                "$ElicitationPath$requestId?confirmation=member&threadId=$threadId"
            } else {
                "$ElicitationPath$requestId?payload=$encodedPayload&threadId=$threadId"
            }

    override fun toString() = "ElicitationActionRequest"
}

internal data class McpElicitationPayload(
    val source: String?,
    val title: String?,
    val message: String,
    val schema: McpElicitationSchema,
    val requiresMemberConfirmation: Boolean,
    val toolContext: String? = null,
)

internal data class McpElicitationSchema(
    val fields: Map<String, McpElicitationField>,
    val required: Set<String>,
)

internal data class McpElicitationOption(val value: String, val label: String)

internal enum class ElicitationStringFormat(val wireName: String) {
    Email("email"),
    Uri("uri"),
    Date("date"),
    DateTime("date-time"),
}

internal data class McpElicitationField(
    val title: String?,
    val description: String?,
    val kind: ElicitationFieldKind,
    val default: JsonElement?,
)

internal sealed interface ElicitationFieldKind {
    data class SingleChoice(val options: List<McpElicitationOption>) : ElicitationFieldKind

    data class MultipleChoice(
        val options: List<McpElicitationOption>,
        val minItems: Int?,
        val maxItems: Int?,
    ) : ElicitationFieldKind

    data object BooleanValue : ElicitationFieldKind

    data class Number(
        val integer: Boolean,
        val minimum: Double?,
        val maximum: Double?,
    ) : ElicitationFieldKind

    data class Text(
        val minLength: Int?,
        val maxLength: Int?,
        val format: ElicitationStringFormat?,
    ) : ElicitationFieldKind
}

internal fun parseElicitationRequest(
    raw: String,
    url: HttpUrl,
    threadId: String,
): ElicitationActionRequest? {
    val requestId = url.encodedPath.removePrefix(ElicitationPath)
    val claimedThread = url.queryParameter("threadId") ?: return null
    val encoded = url.queryParameter("payload") ?: return null
    if (
        !isStrictUuid(requestId) ||
            !isStrictUuid(claimedThread) ||
            !claimedThread.equals(threadId, ignoreCase = true) ||
            url.queryParameterNames != setOf("threadId", "payload") ||
            url.querySize != 2 ||
            url.fragment != null ||
            raw.length > 8192 ||
            raw.any { it < ' ' || it == '\u007f' } ||
            raw.encodeUtf8().size > 8192 ||
            url.toString().encodeUtf8().size > 8192
    )
        return null
    return ElicitationActionRequest(
        requestId.lowercase(Locale.ROOT),
        threadId.lowercase(Locale.ROOT),
        decodeElicitationPayload(encoded) ?: return null,
        encoded,
    )
}

private fun decodeElicitationPayload(encoded: String): McpElicitationPayload? {
    if (!base64Url.matches(encoded)) return null
    val bytes = encoded.decodeBase64() ?: return null
    if (bytes.base64Url().trimEnd('=') != encoded) return null
    return try {
        val json =
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray()))
                .toString()
                .removePrefix("\uFEFF")
        requireBoundedJsonDepth(json)
        parsePayload(Json.parseToJsonElement(json).objectValue())
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: CharacterCodingException) {
        null
    }
}

// The accepted schema has fewer than ten levels. Bound parsing cost even for malformed links.
private fun requireBoundedJsonDepth(json: String) {
    var depth = 0
    var quoted = false
    var escaped = false
    for (char in json) {
        when {
            escaped -> escaped = false
            quoted && char == '\\' -> escaped = true
            char == '"' -> quoted = !quoted
            quoted && char < ' ' -> throw IllegalArgumentException()
            quoted -> continue
            char == '{' || char == '[' -> require(++depth <= 10)
            char == '}' || char == ']' -> require(--depth >= 0)
        }
    }
}

internal fun parseMemberConfirmationPayload(
    payload: Map<String, JsonElement>,
): McpElicitationPayload {
    val json = JsonObject(payload)
    require(
        json.keys.all {
            it in setOf("v", "source", "title", "message", "requestedSchema", "toolContext")
        },
    )
    val toolContext = json["toolContext"]?.stringValue()?.trimElicitation()?.ifEmpty { null }
    return parseCommonPayload(json, requiresMemberConfirmation = true, toolContext = toolContext)
}

private fun parsePayload(payload: JsonObject): McpElicitationPayload {
    require(
        payload.keys.all {
            it in setOf("v", "source", "title", "message", "requestedSchema", "confirmation")
        },
    )
    val confirmation = payload["confirmation"]?.stringValue()
    require(confirmation == null || confirmation == "member")
    return parseCommonPayload(
        payload,
        requiresMemberConfirmation = confirmation == "member",
        toolContext = null,
    )
}

private fun parseCommonPayload(
    payload: JsonObject,
    requiresMemberConfirmation: Boolean,
    toolContext: String?,
): McpElicitationPayload {
    require(payload["v"].numberValue() == 1.0)
    val message = payload["message"].stringValue().trimElicitation()
    require(message.length in 1..2000)
    return McpElicitationPayload(
        source = payload.optionalText("source", 128),
        title = payload.optionalText("title", 128),
        message = message,
        schema = parseSchema(payload["requestedSchema"].objectValue()),
        requiresMemberConfirmation = requiresMemberConfirmation,
        toolContext = toolContext,
    )
}

private fun parseSchema(schema: JsonObject): McpElicitationSchema {
    require(
        schema.keys.all {
            it in
                setOf(
                    "\$schema",
                    "type",
                    "properties",
                    "required",
                    "title",
                    "description",
                    "additionalProperties",
                )
        },
    )
    require(schema["type"].stringValue() == "object")
    schema["\$schema"]?.let { require(it.stringValue().length <= 256) }
    schema.optionalText("title", 128)
    schema.optionalText("description", 512)
    schema["additionalProperties"]?.booleanValue()
    val properties = schema["properties"].objectValue()
    require(properties.size <= 16 && properties.keys.all(::validProperty))
    val required = schema["required"]?.arrayValue()?.map { it.stringValue() }.orEmpty()
    require(required.size <= 16 && required.distinct().size == required.size)
    require(required.all { it in properties })
    // JSON objects in the Web client enumerate array-index keys before other keys.
    val fields =
        properties.entries
            .sortedBy { (key, _) ->
                key.toLongOrNull()?.takeIf { it in 0..4_294_967_294 && it.toString() == key }
                    ?: Long.MAX_VALUE
            }
            .associate { (key, field) -> key to parseField(field.objectValue()) }
    return McpElicitationSchema(fields, required.toSet())
}

private fun validProperty(key: String) =
    key.length <= 64 && key.trimElicitation().isNotEmpty() && key !in reservedProperties

private fun parseField(field: JsonObject): McpElicitationField {
    val default = field["default"]
    val kind =
        when (val type = field["type"].stringValue()) {
            "string" -> parseStringField(field, default)
            "array" -> parseMultipleChoice(field, default)
            "boolean" -> {
                field.checkFieldKeys()
                default?.booleanValue()
                ElicitationFieldKind.BooleanValue
            }
            "number",
            "integer" -> {
                field.checkFieldKeys("minimum", "maximum")
                val minimum = field["minimum"]?.numberValue()
                val maximum = field["maximum"]?.numberValue()
                require(minimum == null || maximum == null || minimum <= maximum)
                default?.numberValue()?.let {
                    require(type != "integer" || it % 1.0 == 0.0)
                    require(
                        (minimum == null || it >= minimum) && (maximum == null || it <= maximum),
                    )
                }
                ElicitationFieldKind.Number(type == "integer", minimum, maximum)
            }
            else -> throw IllegalArgumentException()
        }
    return McpElicitationField(
        field.optionalText("title", 128),
        field.optionalText("description", 512),
        kind,
        default,
    )
}

private fun parseStringField(field: JsonObject, default: JsonElement?): ElicitationFieldKind {
    if ("oneOf" in field || "enum" in field) {
        val options =
            if ("oneOf" in field) {
                field.checkFieldKeys("oneOf")
                titledOptions(field["oneOf"])
            } else {
                field.checkFieldKeys("enum", "enumNames")
                enumOptions(field["enum"], field["enumNames"])
            }
        default?.let { value -> require(options.any { it.value == value.stringValue() }) }
        return ElicitationFieldKind.SingleChoice(options)
    }
    field.checkFieldKeys("minLength", "maxLength", "format")
    val min = field["minLength"]?.intIn(0..ElicitationMaxTextLength)
    val max = field["maxLength"]?.intIn(1..ElicitationMaxTextLength)
    require(min == null || max == null || min <= max)
    val format =
        field["format"]?.stringValue()?.let { value ->
            requireNotNull(ElicitationStringFormat.entries.firstOrNull { it.wireName == value })
        }
    default?.stringValue()?.let {
        require(it.codePointCount(0, it.length) <= ElicitationMaxTextLength)
    }
    return ElicitationFieldKind.Text(min, max, format)
}

private fun parseMultipleChoice(field: JsonObject, default: JsonElement?): ElicitationFieldKind {
    field.checkFieldKeys("items", "uniqueItems", "minItems", "maxItems")
    field["uniqueItems"]?.let { require(it.booleanValue()) }
    val min = field["minItems"]?.intIn(0..32)
    val max = field["maxItems"]?.intIn(1..32)
    require(min == null || max == null || min <= max)
    val items = field["items"].objectValue()
    val options =
        if ("enum" in items) {
            require(items.keys == setOf("type", "enum") && items["type"].stringValue() == "string")
            enumOptions(items["enum"])
        } else {
            require(items.keys.all { it == "anyOf" || it == "type" })
            items["type"]?.let { require(it.stringValue() == "string") }
            titledOptions(items["anyOf"])
        }
    default
        ?.arrayValue()
        ?.map { it.stringValue() }
        ?.let { values ->
            require(values.size <= 32 && values.distinct().size == values.size)
            require(values.all { value -> options.any { it.value == value } })
        }
    return ElicitationFieldKind.MultipleChoice(options, min, max)
}

private fun enumOptions(
    value: JsonElement?,
    names: JsonElement? = null,
): List<McpElicitationOption> {
    val values = value.arrayValue().map { it.stringValue() }
    val labels = names?.arrayValue()?.map { it.stringValue().trimElicitation() }
    require(labels == null || labels.size == values.size && labels.all { it.length in 1..128 })
    return values
        .mapIndexed { index, option -> McpElicitationOption(option, labels?.get(index) ?: option) }
        .also(::checkOptions)
}

private fun titledOptions(value: JsonElement?): List<McpElicitationOption> =
    value
        .arrayValue()
        .map {
            val option = it.objectValue()
            require(option.keys == setOf("const", "title"))
            val label = option["title"].stringValue().trimElicitation()
            require(label.length in 1..128)
            McpElicitationOption(option["const"].stringValue(), label)
        }
        .also(::checkOptions)

private fun checkOptions(options: List<McpElicitationOption>) {
    require(options.size in 1..32 && options.all { it.value.length in 1..256 })
    require(options.distinctBy { it.value }.size == options.size)
}

private fun JsonObject.checkFieldKeys(vararg extra: String) {
    require(keys.all { it in extra || it in setOf("type", "title", "description", "default") })
}

private fun JsonObject.optionalText(key: String, max: Int): String? =
    get(key)?.stringValue()?.let {
        require(it.length <= max)
        it.trimElicitation().ifEmpty { null }
    }

private fun JsonElement?.objectValue() = requireNotNull(this as? JsonObject)

private fun JsonElement?.arrayValue() = requireNotNull(this as? JsonArray)

private fun JsonElement?.stringValue() =
    requireNotNull((this as? JsonPrimitive)?.takeIf { it.isString }).content

private fun JsonElement.booleanValue(): Boolean {
    require(this == JsonPrimitive(true) || this == JsonPrimitive(false))
    return this == JsonPrimitive(true)
}

private fun JsonElement?.numberValue(): Double {
    val raw = requireNotNull((this as? JsonPrimitive)?.takeUnless { it.isString }).content
    require(jsonNumber.matches(raw))
    return requireNotNull(raw.toDoubleOrNull()?.takeIf { it.isFinite() })
}

private fun JsonElement.intIn(range: IntRange): Int {
    val value = numberValue()
    val integer = value.toInt()
    require(integer in range && value == integer.toDouble())
    return integer
}

internal fun String.trimElicitation(): String = trim {
    elicitationWhitespace.matches(it.toString())
}
