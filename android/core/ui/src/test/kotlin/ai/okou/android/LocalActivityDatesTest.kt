package ai.okou.android

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class LocalActivityDatesTest {
    @get:Rule val compose = createComposeRule()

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

    @Test
    fun formatClockTimeAndShortDateTimeHonorHourCycleAndExplicitZone() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val setting = Settings.System.TIME_12_24
        val previousHourCycle = Settings.System.getString(context.contentResolver, setting)
        val instant = millis("2026-02-02T18:30:00Z")
        val utc = TimeZone.getTimeZone("UTC")
        val pacific = TimeZone.getTimeZone("America/Los_Angeles")
        try {
            Settings.System.putString(context.contentResolver, setting, "24")
            assertEquals("18:30", formatClockTime(context, Locale.US, instant, utc))
            assertEquals("10:30", formatClockTime(context, Locale.US, instant, pacific))
            val utc24 = formatShortDateTime(context, Locale.US, instant, utc)
            assertTrue("Expected 24h UTC time in $utc24", utc24.contains("18:30"))
            assertTrue("Expected year in $utc24", utc24.contains("2026"))

            Settings.System.putString(context.contentResolver, setting, "12")
            val utc12 = formatClockTime(context, Locale.US, instant, utc)
            assertTrue(
                "Expected 12h UTC time in $utc12",
                utc12.contains("6:30") && utc12.contains("PM"),
            )
            val japan12 = formatClockTime(context, Locale.JAPAN, instant, utc)
            assertTrue(
                "Expected Japanese 12h UTC time in $japan12",
                japan12.contains("6:30") && !japan12.contains("PM"),
            )
            val pacific12 = formatShortDateTime(context, Locale.US, instant, pacific)
            assertTrue(
                "Expected 12h Pacific time in $pacific12",
                pacific12.contains("10:30") && pacific12.contains("AM"),
            )
        } finally {
            Settings.System.putString(context.contentResolver, setting, previousHourCycle)
        }
    }

    @Test
    fun rememberShortDateTimeRefreshesOnTimeZoneAndHourCycleChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val setting = Settings.System.TIME_12_24
        val previousHourCycle = Settings.System.getString(context.contentResolver, setting)
        val previousZone = TimeZone.getDefault()
        val instant = millis("2026-02-02T18:30:00Z")
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            Settings.System.putString(context.contentResolver, setting, "24")
            compose.setContent { Text(rememberShortDateTime(instant)) }
            compose.onNodeWithText("18:30", substring = true).assertIsDisplayed()

            compose.runOnIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                context.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            compose.waitUntil(3_000) {
                runCatching {
                        compose.onNodeWithText("10:30", substring = true).assertExists()
                        true
                    }
                    .getOrDefault(false)
            }

            compose.runOnIdle { Settings.System.putString(context.contentResolver, setting, "12") }
            compose.waitUntil(3_000) {
                runCatching {
                        compose.onNodeWithText("AM", substring = true).assertExists()
                        true
                    }
                    .getOrDefault(false)
            }
        } finally {
            Settings.System.putString(context.contentResolver, setting, previousHourCycle)
            TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun localSystemTimeFormatRevisionAvoidsPerReaderReceiversAndUpdatesAllReaders() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val setting = Settings.System.TIME_12_24
        val previousHourCycle = Settings.System.getString(context.contentResolver, setting)
        val previousZone = TimeZone.getDefault()
        val firstInstant = millis("2026-02-02T18:30:00Z")
        val secondInstant = millis("2026-02-02T19:45:00Z")
        val provided = mutableIntStateOf(0)
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            Settings.System.putString(context.contentResolver, setting, "24")
            compose.setContent {
                CompositionLocalProvider(LocalSystemTimeFormatRevision provides provided) {
                    Column {
                        Text(rememberShortDateTime(firstInstant))
                        Text(rememberShortDateTime(secondInstant))
                    }
                }
            }
            compose.onNodeWithText("18:30", substring = true).assertIsDisplayed()
            compose.onNodeWithText("19:45", substring = true).assertIsDisplayed()

            compose.runOnIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                context.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            compose.onNodeWithText("18:30", substring = true).assertIsDisplayed()
            compose.onNodeWithText("19:45", substring = true).assertIsDisplayed()

            compose.runOnIdle {
                Settings.System.putString(context.contentResolver, setting, "12")
                provided.intValue++
            }
            compose.waitUntil(3_000) {
                runCatching {
                        compose
                            .onNode(
                                hasText("10:30", substring = true) and
                                    hasText("AM", substring = true),
                            )
                            .assertExists()
                        compose
                            .onNode(
                                hasText("11:45", substring = true) and
                                    hasText("AM", substring = true),
                            )
                            .assertExists()
                        true
                    }
                    .getOrDefault(false)
            }
        } finally {
            Settings.System.putString(context.contentResolver, setting, previousHourCycle)
            TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun provideSystemTimeFormatRevisionSharesOneProviderAndRespectsOuterOverride() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val setting = Settings.System.TIME_12_24
        val previousHourCycle = Settings.System.getString(context.contentResolver, setting)
        val previousZone = TimeZone.getDefault()
        val firstInstant = millis("2026-02-02T18:30:00Z")
        val secondInstant = millis("2026-02-02T19:45:00Z")
        val overrideRevision = mutableIntStateOf(0)
        val useOverride = mutableStateOf(false)
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            Settings.System.putString(context.contentResolver, setting, "24")
            compose.setContent {
                if (useOverride.value) {
                    CompositionLocalProvider(
                        LocalSystemTimeFormatRevision provides overrideRevision,
                    ) {
                        ProvideSystemTimeFormatRevision {
                            Column {
                                Text(rememberShortDateTime(firstInstant))
                                Text(rememberShortDateTime(secondInstant))
                            }
                        }
                    }
                } else {
                    ProvideSystemTimeFormatRevision {
                        Column {
                            Text(rememberShortDateTime(firstInstant))
                            Text(rememberShortDateTime(secondInstant))
                        }
                    }
                }
            }
            compose.onNodeWithText("18:30", substring = true).assertIsDisplayed()
            compose.onNodeWithText("19:45", substring = true).assertIsDisplayed()

            // Without an outer override, the root provider refreshes all descendants.
            compose.runOnIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                context.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            compose.waitUntil(3_000) {
                runCatching {
                        compose.onNodeWithText("10:30", substring = true).assertExists()
                        compose.onNodeWithText("11:45", substring = true).assertExists()
                        true
                    }
                    .getOrDefault(false)
            }

            // With an outer override, nested root providers reuse it instead of registering again.
            compose.runOnIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
                useOverride.value = true
            }
            compose.onNodeWithText("18:30", substring = true).assertIsDisplayed()
            compose.runOnIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                context.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            compose.onNodeWithText("18:30", substring = true).assertIsDisplayed()
            compose.runOnIdle { overrideRevision.intValue++ }
            compose.waitUntil(3_000) {
                runCatching {
                        compose.onNodeWithText("10:30", substring = true).assertExists()
                        true
                    }
                    .getOrDefault(false)
            }
        } finally {
            Settings.System.putString(context.contentResolver, setting, previousHourCycle)
            TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun compactTimestampAndForContextMatchClockSameYearAndPriorYearRules() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val setting = Settings.System.TIME_12_24
        val previousHourCycle = Settings.System.getString(context.contentResolver, setting)
        val utc = TimeZone.getTimeZone("UTC")
        try {
            Settings.System.putString(context.contentResolver, setting, "24")
            val now = millis("2025-12-17T12:00:00Z")
            val dates = LocalActivityDates.forContext(context, nowMillis = now, zone = utc)

            assertEquals("Today", dates.dayLabel(dates.dayOf(now)))
            assertEquals(
                "Yesterday",
                dates.dayLabel(dates.dayOf(millis("2025-12-16T12:00:00Z"))),
            )
            assertEquals("Today 09:15", dates.timestamp(millis("2025-12-17T09:15:00Z")))
            assertEquals("09:15", dates.compactTimestamp(millis("2025-12-17T09:15:00Z")))
            val sameYear = dates.compactTimestamp(millis("2025-11-05T12:00:00Z"))
            assertTrue("Expected month/day without year in $sameYear", sameYear.contains("Nov"))
            assertTrue("Did not expect current year in $sameYear", !sameYear.contains("2025"))
            val priorYear = dates.compactTimestamp(millis("2024-12-20T12:00:00Z"))
            assertTrue(
                "Expected month/day and year in $priorYear",
                priorYear.contains("Dec") && priorYear.contains("2024"),
            )
        } finally {
            Settings.System.putString(context.contentResolver, setting, previousHourCycle)
        }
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
