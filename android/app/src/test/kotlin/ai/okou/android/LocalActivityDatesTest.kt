package ai.okou.android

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
@Config(sdk = [24, 35])
class LocalActivityDatesTest {
    @Test
    fun bothOccurrencesOfLocalMidnightBelongToTheSameDay() {
        val previousDate = millis("2024-11-03T03:59:59.999Z")
        val firstHalfPastMidnight = millis("2024-11-03T04:30:00Z")
        val secondHalfPastMidnight = millis("2024-11-03T05:30:00Z")
        val sameDay = havanaDatesAt("2024-11-03T15:00:00Z")
        val nextDay = havanaDatesAt("2024-11-04T15:00:00Z")

        assertEquals(sameDay.dayOf(firstHalfPastMidnight), sameDay.dayOf(secondHalfPastMidnight))
        assertEquals("Yesterday", sameDay.dayLabel(sameDay.dayOf(previousDate)))
        assertEquals("Nov 2", nextDay.dayLabel(nextDay.dayOf(previousDate)))
        for (createdAt in listOf(firstHalfPastMidnight, secondHalfPastMidnight)) {
            assertEquals("Today", sameDay.dayLabel(sameDay.dayOf(createdAt)))
            assertEquals("Today 00:30", sameDay.timestamp(createdAt))
            assertEquals("Yesterday", nextDay.dayLabel(nextDay.dayOf(createdAt)))
            assertEquals("Yesterday 00:30", nextDay.timestamp(createdAt))
        }
        val later = havanaDatesAt("2024-11-05T15:00:00Z")
        assertEquals("Nov 3", later.dayLabel(later.dayOf(secondHalfPastMidnight)))
    }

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
        val groups =
            dates.groupByDay(
                listOf(futureYear, tomorrow, today, yesterday, yesterdayMorning, old, null),
            ) {
                it
            }

        assertEquals(
            listOf("Jan 1, 2025", "Jun 4", "Today", "Yesterday", "Dec 28, 2023", null),
            groups.keys.map { it?.let(dates::dayLabel) },
        )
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
