package ai.okou.android.chat

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/** Only the server interprets the workflow and filters in the saved fragment. */
@ConsistentCopyVisibility
data class GmailTriggerRequest
private constructor(
    val threadId: String,
    val eventId: String,
    val sourceUrl: String,
) {
    // Same UUIDv5 as gmailTriggerId on Web. The watch and the input share this identity.
    val id: String = run {
        val bytes =
            ByteBuffer.allocate(16)
                .putLong(namespace.mostSignificantBits)
                .putLong(namespace.leastSignificantBits)
        val hash = MessageDigest.getInstance("SHA-1")
        hash.update(bytes.array())
        val digest = hash.digest("${threadId.lowercase()}:${eventId.lowercase()}".toByteArray())
        digest[6] = (digest[6].toInt() and 0x0f or 0x50).toByte()
        digest[8] = (digest[8].toInt() and 0x3f or 0x80).toByte()
        ByteBuffer.wrap(digest).run { UUID(long, long).toString() }
    }

    override fun toString() = "GmailTriggerRequest($eventId)"

    companion object {
        private val namespace = UUID.fromString("5aa21bf4-8499-4f5c-94b5-36c5f45942cd")
        private val link = Regex("""\[[^\]]+]\(([^)]+)\)""")

        fun parse(threadId: String, eventId: String, source: String): GmailTriggerRequest? {
            if (!isStrictUuid(threadId) || !isStrictUuid(eventId)) return null
            val prefix = "/chats/$threadId#gmail-trigger?"
            val line = source.lineSequence().singleOrNull { prefix in it }?.trim() ?: return null
            val url = link.matchEntire(line)?.groupValues?.get(1) ?: line
            if (
                !url.startsWith(prefix) ||
                    url.length !in (prefix.length + 1)..8192 ||
                    url.drop(prefix.length).any { it.isWhitespace() || it == '#' }
            )
                return null
            return GmailTriggerRequest(threadId, eventId, url)
        }
    }
}
