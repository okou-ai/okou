package ai.okou.android.chat

import ai.okou.android.LocalActivityDates
import ai.okou.android.LocalCalendarDay

/**
 * The day labels of the rows that open a new calendar day, by row key; [timeline] is newest first.
 *
 * As on iOS, only what a reader sees as a message starts a day: a prompt, a reply, or a failure
 * under its own avatar, each on the day it was written. Today is named only after a visible
 * yesterday, because a chat that begins today needs no date.
 */
internal fun conversationDayLabels(
    timeline: List<ConversationTimelineRow>,
    dates: LocalActivityDates,
): Map<String, String> {
    val dayOf = dates.dayLookup()
    val starts = mutableListOf<Pair<String, LocalCalendarDay>>()
    for (row in timeline.asReversed()) {
        if (row !is ConversationMessage || !row.opensDay()) continue
        // A message still on its way has no confirmed time yet; it was written just now.
        val day =
            row.message.occurredAtMillis?.let(dayOf)
                ?: if (row.preview != null || row.message.streaming) dates.today else continue
        if (starts.lastOrNull()?.second != day) starts += row.key to day
    }
    val showsToday = starts.any { it.second == dates.yesterday }
    return starts
        .filter { (_, day) -> day != dates.today || showsToday }
        .associate { (key, day) -> key to dates.dayLabel(day) }
}

private fun ConversationMessage.opensDay(): Boolean =
    message.role == HistoryRole.User || message.hasReplyBody() || feedbackHeaderPhase != null
