package ai.okou.android.chat

import com.github.f4b6a3.uuid.factory.standard.NameBasedSha1Factory

// Match Web's gmailTriggerId UUIDv5. This identifies a receipt and grants no access.
private val triggerIds = NameBasedSha1Factory("5aa21bf4-8499-4f5c-94b5-36c5f45942cd")

/** Only the server interprets the workflow and filters in the saved fragment. */
@ConsistentCopyVisibility
data class GmailTriggerRequest
private constructor(
    val threadId: String,
    val eventId: String,
    val sourceUrl: String,
) {
    val id = triggerIds.create("${threadId.lowercase()}:${eventId.lowercase()}").toString()

    override fun toString() = "GmailTriggerRequest($eventId)"

    companion object {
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
