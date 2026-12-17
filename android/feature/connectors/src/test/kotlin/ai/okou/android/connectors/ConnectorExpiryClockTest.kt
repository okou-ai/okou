package ai.okou.android.connectors

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class ConnectorExpiryClockTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun rememberConnectorExpiryClockTicksAtOneMinuteThenRemainingDurationAndStopsAfterExpiry() {
        var fakeNow = Instant.fromEpochSeconds(1_000L)
        val expiry = Instant.fromEpochSeconds(1_090L)
        val observed = mutableListOf<Instant>()
        compose.setContent {
            val current = rememberConnectorExpiryClock(listOf(expiry), now = { fakeNow })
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
    fun rememberConnectorExpiryClockPausesBelowStartedAndRefreshesOnStart() {
        val owner = MutableLifecycleOwner()
        var fakeNow = Instant.fromEpochSeconds(2_000L)
        val expiry = Instant.fromEpochSeconds(2_300L)
        var latest: Instant? = null
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                latest = rememberConnectorExpiryClock(listOf(expiry), now = { fakeNow })
            }
        }
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(2_000L), latest)

        fakeNow += 90.seconds
        compose.mainClock.advanceTimeBy(90_000L)
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(2_000L), latest)

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.STARTED }
        compose.waitForIdle()
        assertEquals(Instant.fromEpochSeconds(2_090L), latest)
    }

    private class MutableLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)

        override val lifecycle: Lifecycle
            get() = registry
    }
}
