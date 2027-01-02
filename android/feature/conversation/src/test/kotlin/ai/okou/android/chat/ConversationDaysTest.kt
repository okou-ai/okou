package ai.okou.android.chat

import ai.okou.android.LocalActivityDates
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationDaysTest {
    private val now = millis("2026-12-22T09:00:00Z")

    @Test
    fun aChatThatBeginsTodayNamesNoDay() {
        val labels = labels(prompt("a", "2026-12-22T08:00:00Z"), reply("b", "2026-12-22T08:01:00Z"))
        assertEquals(emptyMap<String, String>(), labels)
    }

    @Test
    fun eachNewDayIsNamedOnceOnItsFirstMessageAndTodayFollowsYesterday() {
        val labels =
            labels(
                prompt("old", "2026-12-18T08:00:00Z"),
                reply("old-reply", "2026-12-18T08:01:00Z"),
                prompt("yesterday", "2026-12-21T08:00:00Z"),
                reply("late", "2026-12-22T00:10:00Z"),
                prompt("today", "2026-12-22T08:00:00Z"),
            )
        val expected = mapOf("old" to "Dec 18", "yesterday" to "Yesterday", "late" to "Today")
        assertEquals(expected, labels)
    }

    @Test
    fun todayStaysUnnamedAfterAnOlderDay() {
        val labels =
            labels(prompt("old", "2026-12-18T08:00:00Z"), prompt("a", "2026-12-22T08:00:00Z"))
        assertEquals(mapOf("old" to "Dec 18"), labels)
    }

    @Test
    fun aStreamingReplyBelongsToToday() {
        val streaming = reply("live", null, streaming = true)
        val labels = labels(prompt("yesterday", "2026-12-21T23:59:00Z"), streaming)
        assertEquals(mapOf("yesterday" to "Yesterday", "live" to "Today"), labels)
    }

    @Test
    fun anInsertedEarlierMessageTakesTheDividerAcrossUndatedAndStatusRows() {
        val answer = reply("answer", "2026-12-21T10:00:00Z")
        val live = reply("live", null, streaming = true)
        assertEquals(mapOf("answer" to "Yesterday", "live" to "Today"), labels(answer, live))
        val inserted = prompt("inserted", "2026-12-21T09:00:00Z")
        val labels =
            labels(
                inserted,
                ConversationCompletion(inserted.key, null),
                reply("unknown", null),
                answer,
                live,
            )
        assertEquals(mapOf("inserted" to "Yesterday", "live" to "Today"), labels)
    }

    @Test
    fun onlyVisibleMessagesCountForYesterdayEvenWhenTimestampsAreOutOfOrder() {
        val yesterday = prompt("yesterday", "2026-12-21T08:00:00Z")
        val older = prompt("old", "2026-12-18T08:00:00Z")
        val today = prompt("today", "2026-12-22T08:00:00Z")
        assertEquals(
            mapOf("yesterday" to "Yesterday", "old" to "Dec 18", "today" to "Today"),
            labels(yesterday, older, today),
        )
        val blank = reply(" ", "2026-12-21T08:00:00Z")
        assertEquals(mapOf("old" to "Dec 18"), labels(older, blank, today))
    }

    @Test
    fun theSameMessagesRegroupAtMidnightAndInTheNewLocalTimeZoneAndLocale() {
        val evening = prompt("a", "2026-12-21T23:00:00Z")
        val night = reply("b", "2026-12-22T00:30:00Z")
        assertEquals(mapOf("a" to "Yesterday", "b" to "Today"), labels(evening, night))
        assertEquals(
            mapOf("a" to "Yesterday"),
            labels(evening, night, zone = "America/Los_Angeles"),
        )
        assertEquals(
            mapOf("a" to "déc. 21", "b" to "Yesterday"),
            labels(evening, night, clock = millis("2026-12-23T00:00:00Z"), locale = Locale.FRANCE),
        )
    }

    /** Query the lazy rows newest first, even though the input is chronological. */
    private fun labels(
        vararg rows: ConversationTimelineRow,
        clock: Long = now,
        zone: String = "UTC",
        locale: Locale = Locale.US,
    ): Map<String, String> {
        val dates =
            LocalActivityDates(
                clock,
                TimeZone.getTimeZone(zone),
                SimpleDateFormat("HH:mm", locale),
                SimpleDateFormat("MMM d, yyyy", locale),
                SimpleDateFormat("MMM d", locale),
                "Today",
                "Yesterday",
            )
        val timeline = rows.reversed()
        val days = ConversationDays(timeline, dates)
        return buildMap {
            timeline.forEachIndexed { index, row ->
                days.labelAt(index)?.let { put(row.key, it) }
            }
        }
    }

    private fun prompt(id: String, at: String) = message(id, HistoryRole.User, at)

    private fun reply(id: String, at: String?, streaming: Boolean = false) =
        message(id, HistoryRole.Assistant, at, streaming)

    private fun message(id: String, role: HistoryRole, at: String?, streaming: Boolean = false) =
        ConversationMessage(
            HistoryMessage(
                id,
                "run",
                role,
                textBlocks(id),
                streaming = streaming,
                occurredAtMillis = at?.let(::millis),
            ),
        )

    private fun millis(at: String) = Instant.parse(at).toEpochMilli()
}
