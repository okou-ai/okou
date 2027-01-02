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

@Volatile var dayBaseline = false
@Volatile var dayOutput: RunOutputModel? = null

internal inline fun <T> dayProbe(name: String, block: () -> T): T {
    val start = android.os.Debug.threadCpuTimeNanos()
    val result = block()
    val cpu = android.os.Debug.threadCpuTimeNanos() - start
    android.os.Trace.beginSection("pass:$name:$cpu")
    android.os.Trace.endSection()
    return result
}

fun daySample(context: android.content.Context, daily: Boolean, turns: Int, round: Int): String {
    val dates = LocalActivityDates.forContext(context)
    val start = java.time.Instant.parse("2026-11-30T12:00:00Z").toEpochMilli()
    val rows =
        List(2 * turns) { index ->
            val at = start - (index / 2) * (if (daily) 86_400_000L else 60_000L)
            ConversationMessage(
                HistoryMessage(
                    java.util.UUID.randomUUID().toString(),
                    "run",
                    if (index % 2 == 0) HistoryRole.Assistant else HistoryRole.User,
                    listOf(HistoryBlock(HistoryBlockKind.Text, "Message")),
                    occurredAtMillis = at,
                ),
            )
        }
    val eager = conversationDayLabels(rows, dates)
    val days = ConversationDays(rows, dates)
    for (i in rows.indices) check(days.labelAt(i) == eager[rows[i].key])
    val report = StringBuilder()
    fun measure(label: String, repeats: Int, block: () -> Int) {
        fun bytes() =
            checkNotNull(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")).toLong()
        val before = bytes()
        var total = 0
        val elapsed = android.os.SystemClock.elapsedRealtimeNanos()
        val cpu = android.os.Debug.threadCpuTimeNanos()
        repeat(repeats) { total += block() }
        val time = android.os.Debug.threadCpuTimeNanos() - cpu
        val wall = android.os.SystemClock.elapsedRealtimeNanos() - elapsed
        val allocated = bytes() - before
        report.appendLine("$turns,$daily,$round,$label,$repeats,$time,$wall,$allocated,$total")
    }
    fun labels(old: Boolean) {
        if (old) measure("eager", 5) { conversationDayLabels(rows, dates).size }
        else
            measure("eight", 10) {
                val pass = ConversationDays(rows, dates)
                (0..7).sumOf { pass.labelAt(it)?.length ?: 0 }
            }
    }
    labels(round % 2 == 0)
    labels(round % 2 != 0)
    for (where in listOf(4, rows.size * 4 / 5)) {
        val id = rows[where].key
        val timeline: List<ConversationTimelineRow> = rows
        measure("anchor-$where", 50) {
            timeline.indexOfFirst { it is ConversationMessage && (it.key == id || it.includes(id)) }
        }
    }
    return report.toString()
}
