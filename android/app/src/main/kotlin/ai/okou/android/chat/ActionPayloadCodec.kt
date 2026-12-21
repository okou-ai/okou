package ai.okou.android.chat

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8

internal const val ActionPayloadMaxUrlBytes = 8192

private val base64UrlPattern = Regex("[A-Za-z0-9_-]+")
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
    maxJsonDepth: Int = ChatPayloadMaxJsonDepth,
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
    maxDepth: Int = ChatPayloadMaxJsonDepth,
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

internal fun String.trimJsWhitespace(): String = trim(Char::isWebWhitespace)
