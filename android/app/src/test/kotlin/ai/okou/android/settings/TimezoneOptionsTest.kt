package ai.okou.android.settings

import ai.okou.android.TestOkouApplication
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.preferences.timezoneOptions
import android.content.Context
import android.icu.util.TimeZone
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class TimezoneOptionsTest {
    @Test
    fun timezoneOrderAccountsForDaylightSavingAndSortsEqualOffsetsByCity() {
        val utcName =
            ApplicationProvider.getApplicationContext<Context>()
                .getString(UiR.string.settings_timezone_utc)
        val winter =
            timezoneOptions(
                "Europe/London",
                Locale.US,
                utcName,
                Instant.parse("2026-01-15T12:00:00Z").toEpochMilli(),
            )
        val summer =
            timezoneOptions(
                "Europe/London",
                Locale.US,
                utcName,
                Instant.parse("2026-07-15T12:00:00Z").toEpochMilli(),
            )
        val londonInWinter = winter.indexOfFirst { it.id == "Europe/London" }
        val monroviaInWinter = winter.indexOfFirst { it.id == "Africa/Monrovia" }
        val londonInSummer = summer.indexOfFirst { it.id == "Europe/London" }
        val monroviaInSummer = summer.indexOfFirst { it.id == "Africa/Monrovia" }
        assertEquals(0, winter[londonInWinter].offsetMinutes)
        assertEquals(0, winter[monroviaInWinter].offsetMinutes)
        assertTrue(londonInWinter < monroviaInWinter)
        assertEquals(60, summer[londonInSummer].offsetMinutes)
        assertEquals(0, summer[monroviaInSummer].offsetMinutes)
        assertTrue(monroviaInSummer < londonInSummer)
        val offsets = summer.mapNotNull { it.offsetMinutes }
        assertEquals(offsets.sorted(), offsets)
    }

    @Test
    @Config(sdk = [28, 35])
    fun savedIanaAliasUsesTheLocalizedNameOfItsCanonicalZone() {
        val saved = "Asia/Kathmandu"
        val canonical = TimeZone.getCanonicalID(saved)
        val options = timezoneOptions(saved, Locale.SIMPLIFIED_CHINESE, "协调世界时")
        assertTrue(options.any { it.id == "Pacific/Chatham" })
        assertTrue(options.any { it.id == "Etc/UTC" })
        val matching = options.filter { TimeZone.getCanonicalID(it.id) == canonical }
        assertEquals(saved, matching.single().id)
        assertEquals("加德满都", matching.single().name)
    }
}
