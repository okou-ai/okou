package ai.okou.android

import ai.okou.android.preferences.timezoneOptions
import ai.okou.android.web.AuthenticatedWebOpener
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.browser.customtabs.CustomTabsIntent
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import java.util.Locale
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebLinksTest {
    @Test
    fun launchModesReportMissingOrBlockedHandlers() {
        val url = "https://example.com/path?request=123".toHttpUrl()
        for (failure in
            listOf(ActivityNotFoundException("No handler"), SecurityException("Blocked"))) {
            val context =
                object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
                    override fun startActivity(intent: Intent) {
                        throw failure
                    }

                    override fun startActivity(intent: Intent, options: Bundle?) {
                        throw failure
                    }
                }
            assertFalse(openWebLink(context, url))
            assertFalse(openMailLink(context, "mailto:team@example.org"))
        }
    }

    @Test
    fun openWebLinkRoutesEligibleUrlsToAuthenticatedWebOpenerAndFallsBackToCustomTabs() {
        val launchedIntents = mutableListOf<Intent>()
        val context =
            object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
                override fun startActivity(intent: Intent) {
                    launchedIntents += intent
                }

                override fun startActivity(intent: Intent, options: Bundle?) {
                    launchedIntents += intent
                }
            }
        val openedInApp = mutableListOf<Pair<HttpUrl, String>>()
        val opener =
            AuthenticatedWebOpener(
                canOpen = { it.host == "app.okou.ai" },
                open = { target, title -> openedInApp += target to title },
            )

        val firstPartyUrl = "https://app.okou.ai/?settings=billing&billingView=plans".toHttpUrl()
        assertTrue(openWebLink(context, firstPartyUrl, opener, "Upgrade workspace plan"))
        assertTrue(openWebLink(context, "https://app.okou.ai/computers", opener, "Cloud Computers"))
        assertEquals(
            listOf(
                firstPartyUrl to "Upgrade workspace plan",
                "https://app.okou.ai/computers".toHttpUrl() to "Cloud Computers",
            ),
            openedInApp,
        )
        assertTrue(launchedIntents.isEmpty())

        val externalUrl = "https://pv-secret.okou.app/deck?slide=2".toHttpUrl()
        assertTrue(openWebLink(context, externalUrl, opener, "Deck"))
        assertTrue(openWebLink(context, "https://example.com/docs", null))
        assertEquals(2, launchedIntents.size)
        assertEquals(externalUrl.toString(), launchedIntents[0].dataString)
        assertTrue(launchedIntents[0].hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertEquals("https://example.com/docs", launchedIntents[1].dataString)
        assertTrue(launchedIntents[1].hasExtra(CustomTabsIntent.EXTRA_SESSION))
    }

    @Test
    fun emailLaunchUsesSendToAndPreservesTheEncodedDestination() {
        val uri = "mailto:user%2Btag@example.org?subject=Release%20notes"
        var launched: Intent? = null
        val context =
            object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
                override fun startActivity(intent: Intent) {
                    launched = intent
                }
            }

        assertTrue(openMailLink(context, uri))
        assertEquals(Intent.ACTION_SENDTO, launched?.action)
        assertEquals(uri, launched?.dataString)
    }

    @Test
    fun formatRemainingDurationFormatsMinutesHoursDaysAndClampsNonPositiveToOneMinute() {
        assertEquals("1 minute", formatRemainingDuration(Locale.US, (-5).seconds))
        assertEquals("1 minute", formatRemainingDuration(Locale.US, 0.seconds))
        assertEquals("1 minute", formatRemainingDuration(Locale.US, 1.seconds))
        assertEquals("45 minutes", formatRemainingDuration(Locale.US, 45.minutes))
        assertEquals("1 hour", formatRemainingDuration(Locale.US, 1.hours))
        assertEquals("7 days", formatRemainingDuration(Locale.US, 7.days - 1.milliseconds))
        val hoursAndMinutes = formatRemainingDuration(Locale.US, 2.hours + 30.minutes)
        assertTrue(hoursAndMinutes.contains("2 hours") && hoursAndMinutes.contains("30 minutes"))
        val daysAndHours = formatRemainingDuration(Locale.US, 6.days + 23.hours + 16.minutes)
        assertTrue(daysAndHours.contains("6 days") && daysAndHours.contains("23 hours"))
    }

    @Test
    fun timezoneOptionsIncludeCurrentZoneAndUtc() {
        val options = timezoneOptions("Asia/Shanghai", Locale.US, "UTC", atMillis = 0L)
        assertTrue(options.any { it.id == "Asia/Shanghai" })
        assertTrue(options.any { it.id == "Etc/UTC" && it.name == "UTC" && it.offsetMinutes == 0 })
    }

    @Test
    fun memorySnapshotsExpireAfterTenMinutesOfDeepSleep() {
        val mark = MemorySnapshotClock.markNow()
        val wrapped =
            TimedMemorySnapshot(
                "snapshot",
                monotonicTimeSource { MemorySnapshotClock.nowMillis() }.markNow(),
            )
        val uptime = SystemClock.uptimeMillis()

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(599_999))
        assertTrue(mark.isFreshMemorySnapshot())
        assertTrue(wrapped.isFresh())

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        assertFalse(mark.isFreshMemorySnapshot())
        assertFalse(wrapped.isFresh())
        assertEquals(uptime, SystemClock.uptimeMillis())
    }
}
