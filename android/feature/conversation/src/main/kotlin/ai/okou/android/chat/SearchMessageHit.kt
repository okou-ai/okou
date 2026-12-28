package ai.okou.android.chat

import ai.okou.android.api.generated.ChatMessageSearchResponseResultsItem
import ai.okou.android.api.generated.ChatMessageSearchResponseResultsItemMatchedMessageRole
import kotlin.time.Instant

/** [ranges] highlight [content]. [sourceRange] locates the match in the original message. */
data class SearchMessageHit(
    val threadId: String,
    val seqId: Long,
    val content: String,
    val ranges: List<IntRange>,
    val sourceRange: IntRange? = ranges.minByOrNull { it.first },
    val sentAt: Long? = null,
)

internal fun ChatMessageSearchResponseResultsItem.toSearchMessageHit(): SearchMessageHit? {
    val match = matchedMessage
    if (chatThreadId != match.chatThreadId) return null
    val ranges = matchedRanges.mapNotNull { range ->
        if (range.start < 0 || range.end <= range.start || range.end > match.content.length) null
        else range.start.toInt() until range.end.toInt()
    }
    val excerpt =
        if (match.role == ChatMessageSearchResponseResultsItemMatchedMessageRole.ASSISTANT)
            workspaceSearchMessageExcerpt(match.content, ranges)
        else null
    return SearchMessageHit(
        threadId = chatThreadId,
        seqId = match.seqId,
        content = excerpt?.text ?: match.content,
        ranges = excerpt?.ranges ?: ranges,
        sourceRange = excerpt?.sourceRange ?: ranges.minByOrNull { it.first },
        sentAt = Instant.parseOrNull(match.createdAt)?.toEpochMilliseconds(),
    )
}
