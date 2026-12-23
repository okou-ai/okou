package ai.okou.android.chat

import java.net.URLDecoder
import java.security.MessageDigest
import kotlin.uuid.Uuid

private val inputNamespace = Uuid.parse("2ceda042-94b5-46b8-a2d9-fc3dcfa31222")

// Match gmailAttachmentInputId in api-contracts. UUIDv5 identifies a receipt, never a grant.
private fun gmailAttachmentInputId(threadId: String, eventId: String): String {
    val digest = MessageDigest.getInstance("SHA-1")
    digest.update(inputNamespace.toByteArray())
    val name = "${threadId.lowercase()}:${eventId.lowercase()}"
    val bytes = digest.digest(name.encodeToByteArray()).copyOf(Uuid.SIZE_BYTES)
    bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x50).toByte()
    bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
    return Uuid.fromByteArray(bytes).toString()
}

/** A single standalone request in one durable assistant event. Preserve the exact wire URL. */
class GmailAttachmentRequest
private constructor(
    val threadId: String,
    val eventId: String,
    val sourceUrl: String,
    val sender: String,
    val filenames: List<String>,
) {
    val inputId = gmailAttachmentInputId(threadId, eventId)

    companion object {
        private val link = Regex("""\[[^\]]+]\(([^)]+)\)""")
        private val email =
            Regex(
                """(?!\.)(?!.*\.\.)[a-zA-Z0-9_.'%+\-]*[a-zA-Z0-9_+%\-]@(?:[a-zA-Z0-9][a-zA-Z0-9\-]*\.)+[a-zA-Z]{2,}""",
            )
        private val messageId = Regex("[a-fA-F0-9]{1,32}")
        private val forbidden = Regex("""[\p{Cc}\p{Cf}\p{Cs}\\/\uFFFD]""")

        fun parse(
            threadId: String,
            eventId: String,
            source: String,
        ): GmailAttachmentRequest? {
            val path = "/chats/$threadId#gmail-attachment?"
            if (path !in source || !isStrictUuid(threadId) || !isStrictUuid(eventId)) return null
            val line =
                source.lineSequence().filter { path in it }.singleOrNull()?.trim() ?: return null
            val url = link.matchEntire(line)?.groupValues?.get(1) ?: line
            val prefix = if (url.startsWith(path)) path else "https://app.okou.ai$path"
            if (!url.startsWith(prefix) || url.length > 8192) return null
            val query = url.removePrefix(prefix)
            if (query.any { it.isWhitespace() || it == '#' }) return null
            val fields = mutableMapOf<String, MutableList<String>>()
            try {
                for (pair in query.split('&')) {
                    if ('=' !in pair) return null
                    val key = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
                    val value = URLDecoder.decode(pair.substringAfter('='), "UTF-8")
                    fields.getOrPut(key) { mutableListOf() }.add(value)
                }
            } catch (_: IllegalArgumentException) {
                return null
            }
            val sender = fields["from"]?.singleOrNull() ?: return null
            val files = fields["file"] ?: return null
            if (
                fields.size != 4 ||
                    !isStrictUuid(fields["connectionId"]?.singleOrNull()) ||
                    !messageId.matches(fields["messageId"]?.singleOrNull() ?: return null) ||
                    !email.matches(sender) ||
                    files.size !in 1..10 ||
                    files.distinct().size != files.size ||
                    files.any { it.isBlank() || it.length > 255 || forbidden.containsMatchIn(it) }
            )
                return null
            return GmailAttachmentRequest(threadId, eventId, url, sender, files.toList())
        }
    }

    override fun equals(other: Any?): Boolean =
        other is GmailAttachmentRequest &&
            threadId == other.threadId &&
            eventId == other.eventId &&
            sourceUrl == other.sourceUrl

    override fun hashCode(): Int =
        31 * (31 * threadId.hashCode() + eventId.hashCode()) + sourceUrl.hashCode()
}
