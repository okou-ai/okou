package ai.okou.android.chat

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8

internal const val ActionPayloadMaxUrlBytes = 8192

private const val DefaultMaxJsonDepth = 10

private val base64UrlPattern = Regex("[A-Za-z0-9_-]+")
private val strictJsonNumberPattern = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
internal val jsWhitespaceRuns =
    Regex(
        "[\\u0009-\\u000D\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+",
    )

internal data class PayloadActionUrlEnvelope(
    val requestId: String,
    val threadId: String,
    val encodedPayload: String,
    val json: JsonObject,
) {
    override fun toString() = "PayloadActionUrlEnvelope"
}

/**
 * Validates the shared `/<prefix>/<requestId>?payload=<base64url>&threadId=<threadId>` envelope and
 * decodes its payload into a strict RFC 8259-bounded JSON object.
 */
internal fun parsePayloadActionUrl(
    raw: String,
    url: HttpUrl,
    pathPrefix: String,
    threadId: String,
    maxUrlBytes: Int = ActionPayloadMaxUrlBytes,
    maxJsonDepth: Int = DefaultMaxJsonDepth,
): PayloadActionUrlEnvelope? {
    val requestId = url.encodedPath.removePrefix(pathPrefix)
    val claimedThread = url.queryParameter("threadId") ?: return null
    val encoded = url.queryParameter("payload") ?: return null
    if (
        !url.encodedPath.startsWith(pathPrefix) ||
            !isStrictUuid(requestId) ||
            !isStrictUuid(claimedThread) ||
            !claimedThread.equals(threadId, ignoreCase = true) ||
            url.queryParameterNames != setOf("threadId", "payload") ||
            url.querySize != 2 ||
            url.fragment != null ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty() ||
            raw.length > maxUrlBytes ||
            raw.trimJsWhitespace() != raw ||
            raw.any { it < ' ' || it == '\u007f' } ||
            raw.encodeUtf8().size > maxUrlBytes ||
            url.toString().encodeUtf8().size > maxUrlBytes
    ) {
        return null
    }
    val json = decodeStrictBase64UrlJsonObject(encoded, maxJsonDepth) ?: return null
    return PayloadActionUrlEnvelope(
        requestId = requestId.lowercase(Locale.ROOT),
        threadId = threadId.lowercase(Locale.ROOT),
        encodedPayload = encoded,
        json = json,
    )
}

internal fun decodeStrictBase64UrlJsonObject(
    encoded: String,
    maxDepth: Int = DefaultMaxJsonDepth,
): JsonObject? {
    if (!base64UrlPattern.matches(encoded) || encoded.length % 4 == 1) return null
    val bytes = encoded.decodeBase64() ?: return null
    if (bytes.base64Url().trimEnd('=') != encoded) return null
    val text =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray()))
                .toString()
                .removePrefix("\uFEFF")
        } catch (_: CharacterCodingException) {
            return null
        }
    return parseStrictJsonObject(text, maxDepth)
}

internal fun parseStrictJsonObject(json: String, maxDepth: Int = DefaultMaxJsonDepth): JsonObject? {
    if (!hasBoundedStrictJson(json, maxDepth)) return null
    return try {
        Json.parseToJsonElement(json) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun JsonElement?.strictJsonNumberOrNull(): Double? {
    val raw = (this as? JsonPrimitive)?.takeUnless { it.isString }?.content ?: return null
    if (!strictJsonNumberPattern.matches(raw)) return null
    return raw.toDoubleOrNull()?.takeIf { it.isFinite() }
}

internal fun String.trimJsWhitespace(): String {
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
