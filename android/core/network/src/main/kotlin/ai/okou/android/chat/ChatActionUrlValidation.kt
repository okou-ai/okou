package ai.okou.android.chat

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import okhttp3.HttpUrl

private val invalidPercentPattern = Regex("%(?![0-9a-fA-F]{2})")
private val percentRunPattern = Regex("(?:%[0-9a-fA-F]{2})+")

fun chatActionIdMatches(claimedId: String?, authoritativeId: String): Boolean =
    isStrictUuid(claimedId) &&
        isStrictUuid(authoritativeId) &&
        claimedId!!.lowercase(Locale.ROOT) == authoritativeId.lowercase(Locale.ROOT)

fun isValidOptionalCallback(url: HttpUrl, authoritativeId: String): Boolean {
    if ("callbackPrompt" !in url.queryParameterNames && "threadId" !in url.queryParameterNames) {
        return true
    }
    return isValidRequiredCallback(url, authoritativeId)
}

fun isValidRequiredCallback(url: HttpUrl, authoritativeId: String): Boolean {
    val callbackPrompt = url.queryParameter("callbackPrompt")
    val threadId = url.queryParameter("threadId")
    return callbackPrompt != null &&
        callbackPrompt.isNotBlank() &&
        threadId != null &&
        chatActionIdMatches(threadId, authoritativeId)
}

fun hasValidPercentEncoding(value: String): Boolean {
    if (invalidPercentPattern.containsMatchIn(value)) return false
    val decoder =
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
    for (match in percentRunPattern.findAll(value)) {
        val raw = match.value
        val bytes = ByteArray(raw.length / 3)
        for (index in bytes.indices) {
            bytes[index] = raw.substring(index * 3 + 1, index * 3 + 3).toInt(16).toByte()
        }
        try {
            val decoded = decoder.decode(ByteBuffer.wrap(bytes)).toString()
            if (!decoded.toByteArray(Charsets.UTF_8).contentEquals(bytes)) return false
        } catch (_: CharacterCodingException) {
            return false
        }
    }
    return true
}
