package ai.okou.android.settings

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.preferences.TimezoneOptionStore
import ai.okou.android.preferences.timezoneOptions
import android.content.Context
import android.icu.util.TimeZone
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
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
    fun storePrepareMatchesPureOptionsAcrossCanonicalAliasesUtcAndUnknownZones() = runBlocking {
        val store = TimezoneOptionStore(Dispatchers.Default)

        val cases =
            listOf(
                "Europe/London",
                "Asia/Shanghai",
                "Etc/UTC",
                "UTC",
                "Etc/GMT",
                "Asia/Kathmandu",
                "US/Eastern",
                "Custom/Unknown",
            )
        for (zoneId in cases) {
            val expected = timezoneOptions(zoneId, Locale.US, utcName, january)
            assertTrue(zoneId, expected.any { it.id == zoneId })
            val prepared = store.prepare(zoneId, Locale.US, utcName, january)
            assertEquals("Mismatch for $zoneId", expected, prepared)
            assertSame(prepared, store.getIfValid(zoneId, Locale.US, utcName, january))
        }
        // Any canonical zone shares the same cached list within the constant-offset window.
        val canonicalLondon = store.getIfValid("Europe/London", Locale.US, utcName, january)
        val canonicalTokyo =
            store.getIfValid("Asia/Tokyo", Locale.US, utcName, january + 3_600_000L)
        assertNotNull(canonicalLondon)
        assertSame(canonicalLondon, canonicalTokyo)
    }

    @Test
    fun storeDropsStaleOffsetPeriodsAndLocalesAcrossDstBoundaries() = runBlocking {
        val store = TimezoneOptionStore(Dispatchers.Default)
        val beforeFallback = Instant.parse("2026-10-25T00:59:59.999Z").toEpochMilli()
        val atFallback = Instant.parse("2026-10-25T01:00:00.000Z").toEpochMilli()

        val firstHour = store.prepare("Europe/London", Locale.US, utcName, beforeFallback)
        assertEquals(60, firstHour.first { it.id == "Europe/London" }.offsetMinutes)
        assertSame(firstHour, store.getIfValid("Europe/London", Locale.US, utcName, beforeFallback))
        assertNull(store.getIfValid("Europe/London", Locale.US, utcName, atFallback))

        val secondHour = store.prepare("Europe/London", Locale.US, utcName, atFallback)
        assertEquals(0, secondHour.first { it.id == "Europe/London" }.offsetMinutes)
        assertNull(store.getIfValid("Europe/London", Locale.US, utcName, beforeFallback))
        assertSame(secondHour, store.getIfValid("Europe/London", Locale.US, utcName, atFallback))

        val zhLocale = Locale.forLanguageTag("zh-Hans")
        val zh = store.prepare("Asia/Shanghai", zhLocale, "协调世界时", atFallback)
        assertEquals("上海", zh.first { it.id == "Asia/Shanghai" }.name)
        assertEquals(timezoneOptions("Asia/Shanghai", zhLocale, "协调世界时", atFallback), zh)
        assertNull(store.getIfValid("Europe/London", Locale.US, utcName, atFallback))
        assertSame(zh, store.getIfValid("Asia/Shanghai", zhLocale, "协调世界时", atFallback))
    }

    @Test
    fun storeRunsOffMainThreadAndDoesNotPublishWhenCancelled() = runBlocking {
        val dispatched = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val ranOnMain = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "timezone-options-test").apply { isDaemon = true }
        }
        val dispatcher =
            object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    dispatched.countDown()
                    executor.execute {
                        try {
                            if (Looper.myLooper() == Looper.getMainLooper()) ranOnMain.set(true)
                            release.await(10, TimeUnit.SECONDS)
                            block.run()
                        } finally {
                            finished.countDown()
                        }
                    }
                }
            }
        val store = TimezoneOptionStore(dispatcher)
        try {
            var caughtCancellation = false
            val job =
                launch(Dispatchers.Unconfined) {
                    try {
                        store.prepare("Asia/Shanghai", Locale.US, utcName, january)
                    } catch (_: CancellationException) {
                        caughtCancellation = true
                    }
                }
            assertTrue(dispatched.await(5, TimeUnit.SECONDS))
            job.cancel()
            release.countDown()
            job.join()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertTrue(caughtCancellation)
            assertFalse(ranOnMain.get())
            assertNull(store.getIfValid("Asia/Shanghai", Locale.US, utcName, january))
        } finally {
            release.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }
}
