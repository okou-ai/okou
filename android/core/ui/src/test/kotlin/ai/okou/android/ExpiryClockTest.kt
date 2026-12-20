package ai.okou.android

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class ExpiryClockTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun rememberExpiryClockTicksAtOneMinuteThenRemainingDurationAndStopsAfterExpiry() {
        var fakeNow = Instant.fromEpochSeconds(1_000L)
        val expiry = Instant.fromEpochSeconds(1_090L)
        val observed = mutableListOf<Instant>()
        compose.setContent {
            val current = rememberExpiryClock(listOf(expiry), now = { fakeNow })
            if (observed.lastOrNull() != current) observed += current
        }
        compose.waitForIdle()
        assertEquals(listOf(Instant.fromEpochSeconds(1_000L)), observed)

        // First wake is capped at 1 minute (60s < 90s remaining).
        fakeNow += 59.seconds
        compose.mainClock.advanceTimeBy(59_000L)
        compose.waitForIdle()
        assertEquals(1, observed.size)

        fakeNow += 1.seconds
        compose.mainClock.advanceTimeBy(1_000L)
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(1_060L), observed.last())

        // Second wake uses the exact remaining 30s to expiry.
        fakeNow += 29.seconds
        compose.mainClock.advanceTimeBy(29_000L)
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(1_060L), observed.last())

        fakeNow += 1.seconds
        compose.mainClock.advanceTimeBy(1_000L)
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(1_090L), observed.last())

        // Once all expiries have elapsed, the clock stops ticking.
        val countAtExpiry = observed.size
        fakeNow += 120.seconds
        compose.mainClock.advanceTimeBy(120_000L)
        compose.waitForIdle()
        assertEquals(countAtExpiry, observed.size)
    }

    @Test
    fun rememberExpiryClockPausesBelowResumedAndRefreshesOnResume() {
        val owner = MutableLifecycleOwner()
        var fakeNow = Instant.fromEpochSeconds(2_000L)
        val expiry = Instant.fromEpochSeconds(2_500L)
        var latest: Instant? = null
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                latest = rememberExpiryClock(listOf(expiry), now = { fakeNow })
            }
        }
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(2_000L), latest)

        fakeNow += 90.seconds
        compose.mainClock.advanceTimeBy(90_000L)
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(2_000L), latest)

        // STARTED remains paused so off-screen/background destinations do not tick.
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.STARTED }
        fakeNow += 60.seconds
        compose.mainClock.advanceTimeBy(60_000L)
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(2_000L), latest)

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(2_150L), latest)

        // Dropping back to STARTED pauses ticking until RESUMED again.
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.STARTED }
        fakeNow += 120.seconds
        compose.mainClock.advanceTimeBy(120_000L)
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(2_150L), latest)

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(2_270L), latest)
    }

    @Test
    fun rememberExpiryClockMemoizesEmptyExpiriesAndResetsOnChangeWithoutRedundantTick() {
        var fakeNow = Instant.fromEpochSeconds(3_000L)
        var reads = 0
        val expiries = mutableStateOf<List<Instant>>(emptyList())
        val recomposeTick = mutableIntStateOf(0)
        var observed: Instant? = null
        compose.setContent {
            recomposeTick.intValue
            observed =
                rememberExpiryClock(expiries.value) {
                    reads += 1
                    fakeNow
                }
        }
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(3_000L), observed)
        assertEquals(1, reads)

        // Recomposition with empty expiries does not re-read the clock.
        fakeNow += 30.seconds
        compose.runOnIdle { recomposeTick.intValue += 1 }
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(3_000L), observed)
        assertEquals(1, reads)

        // Switching to non-empty expiries reads once synchronously with no redundant resume tick.
        compose.runOnIdle { expiries.value = listOf(fakeNow + 10.minutes) }
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(3_030L), observed)
        assertEquals(2, reads)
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

    private class MutableLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)

        override val lifecycle: Lifecycle
            get() = registry
    }
}
