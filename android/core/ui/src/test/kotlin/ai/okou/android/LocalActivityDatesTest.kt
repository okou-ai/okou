package ai.okou.android

import android.content.*
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS")
class LocalActivityDatesTest : CoreUiContentFixture() {

    @Test
    fun aSkippedMidnightStillStartsANewSection() {
        val beforeJump = millis("2024-03-10T04:59:59.999Z")
        val afterJump = millis("2024-03-10T05:00:00Z")
        val dates = havanaDatesAt("2024-03-10T15:00:00Z")
        val later = havanaDatesAt("2024-03-12T15:00:00Z")

        assertEquals("Yesterday", dates.dayLabel(dates.dayOf(beforeJump)))
        assertEquals("Today", dates.dayLabel(dates.dayOf(afterJump)))
        assertEquals("01:00", dates.clockTime(afterJump))
        assertEquals("Mar 10", later.dayLabel(later.dayOf(afterJump)))
    }

    @Test
    fun sortedRowsKeepLocalDayOrderAndUseClockTimesEvenOnOlderDates() {
        val dates = havanaDatesAt("2024-06-03T15:00:00Z")
        val futureYear = millis("2025-01-01T15:00:00Z")
        val tomorrow = millis("2024-06-04T15:00:00Z")
        val today = millis("2024-06-03T15:00:00Z")
        val yesterday = millis("2024-06-03T03:40:00Z")
        val yesterdayMorning = millis("2024-06-02T14:20:00Z")
        val old = millis("2023-12-28T15:00:00Z")
        val items = listOf(futureYear, tomorrow, today, yesterday, yesterdayMorning, old, null)
        val groups = dates.groupByDay(items) { it }

        val expected = listOf("Jan 1, 2025", "Jun 4", "Today", "Yesterday", "Dec 28, 2023", null)
        assertEquals(expected, groups.keys.map { it?.let(dates::dayLabel) })
        assertEquals(listOf(yesterday, yesterdayMorning), groups[dates.dayOf(yesterday)])
        assertEquals(listOf(null), groups[null])
        assertEquals("10:00", dates.clockTime(old))
        assertEquals("Dec 28, 2023", dates.timestamp(old))
        assertEquals("Jan 1, 2025", dates.timestamp(futureYear))
    }

    private fun millis(iso: String) = Instant.parse(iso).toEpochMilli()

    private fun havanaDatesAt(now: String) =
        LocalActivityDates(
            nowMillis = millis(now),
            zone = TimeZone.getTimeZone("America/Havana"),
            formatTime = SimpleDateFormat("HH:mm", Locale.ROOT),
            formatDate = SimpleDateFormat("MMM d, yyyy", Locale.ROOT),
            formatMonthDay = SimpleDateFormat("MMM d", Locale.ROOT),
            todayLabel = "Today",
            yesterdayLabel = "Yesterday",
        )
}
