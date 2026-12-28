package ai.okou.android.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

const val ChatPayloadMaxJsonDepth = 10

private const val MaxConnectorSlugLength = 64
private val connectorSlugPattern = Regex("^[a-z0-9][a-z0-9-]*$")
private val strictJsonNumberPattern = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

fun isValidConnectorSlug(value: String?): Boolean =
    value != null &&
        value.length in 1..MaxConnectorSlugLength &&
        connectorSlugPattern.matches(value)

// Match ECMAScript String.trim. Kotlin whitespace differs for BOM and control characters.
fun Char.isWebWhitespace() =
    this in '\u0009'..'\u000d' ||
        this in '\u2000'..'\u200a' ||
        this in " \u00a0\u1680\u2028\u2029\u202f\u205f\u3000\ufeff"

fun String.trimJsWhitespace(): String = trim(Char::isWebWhitespace)

fun String.isBlankWebDraft(): Boolean = all(Char::isWebWhitespace)

// The public schemas count Unicode code points. Most strings fit without a second pass.
fun String.hasAtMostCodePoints(limit: Int): Boolean =
    length <= limit || codePointCount(0, length) <= limit

fun parseStrictJsonObject(json: String, maxDepth: Int = ChatPayloadMaxJsonDepth): JsonObject? {
    if (!hasBoundedStrictJson(json, maxDepth)) return null
    return try {
        Json.parseToJsonElement(json) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
}

fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

fun JsonObject.stringField(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

fun JsonElement?.messageParts(): JsonArray? {
    val document = this as? JsonObject ?: return null
    return (document["parts"] as? JsonArray)?.takeIf {
        (document["version"] as? JsonPrimitive)?.intOrNull == 1
    }
}

fun JsonElement?.strictJsonNumberOrNull(): Double? {
    val raw = (this as? JsonPrimitive)?.takeUnless { it.isString }?.content ?: return null
    if (!strictJsonNumberPattern.matches(raw)) return null
    return raw.toDoubleOrNull()?.takeIf { it.isFinite() }
}

private fun hasBoundedStrictJson(json: String, maxDepth: Int): Boolean {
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
                if (depth > maxDepth) return false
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
