package ai.okou.android.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ApiTimestampTest {
    @Test
    fun parsesUtcIsoAndSqlTimestampsWithOptionalFractionalSeconds() {
        val epochSeconds = 1_775_044_800_000L // 2026-04-01T12:00:00Z
        assertEquals(epochSeconds, parseApiTimestampMillis("2026-04-01T12:00:00Z"))
        assertEquals(epochSeconds, parseApiTimestampMillis("2026-04-01 12:00:00"))
        assertEquals(epochSeconds + 500L, parseApiTimestampMillis("2026-04-01T12:00:00.5Z"))
        assertEquals(epochSeconds + 120L, parseApiTimestampMillis("2026-04-01T12:00:00.12Z"))
        assertEquals(epochSeconds + 123L, parseApiTimestampMillis("2026-04-01T12:00:00.123999Z"))
    }

    @Test
    fun parsesPositiveAndNegativeNumericTimezoneOffsets() {
        val expected = parseApiTimestampMillis("2026-04-01T12:00:00Z")
        assertEquals(expected, parseApiTimestampMillis("2026-04-01T20:00:00+08:00"))
        assertEquals(expected, parseApiTimestampMillis("2026-04-01T20:00:00+0800"))
        assertEquals(expected, parseApiTimestampMillis("2026-04-01T07:30:00-04:30"))
        assertEquals(expected, parseApiTimestampMillis("2026-04-01T07:30:00-0430"))
    }

    @Test
    fun handlesLeapYearsAndRejectsInvalidCalendarOrMalformedValues() {
        val leapDay = parseApiTimestampMillis("2024-02-29T00:00:00Z")
        val nextDay = parseApiTimestampMillis("2024-03-01T00:00:00Z")
        assertEquals(86_400_000L, nextDay - leapDay)

        val invalid =
            listOf(
                "",
                "2026-04-01",
                "2025-02-29T00:00:00Z",
                "2026-04-01X12:00:00Z",
                "2026-04-01T24:00:00Z",
                "2026-04-01T12:00:00.Z",
                "2026-04-01T12:00:00Z+01:00",
                "2026-04-01T12:00:00+25:00",
                "2026-04-01T12:00:00+08",
                "2026-04-01T12:00:00+08-00",
            )
        invalid.forEach { raw ->
            assertThrows(ApiFailure.IncompatibleResponse::class.java) {
                parseApiTimestampMillis(raw)
            }
        }
    }
}
