package ai.okou.android

import ai.okou.android.designsystem.components.statusandfeedback.LocalOkouRunningSpinnerClock
import ai.okou.android.designsystem.components.statusandfeedback.OkouActivityBadge
import ai.okou.android.designsystem.components.statusandfeedback.OkouBadgeKind
import ai.okou.android.designsystem.components.statusandfeedback.OkouRunningSpinner
import ai.okou.android.designsystem.components.statusandfeedback.OkouRunningSpinnerClock
import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
        var capturedClock: OkouRunningSpinnerClock? = null
        var spinnerCompositions = 0

        compose.setContent {
            OkouTheme(dark = false) {
                capturedClock = LocalOkouRunningSpinnerClock.current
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
            val startTurn = clock.turnState.floatValue
            compose.mainClock.advanceTimeBy(OkouMotion.runningSpinMillis / 4L)
            assertNotEquals(startTurn, clock.turnState.floatValue)
            assertEquals(compositionsBeforeTicks, spinnerCompositions)

            // Back-stacked destinations drop to CREATED while the host Activity stays RESUMED.
            stepSnapshot { maxState = Lifecycle.State.CREATED }
            assertEquals(0, clock.subscriberCount)
            assertFalse(clock.active.value)
            assertEquals(0f, clock.turnState.floatValue)
            compose.mainClock.advanceTimeBy(OkouMotion.runningSpinMillis / 4L)
            assertEquals(0f, clock.turnState.floatValue)

            // Visible underlays during predictive back move to STARTED and resume spinning.
            stepSnapshot { maxState = Lifecycle.State.STARTED }
            assertEquals(3, clock.subscriberCount)
            assertTrue(clock.active.value)
            compose.mainClock.advanceTimeBy(OkouMotion.runningSpinMillis / 4L)
            assertNotEquals(0f, clock.turnState.floatValue)

            stepSnapshot { count = 1 }
            assertEquals(1, clock.subscriberCount)
            assertTrue(clock.active.value)

            stepSnapshot { count = 0 }
            assertEquals(0, clock.subscriberCount)
            assertFalse(clock.active.value)
            assertEquals(0f, clock.turnState.floatValue)
        }
        compose.waitForIdle()
    }

    @Test
    fun reducedMotionDoesNotSubscribeAndSettlesIdle() {
        val platformScale = mutableFloatStateOf(0f)
        var capturedClock: OkouRunningSpinnerClock? = null

        compose.setContent {
            OkouTheme(dark = false) {
                capturedClock = LocalOkouRunningSpinnerClock.current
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
        assertEquals(0f, clock.turnState.floatValue)
    }

    @Test
    fun nestedOkouThemeReusesParentSpinnerClock() {
        var outerClock: OkouRunningSpinnerClock? = null
        var innerClock: OkouRunningSpinnerClock? = null

        compose.setContent {
            OkouTheme(dark = false) {
                outerClock = LocalOkouRunningSpinnerClock.current
                OkouTheme(dark = true) { innerClock = LocalOkouRunningSpinnerClock.current }
            }
        }

        compose.waitForIdle()
        assertSame(requireNotNull(outerClock), requireNotNull(innerClock))
    }

    @Test
    fun standaloneSpinnerAnimatesWithoutOkouThemeAndStopsOnReducedMotion() {
        val platformScale = mutableFloatStateOf(1f)
        var capturedClock: OkouRunningSpinnerClock? = null

        compose.withManualClock {
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                    capturedClock = LocalOkouRunningSpinnerClock.current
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
