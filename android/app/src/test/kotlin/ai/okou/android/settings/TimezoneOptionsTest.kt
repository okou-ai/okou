package ai.okou.android.settings

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.preferences.TimezoneOptionStore
import ai.okou.android.preferences.timezoneOptions
import android.content.Context
import android.icu.util.TimeZone
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class TimezoneOptionsTest {
    private val utcName by lazy {
        ApplicationProvider.getApplicationContext<Context>()
            .getString(UiR.string.settings_timezone_utc)
    }
    private val january = Instant.parse("2026-01-15T12:00:00Z").toEpochMilli()

    @Test
    fun timezoneOrderAccountsForDaylightSavingAndSortsEqualOffsetsByCity() {
        val winter = timezoneOptions("Europe/London", Locale.US, utcName, january)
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
        val utc = options.single { it.id == "Etc/UTC" }
        assertEquals("协调世界时", utc.name)
        assertEquals(0, utc.offsetMinutes)
        val matching = options.filter { TimeZone.getCanonicalID(it.id) == canonical }
        assertEquals(saved, matching.single().id)
        assertEquals("加德满都", matching.single().name)
    }

    @Test
    @Config(sdk = [28, 35])
    fun savedAliasesAndUnknownZonesStaySelectableAcrossCacheHits() = runBlocking {
        val store = TimezoneOptionStore(Dispatchers.Default)
        for (id in listOf("UTC", "Etc/GMT", "Asia/Kathmandu", "US/Eastern", "Custom/Unknown")) {
            val choices = store.prepare(id, Locale.US, utcName, january)
            assertEquals(id, 1, choices.count { it.id == id })
            assertEquals(choices, store.getIfValid(id, Locale.US, utcName, january))
        }
    }

    @Test
    fun storeDropsStaleOffsetPeriodsAndLocalesAcrossDstBoundaries() = runBlocking {
        val store = TimezoneOptionStore(Dispatchers.Default)
        val beforeFallback = Instant.parse("2026-10-25T00:59:59.999Z").toEpochMilli()
        val atFallback = Instant.parse("2026-10-25T01:00:00.000Z").toEpochMilli()

        val firstHour = store.prepare("Europe/London", Locale.US, utcName, beforeFallback)
        assertEquals(60, firstHour.first { it.id == "Europe/London" }.offsetMinutes)
        assertNull(store.getIfValid("Europe/London", Locale.US, utcName, atFallback))

        val secondHour = store.prepare("Europe/London", Locale.US, utcName, atFallback)
        assertEquals(0, secondHour.first { it.id == "Europe/London" }.offsetMinutes)
        assertNull(store.getIfValid("Europe/London", Locale.US, utcName, beforeFallback))

        val zhLocale = Locale.forLanguageTag("zh-Hans")
        val zh = store.prepare("Asia/Shanghai", zhLocale, "协调世界时", atFallback)
        assertEquals("上海", zh.first { it.id == "Asia/Shanghai" }.name)
        assertNull(store.getIfValid("Europe/London", Locale.US, utcName, atFallback))
    }
}
