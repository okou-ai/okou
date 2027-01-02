package ai.okou.android.chat

import ai.okou.android.LocalActivityDates
import ai.okou.android.LocalCalendarDay

/** Resolve dividers only for requested items in the newest-first timeline. */
internal class ConversationDays(
    private val timeline: List<ConversationTimelineRow>,
    private val dates: LocalActivityDates,
) {
    private val dayOf = dates.dayLookup()

    // Timestamps can arrive out of order. A gap before Today doesn't rule out Yesterday elsewhere.
    private val hasYesterday by
        lazy(LazyThreadSafetyMode.NONE) {
            timeline.any { messageDay(it) == dates.yesterday }
        }

    fun labelAt(index: Int): String? {
        val day = messageDay(timeline[index]) ?: return null
        val previous =
            (index + 1 until timeline.size).firstNotNullOfOrNull { messageDay(timeline[it]) }
        if (day == previous) return null
        if (day == dates.today && previous != dates.yesterday && !hasYesterday) return null
        return dates.dayLabel(day)
    }

    private fun messageDay(row: ConversationTimelineRow): LocalCalendarDay? {
        if (row !is ConversationMessage || !row.opensDay()) return null
        return row.message.occurredAtMillis?.let(dayOf)
            ?: if (row.preview != null || row.message.streaming) dates.today else null
    }
}

private fun ConversationMessage.opensDay(): Boolean =
    message.role == HistoryRole.User || message.hasReplyBody() || feedbackHeaderPhase != null
