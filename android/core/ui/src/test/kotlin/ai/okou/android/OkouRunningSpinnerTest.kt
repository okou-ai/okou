package ai.okou.android

import ai.okou.android.designsystem.components.statusandfeedback.*
import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OkouRunningSpinnerTest : CoreUiActivityFixture() {

    @Test
    fun spinnerAndLoadingMarkPauseOffscreenAndResumeWhenVisible() {
        var maxState by mutableStateOf(Lifecycle.State.CREATED)
        val clock = compose.setAnimationContent {
            ScopedEntryLifecycleOwner(maxState) {
                Column {
                    OkouRunningSpinner()
                    OkouLoadingMark()
                }
            }
        }

        compose.withManualClock {
            // Predictive back reveals the paused destination at STARTED.
            for (visible in listOf(Lifecycle.State.RESUMED, Lifecycle.State.STARTED)) {
                stepSnapshot { maxState = visible }
                clock.assertSubscribers(2)
                compose.mainClock.advanceTimeBy(OkouMotion.runningSpinMillis / 4L)
                assertNotEquals(0L, clock.frameMillisState.longValue)
                stepSnapshot { maxState = Lifecycle.State.CREATED }
                clock.assertSubscribers(0)
                compose.mainClock.advanceTimeBy(OkouMotion.runningSpinMillis / 4L)
                assertEquals(0L, clock.frameMillisState.longValue)
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun reducedMotionDoesNotSubscribeAndSettlesIdle() = compose.checkReducedMotion {
        Column {
            OkouRunningSpinner()
            OkouLoadingMark()
            OkouActivityBadge(OkouBadgeKind.Running) { Box(Modifier.size(20.dp)) }
        }
    }

    @Test
    fun nestedOkouThemeReusesParentAnimationClockForShimmerAndSpinner() {
        var innerClock: OkouAnimationClock? = null
        var active by mutableStateOf(false)

        val clock = compose.setAnimationContent {
            OkouTheme(dark = true) {
                innerClock = LocalOkouAnimationClock.current
                if (active)
                    Column {
                        OkouRunningSpinner()
                        OkouSkeletonBlock(Modifier.size(120.dp, 16.dp))
                    }
            }
        }
        assertSame(clock, requireNotNull(innerClock))

        compose.withManualClock {
            stepSnapshot { active = true }
            clock.assertSubscribers(2)
            stepSnapshot { active = false }
            clock.assertSubscribers(0)
        }
        compose.waitForIdle()
    }

    private fun stepSnapshot(update: () -> Unit) {
        compose.runOnUiThread { Snapshot.withMutableSnapshot { update() } }
        compose.drawFrame()
    }
}
