package ai.okou.android

import ai.okou.android.designsystem.components.statusandfeedback.*
import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OkouRunningSpinnerTest {
    private val motion = TestMotionDurationScale()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    @Test
    fun sharedClockTracksSubscribersPausesBelowStartedAndAvoidsRecomposition() {
        val platformScale = mutableFloatStateOf(1f)
        var maxState by mutableStateOf(Lifecycle.State.RESUMED)
        var count by mutableIntStateOf(0)
        var capturedClock: OkouAnimationClock? = null
        var spinnerCompositions = 0

        compose.setContent {
            OkouTheme(dark = false) {
                capturedClock = LocalOkouAnimationClock.current
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    ScopedEntryLifecycleOwner(maxState) {
                        Column {
                            repeat(count) { index ->
                                SideEffect { spinnerCompositions++ }
                                if (index == 0) {
                                    OkouActivityBadge(OkouBadgeKind.Running) {
                                        Box(Modifier.size(20.dp))
                                    }
                                } else {
                                    OkouRunningSpinner(Modifier.testTag("spinner_$index"))
                                }
                            }
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        val clock = requireNotNull(capturedClock)
        assertEquals(0, clock.subscriberCount)
        assertFalse(clock.active.value)

        compose.withManualClock {
            stepSnapshot { count = 3 }
            assertEquals(3, clock.subscriberCount)
            assertTrue(clock.active.value)

            val compositionsBeforeTicks = spinnerCompositions
            val startFrameMillis = clock.frameMillisState.longValue
            compose.mainClock.advanceTimeBy(OkouMotion.runningSpinMillis / 4L)
            assertNotEquals(startFrameMillis, clock.frameMillisState.longValue)
            assertEquals(compositionsBeforeTicks, spinnerCompositions)

            // Back-stacked destinations drop to CREATED while the host Activity stays RESUMED.
            stepSnapshot { maxState = Lifecycle.State.CREATED }
            assertEquals(0, clock.subscriberCount)
            assertFalse(clock.active.value)
            assertEquals(0L, clock.frameMillisState.longValue)
            compose.mainClock.advanceTimeBy(OkouMotion.runningSpinMillis / 4L)
            assertEquals(0L, clock.frameMillisState.longValue)

            // Visible underlays during predictive back move to STARTED and resume spinning.
            stepSnapshot { maxState = Lifecycle.State.STARTED }
            assertEquals(3, clock.subscriberCount)
            assertTrue(clock.active.value)
            compose.mainClock.advanceTimeBy(OkouMotion.runningSpinMillis / 4L)
            assertNotEquals(0L, clock.frameMillisState.longValue)

            stepSnapshot { count = 1 }
            assertEquals(1, clock.subscriberCount)
            assertTrue(clock.active.value)

            stepSnapshot { count = 0 }
            assertEquals(0, clock.subscriberCount)
            assertFalse(clock.active.value)
            assertEquals(0L, clock.frameMillisState.longValue)
        }
        compose.waitForIdle()
    }

    @Test
    fun reducedMotionDoesNotSubscribeAndSettlesIdle() {
        val platformScale = mutableFloatStateOf(0f)
        var capturedClock: OkouAnimationClock? = null

        compose.setContent {
            OkouTheme(dark = false) {
                capturedClock = LocalOkouAnimationClock.current
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    Column {
                        OkouRunningSpinner()
                        OkouActivityBadge(OkouBadgeKind.Running) { Box(Modifier.size(20.dp)) }
                    }
                }
            }
        }

        compose.waitForIdle()
        val clock = requireNotNull(capturedClock)
        assertEquals(0, clock.subscriberCount)
        assertFalse(clock.active.value)
        assertEquals(0L, clock.frameMillisState.longValue)
    }

    @Test
    fun nestedOkouThemeReusesParentAnimationClockForShimmerAndSpinner() {
        val platformScale = mutableFloatStateOf(1f)
        var outerClock: OkouAnimationClock? = null
        var innerClock: OkouAnimationClock? = null
        var active by mutableStateOf(false)

        compose.setContent {
            OkouTheme(dark = false) {
                outerClock = LocalOkouAnimationClock.current
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    OkouTheme(dark = true) {
                        innerClock = LocalOkouAnimationClock.current
                        if (active) {
                            Column {
                                OkouRunningSpinner()
                                OkouSkeletonBlock(Modifier.size(120.dp, 16.dp))
                            }
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        val clock = requireNotNull(outerClock)
        assertSame(clock, requireNotNull(innerClock))
        assertEquals(0, clock.subscriberCount)

        compose.withManualClock {
            stepSnapshot { active = true }
            assertEquals(2, clock.subscriberCount)
            assertTrue(clock.active.value)
            stepSnapshot { active = false }
            assertEquals(0, clock.subscriberCount)
            assertFalse(clock.active.value)
        }
        compose.waitForIdle()
    }

    @Test
    fun standaloneSpinnerAnimatesWithoutOkouThemeAndStopsOnReducedMotion() {
        val platformScale = mutableFloatStateOf(1f)
        var capturedClock: OkouAnimationClock? = null

        compose.withManualClock {
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                    capturedClock = LocalOkouAnimationClock.current
                    CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                        Box(Modifier.size(32.dp).background(Color.White).testTag("host")) {
                            OkouRunningSpinner()
                        }
                    }
                }
            }

            compose.drawFrame()
            assertNull(capturedClock)
            val initial = compose.onNodeWithTag("host").captureToImage().asAndroidBitmap()
            compose.mainClock.advanceTimeBy(OkouMotion.runningSpinMillis / 4L)
            val rotated = compose.onNodeWithTag("host").captureToImage().asAndroidBitmap()
            assertFalse("Expected standalone spinner arc to rotate", initial.sameAs(rotated))

            stepSnapshot { platformScale.floatValue = 0f }
        }
        compose.waitForIdle()
    }

    private fun stepSnapshot(update: () -> Unit) {
        compose.runOnUiThread { Snapshot.withMutableSnapshot { update() } }
        compose.drawFrame()
    }
}
